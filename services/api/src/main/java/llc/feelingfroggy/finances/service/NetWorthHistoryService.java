package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.stream.Collectors;
import llc.feelingfroggy.finances.domain.Dates;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * What was owned on past days, worked out from the ledger each time it is asked for.
 *
 * <p>{@link SnapshotService} knows only the days the app was running. The ledger goes back further:
 * a balance on any day is the nearest checkpoint with the rows between it and that day added or
 * taken off. Nothing here is stored, so a corrected row corrects the history too.
 *
 * <p>A line starts on the first day every account in it is known ({@code v_account_known_since}).
 * An account is not zero before its data begins, it is unknown, and a line that took it as zero
 * would jump on the day a file happened to start.
 */
@Service
public class NetWorthHistoryService {

    /** This many days, today included, have a point each; older than that, month ends do. */
    static final int DAILY = 90;

    private static final int NAMED = 3;

    public record Point(LocalDate asOf, BigDecimal amount) {
    }

    /**
     * @param startsOn    null when nothing in this line is on record
     * @param startReason why the line starts there, or that there is no line
     * @param span        what is drawn and how it moved; null when nothing is
     */
    public record Line(LocalDate startsOn, String startReason, String span, List<Point> points) {
    }

    /** @param notes what the lines leave out, in sentences; usually empty */
    public record History(Line banks, Line netWorth, List<String> notes) {
    }

    private record Known(String name, boolean bank, boolean fromHoldings, LocalDate from) {
    }

    private record Day(LocalDate asOf, BigDecimal banks, BigDecimal netWorth) {
    }

    /**
     * What an account's holdings were worth on {@code d.day}: the newest positions file on or
     * before it. No quote, and nothing carried backwards.
     *
     * <p>THE ONE PLACE this is decided. A later release can put "shares held that day times that
     * day's closing price" here, as long as it still gives one row of (as_of, worth); an earlier
     * first day also needs {@code known_from} in {@code v_account_known_since} to say so.
     */
    private static final String HOLDINGS_WORTH = """
        SELECT h.as_of, SUM(h.market_value) AS worth
        FROM holding h
        WHERE h.account_id = k.account_id AND h.as_of <= d.day
        GROUP BY h.as_of ORDER BY h.as_of DESC LIMIT 1
        """;

    /**
     * Both lines on each day asked for. The rules are v_account_balance's, read as of that day: a
     * row counts on its posted date where it has one, the newer of a checkpoint and a holdings
     * snapshot wins, and a tie goes to the holdings. So the figure for today is the headline's.
     *
     * <p>From a checkpoint on or before the day ({@code past}), the rows after it are added. With
     * none, the walk is back from the earliest one after the day ({@code next}): the rows between
     * are taken off. With neither, the rows are all there is, and they are summed.
     */
    private static final String ON_EACH_DAY = """
        SELECT d.day,
               SUM(w.amount) FILTER (WHERE k.is_bank)::NUMERIC(19,4) AS banks,
               SUM(w.amount)::NUMERIC(19,4)                          AS net_worth
        FROM unnest(?::date[]) AS d(day)
        JOIN v_account_known_since k ON k.user_id = ? AND k.counts AND k.known_from <= d.day
        LEFT JOIN LATERAL (
            SELECT st.period_end, st.closing_balance FROM statement st
            WHERE st.account_id = k.account_id AND st.period_end <= d.day
            ORDER BY st.period_end DESC LIMIT 1
        ) past ON TRUE
        LEFT JOIN LATERAL (
            SELECT st.period_end, st.closing_balance FROM statement st
            WHERE past.period_end IS NULL AND st.account_id = k.account_id AND st.period_end > d.day
            ORDER BY st.period_end LIMIT 1
        ) next ON TRUE
        LEFT JOIN LATERAL (
        """ + HOLDINGS_WORTH + """
        ) held ON TRUE
        CROSS JOIN LATERAL (
            SELECT COALESCE(SUM(CASE WHEN r.on_day <= d.day THEN r.signed_amount
                                     ELSE -r.signed_amount END), 0) AS amount
            FROM (SELECT signed_amount, COALESCE(posted_date, transaction_date) AS on_day
                  FROM v_transaction_resolved WHERE account_id = k.account_id) r
            WHERE CASE WHEN past.period_end IS NOT NULL THEN r.on_day > past.period_end AND r.on_day <= d.day
                       WHEN next.period_end IS NOT NULL THEN r.on_day > d.day AND r.on_day <= next.period_end
                       ELSE r.on_day <= d.day END
        ) moved
        CROSS JOIN LATERAL (
            SELECT CASE WHEN held.as_of IS NOT NULL
                             AND (past.period_end IS NULL OR held.as_of >= past.period_end) THEN held.worth
                        ELSE COALESCE(past.closing_balance, next.closing_balance, 0) + moved.amount
                   END AS amount
        ) w
        GROUP BY d.day ORDER BY d.day
        """;

    private final JdbcTemplate jdbc;
    private final Clock clock;

