package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import llc.feelingfroggy.finances.domain.AccountType;
import llc.feelingfroggy.finances.domain.Dates;
import llc.feelingfroggy.finances.service.HistoryCoverageService.NamedGap;
import llc.feelingfroggy.finances.service.HoldingsWalkService.Need;
import llc.feelingfroggy.finances.service.HoldingsWalkService.OwnPrices;
import llc.feelingfroggy.finances.service.HoldingsWalkService.Skipped;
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
 * <p>Before the day somebody said it opened ({@code account.opened_on}) an account is not unknown: it
 * is not there, no line waits for it and none leaves it out. From that day to its first record it was
 * worth nothing, if the records come down to nothing at their start. Where they do not, it held
 * something nobody has a record of, and those days stay unknown ({@link Opening}).
 *
 * <p>One line starts earlier, on the first day any account is known: {@link KnownLine}. It is made of
 * fewer accounts the further back it goes, so it carries the day each one is counted from and with how
 * much, and a jump that is an account arriving can be told from money made. A debt that somebody tied
 * to what it is secured by arrives with it, so neither is counted without the other.
 *
 * <p>That line begins with something owned. Days on which only debts are known are not net worth, which
 * nobody can know from them, and they are returned beside it ({@link DebtOnly}). This and an opening day
 * go together so: an account counts as something owned from the day it opened, as nothing until its first
 * money, because somebody has said what it held from then on. It still never begins the line by itself
 * before anything is on record, and a debt with an opening day is still a debt.
 *
 * <p>Property is not in that line, and neither is a debt tied to it. A house has a figure somebody
 * stated and no past, so all it could draw is a wall on the day it was stated. They are beside the
 * line instead ({@link Apart}): its last point and their net are net worth.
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

    /**
     * The day an account is counted from, and what it was worth then; a debt is below zero. Something
     * owned, other than property, and the debts secured by it are one of these, for all of them.
     *
     * @param accountId the account, or what the debts are secured by
     * @param name      every name in it: "Brokerage and Margin loan"
     * @param amount    the net of them on that day
     * @param together  each of them by itself, what is owned first; empty for an account alone
     * @param openedOn  the day it opened, when that is known. Before it, the account is not missing
     * @param opened    it is counted from the day it opened and not from its first record
     * @param firstMoney when {@code opened}, the first day there was any money in it, and what it was
     *     worth that day; null when there has been none
     */
    public record Joined(Long accountId, String name, LocalDate asOf, BigDecimal amount, List<Part> together,
                         LocalDate openedOn, boolean opened, Point firstMoney) {
    }

    public record Part(Long accountId, String name, BigDecimal amount) {
    }

    /**
     * What the known line leaves out on purpose, as of today.
     *
     * @param net      all of the groups together; with the line's last point it is net worth
     * @param sentence what is apart, how much it comes to, from when, and why
     */
    public record Apart(BigDecimal net, String sentence, List<ApartGroup> groups) {
    }

    /**
     * A property and every debt tied to it, those of them with anything on record.
     *
     * @param netFrom the first day all of them are known; null for an account alone, or when one of
     *     them has nothing on record
     * @param points  their net on each day from then on
     */
    public record ApartGroup(String name, BigDecimal net, List<ApartAccount> accounts, LocalDate netFrom,
                             List<Point> points) {
    }

    /**
     * @param asOf     the day of the stated figure the amount starts from; null when nobody stated one
     * @param property a value stated now and then, which holds until the next one; a debt moves between
     * @param startsOn the first day it is known
     * @param statedOn every day a figure was stated for, oldest first
     */
    public record ApartAccount(Long accountId, String name, BigDecimal amount, LocalDate asOf, boolean property,
                               LocalDate startsOn, List<LocalDate> statedOn, List<Point> points) {
    }

    /**
     * The days before the known line begins, on which only debts are known, or all of them when nothing
     * owned ever is.
     *
     * @param to       the day before the line begins, or today when there is no line
     * @param sentence what is on record then, and why it is not the line
     * @param accounts each debt, with the day it is counted from and how much was owed then, below zero
     * @param points   all of them together, below zero
     */
    public record DebtOnly(LocalDate from, LocalDate to, String sentence, List<Joined> accounts, List<Point> points) {
    }

    /**
     * Every account that is known, but for property and what is owed on it, on each day: one is in from its own first day, and before that it
     * is left out and named, never counted as zero. A debt and what it is secured by are in from the
     * later of their first days. It begins on the first day something owned is in it.
     *
     * @param span      as in {@link Line}, with what the accounts that came in later added told apart
     * @param joined    every account in the line, in the order they came in; those of the first day are
     *     what it starts with
     * @param leavesOut which accounts are not in the earlier part, and until when; null when all of
     *     them are in it from its first day
     * @param neverIn accounts with a balance that are in none of it, because what they are tied to has
     *     nothing on record; {@code notes} says so. Usually empty
     * @param apart   property and the debts tied to it; null when there are none. The last point and its
     *     net are net worth, unless {@code neverIn} names an account
     * @param debtOnly the days before it, when only debts are known; null when there are none. With no
     *     points in the line and this set, nothing owned is counted here yet
     */
    public record KnownLine(LocalDate startsOn, String startReason, String span, List<Point> points,
                            List<Joined> joined, String leavesOut, List<String> neverIn, Apart apart,
                            DebtOnly debtOnly) {
    }

    /**
     * @param known what is known on each day, further back than {@code netWorth}, which starts only
     *     when every account is; the two are the same from then on, but for what it keeps apart or
     *     leaves out for good
     * @param investments the investment accounts that are known before their first positions file;
     *     null when no account has a positions file, and then there is nothing to say of it
     * @param fillingIn that closing prices are still to come, and for which accounts; null when not
     * @param investmentNotes the accounts that line leaves out, and why, names waiting to be matched,
     *     days no history file covers, and the hour a crypto price is from, in sentences
     * @param gaps those of {@code investmentNotes} that a person can answer by saying nothing happened
     * @param notes what the lines leave out, in sentences; usually empty
     */
    public record History(Line banks, Line netWorth, KnownLine known, Line investments, String fillingIn,
                          List<String> investmentNotes, List<NamedGap> gaps, List<String> notes) {
    }

    /**
     * @param walk     null for an account that is not valued from a positions file
     * @param from     the first day it is known
     * @param measured the first day its own records give a figure for. From {@code from} until then it
     *     was worth nothing, and the two are one day unless {@code opening} says so
     */
    record Known(Long accountId, String name, boolean bank, Walk walk, LocalDate from, LocalDate measured,
                         boolean property, boolean owed, Long securedBy, Opening opening) {
        boolean goesBack() {
            return walk != null && from.isBefore(walk.fileDay());
        }

        /** Counted from the day it opened, so there is no day on which it was there and not known. */
        boolean opened() {
            return opening.empty();
        }

        /** Where a line that has to start somewhere can start for it: not years of nothing. */
        LocalDate recorded() {
            return opened() ? opening.firstRecord() : from;
        }

        /** Before this day it was not there, so nothing leaves it out; null when nobody has said. */
        LocalDate missingFrom() {
            return opening.on();
        }
    }

    /**
     * What is made of the day somebody said an account opened.
     *
     * @param on    the day; null when none was said, or the records rule it out
     * @param empty it was worth nothing from then to its first record
     * @param note  why the day is not used, or why the days after it are still not known; usually null
     */
    record Opening(LocalDate on, boolean empty, LocalDate firstRecord, LocalDate firstMoney, String note) {

        private static final Opening NOT_SAID = new Opening(null, false, null, null, null);

        /**
         * Nothing on record before the first record is not yet proof of nothing: a first statement that
         * opens with $300 says there was $300. So the records are walked back to their start, and only
         * if that leaves nothing was the account empty until then.
         */
        static Opening of(ResultSet rs, String name, LocalDate from, Walk walk) throws SQLException {
            LocalDate on = rs.getObject("opened_on", LocalDate.class);
            if (on == null || from == null) {
                return NOT_SAID;
            }
            LocalDate firstRecord = rs.getObject("first_record", LocalDate.class);
            LocalDate firstMoney = rs.getObject("first_money", LocalDate.class);
            String said = name + " was said to have opened on " + Dates.date(on);
            if (on.isAfter(firstRecord)) {
                return new Opening(null, false, firstRecord, firstMoney, said + ", and it has a record from "
                    + Dates.date(firstRecord) + ". So that day is not used.");
            }
            if (firstMoney != null && firstMoney.isBefore(from)) {
                // Money went in, and what became of it is not known until later. Other notes say why.
                return new Opening(on, false, firstRecord, firstMoney, null);
            }
            String against = null;
            BigDecimal opened = rs.getBigDecimal("first_opening");
            BigDecimal carried = rs.getBigDecimal("carried");
            boolean walkedBack = walk != null && walk.stop() != Stop.NO_HISTORY && walk.stop() != Stop.NO_SHARES;
            if (opened != null && opened.signum() != 0) {
                against = "the opening balance of " + signed(opened) + " on its first statement says it "
                    + (opened.signum() < 0 ? "owed" : "held") + " money before then";
            } else if (walkedBack) {
                if (walk.stop() != Stop.START) {
                    return new Opening(on, false, firstRecord, firstMoney, null);
                }
                against = walk.emptyBefore() ? null
                    : "its trade history, walked back to its start, does not come down to nothing";
            } else if (rs.getBoolean("from_holdings")) {
                if (from.equals(firstMoney) && on.isBefore(from)) {
                    against = "its first record is a positions file with money already in it";
                }
            } else if (carried.signum() != 0) {
                if (!from.equals(rs.getObject("first_checkpoint", LocalDate.class))) {
                    against = "its records, walked back to the first of them, leave " + signed(carried);
                } else if (on.isBefore(from)) {
                    against = "its first record is already a balance of " + signed(rs.getBigDecimal("first_balance"));
                }
            }
            if (against == null) {
                return new Opening(on, true, firstRecord, firstMoney, null);
            }
            return on.equals(from)
                ? new Opening(null, false, firstRecord, firstMoney, said + ", and " + against + ". So that day is not used.")
                : new Opening(on, false, firstRecord, firstMoney, said + ", and " + against
                    + ". So what it came to is not known before " + Dates.date(from) + ".");
        }
    }

    /**
     * What comes into the known line at once: an account alone, or something owned with every debt secured
     * by it, on the first day all of them are known.
     *
     * @param accounts what is owned first, then its debts by name
     * @param missing  those of them with nothing on record; with any, the rest are never in the line
     */
    private record Together(List<Known> accounts, List<Known> missing) {

        /** The first day all of them that were there are known. */
        LocalDate from() {
            return waitedFor(accounts).max(LocalDate::compareTo)
                .orElseGet(() -> accounts.stream().map(Known::from).min(LocalDate::compareTo).orElseThrow());
        }

        LocalDate recorded() {
            return start(accounts);
        }

        /** Nothing in it is owned. */
        boolean onlyOwed() {
            return accounts.stream().allMatch(Known::owed);
        }

        /** Nobody in it was ever there and not known. */
        boolean opened() {
            return accounts.stream().allMatch(Known::opened);
        }

        /** The first day it is missing from a line, for one that is not {@link #opened}; null for always. */
        LocalDate missingFrom() {
            return accounts.stream().anyMatch(k -> k.missingFrom() == null) ? null
                : accounts.stream().map(Known::missingFrom).min(LocalDate::compareTo).orElseThrow();
        }

        /** The first day there was money in any of it, by the day given; null when there was none. */
        LocalDate firstMoney(LocalDate today) {
            return accounts.stream().map(k -> k.opening().firstMoney())
                .filter(day -> day != null && !day.isAfter(today)).min(LocalDate::compareTo).orElse(null);
        }

        String name() {
            return listed(accounts.stream().map(Known::name).toList());
        }

        BigDecimal worth(Worths worths, LocalDate day) {
            return accounts.stream().map(k -> worths.orNothing(k, day)).reduce(BigDecimal.ZERO, BigDecimal::add);
        }

        /** @param on the day it is counted from: its own, or the line's first when that is later */
        Joined joined(Worths worths, LocalDate on, LocalDate today) {
            LocalDate money = opened() ? firstMoney(today) : null;
            return new Joined(accounts.getFirst().accountId(), name(), on, worth(worths, on),
                accounts.size() == 1 ? List.of()
                    : accounts.stream().map(k -> new Part(k.accountId(), k.name(), worths.orNothing(k, on))).toList(),
                opened() ? from() : missingFrom(), opened(), money == null ? null
                    : new Point(money, worth(worths, money)));
        }
    }

    /** What each known account was worth on each day asked for. No entry is an account not known then. */
    private record Worths(Map<LocalDate, Map<Long, BigDecimal>> byDay) {

        BigDecimal of(Known account, LocalDate day) {
            return byDay.get(day).get(account.accountId());
        }

        /** An account that had not opened yet was worth nothing. Only for days no account is unknown on. */
        BigDecimal orNothing(Known account, LocalDate day) {
            return Objects.requireNonNullElse(of(account, day), BigDecimal.ZERO);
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
     * by its shares and that day's closing prices, and a zero for each day between an account's opening
     * and its first record.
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
        Set<Long> property = all.stream().filter(Known::property).map(Known::accountId).collect(Collectors.toSet());
        Map<Boolean, List<Known>> byApart = all.stream()
            .collect(Collectors.partitioningBy(k -> k.property() || property.contains(k.securedBy())));
        List<Together> every = together(byApart.get(false), known);
        List<Together> apart = together(byApart.get(true), known);
        List<Together> groups = every.stream().filter(t -> t.missing().isEmpty()).toList();
        LocalDate anythingFrom = groups.stream().map(Together::recorded).min(LocalDate::compareTo).orElse(null);
        LocalDate knownFrom = withSomethingOwned(anythingFrom,
            groups.stream().filter(t -> !t.onlyOwed()).map(Together::from));
        LocalDate banksFrom = start(banks);
        LocalDate recordsFrom = start(known);
        LocalDate everythingFrom = withSomethingOwned(recordsFrom,
            known.stream().filter(k -> !k.owed()).map(Known::from));
        LocalDate investmentsFrom = start(goBack);

        SortedSet<LocalDate> days = new TreeSet<>();
        SortedSet<LocalDate> knownDays = new TreeSet<>();
        if (recordsFrom != null) {
            days = days(today, recordsFrom, everythingFrom, banksFrom, investmentsFrom);
        }
        if (anythingFrom != null) {
            // And the day the first money came into one that opened: that is when the line moves for it.
            List<LocalDate> arrivals = groups.stream()
                .flatMap(t -> Stream.of(t.from(), t.opened() ? t.firstMoney(today) : null))
                .filter(day -> day != null && !day.isBefore(anythingFrom)).toList();
            knownDays = days(today, Stream.concat(Stream.of(anythingFrom), arrivals.stream()).toArray(LocalDate[]::new));
            // The day before one comes in as well, so the jump is on its day and not a slope across a month.
            for (LocalDate day : arrivals) {
                if (day.isAfter(anythingFrom)) {
                    knownDays.add(day.minusDays(1));
                }
            }
        }
        Map<Long, List<LocalDate>> stated = stated(userId, byApart.get(true), today);
        SortedSet<LocalDate> apartDays = apartDays(apart, stated, today);
        var both = new TreeSet<>(knownDays);
        both.addAll(days);
        both.addAll(apartDays);
        Worths worths = worths(userId, known, both);
        List<Point> total = worths.points(days, recordsFrom, known);
        List<NamedGap> gaps = gaps(userId, all);
        return new History(
            line(banksFrom, startReason(banksFrom, banks, "bank account and card"),
                worths.points(days, banksFrom, banks), "No bank account or card"),
            netWorthLine(everythingFrom, recordsFrom, known, worths.points(days, everythingFrom, known)),
            knownLine(anythingFrom, knownFrom, every, worths, knownDays, apart,
                apart(userId, apart, every, worths, total, stated, apartDays, today), today),
            all.stream().allMatch(k -> k.walk() == null) ? null : investments(investmentsFrom, goBack,
                worths.points(days, investmentsFrom, goBack)),
            fillingIn(all),
            investmentNotes(userId, all, gaps),
            gaps,
            notes(userId, all, known, every, worths, total, today));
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
        LocalDate money = new Together(known, List.of()).firstMoney(today);
        SortedSet<LocalDate> days = days(today, account.from());
        if (account.opened() && money != null && money.isAfter(account.from())) {
            days.add(money.minusDays(1));
            days.add(money);
        }
        String reason = account.opened()
            ? "Starts on " + Dates.date(account.from()) + ", the day it opened. "
                + (money == null ? "There has been no money in it yet."
                    : "The first money came in on " + Dates.date(money) + ".")
            : "Starts on " + Dates.date(account.from()) + ", the first day this account is known"
                + (account.walk() == null ? "." : ": " + account.walk().because() + ".");
        if (account.opening().note() != null) {
            reason += " " + account.opening().note();
        }
        if (account.goesBack()) {
            reason += " Before its first positions file it is the shares it held each day, at that day's closing price.";
        }
        List<Point> points = worths(userId, known, days).points(days, account.from(), known);
        return Optional.of(new Line(account.from(), reason, span(points), points));
    }

    /** @param only one account whosever books it is in; null for every account that counts */
    private List<Known> accounts(Long userId, Long only) {
        return accounts(userId, walks.walks(userId), "CASE WHEN ?::bigint IS NULL THEN k.counts ELSE k.account_id = ? END",
            only, only);
    }

    /**
     * For {@link PerformanceService}: every open investment account with anything on record, those in books
     * held for someone else as well, on the same rules as the lines here.
     */
    List<Known> investmentAccounts(Long userId) {
        return knownBy(LocalDate.now(clock), accounts(userId, walks.everyWalk(userId),
            "a.is_active AND a.account_type IN ('brokerage', 'retirement')"));
    }

    /** What each was worth on each of the days it is known on, by its account and then the day. */
    Map<Long, NavigableMap<LocalDate, BigDecimal>> worthOn(Long userId, List<Known> known, SortedSet<LocalDate> days) {
        var by = new HashMap<Long, NavigableMap<LocalDate, BigDecimal>>();
        worths(userId, known, days).byDay().forEach((day, each) -> each.forEach((account, worth) ->
            by.computeIfAbsent(account, a -> new TreeMap<>()).put(day, worth)));
        return by;
    }

    private List<Known> accounts(Long userId, List<Walk> every, String which, Object... of) {
        Map<Long, Walk> walked = every.stream().collect(Collectors.toMap(Walk::accountId, Function.identity()));
        Object[] args = Stream.concat(Stream.of(userId), Arrays.stream(of)).toArray();
        return jdbc.query("""
            SELECT k.account_id, k.account_name, k.is_bank, k.known_from, a.account_type,
                   a.secured_by_account_id, k.from_holdings, k.opened_on, k.first_record, k.first_money,
                   k.first_checkpoint, k.carried, k.first_balance, k.first_opening
            FROM v_account_known_since k JOIN account a ON a.id = k.account_id
            WHERE k.user_id = ? AND %s
            ORDER BY k.account_name, k.account_id
            """.formatted(which),
            (rs, i) -> {
                Walk walk = walked.get(rs.getLong("account_id"));
                String name = rs.getString("account_name");
                AccountType type = AccountType.fromCode(rs.getString("account_type"));
                LocalDate measured = walk != null ? walk.from() : rs.getObject("known_from", LocalDate.class);
                Opening opening = Opening.of(rs, name, measured, walk);
                return new Known(rs.getLong("account_id"), name, rs.getBoolean("is_bank"), walk,
                    opening.empty() ? opening.on() : measured, measured,
                    type == AccountType.PROPERTY, type.owed(),
                    rs.getObject("secured_by_account_id", Long.class), opening);
            },
            args);
    }

    private static List<Known> knownBy(LocalDate today, List<Known> accounts) {
        return accounts.stream().filter(k -> k.from() != null && !k.from().isAfter(today)).toList();
    }

    /**
     * The accounts as they are counted together, in the order of their names. A group with nothing on
     * record at all is in no line and is not here.
     */
    private static List<Together> together(List<Known> all, List<Known> known) {
        var groups = new LinkedHashMap<Long, List<Known>>();
        for (Known k : all) {
            var group = groups.computeIfAbsent(k.securedBy() == null ? k.accountId() : k.securedBy(),
                id -> new ArrayList<>());
            if (k.securedBy() == null) {
                group.addFirst(k);
            } else {
                group.add(k);
            }
        }
        return groups.values().stream()
            .map(group -> new Together(group.stream().filter(known::contains).toList(),
                group.stream().filter(k -> !known.contains(k)).toList()))
            .filter(t -> !t.accounts().isEmpty()).toList();
    }

    /**
     * The first of the days given on which something owned is there, and not before {@code start}. Null
     * when nothing owned ever is there: what is left is only debts, and that is not net worth.
     */
    private static LocalDate withSomethingOwned(LocalDate start, Stream<LocalDate> owned) {
        return start == null ? null
            : owned.min(LocalDate::compareTo).map(day -> day.isBefore(start) ? start : day).orElse(null);
    }

    private Line netWorthLine(LocalDate from, LocalDate recordsFrom, List<Known> known, List<Point> points) {
        if (from == null && recordsFrom != null) {
            return new Line(null, "Only debts are on record, and that is not net worth.", null, List.of());
        }
        // Later than the records only when everything owned opened after a debt was known.
        return line(from, Objects.equals(from, recordsFrom) ? startReason(from, known, "account")
            : "Starts on " + Dates.date(from) + ", the first day something you own had opened. Before it only debts are"
                + " on record.", points, "No account");
    }

    /**
     * @param first   the first day anything is counted, a debt too
     * @param from    the first day something owned is; null when nothing owned ever is
     * @param allDays every day from {@code first} on that has a point, in the line or before it
     */
    private KnownLine knownLine(LocalDate first, LocalDate from, List<Together> every, Worths worths,
                                SortedSet<LocalDate> allDays, List<Together> keptApart, Apart apart,
                                LocalDate today) {
        List<String> neverIn = every.stream().filter(t -> !t.missing().isEmpty())
            .flatMap(t -> t.accounts().stream()).map(Known::name).toList();
        if (first == null) {
            return new KnownLine(null, neverIn.isEmpty() && apart == null ? "No account has anything on record yet."
                : "No account can be counted here yet.", null, List.of(), List.of(), null, neverIn, apart, null);
        }
        DebtOnly debtOnly = debtOnly(first, from, every, worths, allDays, keptApart, today);
        if (from == null) {
            return new KnownLine(null, "Nothing you own is counted here yet, so there is no line.", null, List.of(),
                List.of(), null, neverIn, apart, debtOnly);
        }
        SortedSet<LocalDate> days = allDays.tailSet(from);
        // Its own day, or the line's first for one that opened before there was a record to begin with.
        Function<Together, LocalDate> comesIn = t -> t.from().isBefore(from) ? from : t.from();
        // A stable sort, so accounts that come in on one day stay in the order of their names.
        List<Together> inOrder = every.stream().filter(t -> t.missing().isEmpty())
            .sorted(Comparator.comparing(comesIn)).toList();
        List<Joined> joined = inOrder.stream().map(t -> t.joined(worths, comesIn.apply(t), today)).toList();
        List<Together> later = inOrder.stream().filter(t -> comesIn.apply(t).isAfter(from)).toList();
        List<Together> notKnown = later.stream().filter(t -> !t.opened()).toList();
        List<Known> startsWith = inOrder.subList(0, inOrder.size() - later.size()).stream()
            .flatMap(t -> t.accounts().stream()).toList();
        List<Point> points = days.stream().map(day -> new Point(day, inOrder.stream()
            .filter(t -> !comesIn.apply(t).isAfter(day)).map(t -> t.worth(worths, day))
            .reduce(BigDecimal.ZERO, BigDecimal::add))).toList();
        // One kept waiting or apart was known before the line begins, so this is not the first day anything is.
        boolean waited = elsewhere(first, from, every, keptApart) || !neverIn.isEmpty();
        String reason = "Starts on " + Dates.date(from) + ", the first day "
            + (debtOnly == null ? "any account" : "something you own") + " is "
            + (waited ? "in this line" : "known")
            + (notKnown.isEmpty() && neverIn.isEmpty() ? ", and every account" + (apart == null ? "" : " in it")
                + " is known from then on" + (later.isEmpty() ? "." : ", or from the day it opened.")
                : ", with " + names(startsWith) + ".");
        // Counted from nothing, so its first money is a rise in the line and no arrival takes it off.
        List<String> funded = joined.stream().filter(j -> j.opened() && j.firstMoney() != null
            && j.firstMoney().asOf().isAfter(from)).map(Joined::name).toList();
        String putIn = funded.isEmpty() ? "" : " That has in it the first money put into " + listed(funded)
            + ", which is not money made.";
        if (notKnown.isEmpty()) {
            return new KnownLine(from, reason, span(points) + putIn, points, joined, null, neverIn, apart, debtOnly);
        }
        BigDecimal added = joined.stream().filter(j -> j.asOf().isAfter(from) && !j.opened()).map(Joined::amount)
            .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal rest = points.getLast().amount().subtract(points.getFirst().amount()).subtract(added);
        String span = span(points) + " Accounts whose records begin later " + moved(added) + ", and everything else "
            + moved(rest) + "." + putIn;
        String leavesOut = "Before " + Dates.date(notKnown.getLast().from()) + " this leaves out: "
            + notKnown.stream().map(t -> t.name() + " (" + (t.missingFrom() != null && t.missingFrom().isAfter(from)
                ? "from " + Dates.date(t.missingFrom()) + ", when it opened, " : "")
                + "until " + Dates.date(t.from()) + ")").collect(Collectors.joining(", "))
            + ". Nobody knows what an account held before its first record, so it is counted from that day."
            + (notKnown.stream().allMatch(t -> t.accounts().size() == 1) ? ""
                : " A debt and what it is secured by are counted together, once both are known.")
            + " The jump there is not money made or lost.";
        return new KnownLine(from, reason, span, points, joined, leavesOut, neverIn, apart, debtOnly);
    }

    /** The debts counted before {@code from}, or all of them when it is null. */
    private static List<Together> debtsBefore(LocalDate from, List<Together> every) {
        return every.stream().filter(t -> t.missing().isEmpty() && t.onlyOwed())
            .filter(t -> from == null || t.from().isBefore(from)).toList();
    }

    /**
     * Whether an account that is not one of the debts counted before {@code from} has something on record
     * by then: property or what is owed on it, or one that waits for what it is tied to.
     */
    private static boolean elsewhere(LocalDate first, LocalDate from, List<Together> every,
                                     List<Together> keptApart) {
        List<Together> debts = first.equals(from) ? List.of() : debtsBefore(from, every);
        return Stream.concat(every.stream(), keptApart.stream()).filter(t -> !debts.contains(t))
            .flatMap(t -> t.accounts().stream()).anyMatch(k -> from == null || k.recorded().isBefore(from));
    }

    /** The days from {@code first} until something owned is in the line. Null when there are none. */
    private static DebtOnly debtOnly(LocalDate first, LocalDate from, List<Together> every, Worths worths,
                                     SortedSet<LocalDate> allDays, List<Together> keptApart, LocalDate today) {
        if (first.equals(from)) {
            return null;
        }
        Function<Together, LocalDate> comesIn = t -> t.from().isBefore(first) ? first : t.from();
        List<Together> debts = debtsBefore(from, every).stream().sorted(Comparator.comparing(comesIn)).toList();
        SortedSet<LocalDate> days = from == null ? allDays : allDays.headSet(from);
        List<Point> points = days.stream().map(day -> new Point(day, debts.stream()
            .filter(t -> !comesIn.apply(t).isAfter(day)).map(t -> t.worth(worths, day))
            .reduce(BigDecimal.ZERO, BigDecimal::add))).toList();

        boolean one = debts.size() == 1;
        // Property is beside the line, and one of a pair waits for the other: on record, and not counted.
        String where = elsewhere(first, from, every, keptApart) ? "counted here" : "on record";
        String only = "he only thing" + (one ? " " : "s ") + where + (one ? " is " : " are ")
            + listed(debts.stream().map(Together::name).toList()) + (one ? ", which is a debt." : ", which are debts.")
            + " That is not net worth, so ";
        String sentence = from == null
            ? "T" + only + "there is no line until something you own is " + where + "."
            : "Before " + Dates.date(from) + " t" + only + startsWhen(from, where, every);
        return new DebtOnly(first, from == null ? today : from.minusDays(1), sentence,
            debts.stream().map(t -> t.joined(worths, comesIn.apply(t), today)).toList(), points);
    }

    /** What is owned can be there from the day it opened, before it has a record. */
    private static String startsWhen(LocalDate from, String where, List<Together> every) {
        List<Together> owned = every.stream().filter(t -> t.missing().isEmpty() && !t.onlyOwed())
            .filter(t -> t.from().equals(from)).toList();
        return owned.stream().allMatch(t -> t.opened() && t.recorded().isAfter(from))
            ? "the line starts on the day " + listed(owned.stream().map(Together::name).toList()) + " opened."
            : "the line starts when something you own is first " + where + ".";
    }

    /** The days somebody stated a balance for, or a statement gave one, by account. */
    private Map<Long, List<LocalDate>> stated(Long userId, List<Known> accounts, LocalDate today) {
        var stated = new HashMap<Long, List<LocalDate>>();
        if (!accounts.isEmpty()) {
            jdbc.query("""
                SELECT account_id, period_end FROM statement
                WHERE user_id = ? AND account_id = ANY (?::bigint[]) AND period_end <= ?
                ORDER BY account_id, period_end
                """, rs -> {
                    stated.computeIfAbsent(rs.getLong("account_id"), id -> new ArrayList<>())
                        .add(rs.getObject("period_end", LocalDate.class));
                }, userId, array(accounts.stream().map(Known::accountId).toList()), today);
        }
        return stated;
    }

    /** As the other lines are spaced, with every day a figure was stated for. */
    private static SortedSet<LocalDate> apartDays(List<Together> keptApart, Map<Long, List<LocalDate>> stated,
                                                  LocalDate today) {
        List<Known> accounts = keptApart.stream().flatMap(t -> t.accounts().stream()).toList();
        if (accounts.isEmpty()) {
            return new TreeSet<>();
        }
        SortedSet<LocalDate> days = days(today, accounts.stream().map(Known::from).toArray(LocalDate[]::new));
        accounts.forEach(k -> days.addAll(stated.getOrDefault(k.accountId(), List.of())));
        return days;
    }

    /** Property and the debts tied to it, today and on past days. Null when there is nothing to keep apart. */
    private Apart apart(Long userId, List<Together> keptApart, List<Together> every, Worths worths,
                        List<Point> netWorth, Map<Long, List<LocalDate>> stated, SortedSet<LocalDate> days,
                        LocalDate today) {
        if (keptApart.isEmpty()) {
            return null;
        }
        List<Known> accounts = keptApart.stream().flatMap(t -> t.accounts().stream()).toList();
        List<ApartGroup> groups = keptApart.stream().map(t -> {
            LocalDate netFrom = t.accounts().size() > 1 && t.missing().isEmpty() ? t.from() : null;
            return new ApartGroup(t.name(), t.worth(worths, today), t.accounts().stream().map(k -> {
                List<LocalDate> on = stated.getOrDefault(k.accountId(), List.of());
                return new ApartAccount(k.accountId(), k.name(), worths.of(k, today), on.isEmpty() ? null : on.getLast(),
                    k.property(), k.from(), on, worths.points(days, k.from(), List.of(k)));
            }).toList(), netFrom, worths.points(days, netFrom, t.accounts()));
        }).toList();
        BigDecimal net = groups.stream().map(ApartGroup::net).reduce(BigDecimal.ZERO, BigDecimal::add);

        Set<Long> moved = new TreeSet<>(jdbc.queryForList(
            "SELECT DISTINCT account_id FROM v_transaction_resolved WHERE user_id = ? AND account_id = ANY (?::bigint[])",
            Long.class, userId, array(accounts.stream().map(Known::accountId).toList())));
        boolean one = accounts.size() == 1;
        // An account that waits for good is in net worth and in neither of these, so "with them" would be untrue.
        boolean addsUp = every.stream().allMatch(t -> t.missing().isEmpty());
        String sentence = listed(accounts.stream().map(Known::name).toList()) + (one ? " is" : " are")
            + " kept beside this line: " + signed(net) + (one ? "" : " between them") + " today. "
            + accounts.stream().map(k -> stated.getOrDefault(k.accountId(), List.of()).size() == 1
                    && !moved.contains(k.accountId())
                ? k.name() + " has one stated " + (k.property() ? "value" : "balance") + ", from "
                    + Dates.date(stated.get(k.accountId()).getFirst()) + ", so it has no past to draw."
                : k.name() + " is known from " + Dates.date(k.from()) + ".").collect(Collectors.joining(" "))
            + (addsUp ? " With " + (one ? "it" : "them") : " With every account") + ", net worth today is "
            + signed(netWorth.getLast().amount()) + ".";
        return new Apart(net, sentence, groups);
    }

    /** "$5.00", "-$5.00". */
    private static String signed(BigDecimal amount) {
        BigDecimal cents = amount.setScale(2, RoundingMode.HALF_UP);
        return (cents.signum() < 0 ? "-" : "") + dollars(cents);
    }

    /** "added $5.00", "took off $5.00", "changed nothing". */
    private static String moved(BigDecimal amount) {
        BigDecimal cents = amount.setScale(2, RoundingMode.HALF_UP);
        return cents.signum() == 0 ? "changed nothing" : (cents.signum() > 0 ? "added " : "took off ") + dollars(cents);
    }

    private static String dollars(BigDecimal amount) {
        return String.format(Locale.US, "$%,.2f", amount.abs());
    }

    private Worths worths(Long userId, List<Known> known, SortedSet<LocalDate> days) {
        var accounts = new ArrayList<Long>();
        var on = new ArrayList<LocalDate>();
        var worth = new ArrayList<BigDecimal>();
        for (Known k : known) {
            // It had opened, and nothing had come in yet.
            for (LocalDate day : days.subSet(k.from(), k.measured())) {
                accounts.add(k.accountId());
                on.add(day);
                worth.add(BigDecimal.ZERO);
            }
            if (k.walk() == null) {
                continue;
            }
            for (LocalDate day : days.subSet(k.measured(), k.walk().fileDay())) {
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
    static SortedSet<LocalDate> days(LocalDate today, LocalDate... starts) {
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

    /** The first known day of each account a line has to wait for. One that opened is never one. */
    private static Stream<LocalDate> waitedFor(List<Known> accounts) {
        return accounts.stream().filter(k -> !k.opened()).map(Known::from);
    }

    /** The first day every account that was there is known, and at least one has a record. Null for none. */
    private static LocalDate start(List<Known> accounts) {
        return waitedFor(accounts).max(LocalDate::compareTo)
            .orElseGet(() -> accounts.stream().map(Known::recorded).min(LocalDate::compareTo).orElse(null));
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
        List<Known> openedLater = accounts.stream().filter(k -> k.opened() && k.from().isAfter(from)).toList();
        List<Known> last = accounts.stream().filter(k -> !k.opened() && k.from().equals(from)).toList();
        if (last.isEmpty()) {
            return "Starts on " + Dates.date(from) + ", where the records begin. Every " + each
                + " is known from the day it opened.";
        }
        String starts = "Starts on " + Dates.date(from) + ", the first day every " + each
            + (openedLater.isEmpty() ? "" : " open by then") + " is known.";
        if (last.size() < accounts.size()) {
            starts += " " + names(last) + (last.size() == 1 ? " starts last." : " start last.");
        }
        if (!openedLater.isEmpty()) {
            starts += " " + names(openedLater) + " opened later, and " + (openedLater.size() == 1 ? "is" : "are")
                + " not missing before then.";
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

    /**
     * The walk goes on across a gap as if nothing happened in it. From the first positions file on the
     * files say what was held, so a gap after that changes nothing here.
     */
    private List<NamedGap> gaps(Long userId, List<Known> all) {
        var gaps = coverage.gaps(userId);
        return all.stream().filter(k -> k.walk() != null)
            .flatMap(k -> gaps.getOrDefault(k.accountId(), List.of()).stream()
                .filter(gap -> gap.from().isBefore(k.walk().fileDay()))
                .map(gap -> NamedGap.of(k.accountId(), k.name(), gap, "No history file for " + k.name() + " covers "
                    + gap.days() + ", and before its first positions file it is worked out as if nothing happened then. "
                    + gap.advice())))
            .toList();
    }

    private List<String> investmentNotes(Long userId, List<Known> all, List<NamedGap> gaps) {
        var notes = leftOut(all);
        gaps.forEach(gap -> notes.add(gap.note()));
        all.stream().filter(k -> k.goesBack() && !k.walk().byItsOwn().isEmpty()).forEach(k -> notes.add(ownPrices(k)));
        all.stream().filter(k -> k.goesBack() && !k.walk().skipped().isEmpty()).forEach(k -> notes.add(skipped(k)));
        all.stream().filter(k -> k.goesBack() && !k.walk().earlierTickers().isEmpty()).forEach(k -> notes.add("In " + k.name()
            + ", " + k.walk().earlierTickers().stream().map(t -> t.ticker() + " is taken as an earlier ticker of "
                + t.symbol() + ", as somebody said on " + Dates.date(t.saidOn())).collect(Collectors.joining("; ")) + "."));
        notes.addAll(statedOtherwise(userId, all));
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

    /** What no source carries, and so is not known between the days its own history has a price for. */
    private static String ownPrices(Known account) {
        List<OwnPrices> own = account.walk().byItsOwn();
        String in = "In " + account.name() + ", ";
        if (own.size() == 1) {
            return in + own.getFirst().symbol() + " is priced only on days its own history traded: "
                + days(own.getFirst()) + ". Between them it is drawn at the last of those prices.";
        }
        return in + listed(own.stream().map(o -> o.symbol() + " (" + days(o) + ")").toList())
            + " are priced only on days their own history traded. Between them each is drawn at the last of those prices.";
    }

    private static String days(OwnPrices own) {
        return days(own.days());
    }

    private static String days(int days) {
        return days + (days == 1 ? " day" : " days");
    }

    /** A source that carries a security had no price on a day the market was open, and what was used. */
    private static String skipped(Known account) {
        return "In " + account.name() + ", a price source skipped days the market was open. "
            + account.walk().skipped().stream().map(NetWorthHistoryService::stoodIn).collect(Collectors.joining(" "));
    }

    private static String stoodIn(Skipped s) {
        var used = new ArrayList<String>();
        if (!s.own().isEmpty()) {
            used.add("priced by the account's own history on " + days(s.own()));
        }
        if (!s.held().isEmpty()) {
            used.add("held at the close before on " + days(s.held()));
        }
        return s.symbol() + " is " + String.join(" and ", used) + ".";
    }

    /** "2 days (Jun 5, 2025 and Aug 14, 2025)". */
    private static String days(List<LocalDate> days) {
        var named = new ArrayList<>(days.stream().limit(NAMED).map(Dates::date).toList());
        if (days.size() > NAMED) {
            named.add((days.size() - NAMED) + " more");
        }
        return days(days.size()) + " (" + listed(named) + ")";
    }

    /**
     * What a statement, or a person, said an account held on a day the walk has a figure for, where the
     * two are more than a dollar apart. The line is drawn from the walk and this does not move it.
     */
    private List<String> statedOtherwise(Long userId, List<Known> all) {
        var notes = new ArrayList<String>();
        for (Known k : all) {
            if (!k.goesBack()) {
                continue;
            }
            var stated = jdbc.query("""
                SELECT period_end, closing_balance FROM statement
                WHERE user_id = ? AND account_id = ? AND period_end >= ? AND period_end < ? ORDER BY period_end
                """, (rs, i) -> new Point(rs.getObject("period_end", LocalDate.class), rs.getBigDecimal("closing_balance")),
                userId, k.accountId(), k.walk().from(), k.walk().fileDay());
            List<String> apart = stated.stream()
                .filter(s -> s.amount().subtract(k.walk().worthOn(s.asOf())).abs().compareTo(BigDecimal.ONE) > 0)
                .map(s -> "on " + Dates.date(s.asOf()) + " it was stated as " + signed(s.amount())
                    + " and what it held comes to " + signed(k.walk().worthOn(s.asOf()))).toList();
            if (!apart.isEmpty()) {
                notes.add(k.name() + " differs from " + (stated.size() == 1 ? "its one stated balance"
                    : apart.size() + " of its " + stated.size() + " stated balances") + ": " + String.join("; ", apart)
                    + ". The line is what it held, and a stated balance does not move it.");
            }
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

    private List<String> notes(Long userId, List<Known> all, List<Known> known, List<Together> every,
                               Worths worths, List<Point> points, LocalDate today) {
        var notes = new ArrayList<String>();
        List<Known> nothing = all.stream().filter(k -> !known.contains(k)).toList();
        if (!nothing.isEmpty() && !known.isEmpty()) {
            notes.add(names(nothing) + (nothing.size() == 1 ? " has" : " have")
                + " nothing on record yet and " + (nothing.size() == 1 ? "is" : "are") + " in neither line.");
        }
        known.stream().map(k -> k.opening().note()).filter(Objects::nonNull).forEach(notes::add);
        for (Together t : every) {
            if (t.missing().isEmpty()) {
                continue;
            }
            BigDecimal held = t.worth(worths, today).setScale(2, RoundingMode.HALF_UP);
            notes.add("What is known leaves out " + t.name() + " altogether: a debt is counted there only together"
                + " with what it is secured by, and " + listed(t.missing().stream().map(Known::name).toList())
                + (t.missing().size() == 1 ? " has" : " have") + " nothing on record yet."
                + (held.signum() == 0 ? ""
                    : " So its last figure is " + dollars(held) + (held.signum() < 0 ? " more" : " less")
                        + " than with " + t.name() + " in it.")
                + " Give " + (t.missing().size() == 1 ? "it a balance" : "them balances") + " and all of them are counted.");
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
        return listed(names);
    }

    /** "A", "A and B", "A, B and C", all of them. */
    private static String listed(List<String> names) {
        String last = names.getLast();
        return names.size() == 1 ? last : String.join(", ", names.subList(0, names.size() - 1)) + " and " + last;
    }
}
