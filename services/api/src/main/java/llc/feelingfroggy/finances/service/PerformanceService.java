package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.NavigableSet;
import java.util.Objects;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import llc.feelingfroggy.finances.domain.Dates;
import llc.feelingfroggy.finances.service.HoldingsWalkService.Account;
import llc.feelingfroggy.finances.service.HoldingsWalkService.Move;
import llc.feelingfroggy.finances.service.HoldingsWalkService.Prices;
import llc.feelingfroggy.finances.service.HoldingsWalkService.Stop;
import llc.feelingfroggy.finances.service.IndexTrack.Flow;
import llc.feelingfroggy.finances.service.IndexTrack.Shadow;
import llc.feelingfroggy.finances.service.NetWorthHistoryService.Known;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * How the investments have done beside the index: the same money, put into SPY on the same days.
 *
 * <p>An account's value on its first day counts as money put in that day. After that, money put in or
 * taken out is only what crossed the account's edge ({@link AccountEdge}). What the account was worth is
 * {@link NetWorthHistoryService}'s answer and {@link HoldingsWalkService}'s, and there is no second way of
 * valuing one here: from the first positions file on, the days are the days of the files, and both sides
 * stand still between them. No quote is in any of it.
 *
 * <p>A figure needs all of its parts. Without SPY's closes or its dividends there is a sentence and no
 * figure; an account whose money cannot be followed is left out by name; and where a file holds something
 * the history does not explain, the account is followed only as far as the file before it, because the
 * difference would read as something it earned.
 *
 * <p>Books held for someone else are in none of the household's figures and have rows of their own.
 */
@Service
public class PerformanceService {

    /** A figure from longer ago than this does not say what an account was worth on the day asked about. */
    private static final int NEAR_ENOUGH = 31;
    /** How far a file may be past the last record of money going in before that is said. */
    private static final int A_WEEK = 7;
    private static final int RECENT = 30;
    /** What a file may hold beside what its history says: rounding, and a price a moment later. */
    private static final BigDecimal UNEXPLAINED = new BigDecimal("0.0025");
    private static final Pattern OPTION = Pattern.compile("^-?[A-Z.]{1,6}\\d{6}[CP]\\d+(\\.\\d+)?$");
    private static final Pattern REINVESTED = Pattern.compile("(?i)\\b(reinvest\\w*|dividends?|interest|cap(ital)? gains?|revenue credits?)\\b");
    private static final Pattern CHARGED = Pattern.compile("(?i)\\b(fees?|expenses?|charges?)\\b");
    private static final Pattern CAME_OF = Pattern.compile("(?i)\\b(merger|spin-?off)\\b");
    private static final Pattern MOVED = Pattern.compile("(?i)\\b(transfer\\w*|acat|journal\\w*|conversion|rollover)\\b");

