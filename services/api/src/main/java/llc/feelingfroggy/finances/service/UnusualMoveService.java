package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.sql.Array;
import java.sql.Date;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import llc.feelingfroggy.finances.domain.Dates;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Whether a share's latest move is unusual for that share (M13c): ranked against its own daily moves over the
 * closes kept, and never a fixed percent. The only place this is worked out.
 *
 * <p>Nothing is fetched for it. A move is larger than usual when it is larger in size than 97.5% of the
 * others. It is a fact about the past and says nothing about what comes next.
 */
@Service
public class UnusualMoveService {

    static final int CLOSES_NEEDED = 120;
    static final int SESSIONS = 500;
    /** In tenths of a percent, so that the comparison is between whole numbers. */
    private static final int LARGER_THAN = 975;
    /** Two closes further apart than this have a session between them that nobody kept. */
    private static final int LONGEST_WEEKEND = 5;
    /** A split of three for two looks like a fall of a third. */
    private static final BigDecimal COULD_BE_A_SPLIT = new BigDecimal("0.30");

    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
    private static final MathContext EXACT = MathContext.DECIMAL64;

    /**
     * @param outcome {@code unusual}, {@code usual}, {@code not_enough_history}, {@code split} (it cannot be
     *     told from one), or {@code not_applicable}
     * @param says that in words; null when there is nothing to say
     * @param rank only the comparison, for a line that already has the move; null unless unusual
     * @param day the session the move was in; null with no move
     * @param larger how many of the {@code sessions} moved more
     * @param live whether it is a trade of a session that may still be going, and not a close
     */
    public record Verdict(String outcome, String says, String rank, LocalDate day, int sessions, int larger,
                          boolean live, String source) {

        public boolean unusual() {
            return "unusual".equals(outcome);
        }
    }

    private record Quoted(String symbol, String kind, BigDecimal price, BigDecimal previous, Instant asOf,
                          LocalDate closeDate, boolean official, String source) {
    }

    private record Close(LocalDate day, BigDecimal close, BigDecimal split) {
    }

    private final JdbcTemplate jdbc;
    private final Clock clock;

