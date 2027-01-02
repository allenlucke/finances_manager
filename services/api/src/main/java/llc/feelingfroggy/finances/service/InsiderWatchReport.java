package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import llc.feelingfroggy.finances.ai.MarketDataClient;
import llc.feelingfroggy.finances.config.InsiderWatchProperties;
import llc.feelingfroggy.finances.domain.Dates;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * What the record of insider filings has in it so far, in sentences with their counts (M13l, D-19). It only
 * reads. Nothing here says to buy, and an average is given only with {@value #ENOUGH} cases behind it.
 */
@Service
public class InsiderWatchReport {

    static final int ENOUGH = 30;
    private static final int NEWEST = 100;
    /** A difference between two clocks this large would be most of what is measured. */
    private static final BigDecimal CLOCKS_APART = new BigDecimal("3");

    /** Seen while the list was being read steadily, and accepted while the market was open. */
    private static final String TIMED = "(f.since_last_look <= " + InsiderWatchService.STEADY_SECONDS
        + " AND COALESCE(f.accepted_at, f.listed_accepted_at) >= d.opens_at)";
    private static final String SECONDS =
        "extract(epoch FROM f.first_seen_at - COALESCE(f.accepted_at, f.listed_accepted_at))";

    private final JdbcTemplate jdbc;
    private final MarketDataClient marketData;
    private final SymbolNames names;
    private final InsiderWatchProperties settings;
    private final Clock clock;

    public InsiderWatchReport(JdbcTemplate jdbc, MarketDataClient marketData, SymbolNames names,
                              InsiderWatchProperties settings, Clock clock) {
        this.jdbc = jdbc;
        this.marketData = marketData;
        this.names = names;
        this.settings = settings;
        this.clock = clock;
    }

    /**
     * @param on whether it looks at all
     * @param standing whether it does and when, or the setting that stops it
     * @param cautions to be read before any figure
     * @param troubles the newest stretches it could not look in, a sentence each
     * @param purchases the newest {@value #NEWEST} of {@code recorded}
     */
    public record Report(boolean on, String standing, List<String> cautions, LocalDate since, Seen seen,
                         int recorded, Moves moves, List<String> troubles, List<Purchase> purchases) {
    }

    /**
     * @param filings every Form 4 and 4/A seen
     * @param timed those the seconds are of: accepted in the session, and on the list for the first time while it
     *     was being read every few seconds
     */
    public record Seen(int filings, int timed, boolean tooFew, BigDecimal median, BigDecimal quarter,
                       BigDecimal threeQuarters, BigDecimal fastest, BigDecimal slowest, String says) {
    }

    /**
     * From the ask when it was seen to that day's close, in percent, beside SPY's from its own ask.
     *
     * @param average null while there are too few
     */
    public record Moves(int counted, boolean tooFew, BigDecimal average, BigDecimal spyAverage, String says) {
    }

    /**
     * @param timed whether {@code seconds} says anything about the SEC's delay
     * @param closeNote why there is no close, or null
     * @param movePct null when there was no ask or is no close
     */
    public record Purchase(long id, String symbol, String name, String relationship, BigDecimal dollars,
                           BigDecimal lowestPrice, Instant acceptedAt, Instant firstSeenAt, BigDecimal seconds,
                           boolean timed, List<Quoted> quotes, BigDecimal close, BigDecimal spyClose,
                           String closeFrom, String closeNote, BigDecimal movePct, BigDecimal spyMovePct) {
    }

    /**
     * @param moment {@code sight}, {@code minute_1} or {@code minute_5}
     * @param note why there is no price, or whose quotes these are
     */
    public record Quoted(String moment, String outcome, String note, Instant askedAt, BigDecimal bid, BigDecimal ask,
                         Instant quotedAt, BigDecimal price, Instant tradedAt, BigDecimal spyBid, BigDecimal spyAsk,
                         Instant spyQuotedAt, BigDecimal spyPrice, Instant spyTradedAt, String source, String feed) {
    }

    public Report of(Long userId) {
        String off = !settings.enabled() ? "It is off. INSIDER_WATCH_ENABLED=true turns it on." : filingsOff();
        Seen seen = seen(userId);
        Moves moves = moves(userId);
        List<Purchase> purchases = purchases(userId);
        LocalDate since = jdbc.queryForObject("SELECT min(day) FROM insider_watch_day WHERE user_id = ?",
            LocalDate.class, userId);
        Integer recorded = jdbc.queryForObject("SELECT count(*) FROM insider_purchase WHERE user_id = ?", Integer.class,
            userId);
        return new Report(off == null, off != null ? off
            : "It looks at the SEC's list every two to three seconds from 9:30 AM to 4:00 PM in New York, on trading days.",
            cautions(userId, moves), since, seen, recorded == null ? 0 : recorded, moves, troubles(userId), purchases);
    }

    /** Asked of the service on this machine, and never of the SEC. */
    private String filingsOff() {
        var status = marketData.status();
        return status == null ? null : status.filingsOff();
    }

    private List<String> cautions(Long userId, Moves moves) {
        var said = new ArrayList<String>();
        said.add("This is a record of what was seen. Nothing was bought, and it is not a reason to buy.");
        boolean fake = Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM insider_purchase_quote WHERE user_id = ? AND source = 'fake')", Boolean.class,
            userId));
        if (fake) {
            said.add("Some of these quotes are fake.");
        }
        said.add("The quotes are from one exchange (IEX), which has a small part of all trading. What a buyer would have "
            + "paid can be different.");
        if (moves.tooFew()) {
            said.add("Fewer than " + ENOUGH + " cases is too few to say anything about what the shares did.");
        }
        BigDecimal apart = jdbc.queryForObject("""
            SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY extract(epoch FROM first_seen_at - sec_clock_at))::numeric
            FROM (SELECT first_seen_at, sec_clock_at FROM insider_filing_seen
                  WHERE user_id = ? AND sec_clock_at IS NOT NULL ORDER BY id DESC LIMIT 200) newest
            """, BigDecimal.class, userId);
        if (apart != null && apart.abs().compareTo(CLOCKS_APART) > 0) {
            said.add("This computer's clock is about " + tenth(apart.abs()).toPlainString() + " seconds "
                + (apart.signum() > 0 ? "ahead of" : "behind") + " the SEC's, and the seconds below are off by that much.");
        }
        return said;
    }

    private Seen seen(Long userId) {
        return jdbc.queryForObject("""
            SELECT count(*) AS filings, count(*) FILTER (WHERE %1$s) AS timed,
                   (percentile_cont(0.5) WITHIN GROUP (ORDER BY %2$s) FILTER (WHERE %1$s))::numeric AS median,
                   (percentile_cont(0.25) WITHIN GROUP (ORDER BY %2$s) FILTER (WHERE %1$s))::numeric AS quarter,
                   (percentile_cont(0.75) WITHIN GROUP (ORDER BY %2$s) FILTER (WHERE %1$s))::numeric AS three_quarters,
                   min(%2$s) FILTER (WHERE %1$s) AS fastest, max(%2$s) FILTER (WHERE %1$s) AS slowest
            FROM insider_filing_seen f JOIN insider_watch_day d ON d.user_id = f.user_id AND d.day = f.session_day
            WHERE f.user_id = ?
            """.formatted(TIMED, SECONDS), (rs, i) -> {
                int filings = rs.getInt("filings");
                int timed = rs.getInt("timed");
                BigDecimal median = tenth(rs.getBigDecimal("median"));
                BigDecimal quarter = tenth(rs.getBigDecimal("quarter"));
                BigDecimal threeQuarters = tenth(rs.getBigDecimal("three_quarters"));
                BigDecimal fastest = tenth(rs.getBigDecimal("fastest"));
                BigDecimal slowest = tenth(rs.getBigDecimal("slowest"));
                String says = filings == 0 ? "No filings have been seen yet."
                    : timed == 0 ? count(filings, "filing") + " seen, and none of them while the list was being read steadily, "
                        + "so nothing is known yet about how soon one can be seen."
                    : (timed < ENOUGH ? "Too few to say much. " : "") + "Of " + count(timed, "filing")
                        + " timed, half were seen within " + median.toPlainString() + " seconds of when the SEC accepted them. "
                        + "The middle half took " + quarter.toPlainString() + " to " + threeQuarters.toPlainString()
                        + " seconds, the fastest " + fastest.toPlainString() + " and the slowest " + slowest.toPlainString()
                        + "." + (filings == timed ? "" : " " + (filings - timed) + " more "
                            + (filings - timed == 1 ? "is" : "are") + " not timed: accepted before the open, or already on the "
                            + "list when it was looked at after a gap.");
                return new Seen(filings, timed, timed < ENOUGH, median, quarter, threeQuarters, fastest, slowest, says);
            }, userId);
    }

    private Moves moves(Long userId) {
        return jdbc.queryForObject("""
            SELECT count(*) AS counted, avg(100 * (p.close / q.ask - 1)) AS average,
                   avg(100 * (p.spy_close / q.spy_ask - 1)) AS spy
            FROM insider_purchase p JOIN insider_filing_seen f ON f.id = p.filing_id
            JOIN insider_watch_day d ON d.user_id = f.user_id AND d.day = f.session_day
            JOIN insider_purchase_quote q ON q.purchase_id = p.id AND q.moment = 'sight'
            WHERE p.user_id = ? AND p.close IS NOT NULL AND q.ask IS NOT NULL AND q.spy_ask IS NOT NULL AND %s
            """.formatted(TIMED), (rs, i) -> {
                int counted = rs.getInt("counted");
                if (counted < ENOUGH) {
                    return new Moves(counted, true, null, null, counted == 0
                        ? "No purchase has both an ask when it was seen and a close yet."
                        : "Too few to say: " + count(counted, "purchase") + " so far with an ask when it was seen and a close.");
                }
                BigDecimal average = percent(rs.getBigDecimal("average"));
                BigDecimal spy = percent(rs.getBigDecimal("spy"));
                return new Moves(counted, false, average, spy, "Over " + counted + " purchases, from the ask when each was "
                    + "seen to that day's close, the average move was " + signed(average) + ", and SPY's over the same hours was "
                    + signed(spy) + ".");
            }, userId);
    }

    private List<String> troubles(Long userId) {
        return jdbc.query("""
            SELECT kind, detail, began_at, times, asks_again_at, ended_at FROM insider_watch_trouble
            WHERE user_id = ? ORDER BY began_at DESC, id DESC LIMIT 5
            """, (rs, i) -> {
                Instant ended = instant(rs, "ended_at");
                String said = moment(instant(rs, "began_at")) + ": " + rs.getString("detail");
                if ("overran".equals(rs.getString("kind"))) {
                    return said;
                }
                int times = rs.getInt("times");
                return said + (times > 1 ? " That happened " + times + " times." : "")
                    + (ended != null ? " It was answered again " + moment(ended) + "."
                        : " It looks again after " + moment(instant(rs, "asks_again_at")) + ", while the market is open.");
            }, userId);
    }

    private List<Purchase> purchases(Long userId) {
        Map<Long, List<Quoted>> quotes = jdbc.query("""
            SELECT * FROM insider_purchase_quote WHERE purchase_id IN
                (SELECT id FROM insider_purchase WHERE user_id = ? ORDER BY id DESC LIMIT %d)
            ORDER BY due_at, id
            """.formatted(NEWEST), (rs, i) -> Map.entry(rs.getLong("purchase_id"), quoted(rs)), userId).stream()
            .collect(Collectors.groupingBy(Map.Entry::getKey,
                Collectors.mapping(Map.Entry::getValue, Collectors.toList())));
        var known = names.known(userId);
        return jdbc.query("""
            SELECT p.*, f.symbol, COALESCE(f.accepted_at, f.listed_accepted_at) AS accepted, f.first_seen_at,
                   %s AS seconds, COALESCE(%s, FALSE) AS timed
            FROM insider_purchase p JOIN insider_filing_seen f ON f.id = p.filing_id
            JOIN insider_watch_day d ON d.user_id = f.user_id AND d.day = f.session_day
            WHERE p.user_id = ? ORDER BY p.id DESC LIMIT %d
            """.formatted(SECONDS, TIMED, NEWEST), (rs, i) -> {
                String symbol = rs.getString("symbol");
                String name = symbol == null ? null : known.of(symbol);
                long id = rs.getLong("id");
                List<Quoted> of = quotes.getOrDefault(id, List.of());
                Quoted sight = of.stream().filter(q -> "sight".equals(q.moment())).findFirst().orElse(null);
                BigDecimal close = rs.getBigDecimal("close");
                BigDecimal spyClose = rs.getBigDecimal("spy_close");
                String none = rs.getString("close_not_had");
                return new Purchase(id, symbol,
                    name != null ? name : SymbolNames.shown(symbol == null ? "" : symbol, rs.getString("issuer_name")),
                    rs.getString("relationship"), rs.getBigDecimal("dollars"), rs.getBigDecimal("lowest_price"),
                    instant(rs, "accepted"), instant(rs, "first_seen_at"), tenth(rs.getBigDecimal("seconds")),
                    rs.getBoolean("timed"), of, close, spyClose, rs.getString("close_from"),
                    close != null ? null : none != null ? none : "The close is not in yet.",
                    move(sight == null ? null : sight.ask(), close), move(sight == null ? null : sight.spyAsk(), spyClose));
            }, userId);
    }

    private static Quoted quoted(ResultSet rs) throws SQLException {
        String outcome = rs.getString("outcome");
        String feed = rs.getString("feed");
        String note = switch (outcome == null ? "due" : outcome) {
            case "had" -> "iex".equals(feed) ? "one exchange (IEX)" : "fake".equals(feed) ? "fake" : feed;
            case "no_quote" -> "The price source has no quote for it.";
            case "could_not_ask" -> "It could not be asked. " + FilingService.sentence(rs.getString("detail"));
            case "closed" -> "The market had closed by then.";
            case "missed" -> "It was not asked for in time.";
            case "no_ticker" -> "The filing names no ticker.";
            default -> "Not asked for yet.";
        };
        return new Quoted(rs.getString("moment"), outcome, note, instant(rs, "asked_at"), rs.getBigDecimal("bid"),
            rs.getBigDecimal("ask"), instant(rs, "quoted_at"), rs.getBigDecimal("price"), instant(rs, "traded_at"),
            rs.getBigDecimal("spy_bid"), rs.getBigDecimal("spy_ask"), instant(rs, "spy_quoted_at"),
            rs.getBigDecimal("spy_price"), instant(rs, "spy_traded_at"), rs.getString("source"), feed);
    }

    private static BigDecimal move(BigDecimal ask, BigDecimal close) {
        return ask == null || close == null ? null
            : percent(close.subtract(ask).multiply(BigDecimal.valueOf(100)).divide(ask, 6, RoundingMode.HALF_UP));
    }

    private static BigDecimal percent(BigDecimal n) {
        return n.setScale(2, RoundingMode.HALF_UP);
    }

    private static String signed(BigDecimal pct) {
        return (pct.signum() > 0 ? "+" : "") + pct.toPlainString() + "%";
    }

    private static BigDecimal tenth(BigDecimal seconds) {
        return seconds == null ? null : seconds.setScale(1, RoundingMode.HALF_UP);
    }

    private static String count(int n, String what) {
        return n + " " + what + (n == 1 ? "" : "s");
    }

    private String moment(Instant at) {
        return Dates.moment(at, clock.getZone());
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        var at = rs.getObject(column, OffsetDateTime.class);
        return at == null ? null : at.toInstant();
    }
}