    public NetWorthHistoryService(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public History history(Long userId) {
        LocalDate today = LocalDate.now(clock);
        List<Known> all = jdbc.query("""
            SELECT account_name, is_bank, from_holdings, known_from
            FROM v_account_known_since WHERE user_id = ? AND counts
            ORDER BY account_name, account_id
            """,
            (rs, i) -> new Known(rs.getString("account_name"), rs.getBoolean("is_bank"),
                rs.getBoolean("from_holdings"), rs.getObject("known_from", LocalDate.class)),
            userId);
        List<Known> known = all.stream().filter(k -> k.from() != null && !k.from().isAfter(today)).toList();
        List<Known> banks = known.stream().filter(Known::bank).toList();
        LocalDate banksFrom = latest(banks);
        LocalDate everythingFrom = latest(known);

        List<Day> days = everythingFrom == null ? List.of()
            : onEachDay(userId, days(banksFrom, everythingFrom, today));
        var bankPoints = new ArrayList<Point>();
        var allPoints = new ArrayList<Point>();
        for (Day day : days) {
            if (banksFrom != null && !day.asOf().isBefore(banksFrom)) {
                bankPoints.add(new Point(day.asOf(), day.banks()));
            }
            if (!day.asOf().isBefore(everythingFrom)) {
                allPoints.add(new Point(day.asOf(), day.netWorth()));
            }
        }
        return new History(
            line(banksFrom, banks, bankPoints, "bank account and card", "No bank account or card"),
            line(everythingFrom, known, allPoints, "account", "No account"),
            notes(userId, all, known, allPoints, today));
    }

    private List<Day> onEachDay(Long userId, SortedSet<LocalDate> days) {
        String array = days.stream().map(LocalDate::toString).collect(Collectors.joining(",", "{", "}"));
        return jdbc.query(ON_EACH_DAY,
            (rs, i) -> new Day(rs.getObject("day", LocalDate.class), rs.getBigDecimal("banks"),
                rs.getBigDecimal("net_worth")),
            array, userId);
    }

    /** The day each line starts, month ends until the daily stretch, then every day to today. */
    private static SortedSet<LocalDate> days(LocalDate banksFrom, LocalDate everythingFrom, LocalDate today) {
        var days = new TreeSet<LocalDate>();
        days.add(everythingFrom);
        if (banksFrom != null) {
            days.add(banksFrom);
        }
        LocalDate first = days.first();
        LocalDate daily = today.minusDays(DAILY - 1L);
        for (LocalDate end = YearMonth.from(first).atEndOfMonth(); end.isBefore(daily);
             end = YearMonth.from(end).plusMonths(1).atEndOfMonth()) {
            days.add(end);
        }
        for (LocalDate day = first.isAfter(daily) ? first : daily; !day.isAfter(today); day = day.plusDays(1)) {
            days.add(day);
        }
        return days;
    }

    private static LocalDate latest(List<Known> accounts) {
        return accounts.stream().map(Known::from).max(LocalDate::compareTo).orElse(null);
    }

    private Line line(LocalDate from, List<Known> accounts, List<Point> points, String each, String none) {
        if (from == null) {
            return new Line(null, none + " has anything on record yet.", null, List.of());
        }
        return new Line(from, startReason(from, accounts, each), span(points), points);
    }

    private static String startReason(LocalDate from, List<Known> accounts, String each) {
        String starts = "Starts on " + Dates.date(from) + ", the first day every " + each + " is known.";
        List<Known> last = accounts.stream().filter(k -> k.from().equals(from)).toList();
        if (last.size() < accounts.size()) {
            starts += " " + names(last) + (last.size() == 1 ? " starts last." : " start last.");
        }
        if (last.stream().anyMatch(Known::fromHoldings)) {
            starts += " An investment account is known only from its first positions file.";
        }
        return starts;
    }

    private String span(List<Point> points) {
        Point first = points.getFirst();
        Point last = points.getLast();
        if (points.size() == 1) {
            return Dates.date(first.asOf()) + " only, so there is no line yet.";
        }
        LocalDate daily = last.asOf().minusDays(DAILY - 1L);
        BigDecimal change = last.amount().subtract(first.amount()).setScale(2, RoundingMode.HALF_UP);
        return Dates.date(first.asOf()) + " to " + Dates.date(last.asOf())
            + (first.asOf().isBefore(daily) ? ", month ends and then every day from " + Dates.date(daily) + ". "
                : ", one point a day. ")
            + (change.signum() == 0 ? "No change from first to last."
                : (change.signum() > 0 ? "Up " : "Down ")
                    + String.format(Locale.US, "$%,.2f", change.abs()) + " from first to last.");
    }

    private List<String> notes(Long userId, List<Known> all, List<Known> known, List<Point> points,
                               LocalDate today) {
        var notes = new ArrayList<String>();
        List<Known> nothing = all.stream().filter(k -> !known.contains(k)).toList();
        if (!nothing.isEmpty() && !known.isEmpty()) {
            notes.add(names(nothing) + (nothing.size() == 1 ? " has" : " have")
                + " nothing on record yet and " + (nothing.size() == 1 ? "is" : "are") + " in neither line.");
        }
        // The rules are the headline's, read as of today, and the headline does not stop at today. So
        // where the two differ, something is dated later; without this the gap would go unexplained.
        BigDecimal headline = points.isEmpty() ? null : jdbc.queryForObject(
            "SELECT net_worth FROM v_net_worth WHERE user_id = ? AND ledger_entity_id IS NULL",
            BigDecimal.class, userId);
        if (headline != null && headline.compareTo(points.getLast().amount()) != 0) {
            notes.add("Anything dated after " + Dates.date(today) + " is not in the lines yet.");
        }
        return notes;
    }

    /** "A", "A and B", "A, B and C", "A, B, C and 2 more". */
    private static String names(List<Known> accounts) {
        var names = new ArrayList<>(accounts.stream().limit(NAMED).map(Known::name).toList());
        if (accounts.size() > NAMED) {
            names.add((accounts.size() - NAMED) + " more");
        }
        String last = names.removeLast();
        return names.isEmpty() ? last : String.join(", ", names) + " and " + last;
    }
}
