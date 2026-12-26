package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;
import llc.feelingfroggy.finances.domain.Dates;
import llc.feelingfroggy.finances.service.HoldingsWalkService.Need;
import llc.feelingfroggy.finances.service.HoldingsWalkService.Stop;
import llc.feelingfroggy.finances.service.HoldingsWalkService.Walk;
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
 * would jump on the day a file happened to start. An investment account can be known before its
 * first positions file as well, as far back as {@link HoldingsWalkService} can work it out.
 *
 * <p>One line starts earlier, on the first day any account is known: {@link KnownLine}. It is made of
 * fewer accounts the further back it goes, so it carries the day each one joins and with how much,
 * and a jump that is an account joining can be told from money made.
 */
@Service
public class NetWorthHistoryService {

    /** This many days, today included, have a point each; older than that, month ends do. */
    static final int DAILY = 90;

    private static final int NAMED = 3;
    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
    private static final DateTimeFormatter HOUR = DateTimeFormatter.ofPattern("h:mm a", Locale.US);

    public record Point(LocalDate asOf, BigDecimal amount) {
    }

    /**
     * @param startsOn    null when nothing in this line is on record
     * @param startReason why the line starts there, or that there is no line
     * @param span        what is drawn and how it moved; null when nothing is
     */
    public record Line(LocalDate startsOn, String startReason, String span, List<Point> points) {
    }

    /** The first day an account is known, and what it was worth then; a debt joins below zero. */
    public record Joined(Long accountId, String name, LocalDate asOf, BigDecimal amount) {
    }

    /**
     * Every account that is known, on each day: one is in from its own first day, and before that it
     * is left out and named, never counted as zero.
     *
     * @param span      as in {@link Line}, with what the accounts joining added told apart
     * @param joined    every account in the line, in the order they came in; those of the first day are
     *     what it starts with
     * @param leavesOut which accounts are not in the earlier part, and until when; null when all of
     *     them are in it from its first day
     */
    public record KnownLine(LocalDate startsOn, String startReason, String span, List<Point> points,
                            List<Joined> joined, String leavesOut) {
    }

    /**
     * @param known what is known on each day, further back than {@code netWorth}, which starts only
     *     when every account is; the two are the same from then on
     * @param investments the investment accounts that are known before their first positions file;
     *     null when no account has a positions file, and then there is nothing to say of it
     * @param fillingIn that closing prices are still to come, and for which accounts; null when not
     * @param investmentNotes the accounts that line leaves out, and why, names waiting to be matched,
     *     days no history file covers, and the hour a crypto price is from, in sentences
     * @param notes what the lines leave out, in sentences; usually empty
     */
    public record History(Line banks, Line netWorth, KnownLine known, Line investments, String fillingIn,
                          List<String> investmentNotes, List<String> notes) {
    }

    /** @param walk null for an account that is not valued from a positions file */
    private record Known(Long accountId, String name, boolean bank, Walk walk, LocalDate from) {
        boolean goesBack() {
            return walk != null && walk.goesBack();
        }
    }

    /** What each known account was worth on each day asked for. No entry is an account not known then. */
    private record Worths(Map<LocalDate, Map<Long, BigDecimal>> byDay) {

        BigDecimal of(Known account, LocalDate day) {
            return byDay.get(day).get(account.accountId());
        }

        /** The sum on each of the days from {@code from} on. */
        List<Point> points(Collection<LocalDate> days, LocalDate from, List<Known> accounts) {
            if (from == null) {
                return List.of();
            }
            return days.stream().filter(day -> !day.isBefore(from))
                .map(day -> new Point(day, accounts.stream().map(k -> of(k, day)).filter(Objects::nonNull)
                    .reduce(BigDecimal.ZERO, BigDecimal::add)))
                .toList();
        }
    }

    /**
     * What an account's holdings were worth on {@code d.day}: the newest positions file on or
     * before it, at the file's own values and never at a quote. Before the first one there is no
     * row here, and the figure is {@code walked}, from {@link HoldingsWalkService}.
     */
    private static final String HOLDINGS_WORTH = """
        SELECT h.as_of, SUM(h.market_value) AS worth
        FROM holding h
        WHERE h.account_id = k.account_id AND h.as_of <= d.day
        GROUP BY h.as_of ORDER BY h.as_of DESC LIMIT 1
        """;