    public UnusualMoveService(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public Verdict of(long securityId) {
        Optional<Quoted> quoted = jdbc.query("""
            SELECT k.symbol, k.kind, q.price, q.previous_close, q.as_of, q.close_date, q.official, q.source
            FROM v_latest_quote q JOIN v_security_kind k ON k.security_id = q.security_id
            WHERE q.security_id = ?
            """, (rs, i) -> new Quoted(rs.getString("symbol"), rs.getString("kind"), rs.getBigDecimal("price"),
                rs.getBigDecimal("previous_close"), rs.getObject("as_of", OffsetDateTime.class).toInstant(),
                rs.getObject("close_date", LocalDate.class), rs.getBoolean("official"), rs.getString("source")),
            securityId).stream().findFirst();
        if (quoted.isEmpty()) {
            return nothing("not_applicable", null, null);
        }
        Quoted q = quoted.get();
        // A coin's day ends at another hour, and a fund's one price a day falls when it pays out.
        if ("cash".equals(q.kind()) || Symbols.crypto(q.symbol()) || (q.closeDate() != null && !q.official())
                || q.previous() == null || q.previous().signum() == 0) {
            return nothing("not_applicable", null, null);
        }
        LocalDate day = q.closeDate() != null ? q.closeDate() : q.asOf().atZone(NEW_YORK).toLocalDate();
        BigDecimal move = q.price().divide(q.previous(), EXACT).subtract(BigDecimal.ONE);
        String split = splitThatDay(securityId, day, move);
        if (split != null) {
            return nothing("split", split, day);
        }

        List<Close> closes = closes(securityId, day, "fake".equals(q.source()));
        // The first of them is only what the second is measured from, so its own split does not matter.
        if (closes.stream().skip(1).anyMatch(c -> c.split() == null)) {
            return nothing("split", "Its moves are not compared with one another: the source of its past prices did "
                + "not say whether it split in those days.", day);
        }
        List<BigDecimal> moves = moves(closes, missing(securityId));
        if (moves.size() < CLOSES_NEEDED - 1) {
            return nothing("not_enough_history", closes.size() < CLOSES_NEEDED
                ? closes.size() + " closing prices are kept from before that day, and " + CLOSES_NEEDED
                    + " are needed to say whether a move is unusual for it."
                : "Too many days are missing from the closing prices kept to say whether a move is unusual for it.", day);
        }
        BigDecimal size = move.abs();
        int smaller = (int) moves.stream().filter(m -> m.compareTo(size) < 0).count();
        int larger = (int) moves.stream().filter(m -> m.compareTo(size) > 0).count();
        if (size.signum() == 0 || smaller * 1000L < moves.size() * (long) LARGER_THAN) {
            return new Verdict("usual", null, null, day, moves.size(), larger, q.closeDate() == null, q.source());
        }
        String rank = "In the " + moves.size() + " sessions kept, "
            + (larger == 0 ? "no day" : "only " + larger + (larger == 1 ? " day" : " days")) + " moved more.";
        LocalDate today = Instant.now(clock).atZone(NEW_YORK).toLocalDate();
        String says = q.symbol() + (move.signum() < 0 ? " fell " : " rose ")
            + size.movePointRight(2).setScale(1, RoundingMode.HALF_UP).toPlainString() + "% "
            + (day.equals(today) ? "today" : "on " + Dates.date(day)) + ". " + rank;
        return new Verdict("unusual", says, rank, day, moves.size(), larger, q.closeDate() == null, q.source());
    }

    private static Verdict nothing(String outcome, String says, LocalDate day) {
        return new Verdict(outcome, says, null, day, 0, 0, false, null);
    }

    /**
     * A price after a split beside a close before it is no move. Why it cannot be compared, or null when it
     * can. A large one that nobody has checked for a split could be one.
     */
    private String splitThatDay(long securityId, LocalDate day, BigDecimal move) {
        List<Boolean> known = jdbc.query("""
            SELECT EXISTS (SELECT 1 FROM jsonb_path_query(p.answer, '$.splits[*]') s
                           WHERE s ->> 'exDate' = ?) AS split,
                   (p.answered_at AT TIME ZONE 'America/New_York')::date >= ? AS checked
            FROM symbol_profile p
            WHERE p.security_id = ? AND p.part = 'actions' AND p.answer ->> 'outcome' IN ('found', 'nothing_in_range')
            """, (rs, i) -> rs.getBoolean("split") ? Boolean.TRUE : rs.getBoolean("checked") ? Boolean.FALSE : null,
            day.toString(), Date.valueOf(day), securityId);
        if (known.contains(Boolean.TRUE)) {
            return "It split on " + Dates.date(day) + ", so that day's price is not compared with the one before.";
        }
        return move.abs().compareTo(COULD_BE_A_SPLIT) < 0 || known.contains(Boolean.FALSE) ? null
            : "The price moved by as much as a split would move it, and nobody has said yet whether it split on "
                + Dates.date(day) + ".";
    }

    /** The newest from before the day, oldest first: one more than the sessions, to measure the first from. */
    private List<Close> closes(long securityId, LocalDate day, boolean fake) {
        return jdbc.query("""
            SELECT close_date, close, split_factor FROM daily_close
            WHERE security_id = ? AND close_date < ? AND (source = 'fake') = ?
            ORDER BY close_date DESC LIMIT ?
            """, (rs, i) -> new Close(rs.getObject("close_date", LocalDate.class), rs.getBigDecimal("close"),
                rs.getBigDecimal("split_factor")), securityId, Date.valueOf(day), fake, SESSIONS + 1).reversed();
    }

    private List<LocalDate> missing(long securityId) {
        return jdbc.query("SELECT missing FROM close_backfill WHERE security_id = ?", (rs, i) -> {
            Array days = rs.getArray(1);
            return Arrays.stream((Date[]) days.getArray()).map(Date::toLocalDate).toList();
        }, securityId).stream().findFirst().orElse(List.of());
    }

    /** The size of each session's move, in the shares of its own day. Over a missing day it is two moves. */
    private static List<BigDecimal> moves(List<Close> closes, List<LocalDate> missing) {
        var moves = new ArrayList<BigDecimal>();
        for (int i = 1; i < closes.size(); i++) {
            Close before = closes.get(i - 1);
            Close now = closes.get(i);
            if (ChronoUnit.DAYS.between(before.day(), now.day()) > LONGEST_WEEKEND
                    || missing.stream().anyMatch(d -> d.isAfter(before.day()) && d.isBefore(now.day()))) {
                continue;
            }
            moves.add(now.close().multiply(now.split(), EXACT).divide(before.close(), EXACT)
                .subtract(BigDecimal.ONE).abs());
        }
        return moves;
    }
}