    private final NetWorthHistoryService history;
    private final HoldingsWalkService walks;
    private final HistoryCoverageService coverage;
    private final CloseHistoryService closes;
    private final IndexDividendService dividends;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public PerformanceService(NetWorthHistoryService history, HoldingsWalkService walks, HistoryCoverageService coverage,
                              CloseHistoryService closes, IndexDividendService dividends, JdbcTemplate jdbc, Clock clock) {
        this.history = history;
        this.walks = walks;
        this.coverage = coverage;
        this.closes = closes;
        this.dividends = dividends;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /**
     * One thing beside the same money in SPY.
     *
     * @param worth what it was worth on {@code to}
     * @param index what the same money in SPY would have been worth then
     * @param difference {@code worth} less {@code index}
     * @param verdict that in words: "$120.00 ahead of SPY"
     * @param note what else there is to know about it, in a sentence; usually null
     * @param putIn what was put in less what was taken out, the value on the first day included
     * @param rate the yearly rate with the timing of the money taken into account, in percent to one
     *     decimal; over the days themselves when they are under a year; null when no rate can be given
     * @param indexRate the same for SPY
     * @param yearly whether the two rates are for a year
     */
    public record Comparison(LocalDate from, LocalDate to, BigDecimal worth, BigDecimal index, BigDecimal difference,
                             String verdict, String note, BigDecimal putIn, BigDecimal rate, BigDecimal indexRate, boolean yearly) {
    }

    /** @param why there is no comparison, in a sentence; null when there is one. Only for books held for someone else */
    public record AccountRow(Long accountId, String name, Comparison comparison, String why) {
    }

    /** One day of the graph. Each account stands at its last known day on or before it. */
    public record Point(LocalDate asOf, BigDecimal worth, BigDecimal index, BigDecimal putIn) {
    }

    /**
     * @param key {@code since}, {@code year}, {@code 1y}, {@code 3y} or {@code 5y}
     * @param keys every period this is, when more than one comes to the same thing; {@code key} is the first
     * @param same that in a sentence; null when it is one period
     * @param sentence the answer in dollars, or why there is none
     * @param household null when no account can be compared over it
     * @param others accounts in books held for someone else, in none of the household's figures
     * @param leftOut each of the household's accounts that is not in it, with why, in a sentence
     * @param small accounts with next to nothing in them, counted and not listed; null when there are none
     * @param othersSmall the same for books held for someone else
     */
    public record Period(String key, String label, List<String> keys, String same, String sentence,
                         Comparison household, List<AccountRow> accounts, List<AccountRow> others,
                         List<String> leftOut, String small, String othersSmall, List<Point> points) {
    }

    /** @param recent why the figures say little yet; null for one held longer than a month */
    public record HoldingRow(Long securityId, String symbol, String name, Comparison comparison, String recent) {
    }

    public record NotCompared(String symbol, String why) {
    }

    /**
     * @param cannot how many cannot be compared, in a sentence; null when there are none
     * @param leftOut options and coins, counted; null when there are none
     */
    public record Holdings(List<HoldingRow> rows, String cannot, List<NotCompared> notCompared, String leftOut) {
    }

    /**
     * @param waiting why there is no figure yet, in a sentence; null when there can be figures
     * @param cautions what to read before the figures
     * @param notes what the records leave open, account by account
     */
    public record Performance(String index, String waiting, List<String> cautions, List<String> notes,
                              List<Period> periods, Holdings holdings) {
    }

    // ---------- what has to be fetched ----------

    /** Leaves requests for what the comparison needs. The price refreshes work through them. */
    @Transactional
    public void prepare(Long userId) {
        List<Known> accounts = history.investmentAccounts(userId);
        LocalDate first = firstNeeded(userId, accounts);
        if (first == null) {
            return;
        }
        jdbc.update("""
            INSERT INTO security (user_id, symbol, name) VALUES (?, ?, NULL) ON CONFLICT (user_id, symbol) DO NOTHING
            """, userId, SessionReturns.MARKET);
        long spy = index(userId);
        LocalDate yesterday = LocalDate.now(clock.withZone(SessionReturns.NEW_YORK)).minusDays(1);
        if (!first.isAfter(yesterday)) {
            closes.want(userId, spy, first.minusDays(A_WEEK), yesterday);
        }
        dividends.want(userId, spy, first);
        // The household's own are asked for with net worth. Nothing else asks for these.
        jdbc.queryForList("""
            SELECT a.id FROM account a JOIN ledger_entity e ON e.id = a.ledger_entity_id
            WHERE a.user_id = ? AND e.kind = 'held'
            """, Long.class, userId).forEach(held -> accounts.stream()
                .filter(k -> k.accountId().equals(held) && k.walk() != null).flatMap(k -> k.walk().needs().stream())
                .filter(n -> !n.from().isAfter(n.to()))
                .forEach(n -> closes.want(userId, n.securityId(), n.from(), n.to())));
    }

    /**
     * The first day the comparison needs the index for. Worked out here and never read back from
     * {@code close_request}: an event study widens that row to days no account needs, and the comparison
     * would then wait for years of prices it never reads.
     */
    private LocalDate firstNeeded(Long userId, List<Known> accounts) {
        LocalDate first = accounts.stream().map(Known::measured).min(Comparator.naturalOrder()).orElse(null);
        if (first == null) {
            return null;
        }
        // As far back as a history could take an account, before its prices are in and it is known that far.
        LocalDate traded = jdbc.queryForObject("""
            SELECT MIN(m.trade_date) FROM security_movement m JOIN account a ON a.id = m.account_id
            WHERE m.user_id = ? AND a.is_active AND a.account_type IN ('brokerage', 'retirement')
            """, LocalDate.class, userId);
        return traded != null && traded.isBefore(first) ? traded : first;
    }

    private Long index(Long userId) {
        return jdbc.queryForList("SELECT id FROM security WHERE user_id = ? AND symbol = ?", Long.class, userId,
            SessionReturns.MARKET).stream().findFirst().orElse(null);
    }

    // ---------- the answer ----------

    @Transactional(readOnly = true)
    public Performance performance(Long userId) {
        LocalDate today = LocalDate.now(clock);
        List<Known> known = history.investmentAccounts(userId);
        if (known.isEmpty()) {
            return new Performance(SessionReturns.MARKET, "No investment account has a value on record yet, so there is "
                + "nothing to hold beside the index.", List.of(), List.of(), List.of(), null);
        }
        Long spy = index(userId);
        Map<Long, Prices> prices = walks.prices(userId);
        Prices spyPrices = spy == null ? Prices.NOTHING : prices.getOrDefault(spy, Prices.NOTHING);
        IndexDividendService.Kept paid = spy == null ? null : dividends.kept(spy);
        LocalDate needed = firstNeeded(userId, known);
        LocalDate wanted = spy == null || needed == null ? null : needed.minusDays(A_WEEK);
        String waiting = waiting(spyPrices, paid, wanted);
        IndexTrack index = waiting != null ? null
            : IndexTrack.of(spyPrices, paid.paid(), paid.from(), paid.to());
        if (index == null) {
            return new Performance(SessionReturns.MARKET, waiting != null ? waiting
                : "SPY's closing prices and its dividends are not on record for the same days yet, so there is nothing "
                    + "to compare with.", List.of(), List.of(), List.of(), null);
        }
        Map<Long, Account> whole = walks.accounts(userId, true, true).stream()
            .collect(Collectors.toMap(Account::id, Function.identity()));
        var notes = new ArrayList<String>();
        List<Track> tracks = tracks(userId, known, whole, prices, index, notes);

        var periods = new ArrayList<Period>();
        periods.add(period("since", "Since known", null, tracks, index));
        periods.add(period("year", "This year", LocalDate.of(today.getYear() - 1, 12, 31), tracks, index));
        periods.add(period("1y", "1 year", today.minusYears(1), tracks, index));
        periods.add(period("3y", "3 years", today.minusYears(3), tracks, index));
        periods.add(period("5y", "5 years", today.minusYears(5), tracks, index));
        return new Performance(SessionReturns.MARKET, null,
            cautions(periods.getFirst(), index, known, paid.madeUp() || spyPrices.closes().values().stream().anyMatch(c -> "fake".equals(c.source()))),
            notes,
            once(periods, today.minusYears(1).equals(LocalDate.of(today.getYear() - 1, 12, 31))), holdings(userId, whole, prices, index, today));
    }

    /** Why nothing can be worked out yet; null when it can. */
    private static String waiting(Prices spy, IndexDividendService.Kept paid, LocalDate wanted) {
        String next = " They are asked for with the next price refresh.";
        if ("none".equals(spy.outcome()) || "empty".equals(spy.outcome())) {
            return "No price source here has SPY's closing prices, so there is nothing to compare with.";
        }
        if (wanted == null || spy.closes().isEmpty() || spy.from() == null || spy.from().isAfter(wanted)) {
            return "SPY's closing prices are not in yet, so there is nothing to compare with." + ("failed".equals(spy.outcome())
                ? " They could not be asked for, and will be asked for again." : next);
        }
        if (paid.from() == null || paid.toCome()) {
            return "SPY's dividends are not in yet, and leaving them out would make the index look worse than it did. So "
                + "there is no comparison yet." + (paid.failure() != null
                    ? " They could not be asked for: " + paid.failure() + " They will be asked for again."
                    : paid.askAgainAt() == null || paid.toCome() ? next
                        : " The list that came has quarters missing, and will be asked for again.");
        }
        return null;
    }

    private static List<String> cautions(Period since, IndexTrack index, List<Known> known, boolean madeUp) {
        var cautions = new ArrayList<String>();
        if (madeUp) {
            cautions.add("SPY's prices or dividends here are made up, because the price source is the fake one. "
                + "None of this is a fact.");
        }
        if (known.stream().anyMatch(k -> k.measured().isBefore(index.first()))) {
            cautions.add("SPY's prices and dividends are on record here only from " + Dates.date(index.first())
                + ", so nothing before that day is in any of this.");
        }
        cautions.add("An account that holds bonds, cash or a target-date fund is not built to match the index, so being "
            + "behind it or ahead of it is partly what it was built for.");
        Comparison all = since.household();
        if (all != null && !all.yearly()) {
            long days = ChronoUnit.DAYS.between(all.from(), all.to());
            cautions.add("The longest record here covers " + days + (days == 1 ? " day" : " days")
                + ". A record of less than a year says very little.");
        } else if (all != null && ChronoUnit.DAYS.between(all.from(), all.to()) < 5L * IndexTrack.YEAR) {
            cautions.add("The longest record here is under five years, and a record that short says little.");
        }
        cautions.add("This is what happened. It does not say what will happen next, or what to do.");
        return cautions;
    }

    // ---------- an account ----------

    /**
     * One account, as far as its value and its money are both known.
     *
     * @param days the days it has a value for, from its first positions file on; every day before that is one too
     * @param last the last of its days that can be used; null when none can
     * @param flows what crossed its edge
     * @param unpriced days something crossed that nobody can put a figure on
     * @param why why it is in none of this; null when it can be
     */
    private record Track(Known account, boolean others, NavigableMap<LocalDate, BigDecimal> days, LocalDate last,
                         List<Flow> flows, List<LocalDate> unpriced, String why) {

        String name() {
            return account.name();
        }

        LocalDate first() {
            return account.measured();
        }

        private boolean walked(LocalDate day) {
            return account.goesBack() && day.isBefore(account.walk().fileDay()) && !day.isBefore(first());
        }

        /** The last day on or before this one that it has a value for. */
        LocalDate floor(LocalDate day) {
            LocalDate until = day.isAfter(last) ? last : day;
            return walked(until) ? until : days.floorKey(until);
        }

        LocalDate ceiling(LocalDate day) {
            return walked(day) ? day : days.ceilingKey(day);
        }

        BigDecimal worth(LocalDate day) {
            return walked(day) ? account.walk().worthOn(day) : days.get(day);
        }
    }

    private List<Track> tracks(Long userId, List<Known> known, Map<Long, Account> whole, Map<Long, Prices> prices,
                               IndexTrack index, List<String> notes) {
        var others = new TreeSet<>(jdbc.queryForList("""
            SELECT a.id FROM account a JOIN ledger_entity e ON e.id = a.ledger_entity_id
            WHERE a.user_id = ? AND e.kind = 'held'
            """, Long.class, userId));
        Map<Long, TreeMap<LocalDate, List<Lot>>> files = files(userId);
        Map<Long, TreeSet<LocalDate>> days = new HashMap<>();
        files.forEach((id, by) -> days.put(id, new TreeSet<>(by.keySet())));
        jdbc.query("SELECT account_id, period_end FROM statement WHERE user_id = ?", rs -> {
            long id = rs.getLong("account_id");
            if (!whole.containsKey(id) || whole.get(id).moves().isEmpty()) {
                days.computeIfAbsent(id, k -> new TreeSet<>()).add(rs.getObject("period_end", LocalDate.class));
            }
        }, userId);
        var worth = history.worthOn(userId, known, known.stream()
            .flatMap(k -> days.getOrDefault(k.accountId(), new TreeSet<>()).stream().filter(d -> !d.isBefore(k.measured())))
            .collect(Collectors.toCollection(TreeSet::new)));
        Map<Long, List<Row>> ledger = ledger(userId);
        Map<Long, LocalDate> covered = new HashMap<>();
        jdbc.query("SELECT account_id, MAX(last_day) AS last_day FROM history_coverage WHERE user_id = ? GROUP BY account_id",
            rs -> {
                covered.put(rs.getLong("account_id"), rs.getObject("last_day", LocalDate.class));
            }, userId);
        var gaps = coverage.gaps(userId);

        var tracks = new ArrayList<Track>();
        for (Known k : known) {
            Long id = k.accountId();
            var own = new TreeMap<LocalDate, BigDecimal>();
            worth.getOrDefault(id, new TreeMap<>()).forEach((day, amount) -> {
                if (days.getOrDefault(id, new TreeSet<>()).contains(day) && !day.isBefore(k.measured())) {
                    own.put(day, amount);
                }
            });
            Account account = whole.get(id);
            List<Move> moves = account == null ? List.of() : account.moves();
            List<Row> rows = ledger.getOrDefault(id, List.of());
            Money money = money(k, account, moves, rows, prices, notes);
            String why = null;
            LocalDate last = null;
            if (moves.isEmpty() && rows.isEmpty()) {
                why = k.name() + " has no record of money going in or out, so what it earned cannot be told from what was put in.";
            } else if (own.isEmpty()) {
                why = k.name() + " has no positions file or statement balance to go by.";
            } else {
                last = moves.isEmpty()
                    ? asFarAsRecords(k, own.navigableKeySet(), rows, covered.get(id), notes)
                    : asFarAsExplained(k, account, files.getOrDefault(id, new TreeMap<>()), rows, notes);
            }
            Track track = new Track(k, others.contains(id), own, last, money.flows(), money.unpriced(), why);
            if (why == null && last.isAfter(index.last())) {
                LocalDate until = track.first().isAfter(index.last()) ? null : track.floor(index.last());
                String missing = "SPY's close or dividends are not in for " + Dates.date(last) + " yet, ";
                if (until == null) {
                    why = missing + "so " + k.name() + " cannot be compared until they are.";
                } else {
                    notes.add(missing + "so " + k.name() + " is counted up to " + Dates.date(until) + ".");
                }
                track = new Track(k, track.others(), own, until, money.flows(), money.unpriced(), why);
            }
            tracks.add(track);
            if (k.walk() != null && k.walk().stop() == Stop.PRICES_TO_COME) {
                notes.add(k.name() + " may be known further back than " + Dates.date(k.measured()) + ": "
                    + k.walk().because() + ".");
            }
            gaps.getOrDefault(id, List.of()).stream().filter(g -> g.to().isAfter(k.measured())).forEach(g ->
                notes.add("No history file for " + k.name() + " covers " + g.days()
                    + ". Money that went in or out then is not counted as put in or taken out."));
        }
        return tracks;
    }

    /**
     * @param flows by day; {@code unpriced} are days shares crossed that nobody can put a figure on
     */
    private record Money(List<Flow> flows, List<LocalDate> unpriced) {
    }

    /**
     * What crossed the account's edge. An account with a history of shares goes by that history, and by its
     * ledger only for rows newer than it; one without goes by its ledger.
     */
    private Money money(Known k, Account account, List<Move> moves, List<Row> rows, Map<Long, Prices> prices,
                        List<String> notes) {
        var flows = new ArrayList<Flow>();
        var unpriced = new ArrayList<LocalDate>();
        int unknown = 0;
        BigDecimal unknownDollars = BigDecimal.ZERO;
        for (Move m : moves) {
            if (!m.readable() || "trade".equals(m.kind()) || "split".equals(m.kind())) {
                continue;
            }
            boolean shares = m.quantity().signum() != 0;
            int sign = shares ? m.quantity().signum() : m.cash().signum();
            AccountEdge.Side side = AccountEdge.of(m.description(), sign);
            BigDecimal amount = shares ? worth(account, m, prices) : m.cash();
            if (side == AccountEdge.Side.UNKNOWN) {
                unknown++;
                unknownDollars = unknownDollars.add(amount == null ? BigDecimal.ZERO : amount.abs());
                // Shares that were neither traded nor split came from outside or went there.
                side = shares ? AccountEdge.Side.ACROSS : AccountEdge.Side.INSIDE;
            }
            if (side == AccountEdge.Side.ACROSS) {
                if (amount == null) {
                    unpriced.add(m.day());
                } else {
                    flows.add(new Flow(m.day(), amount));
                }
            }
        }
        LocalDate after = moves.isEmpty() ? null : moves.getLast().day();
        boolean moneyOnly = account != null && account.moneyOnly();
        for (Row r : rows) {
            if (after != null && !r.day().isAfter(after)) {
                continue;
            }
            AccountEdge.Side side = r.elsewhere() ? AccountEdge.Side.ACROSS : AccountEdge.of(r.description(), r.amount().signum());
            if (side == AccountEdge.Side.UNKNOWN) {
                if (moneyOnly || r.transfer()) {
                    side = AccountEdge.Side.ACROSS;
                } else {
                    unknown++;
                    unknownDollars = unknownDollars.add(r.amount().abs());
                }
            }
            if (side == AccountEdge.Side.ACROSS) {
                flows.add(new Flow(r.day(), r.amount()));
            }
        }
        if (unknown > 0) {
            notes.add(unknown + (unknown == 1 ? " row" : " rows") + " in the history of " + k.name() + ", "
                + dollars(unknownDollars) + " in all, " + (unknown == 1 ? "does" : "do") + " not say whether money was put "
                + "in or earned. Cash was taken as earned or spent inside the account, and shares as put in or taken out.");
        }
        return new Money(flows, unpriced);
    }

    /** What shares that came or went without cash were worth: by the row, or by that day's close. */
    private static BigDecimal worth(Account account, Move m, Map<Long, Prices> prices) {
        BigDecimal dollars = m.stated();
        if (dollars == null) {
            BigDecimal price = m.price();
            if (price == null) {
                Long id = account.counted(m);
                price = id == null ? null : prices.getOrDefault(id, Prices.NOTHING).on(m.day());
            }
            dollars = price == null ? null : price.multiply(m.quantity().abs()).setScale(2, RoundingMode.HALF_UP);
        }
        return dollars == null ? null : m.quantity().signum() < 0 ? dollars.negate() : dollars;
    }

    /**
     * For an account whose history has its shares: the last file whose holdings are the file before it plus
     * the history. Anything over is money or shares nobody recorded, and would read as something it earned.
     */
    private static LocalDate asFarAsExplained(Known k, Account account, NavigableMap<LocalDate, List<Lot>> files,
                                              List<Row> rows, List<String> notes) {
        LocalDate until = files.ceilingKey(k.walk() == null ? k.measured() : k.walk().fileDay());
        LocalDate lastMove = account.moves().getLast().day();
        for (LocalDate next = files.higherKey(until); next != null; next = files.higherKey(until)) {
            LocalDate from = until;
            LocalDate to = next;
            BigDecimal over = BigDecimal.ZERO;
            BigDecimal worth = BigDecimal.ZERO;
            Map<Long, BigDecimal> shares = new HashMap<>();
            Map<Long, BigDecimal> price = new HashMap<>();
            for (LocalDate file : List.of(from, to)) {
                int sign = file.equals(to) ? 1 : -1;
                for (Lot lot : files.get(file)) {
                    worth = sign > 0 ? worth.add(lot.value()) : worth;
                    if (lot.cash()) {
                        over = over.add(lot.value().multiply(BigDecimal.valueOf(sign)));
                    } else if (lot.quantity() != null && lot.quantity().signum() != 0) {
                        shares.merge(lot.securityId(), lot.quantity().multiply(BigDecimal.valueOf(sign)), BigDecimal::add);
                        price.put(lot.securityId(), lot.value().divide(lot.quantity(), IndexTrack.EXACT));
                    }
                }
            }
            for (Move m : account.moves()) {
                if (!m.day().isAfter(from) || m.day().isAfter(to)) {
                    continue;
                }
                over = over.subtract(m.cash());
                Long id = m.movesShares() ? account.counted(m) : null;
                if (id != null) {
                    shares.merge(id, m.quantity().negate(), BigDecimal::add);
                    // Bought and sold again between two files, at what the row says.
                    price.computeIfAbsent(id, i -> Objects.requireNonNullElse(m.paid(), BigDecimal.ZERO));
                }
            }
            for (Row r : rows) {
                if (r.day().isAfter(lastMove) && r.day().isAfter(from) && !r.day().isAfter(to)) {
                    over = over.subtract(r.amount());
                }
            }
            for (var e : shares.entrySet()) {
                over = over.add(e.getValue().multiply(price.get(e.getKey()), IndexTrack.EXACT), IndexTrack.EXACT);
            }
            if (over.abs().compareTo(worth.abs().multiply(UNEXPLAINED).max(BigDecimal.ONE)) > 0) {
                notes.add("The positions file of " + k.name() + " from " + Dates.date(to) + " holds " + dollars(over.abs())
                    + (over.signum() > 0 ? " more" : " less") + " than its history explains, so it is counted up to "
                    + Dates.date(from) + ". Bringing in its history for those days settles it.");
                return from;
            }
            until = next;
        }
        return until;
    }

    /** For an account with money on record and no shares: the last value its records of money come near. */
    private static LocalDate asFarAsRecords(Known k, NavigableSet<LocalDate> days, List<Row> rows,
                                            LocalDate covered, List<String> notes) {
        LocalDate records = rows.getLast().day();
        if (covered != null && covered.isAfter(records)) {
            records = covered;
        }
        LocalDate until = days.first();
        for (LocalDate next : days.tailSet(until, false)) {
            if (next.isAfter(records.plusDays(NEAR_ENOUGH))) {
                notes.add("Money put into or taken out of " + k.name() + " is on record up to " + Dates.date(records)
                    + ", so it is counted up to " + Dates.date(until) + " and not to its newest value.");
                return until;
            }
            until = next;
        }
        if (until.isAfter(records.plusDays(A_WEEK))) {
            notes.add("Money put into or taken out of " + k.name() + " is on record up to " + Dates.date(records)
                + ", and its newest value is from " + Dates.date(until)
                + ". Anything put in between those days is counted as growth.");
        }
        return until;
    }

    // ---------- a period ----------

    /**
     * Periods that come to the same thing, said once. On the last day of a year this year and one year are the
     * same days, and an account that opened a year ago is the same over three years and over five. Two that
     * have no figure are joined only on that last day, because nothing else says they are the same days.
     */
    static List<Period> once(List<Period> periods, boolean lastDayOfYear) {
        var once = new ArrayList<Period>();
        for (Period p : periods) {
            Period first = once.stream().filter(o -> (p.household() != null
                    || lastDayOfYear && "1y".equals(p.key()) && "year".equals(o.key()))
                && Objects.equals(p.household(), o.household())
                && p.accounts().equals(o.accounts()) && p.others().equals(o.others())
                && p.leftOut().equals(o.leftOut())).findFirst().orElse(null);
            if (first == null) {
                once.add(p);
                continue;
            }
            String label = first.label() + ", " + p.label();
            once.set(once.indexOf(first), new Period(first.key(), label,
                Stream.concat(first.keys().stream(), p.keys().stream()).toList(),
                "These come to the same days today, so they are shown once: " + label + ".", first.sentence(),
                first.household(), first.accounts(), first.others(), first.leftOut(), first.small(),
                first.othersSmall(), first.points()));
        }
        return once;
    }

    /**
     * One account over one period.
     *
     * @param shadow its own money in SPY, which cannot hold less than none
     * @param moved what it moved of the household's, which can
     */
    private record Run(Track track, LocalDate start, LocalDate end, List<Flow> flows, Shadow shadow,
                       NavigableMap<LocalDate, BigDecimal> moved) {

        /** Next to nothing in it at either end, and nothing went in or out. */
        boolean small() {
            return flows.size() == 1 && worth(start).abs().compareTo(BigDecimal.ONE) < 0
                && worth(end).abs().compareTo(BigDecimal.ONE) < 0;
        }

        BigDecimal worth(LocalDate day) {
            return track.worth(day);
        }

        BigDecimal putIn(LocalDate day) {
            return flows.stream().filter(f -> !f.day().isAfter(day)).map(Flow::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
        }
    }

    /** @param from its first day; null for as far back as each account is known */
    private static Period period(String key, String label, LocalDate from, List<Track> tracks, IndexTrack index) {
        var runs = new ArrayList<Run>();
        var ours = new ArrayList<String>();
        var others = new ArrayList<AccountRow>();
        for (Track t : tracks) {
            Consumer<String> leftOut = why -> {
                if (t.others()) {
                    others.add(new AccountRow(t.account().accountId(), t.name(), null, why));
                } else {
                    ours.add(why);
                }
            };
            if (t.why() != null) {
                leftOut.accept(t.why());
                continue;
            }
            LocalDate start;
            if (from == null) {
                start = t.ceiling(t.first().isBefore(index.first()) ? index.first() : t.first());
            } else if (t.first().isAfter(from)) {
                if (!t.account().opened()) {
                    leftOut.accept(t.name() + " is known only from " + Dates.date(t.first()) + ", so it is not in this.");
                    continue;
                }
                start = t.first();
            } else {
                start = t.floor(from);
                if (start.isBefore(from.minusDays(NEAR_ENOUGH))) {
                    leftOut.accept(t.last().isBefore(from.minusDays(NEAR_ENOUGH))
                        ? t.name() + " can be followed only up to " + Dates.date(t.last()) + ", so it is not in this."
                        : t.name() + " has no value on record within a month before " + Dates.date(from)
                            + ", so it is not in this.");
                    continue;
                }
                if (start.isBefore(index.first())) {
                    leftOut.accept("SPY is known here only from " + Dates.date(index.first()) + ", so " + t.name()
                        + " is not in this.");
                    continue;
                }
            }
            if (start == null || !start.isBefore(t.last())) {
                leftOut.accept(t.name() + " has only one day in this that can be used, so there is nothing to measure yet.");
                continue;
            }
            LocalDate first = start;
            LocalDate crossed = t.unpriced().stream().filter(d -> d.isAfter(first) && !d.isAfter(t.last())).findFirst()
                .orElse(null);
            if (crossed != null) {
                leftOut.accept("Shares came into or left " + t.name() + " on " + Dates.date(crossed)
                    + " and nobody has a price for them, so it is not in this.");
                continue;
            }
            var flows = new ArrayList<Flow>();
            flows.add(new Flow(start, t.worth(start)));
            t.flows().stream().filter(f -> f.day().isAfter(first) && !f.day().isAfter(t.last())).forEach(flows::add);
            Shadow shadow = index.of(flows, t.last());
            if (shadow.without() != null) {
                leftOut.accept("There is no closing price for SPY on " + Dates.date(shadow.without()) + ", so " + t.name()
                    + " is not in this.");
                continue;
            }
            runs.add(new Run(t, start, t.last(), flows, shadow, index.moved(flows)));
        }
        List<Run> mine = runs.stream().filter(r -> !r.track().others()).toList();
        List<Run> theirs = runs.stream().filter(r -> r.track().others()).toList();
        Pool pool = mine.isEmpty() ? null : Pool.of(mine, index);
        Comparison household = pool == null ? null : compare(pool);
        others.addAll(rows(theirs));
        others.sort(Comparator.comparing(AccountRow::name).thenComparing(AccountRow::accountId));
        return new Period(key, label, List.of(key), null, sentence(household, mine), household, rows(mine), others, ours,
            small(mine, " What is in %s is counted above."), small(theirs, ""),
            pool == null ? List.of() : points(pool));
    }

    /** How many are not listed. {@code after} has a place for "it" or "them". */
    private static String small(List<Run> runs, String after) {
        long small = runs.stream().filter(Run::small).count();
        return small == 0 ? null : (small == 1 ? "1 account with less than $1.00 in it is not listed."
            : small + " accounts with less than $1.00 in each are not listed.")
                + after.formatted(small == 1 ? "it" : "them");
    }

    private static List<AccountRow> rows(List<Run> runs) {
        return runs.stream().filter(r -> !r.small()).map(r -> new AccountRow(r.track().account().accountId(),
            r.track().name(), compare(r.flows(), List.of(new Flow(r.end(), r.worth(r.end()))),
                List.of(new Flow(r.end(), r.shadow().on(r.end()))), r.shadow().ranOut()), null)).toList();
    }

    /**
     * The household's accounts as one pool of money. What leaves one and goes into another the same day never
     * left, and an account that took out more than its own money in SPY had come to took it from the rest.
     * Each still stands at its own last known day, on both sides.
     *
     * @param putBack shares put back where the pool itself would have held less than none; usually empty
     */
    private record Pool(List<Run> runs, IndexTrack index, List<Flow> flows, NavigableMap<LocalDate, BigDecimal> putBack) {

        static Pool of(List<Run> runs, IndexTrack index) {
            List<Flow> flows = runs.stream().flatMap(r -> r.flows().stream()).toList();
            return new Pool(runs, index, flows, index.putBack(flows));
        }

        /** What an account's part of SPY came to on its last known day by this one; null without a close. */
        Flow part(Run r, LocalDate day) {
            LocalDate at = r.track().floor(day);
            BigDecimal price = index.on(at);
            return price == null ? null : new Flow(at, r.moved().floorEntry(at).getValue().multiply(price, IndexTrack.EXACT));
        }

        /** All the parts, and never less than nothing. */
        BigDecimal worth(Collection<Flow> parts, LocalDate day) {
            BigDecimal all = parts.stream().map(Flow::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
            var back = putBack.floorEntry(day);
            BigDecimal price = back == null ? null : index.on(day);
            return (price == null ? all : all.add(back.getValue().multiply(price, IndexTrack.EXACT)))
                .max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        }
    }

    private static Comparison compare(Pool pool) {
        List<Flow> left = pool.runs().stream().map(r -> new Flow(r.end(), r.worth(r.end()))).toList();
        List<Flow> parts = pool.runs().stream().map(r -> pool.part(r, r.end())).toList();
        boolean ranOut = !pool.putBack().isEmpty();
        LocalDate end = left.stream().map(Flow::day).max(Comparator.naturalOrder()).orElseThrow();
        // The rate is not given once it ran out, so the days of the parts matter only when it did not.
        return compare(pool.flows(), left, ranOut ? List.of(new Flow(end, pool.worth(parts, end))) : parts,
            ranOut ? pool.putBack().firstKey() : null);
    }

    /** @param ranOut the day the money in SPY would have been used up; null when it never was */
    private static Comparison compare(List<Flow> flows, List<Flow> left, List<Flow> inIndex, LocalDate ranOut) {
        BigDecimal worth = sum(left);
        BigDecimal index = sum(inIndex);
        BigDecimal difference = worth.subtract(index);
        LocalDate from = flows.stream().map(Flow::day).min(Comparator.naturalOrder()).orElseThrow();
        LocalDate to = left.stream().map(Flow::day).max(Comparator.naturalOrder()).orElseThrow();
        String verdict = difference.signum() == 0 ? "The same as SPY"
            : dollars(difference.abs()) + (difference.signum() > 0 ? " ahead of SPY" : " behind SPY");
        // It would have been below nothing, and nobody can hold that, so the gap is at least this.
        String note = ranOut == null ? null : "The same money in SPY would have been used up on " + Dates.date(ranOut)
            + ", so this is only part of the difference.";
        return new Comparison(from, to, worth, index, difference, verdict, note, sum(flows), IndexTrack.rate(flows, left),
            ranOut != null ? null : IndexTrack.rate(flows, inIndex), ChronoUnit.DAYS.between(from, to) >= IndexTrack.YEAR);
    }

    private static String sentence(Comparison household, List<Run> runs) {
        if (household == null) {
            return "None of the household's accounts can be compared over this.";
        }
        boolean one = runs.size() == 1;
        return (one ? "This account is" : "These " + runs.size() + " accounts are") + " worth " + dollars(household.worth())
            + ". The same money put into the S&P 500 (SPY) on the same days would be worth "
            + dollars(household.index()) + ".";
    }

    private static List<Point> points(Pool pool) {
        List<Run> runs = pool.runs();
        LocalDate end = runs.stream().map(Run::end).max(Comparator.naturalOrder()).orElseThrow();
        return NetWorthHistoryService.days(end, runs.stream().map(Run::start).toArray(LocalDate[]::new)).stream().map(day -> {
            BigDecimal worth = BigDecimal.ZERO;
            var parts = new ArrayList<Flow>();
            BigDecimal putIn = BigDecimal.ZERO;
            for (Run r : runs) {
                if (!day.isBefore(r.start())) {
                    LocalDate at = r.track().floor(day);
                    Flow part = pool.part(r, day);
                    if (part == null) {
                        return null;
                    }
                    worth = worth.add(r.worth(at));
                    parts.add(part);
                    putIn = putIn.add(r.putIn(at));
                }
            }
            return new Point(day, worth, pool.worth(parts, day), putIn);
        }).filter(Objects::nonNull).toList();
    }

    // ---------- each holding ----------

    private record Lot(Long accountId, String accountName, Long securityId, String symbol, String name, boolean cash,
                       BigDecimal quantity, BigDecimal value, LocalDate day) {
    }

    /** What one account did with one security, and either what to compare or why it cannot be. */
    private record Traced(List<Flow> flows, LocalDate first, String why) {
        static Traced not(String why) {
            return new Traced(List.of(), null, why);
        }
    }

    private Holdings holdings(Long userId, Map<Long, Account> whole, Map<Long, Prices> prices, IndexTrack index,
                              LocalDate today) {
        List<Lot> lots = jdbc.query("""
            SELECT v.account_id, v.account_name, v.security_id, v.symbol, v.security_name, v.is_cash, h.quantity,
                   v.market_value, v.as_of
            FROM v_investment_holding v JOIN holding h
              ON h.account_id = v.account_id AND h.security_id = v.security_id AND h.as_of = v.as_of
            WHERE v.user_id = ? AND NOT v.held_for_others ORDER BY v.symbol, v.account_name
            """, (rs, i) -> new Lot(rs.getLong("account_id"), rs.getString("account_name"), rs.getLong("security_id"),
                rs.getString("symbol"), rs.getString("security_name"),
                rs.getBoolean("is_cash") || HoldingsWalkService.UNSETTLED.equals(rs.getString("symbol"))
                    || Symbols.moneyFund(rs.getString("symbol")),
                rs.getBigDecimal("quantity"), rs.getBigDecimal("market_value"), rs.getObject("as_of", LocalDate.class)),
            userId);
        Map<Long, List<Lot>> bySecurity = lots.stream().filter(l -> !l.cash() && l.value().signum() != 0)
            .collect(Collectors.groupingBy(Lot::securityId, LinkedHashMap::new, Collectors.toList()));
        var rows = new ArrayList<HoldingRow>();
        var not = new ArrayList<NotCompared>();
        int options = 0;
        int coins = 0;
        for (List<Lot> held : bySecurity.values()) {
            Lot one = held.getFirst();
            if (OPTION.matcher(one.symbol()).matches()) {
                options++;
                continue;
            }
            if (Symbols.crypto(one.symbol())) {
                coins++;
                continue;
            }
            var flows = new ArrayList<Flow>();
            var left = new ArrayList<Flow>();
            var same = new ArrayList<Flow>();
            LocalDate first = null;
            LocalDate ranOut = null;
            String why = null;
            for (Lot lot : held) {
                Traced traced = traced(whole.get(lot.accountId()), lot, prices);
                why = traced.why();
                Shadow shadow = null;
                if (why == null && traced.first().isBefore(index.first())) {
                    why = "SPY is known here only from " + Dates.date(index.first()) + ", after its first purchase";
                } else if (why == null) {
                    shadow = index.of(traced.flows(), lot.day());
                    why = shadow.without() == null ? null
                        : "there is no closing price or dividend record for SPY on " + Dates.date(shadow.without()) + " yet";
                }
                if (why != null) {
                    why = held.size() == 1 ? why : "in " + lot.accountName() + ", " + why;
                    break;
                }
                flows.addAll(traced.flows());
                left.add(new Flow(lot.day(), lot.value()));
                same.add(new Flow(lot.day(), shadow.on(lot.day())));
                first = first == null || traced.first().isBefore(first) ? traced.first() : first;
                ranOut = shadow.ranOut() == null || ranOut != null && ranOut.isBefore(shadow.ranOut()) ? ranOut : shadow.ranOut();
            }
            if (why != null) {
                not.add(new NotCompared(one.symbol(), why));
                continue;
            }
            rows.add(new HoldingRow(one.securityId(), one.symbol(), one.name(), compare(flows, left, same, ranOut),
                first.isBefore(today.minusDays(RECENT)) ? null
                    : "First purchased on " + Dates.date(first) + ". A month is not a record."));
        }
        rows.sort(Comparator.comparing((HoldingRow r) -> r.comparison().difference()).reversed().thenComparing(HoldingRow::symbol));
        String leftOut = Stream.of(count(options, "option"), count(coins, "coin")).filter(Objects::nonNull)
            .collect(Collectors.joining(" and "));
        return new Holdings(rows, not.isEmpty() ? null : (not.size() == 1
            ? "1 holding cannot be compared, because not all of its shares can be followed from the day they were paid for."
            : not.size() + " holdings cannot be compared, because not all of their shares can be followed from the day "
                + "they were paid for."), not,
            leftOut.isEmpty() ? null : "Options and crypto are not held beside the index, so " + leftOut
                + (options + coins == 1 ? " is" : " are") + " left out.");
    }

    private static String count(int of, String what) {
        return of == 0 ? null : of + " " + what + (of == 1 ? "" : "s");
    }

    /**
     * Follows the shares in a file back to what was paid for them. What was paid is money put in; what a sale
     * or a cash dividend brought is money taken out, on both sides.
     */
    private static Traced traced(Account account, Lot lot, Map<Long, Prices> prices) {
        if (lot.quantity() == null) {
            return Traced.not("its positions file gives no share count");
        }
        if (!Symbols.askable(lot.symbol()) || "none".equals(prices.getOrDefault(lot.securityId(), Prices.NOTHING).outcome())) {
            return Traced.not("no price source carries it, as for a plan's own fund");
        }
        List<Move> all = account == null ? List.of() : account.moves().stream().filter(m -> !m.day().isAfter(lot.day())).toList();
        List<Move> own = all.stream().filter(m -> m.movesShares() && lot.securityId().equals(account.counted(m))).toList();
        if (own.isEmpty()) {
            return Traced.not("no purchase of it is on record");
        }
        Move opening = own.getFirst();
        if (HoldingsWalkService.sharesOn(opening.day().minusDays(1), own, lot.quantity()).signum() != 0) {
            return Traced.not("its history does not account for all " + lot.quantity().stripTrailingZeros().toPlainString()
                + " shares");
        }
        Move unreadable = all.stream().filter(m -> !m.readable() && !m.day().isBefore(opening.day())).findFirst().orElse(null);
        if (unreadable != null) {
            return Traced.not("a row in the account's history on " + Dates.date(unreadable.day()) + " could not be read");
        }
        List<Move> paid = all.stream().filter(m -> "cash".equals(m.kind()) && !m.day().isBefore(opening.day())
            && names(m.description(), lot.symbol())
            && AccountEdge.of(m.description(), m.cash().signum()) == AccountEdge.Side.INSIDE).toList();
        var flows = new ArrayList<Flow>();
        BigDecimal shares = BigDecimal.ZERO;
        for (Move m : own) {
            shares = shares.add(m.quantity());
            if (shares.compareTo(HoldingsWalkService.NO_SHARES.negate()) < 0) {
                return Traced.not("its history takes out shares on " + Dates.date(m.day()) + " that it never brought in");
            }
            String says = m.description() == null ? "" : m.description();
            if (CAME_OF.matcher(says).find()) {
                return Traced.not("shares of it came or went in a merger or a spin-off on " + Dates.date(m.day()));
            }
            if ("split".equals(m.kind())) {
                continue;
            }
            if ("trade".equals(m.kind())) {
                // A dividend that bought shares never left. When its cash is not on record as this one's,
                // counting only the purchase would make it look like new money.
                boolean unpaid = REINVESTED.matcher(says).find() && paid.stream().noneMatch(d ->
                    Math.abs(ChronoUnit.DAYS.between(d.day(), m.day())) <= A_WEEK && d.cash().signum() > 0);
                if (!unpaid) {
                    flows.add(new Flow(m.day(), m.cash().negate()));
                }
                continue;
            }
            if (MOVED.matcher(says).find()) {
                return Traced.not("shares of it were moved in or out on " + Dates.date(m.day()) + ", and what was paid for "
                    + "them is not on record");
            }
            if (REINVESTED.matcher(says).find() || CHARGED.matcher(says).find()) {
                // Shares it earned, or lost to a fee, are how it did.
                continue;
            }
            if (m.stated() == null) {
                return Traced.not("a row on " + Dates.date(m.day()) + " has shares of it and no dollars");
            }
            flows.add(new Flow(m.day(), m.quantity().signum() < 0 ? m.stated().negate() : m.stated()));
        }
        if (flows.stream().noneMatch(f -> f.amount().signum() > 0)) {
            return Traced.not("no purchase of it is on record");
        }
        paid.forEach(d -> flows.add(new Flow(d.day(), d.cash().negate())));
        return new Traced(flows, opening.day(), null);
    }

    /** "DIVIDEND RECEIVED EXAMPLE CORP (EXMP) (Cash)" and "Dividend EXMP" both name EXMP. */
    private static boolean names(String description, String symbol) {
        return description != null && (description.contains("(" + symbol + ")") || description.strip().endsWith(" " + symbol));
    }

    // ---------- what is on record ----------

    /** @param elsewhere it was matched to another account of the person's own */
    private record Row(LocalDate day, BigDecimal amount, String description, boolean transfer, boolean elsewhere) {
    }

    private Map<Long, List<Row>> ledger(Long userId) {
        Map<Long, List<Row>> rows = new HashMap<>();
        jdbc.query("""
            SELECT r.account_id, COALESCE(r.posted_date, r.transaction_date) AS on_day, r.signed_amount, r.description,
                   r.is_transfer, r.transfer_account_id IS NOT NULL AS elsewhere
            FROM v_transaction_resolved r
            WHERE r.user_id = ? AND r.account_type IN ('brokerage', 'retirement')
            ORDER BY on_day, r.id
            """, rs -> {
                rows.computeIfAbsent(rs.getLong("account_id"), k -> new ArrayList<>()).add(new Row(
                    rs.getObject("on_day", LocalDate.class), rs.getBigDecimal("signed_amount"), rs.getString("description"),
                    rs.getBoolean("is_transfer"), rs.getBoolean("elsewhere")));
            }, userId);
        return rows;
    }

    /** Every positions file of every account, by its day. */
    private Map<Long, TreeMap<LocalDate, List<Lot>>> files(Long userId) {
        Map<Long, TreeMap<LocalDate, List<Lot>>> files = new HashMap<>();
        jdbc.query("""
            SELECT h.account_id, h.as_of, h.security_id, s.symbol, s.is_cash, h.quantity, h.market_value
            FROM holding h JOIN security s ON s.id = h.security_id WHERE h.user_id = ?
            """, rs -> {
                String symbol = rs.getString("symbol");
                LocalDate day = rs.getObject("as_of", LocalDate.class);
                files.computeIfAbsent(rs.getLong("account_id"), k -> new TreeMap<>())
                    .computeIfAbsent(day, k -> new ArrayList<>())
                    .add(new Lot(rs.getLong("account_id"), null, rs.getLong("security_id"), symbol, null,
                        rs.getBoolean("is_cash") || HoldingsWalkService.UNSETTLED.equals(symbol) || Symbols.moneyFund(symbol),
                        rs.getBigDecimal("quantity"), rs.getBigDecimal("market_value"), day));
            }, userId);
        return files;
    }

    private static BigDecimal sum(Collection<Flow> flows) {
        return flows.stream().map(Flow::amount).reduce(BigDecimal.ZERO, BigDecimal::add).setScale(2, RoundingMode.HALF_UP);
    }

    private static String dollars(BigDecimal amount) {
        return (amount.signum() < 0 ? "-$" : "$") + String.format(Locale.US, "%,.2f", amount.abs());
    }
}