    /**
     * Each account on each day asked for that it is known on. The rules are v_account_balance's, read as of that day: a
     * row counts on its posted date where it has one, the newer of a checkpoint and a holdings
     * snapshot wins, and a tie goes to the holdings. So the figure for today is the headline's.
     *
     * <p>From a checkpoint on or before the day ({@code past}), the rows after it are added. With
     * none, the walk is back from the earliest one after the day ({@code next}): the rows between
     * are taken off. With neither, the rows are all there is, and they are summed.
     *
     * <p>{@code walked} has a row for each day asked for that an investment account is known on only
     * by its shares and that day's closing prices.
     */
    private static final String ON_EACH_DAY = """
        SELECT d.day, k.account_id, w.amount::NUMERIC(19,4) AS worth
        FROM unnest(?::date[]) AS d(day)
        JOIN v_account_known_since k ON k.user_id = ? AND k.account_id = ANY (?::bigint[])
        LEFT JOIN unnest(?::bigint[], ?::date[], ?::numeric[]) AS walked(account_id, day, worth)
               ON walked.account_id = k.account_id AND walked.day = d.day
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
            SELECT CASE WHEN walked.worth IS NOT NULL THEN walked.worth
                        WHEN held.as_of IS NOT NULL
                             AND (past.period_end IS NULL OR held.as_of >= past.period_end) THEN held.worth
                        ELSE COALESCE(past.closing_balance, next.closing_balance, 0) + moved.amount
                   END AS amount
        ) w
        WHERE k.known_from <= d.day OR walked.worth IS NOT NULL
        """;

    private final HoldingsWalkService walks;
    private final HistoryCoverageService coverage;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public NetWorthHistoryService(HoldingsWalkService walks, HistoryCoverageService coverage, JdbcTemplate jdbc,
                                  Clock clock) {
        this.walks = walks;
        this.coverage = coverage;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public History history(Long userId) {
        LocalDate today = LocalDate.now(clock);
        List<Known> all = accounts(userId, null);
        List<Known> known = knownBy(today, all);
        List<Known> banks = known.stream().filter(Known::bank).toList();
        List<Known> goBack = known.stream().filter(Known::goesBack).toList();
        LocalDate anythingFrom = known.stream().map(Known::from).min(LocalDate::compareTo).orElse(null);
        LocalDate banksFrom = latest(banks);
        LocalDate everythingFrom = latest(known);
        LocalDate investmentsFrom = latest(goBack);

        SortedSet<LocalDate> days = new TreeSet<>();
        SortedSet<LocalDate> knownDays = new TreeSet<>();
        if (everythingFrom != null) {
            days = days(today, everythingFrom, banksFrom, investmentsFrom);
            knownDays = days(today, known.stream().map(Known::from).toArray(LocalDate[]::new));
            // The day before one joins as well, so the jump is on its day and not a slope across a month.
            for (Known k : known) {
                if (k.from().isAfter(anythingFrom)) {
                    knownDays.add(k.from().minusDays(1));
                }
            }
        }
        var both = new TreeSet<>(knownDays);
        both.addAll(days);
        Worths worths = worths(userId, known, both);
        List<Point> netWorth = worths.points(days, everythingFrom, known);
        return new History(
            line(banksFrom, startReason(banksFrom, banks, "bank account and card"),
                worths.points(days, banksFrom, banks), "No bank account or card"),
            line(everythingFrom, startReason(everythingFrom, known, "account"), netWorth, "No account"),
            knownLine(anythingFrom, everythingFrom, known, worths, knownDays),
            all.stream().allMatch(k -> k.walk() == null) ? null : investments(investmentsFrom, goBack,
                worths.points(days, investmentsFrom, goBack)),
            fillingIn(all),
            investmentNotes(userId, all),
            notes(userId, all, known, netWorth, today));
    }

    /**
     * One account by itself, on the same rules and the same figures. Books held for someone else are
     * in no line above, and an account in them still has its own. Empty when there is no such account.
     */
    @Transactional(readOnly = true)
    public Optional<Line> account(Long userId, Long accountId) {
        LocalDate today = LocalDate.now(clock);
        List<Known> one = accounts(userId, accountId);
        if (one.isEmpty()) {
            return Optional.empty();
        }
        List<Known> known = knownBy(today, one);
        if (known.isEmpty()) {
            return Optional.of(new Line(null, "Nothing is on record for this account yet.", null, List.of()));
        }
        Known account = known.getFirst();
        SortedSet<LocalDate> days = days(today, account.from());
        String reason = "Starts on " + Dates.date(account.from()) + ", the first day this account is known"
            + (account.walk() == null ? "." : ": " + account.walk().because() + ".");
        if (account.goesBack()) {
            reason += " Before its first positions file it is the shares it held each day, at that day's closing price.";
        }
        List<Point> points = worths(userId, known, days).points(days, account.from(), known);
        return Optional.of(new Line(account.from(), reason, span(points), points));
    }

    /** @param only one account whosever books it is in; null for every account that counts */
    private List<Known> accounts(Long userId, Long only) {
        Map<Long, Walk> walked = walks.walks(userId).stream()
            .collect(Collectors.toMap(Walk::accountId, Function.identity()));
        return jdbc.query("""
            SELECT account_id, account_name, is_bank, known_from
            FROM v_account_known_since
            WHERE user_id = ? AND CASE WHEN ?::bigint IS NULL THEN counts ELSE account_id = ? END
            ORDER BY account_name, account_id
            """,
            (rs, i) -> {
                Walk walk = walked.get(rs.getLong("account_id"));
                return new Known(rs.getLong("account_id"), rs.getString("account_name"), rs.getBoolean("is_bank"),
                    walk, walk != null ? walk.from() : rs.getObject("known_from", LocalDate.class));
            },
            userId, only, only);
    }

    private static List<Known> knownBy(LocalDate today, List<Known> accounts) {
        return accounts.stream().filter(k -> k.from() != null && !k.from().isAfter(today)).toList();
    }

    private KnownLine knownLine(LocalDate from, LocalDate everythingFrom, List<Known> known, Worths worths,
                                SortedSet<LocalDate> days) {
        if (from == null) {
            return new KnownLine(null, "No account has anything on record yet.", null, List.of(), List.of(), null);
        }
        // A stable sort, so accounts that join on one day stay in the order of their names.
        List<Known> inOrder = known.stream().sorted(Comparator.comparing(Known::from)).toList();
        List<Joined> joined = inOrder.stream()
            .map(k -> new Joined(k.accountId(), k.name(), k.from(), worths.of(k, k.from()))).toList();
        List<Known> later = inOrder.stream().filter(k -> k.from().isAfter(from)).toList();
        List<Known> first = inOrder.subList(0, inOrder.size() - later.size());
        List<Point> points = worths.points(days, from, known);
        String reason = "Starts on " + Dates.date(from) + ", the first day any account is known"
            + (later.isEmpty() ? ", and every account is known from then on." : ", with " + names(first) + ".");
        if (later.isEmpty()) {
            return new KnownLine(from, reason, span(points), points, joined, null);
        }
        BigDecimal added = joined.stream().filter(j -> j.asOf().isAfter(from)).map(Joined::amount)
            .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal rest = points.getLast().amount().subtract(points.getFirst().amount()).subtract(added);
        String span = span(points) + " Accounts joining " + moved(added) + ", and everything else " + moved(rest) + ".";
        String leavesOut = "Before " + Dates.date(everythingFrom) + " this leaves out: "
            + later.stream().map(k -> k.name() + " (until " + Dates.date(k.from()) + ")").collect(Collectors.joining(", "))
            + ". Nobody knows what an account held before its first record, so it joins on that day. The jump there is"
            + " not money made or lost.";
        return new KnownLine(from, reason, span, points, joined, leavesOut);
    }

    /** "added $5.00", "took off $5.00", "changed nothing". */
    private static String moved(BigDecimal amount) {
        BigDecimal cents = amount.setScale(2, RoundingMode.HALF_UP);
        return cents.signum() == 0 ? "changed nothing"
            : (cents.signum() > 0 ? "added " : "took off ") + String.format(Locale.US, "$%,.2f", cents.abs());
    }

    private Worths worths(Long userId, List<Known> known, SortedSet<LocalDate> days) {
        var accounts = new ArrayList<Long>();
        var on = new ArrayList<LocalDate>();
        var worth = new ArrayList<BigDecimal>();
        for (Known k : known) {
            if (!k.goesBack()) {
                continue;
            }
            for (LocalDate day : days.subSet(k.from(), k.walk().fileDay())) {
                accounts.add(k.accountId());
                on.add(day);
                worth.add(k.walk().worthOn(day));
            }
        }
        var byDay = new HashMap<LocalDate, Map<Long, BigDecimal>>();
        days.forEach(day -> byDay.put(day, new HashMap<>()));
        if (!days.isEmpty()) {
            jdbc.query(ON_EACH_DAY,
                rs -> {
                    byDay.get(rs.getObject("day", LocalDate.class))
                        .put(rs.getLong("account_id"), rs.getBigDecimal("worth"));
                },
                array(days), userId, array(known.stream().map(Known::accountId).toList()),
                array(accounts), array(on), array(worth));
        }
        return new Worths(byDay);
    }

    private static String array(Collection<?> values) {
        return values.stream().map(v -> v instanceof BigDecimal d ? d.toPlainString() : v.toString())
            .collect(Collectors.joining(",", "{", "}"));
    }

    /** The day each line starts, month ends until the daily stretch, then every day to today. */
    private static SortedSet<LocalDate> days(LocalDate today, LocalDate... starts) {
        var days = new TreeSet<LocalDate>();
        for (LocalDate start : starts) {
            if (start != null) {
                days.add(start);
            }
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

    private Line line(LocalDate from, String startReason, List<Point> points, String none) {
        return from == null ? new Line(null, none + " has anything on record yet.", null, List.of())
            : new Line(from, startReason, span(points), points);
    }

    private Line investments(LocalDate from, List<Known> accounts, List<Point> points) {
        if (from == null) {
            return new Line(null, "No investment account is known before its first positions file yet.", null, List.of());
        }
        return new Line(from, startReason(from, accounts, "account in this line")
            + " Before an account's first positions file it is the shares it held each day, at that day's closing price.",
            span(points), points);
    }

    private static String startReason(LocalDate from, List<Known> accounts, String each) {
        if (from == null) {
            return null;
        }
        String starts = "Starts on " + Dates.date(from) + ", the first day every " + each + " is known.";
        List<Known> last = accounts.stream().filter(k -> k.from().equals(from)).toList();
        if (last.size() < accounts.size()) {
            starts += " " + names(last) + (last.size() == 1 ? " starts last." : " start last.");
        }
        List<Known> fromFiles = last.stream().filter(k -> k.walk() != null).toList();
        if (fromFiles.size() == 1) {
            // "its trade history starts that day": why this account is not known any earlier.
            starts += " That is as far back as " + fromFiles.getFirst().name() + " is known: "
                + fromFiles.getFirst().walk().because() + ".";
        } else if (fromFiles.size() > 1) {
            starts += " An investment account is known from its first positions file, and before it only as far"
                + " as its trade history and closing prices reach.";
        }
        return starts;
    }

    /** Accounts whose closes are not all in. How far back they go can still change. */
    private static String fillingIn(List<Known> all) {
        List<Known> waiting = all.stream().filter(k -> k.walk() != null && !k.walk().unpriced().isEmpty()).toList();
        if (waiting.isEmpty()) {
            return null;
        }
        long needed = waiting.stream().flatMap(k -> k.walk().needs().stream()).map(Need::securityId).distinct().count();
        long toCome = waiting.stream().flatMap(k -> k.walk().unpriced().stream()).distinct().count();
        return "Closing prices are still being filled in for " + names(waiting) + ": " + (needed - toCome) + " of "
            + needed + (needed == 1 ? " symbol is in." : " symbols are in.")
            + " Each price refresh adds a few, while market data is on.";
    }

    private List<String> investmentNotes(Long userId, List<Known> all) {
        var notes = leftOut(all);
        // The walk goes on across a gap as if nothing happened in it. From the first positions file on
        // the files say what was held, so a gap after that changes nothing here.
        var gaps = coverage.gaps(userId);
        for (Known k : all) {
            gaps.getOrDefault(k.accountId(), List.of()).stream()
                .filter(gap -> k.walk() != null && gap.from().isBefore(k.walk().fileDay()))
                .forEach(gap -> notes.add("No history file for " + k.name() + " covers " + gap.days() + ", and before"
                    + " its first positions file it is worked out as if nothing happened then. " + gap.advice()));
        }
        // What trades around the clock has no closing bell, so its day ends when its source says.
        Set<Long> inLine = all.stream().filter(Known::goesBack).flatMap(k -> k.walk().needs().stream())
            .map(Need::securityId).collect(Collectors.toSet());
        if (!inLine.isEmpty()) {
            jdbc.query("""
                SELECT DISTINCT ON (s.symbol) s.symbol, c.close_date, c.closes_at
                FROM daily_close c JOIN security s ON s.id = c.security_id
                WHERE c.user_id = ? AND c.closes_at IS NOT NULL AND c.security_id = ANY (?::bigint[])
                ORDER BY s.symbol, c.close_date DESC
                """, rs -> {
                    var ends = rs.getObject("closes_at", OffsetDateTime.class).atZoneSameInstant(NEW_YORK);
                    boolean sameDay = ends.toLocalDate().equals(rs.getObject("close_date", LocalDate.class));
                    notes.add("A day's price of " + rs.getString("symbol") + " is its last one before "
                        + ends.format(HOUR) + " New York time" + (sameDay ? "." : " the next day."));
                }, userId, array(inLine));
        }
        return notes;
    }

    private static List<String> leftOut(List<Known> all) {
        var notes = new ArrayList<String>();
        List<Known> out = all.stream().filter(k -> k.walk() != null && !k.goesBack()).toList();
        List<Known> moneyOnly = out.stream().filter(k -> k.walk().stop() == Stop.NO_SHARES).toList();
        if (!moneyOnly.isEmpty()) {
            notes.add(names(moneyOnly) + (moneyOnly.size() == 1
                ? " is not in this line. Its history file lists contributions and no shares, so it is known only from its"
                    + " first positions file."
                : " are not in this line. Their history files list contributions and no shares, so they are known only"
                    + " from their first positions files."));
        }
        List<Known> silent = out.stream().filter(k -> k.walk().stop() == Stop.NO_HISTORY).toList();
        if (!silent.isEmpty()) {
            notes.add(names(silent) + (silent.size() == 1
                ? " is not in this line. It has no trade history on record, so it is known only from its first positions file."
                : " are not in this line. They have no trade history on record, so they are known only from their first"
                    + " positions files."));
        }
        for (Known k : out) {
            if (k.walk().stop() == Stop.FAULT || k.walk().stop() == Stop.START) {
                notes.add(k.name() + " is not in this line. It is not known before " + Dates.date(k.from()) + ": "
                    + k.walk().because() + ".");
            }
        }
        // In the line, and it would go further back but for this.
        for (Known k : all) {
            if (k.goesBack() && k.walk().stop() == Stop.FAULT) {
                notes.add(k.name() + " is not known before " + Dates.date(k.from()) + ": " + k.walk().because() + ".");
            }
        }
        // Something else stopped the walk first, and a name is in its way after that.
        for (Known k : all) {
            int unmatched = k.walk() == null ? 0 : k.walk().unmatched().size();
            if (unmatched > 0 && !k.walk().because().endsWith("waiting to be matched to a symbol")) {
                notes.add(k.name() + " has " + (unmatched == 1 ? "a name" : unmatched + " names")
                    + " in its trade history waiting to be matched to a symbol.");
            }
        }
        return notes;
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
