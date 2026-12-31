package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import llc.feelingfroggy.finances.domain.Dates;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * What an investment account was worth before its first positions file: the shares that file lists,
 * walked back through the account's trade history, at each day's closing price, and its cash walked
 * back the same way.
 *
 * <p>The walk goes back from the file and stops at the first thing it cannot account for: a row
 * nobody could read, more shares sold than were held, a split the history does not have, a day with
 * no price. What was held before that is unknown, never estimated, and the account says why. Days
 * after it are not affected, because the walk to them never crossed it.
 *
 * <p>Going back and then forward again always lands on the file, so that proves nothing. What does
 * test a history is that no holding goes below zero on the way back, that cash does not stay below
 * zero, that the price source's splits and the history's are the same splits, and that the closes
 * agree with the price in the file.
 *
 * <p>A security no price source carries, such as a plan's own trust, can have a history that says what
 * a share changed hands at. Then, and only then, it is priced by that history: each day at the last of
 * those prices, for as long as there is no newer one. It is the one price that is carried past a day the
 * market was open, so {@link Walk#byItsOwn} names it for the screen to say.
 *
 * <p>A source that does carry a security can still skip a day. That day is priced by the account's own
 * history when it traded then, and otherwise held at the close before, when the source has the market
 * days on both sides of it. {@link Walk#skipped} names each one. Two days running are not bridged.
 *
 * <p>A row that names its security in words, or by a CUSIP, is one the walk can use only once
 * somebody has said which symbol that is and the prices bore it out ({@link SecurityNameService}). The
 * same goes for a ticker that a security had before its present one: once that is confirmed, the rows
 * under both are one holding, and {@link Walk#earlierTickers} says so.
 *
 * <p>Nothing here is stored and nothing here asks for a price. {@link CloseHistoryService} does that.
 */
@Service
public class HoldingsWalkService {

    /** The longest a price is good for: a Thursday's over a Friday holiday and a weekend, and a day. */
    static final int LONGEST_CLOSURE = 4;
    /** Prices are asked for from this long before the first day, so that day has one to carry. */
    private static final int LOOK_BACK = 7;
    /** A broker's split row can be dated some days off the first day at the new price. */
    private static final int SPLIT_DAYS = 7;
    /** A purchase can come before the deposit that pays for it, by as long as the two take to settle. */
    private static final int CASH_SHORT_DAYS = 7;
    /** Share counts are kept to three decimals by most brokers; less than this is their rounding. */
    static final BigDecimal NO_SHARES = new BigDecimal("0.005");
    /** So a row given to three decimals can be off by this, and a sum of such rows by this for each. */
    private static final BigDecimal ROUNDING = new BigDecimal("0.0005");
    /** A price from the account's own history is held against the file's only when it is this recent. */
    private static final int STILL_COMPARABLE = 31;
    private static final BigDecimal SMALL_SPLIT = new BigDecimal("0.04");
    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
    /** Fidelity's line for trades that have not settled. The walk is by trade date, so it is cash. */
    static final String UNSETTLED = "PENDING ACTIVITY";

    private final JdbcTemplate jdbc;
    private final Clock clock;

    public HoldingsWalkService(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** Why the walk stopped. {@code START} is the end of the history, which is not a fault,
     * and {@code NO_SHARES} a history that lists money and never a share. */
    public enum Stop { NO_HISTORY, NO_SHARES, START, PRICES_TO_COME, FAULT }

    /** The closes one security needs so that every day it was held can be priced. */
    public record Need(long securityId, String symbol, LocalDate from, LocalDate to) {
        Need with(Need other) {
            return new Need(securityId, symbol, from.isBefore(other.from) ? from : other.from,
                to.isAfter(other.to) ? to : other.to);
        }
    }

    /**
     * One account.
     *
     * @param fileDay its first positions file
     * @param from the first day it is known; {@code fileDay} when the walk got nowhere
     * @param because why not before {@code from}, as a clause: "its trade history starts that day"
     * @param unpriced needed securities whose closes are not in yet
     * @param emptyBefore the history was walked to its first row and leaves nothing before it
     * @param unmatched what its history calls securities that nobody has matched to a symbol
     * @param byItsOwn securities priced by the account's own history, because no source carries them
     * @param skipped securities with days in the walk that their price source skipped
     * @param earlierTickers tickers its history uses, in the days walked, for a security since renamed
     */
    public record Walk(long accountId, LocalDate fileDay, LocalDate from, Stop stop, String because,
                       List<Need> needs, Set<Long> unpriced, List<String> unmatched, boolean emptyBefore,
                       List<OwnPrices> byItsOwn, List<Skipped> skipped,
                       List<EarlierTicker> earlierTickers, Valuer valuer) {

        public boolean goesBack() {
            return from.isBefore(fileDay);
        }

        /** What it was worth at the close of a day in {@code [from, fileDay)}. */
        public BigDecimal worthOn(LocalDate day) {
            return valuer.on(day);
        }
    }

    /** @param days on how many days before the first positions file the history has a price */
    public record OwnPrices(String symbol, int days) {
    }

    /**
     * Days the market was open and a source that carries the security had no price.
     *
     * @param own days priced by what the account's own history paid or was paid
     * @param held days held at the close before
     */
    public record Skipped(String symbol, List<LocalDate> own, List<LocalDate> held) {
    }

    /** @param saidOn the day somebody said so */
    public record EarlierTicker(String ticker, String symbol, LocalDate saidOn) {
    }

    interface Valuer {
        BigDecimal on(LocalDate day);
    }

    record Held(Long securityId, String symbol, String name, boolean cash, BigDecimal quantity,
                        BigDecimal value, BigDecimal price) {
    }

    record Move(LocalDate day, Long securityId, String symbol, String name, String kind,
                BigDecimal quantity, BigDecimal cash, BigDecimal stated, BigDecimal price, boolean readable,
                String description) {
        Move on(LocalDate other) {
            return new Move(other, securityId, symbol, name, kind, quantity, cash, stated, price, readable, description);
        }

        /** Shares of a fund that is always a dollar are that many dollars. */
        Move asCash() {
            return new Move(day, null, null, null, "cash", BigDecimal.ZERO, cash.add(quantity), null, null,
                readable, description);
        }

        boolean movesShares() {
            return readable && quantity.signum() != 0;
        }

        /** What a share changed hands at: the row's own price, or its dollars over its shares. Null for neither. */
        BigDecimal paid() {
            if ("split".equals(kind) && cash.signum() == 0) {
                return null;
            }
            BigDecimal dollars = cash.signum() != 0 ? cash.abs() : stated;
            return price != null ? price
                : dollars == null ? null : dollars.divide(quantity.abs(), 4, RoundingMode.HALF_UP);
        }

        /** The CUSIP the row goes by, or null. A symbol that is not one is the row's own answer. */
        String cusip() {
            if (symbol != null) {
                return Symbols.cusip(symbol) ? symbol : null;
            }
            String named = Symbols.cusipIn(name);
            return named != null ? named : Symbols.cusipIn(description);
        }

        /** What makes two rows the same unmatched security; null when the row says nothing at all. */
        String key() {
            return cusip() != null ? cusip() : Symbols.name(name);
        }

        /** What the file calls it, for a person. */
        String called() {
            return name != null ? name : cusip();
        }
    }

    record Close(BigDecimal price, BigDecimal splitFactor, String source) {
    }

    /**
     * What is in for one security. {@code none} and {@code empty} are answers; the rest is not one yet.
     *
     * @param own the closes are the account's own history's, for a security no source carries
     */
    record Prices(String outcome, LocalDate from, LocalDate to, Set<LocalDate> missing,
                          NavigableMap<LocalDate, Close> closes, boolean own) {

        static final Prices NOTHING = new Prices(null, null, null, Set.of(), new TreeMap<>(), false);

        /** The same with what the history's rows say, if every source has said it does not carry this. */
        Prices orOwn(List<Move> rows) {
            if (!"none".equals(outcome)) {
                return this;
            }
            var priced = new TreeMap<LocalDate, Close>();
            rows.stream().filter(m -> m.price() != null).forEach(m -> priced.put(m.day(), new Close(m.price(), null, null)));
            return priced.isEmpty() ? this : new Prices(outcome, from, to, missing, priced, true);
        }

        boolean covers(LocalDate day) {
            return from != null && !day.isBefore(from) && !day.isAfter(to);
        }

        boolean settled() {
            return "none".equals(outcome) || "empty".equals(outcome);
        }

        /** The day's close, or the last one before it when the market was shut in between. */
        BigDecimal on(LocalDate day) {
            if (own) {
                // Nobody has a newer one, however long ago it was. The walk says that this is done.
                return closes.floorEntry(day) == null ? null : closes.floorEntry(day).getValue().price();
            }
            var last = covers(day) ? closes.floorEntry(day) : null;
            if (last == null || last.getKey().isBefore(day.minusDays(LONGEST_CLOSURE))
                    || missing.stream().anyMatch(gap -> gap.isAfter(last.getKey()) && !gap.isAfter(day))) {
                return null;
            }
            return last.getValue().price();
        }
    }

    /** A security's prices with something standing in on days its source skipped, and which days those are. */
    private record Bridged(Prices prices, Set<LocalDate> own, Set<LocalDate> held) {

        /** @param rows what the account's history says of this security */
        static Bridged of(Prices its, List<Move> rows) {
            var own = new TreeSet<LocalDate>();
            var held = new TreeSet<LocalDate>();
            if (its.own() || its.settled()) {
                return new Bridged(its, own, held);
            }
            var closes = new TreeMap<>(its.closes());
            for (Move m : rows) {
                if (m.price() != null && its.missing().contains(m.day())) {
                    closes.put(m.day(), new Close(m.price(), null, null));
                    own.add(m.day());
                }
            }
            var unknown = new TreeSet<>(its.missing());
            unknown.removeAll(own);
            for (LocalDate day : unknown) {
                if (alone(day, its, unknown, rows)) {
                    closes.put(day, its.closes().lowerEntry(day).getValue());
                    held.add(day);
                }
            }
            unknown.removeAll(held);
            return new Bridged(new Prices(its.outcome(), its.from(), its.to(), unknown, closes, false), own, held);
        }

        /**
         * Whether the source has the market day before and, once whatever the history priced is past, the
         * one after. Not near a split: the source may have said its factor on the very day it skipped, and
         * the shares and the price would then change on different days.
         */
        private static boolean alone(LocalDate day, Prices its, Set<LocalDate> unknown, List<Move> rows) {
            var before = its.closes().lowerEntry(day);
            var after = its.closes().higherEntry(day);
            return before != null && after != null && its.covers(before.getKey()) && its.covers(after.getKey())
                && !before.getKey().isBefore(day.minusDays(LONGEST_CLOSURE))
                && !after.getKey().isAfter(day.plusDays(LONGEST_CLOSURE))
                && Objects.equals(before.getValue().source(), after.getValue().source())
                && its.missing().stream().noneMatch(d -> d.isAfter(before.getKey()) && d.isBefore(day))
                && unknown.stream().noneMatch(d -> d.isAfter(day) && d.isBefore(after.getKey()))
                && rows.stream().noneMatch(m -> "split".equals(m.kind())
                    && Math.abs(ChronoUnit.DAYS.between(m.day(), day)) <= SPLIT_DAYS);
        }
    }

    /** Something said about a name ({@code security_name_match}). */
    record Match(long id, long accountId, String kind, String called, long securityId, String symbol,
                 boolean cash, String status, String evidence, LocalDate saidOn) {
        boolean is(Move m) {
            return called.equals(calledBy(kind, m));
        }

        /** What a row goes by, as a match of this kind compares it. */
        static String calledBy(String kind, Move m) {
            return switch (kind) {
                case "cusip" -> m.cusip();
                case "ticker" -> Symbols.name(m.symbol());
                default -> Symbols.name(m.name());
            };
        }

        /** Said of a ticker the rows do state, and not of a name or a CUSIP that states none. */
        boolean ofTicker() {
            return "ticker".equals(kind);
        }

        boolean confirmed() {
            return "confirmed".equals(status);
        }

        boolean dropped() {
            return "dropped".equals(status);
        }
    }

    /** One account's history, up to its first positions file unless all of it was asked for, and what is known about it. */
    record Account(long id, LocalDate fileDay, List<Held> held, List<Move> moves, List<Match> matches,
                   boolean moneyOnly) {

        /** Whether the row says itself which security it is: by symbol, or by a holding's own name. */
        Long own(Move m) {
            if (m.securityId() != null) {
                boolean stated = !Symbols.cusip(m.symbol())
                    || held.stream().anyMatch(h -> m.securityId().equals(h.securityId()));
                return stated ? m.securityId() : null;
            }
            var same = m.name() == null ? List.<Held>of() : held.stream()
                .filter(h -> !h.cash() && h.quantity() != null && m.name().equalsIgnoreCase(h.name())).toList();
            return same.size() == 1 ? same.getFirst().securityId() : null;
        }

        /**
         * What somebody said about a row: which symbol it is, when it does not say so itself, or that its
         * ticker is an earlier one. Null when nobody has.
         */
        Match said(Move m) {
            boolean stated = own(m) != null;
            return matches.stream().filter(x -> !x.dropped() && x.ofTicker() == stated && x.is(m)).findFirst()
                .orElse(null);
        }

        /** The rows that move shares and go by this, among those a match of the kind can be about. */
        List<Move> called(String kind, String called) {
            return moves.stream().filter(m -> m.movesShares() && "ticker".equals(kind) == (own(m) != null)
                && called.equals(Match.calledBy(kind, m))).toList();
        }

        /** The security a row counts as: its own, or what a confirmed match says. Null while nothing settles it. */
        Long counted(Move m) {
            Match said = said(m);
            return said != null && said.confirmed() ? Long.valueOf(said.securityId()) : own(m);
        }
    }

    private record Fault(LocalDate day, Stop stop, String because) {
    }

    /** Every counted account with a positions file. Books held for someone else are in no total. */
    @Transactional(readOnly = true)
    public List<Walk> walks(Long userId) {
        return walked(userId, accounts(userId));
    }

    /** The same with accounts in books held for someone else, which are in no figure of the household's. */
    @Transactional(readOnly = true)
    List<Walk> everyWalk(Long userId) {
        return walked(userId, accounts(userId, true, false));
    }

    private List<Walk> walked(Long userId, List<Account> accounts) {
        Map<Long, Prices> prices = accounts.stream().allMatch(a -> a.moves().isEmpty()) ? Map.of() : prices(userId);
        return accounts.stream().map(a -> walk(a, prices)).toList();
    }

    List<Account> accounts(Long userId) {
        return accounts(userId, false, false);
    }

    /**
     * @param others books held for someone else as well
     * @param whole  every row on record, and not only those up to the first positions file
     */
    List<Account> accounts(Long userId, boolean others, boolean whole) {
        Map<Long, LocalDate> files = new TreeMap<>();
        jdbc.query("""
            SELECT account_id, known_from FROM v_account_known_since
            WHERE user_id = ? AND (counts OR ?) AND from_holdings
            """, rs -> {
                files.put(rs.getLong("account_id"), rs.getObject("known_from", LocalDate.class));
            }, userId, others);
        if (files.isEmpty()) {
            return List.of();
        }
        Map<Long, List<Held>> held = held(userId);
        Map<Long, List<Move>> moves = moves(userId);
        Map<Long, List<Match>> matches = matches(userId);
        Set<Long> moneyOnly = moneyOnly(userId);
        return files.entrySet().stream().map(e -> new Account(e.getKey(), e.getValue(),
                held.getOrDefault(e.getKey(), List.of()),
                moves.getOrDefault(e.getKey(), List.of()).stream()
                    .filter(m -> whole || !m.day().isAfter(e.getValue())).toList(),
                matches.getOrDefault(e.getKey(), List.of()), moneyOnly.contains(e.getKey())))
            .toList();
    }

    private Walk walk(Account account, Map<Long, Prices> known) {
        LocalDate fileDay = account.fileDay();
        List<Held> held = account.held();
        if (account.moves().isEmpty()) {
            return new Walk(account.id(), fileDay, fileDay, account.moneyOnly() ? Stop.NO_SHARES : Stop.NO_HISTORY,
                account.moneyOnly() ? "its history file lists contributions and no shares"
                    : "it has no trade history on record before its first positions file",
                List.of(), Set.of(), List.of(), false, List.of(), List.of(), List.of(), day -> null);
        }
        // Shares of a money fund that somebody named are cash from here on.
        List<Move> moves = account.moves().stream().map(m -> {
            Match said = m.movesShares() ? account.said(m) : null;
            return said != null && said.confirmed() && said.cash() ? m.asCash() : m;
        }).toList();
        var faults = new ArrayList<Fault>();
        faults.add(new Fault(moves.getFirst().day(), Stop.START, "its trade history on record starts that day"));

        BigDecimal cash = BigDecimal.ZERO;
        Map<Long, Held> holdings = new HashMap<>();
        for (Held h : held) {
            if (h.cash()) {
                cash = cash.add(h.value());
            } else if (h.quantity() != null) {
                holdings.put(h.securityId(), h);
            } else if (h.value().signum() != 0) {
                faults.add(fault(fileDay, "its first positions file gives no share count for " + h.symbol()));
            }
        }

        var unmatched = new HashMap<String, Move>();
        var checking = new HashMap<Match, LocalDate>();
        Map<Long, List<Move>> bySecurity = new TreeMap<>();
        Map<Long, String> symbols = new HashMap<>();
        for (Move m : moves) {
            if (!m.readable()) {
                faults.add(fault(m.day(), "a row in its trade history on " + Dates.date(m.day()) + " could not be read"));
            } else if (m.quantity().signum() != 0) {
                Long id = account.counted(m);
                Match said = account.said(m);
                if (id != null) {
                    // An earlier ticker still being checked changes nothing: the row is what it says it is.
                    boolean used = said != null && said.confirmed();
                    if (used || m.symbol() != null) {
                        symbols.put(id, used ? said.symbol() : m.symbol());
                    }
                    bySecurity.computeIfAbsent(id, k -> new ArrayList<>()).add(m);
                } else if (said != null) {
                    checking.merge(said, m.day(), HoldingsWalkService::later);
                } else if (m.key() != null) {
                    // The moves are in order of their days, so the last one put is the latest.
                    unmatched.put(m.key(), m);
                } else {
                    faults.add(fault(m.day(), "its trade history moves shares of something it does not name on "
                        + Dates.date(m.day())));
                }
            }
        }
        List<Move> latest = unmatched.values().stream()
            .sorted(Comparator.comparing(Move::day).reversed().thenComparing(Move::called)).toList();
        List<String> names = latest.stream().map(Move::called).toList();
        if (!names.isEmpty()) {
            faults.add(fault(latest.getFirst().day(), waiting(names)));
        }
        // What has to be priced to check a match that nothing can be built on yet.
        var toCheck = new ArrayList<Need>();
        checking.forEach((said, day) -> faults.add(unchecked(account, said, day, known, toCheck)));
        Map<Long, Match> renaming = new HashMap<>();
        account.matches().stream().filter(x -> x.ofTicker() && "waiting".equals(x.status()))
            .forEach(x -> account.called(x.kind(), x.called()).stream().findFirst()
                .ifPresent(m -> renaming.put(account.own(m), x)));
        holdings.values().forEach(h -> {
            symbols.put(h.securityId(), h.symbol());
            bySecurity.computeIfAbsent(h.securityId(), k -> new ArrayList<>());
        });

        // For this account alone: what its own history says of a price is its own.
        Map<Long, Prices> prices = new HashMap<>(known);
        prices.replaceAll((id, its) -> its.orOwn(bySecurity.getOrDefault(id, List.of())));

        Map<Long, NavigableMap<LocalDate, BigDecimal>> shares = new HashMap<>();
        bySecurity.forEach((id, own) -> {
            Held h = holdings.get(id);
            BigDecimal atFile = h == null ? BigDecimal.ZERO : h.quantity();
            Prices its = prices.getOrDefault(id, Prices.NOTHING);
            var lined = withSplits(own, atFile, fileDay, its, symbols.get(id), faults);
            var gone = new ArrayList<Fault>();
            shares.put(id, sharesBack(lined, atFile, symbols.get(id), gone));
            // The shares left under a ticker somebody has said is an earlier one, so that is what it waits for.
            Match said = renaming.get(id);
            Fault why = said == null ? null
                : unchecked(account, said, gone.isEmpty() ? fileDay : gone.getFirst().day(), known, toCheck);
            gone.forEach(f -> faults.add(why == null ? f : why));
            if (h != null && !agrees(h, its, fileDay)) {
                faults.add(fault(fileDay, (its.own() ? "the last price its own history has for " : "the closing price of ")
                    + h.symbol() + " is nowhere near the price in its first positions file"));
            }
        });
        NavigableMap<LocalDate, BigDecimal> cashFrom = cashBack(moves, cash, faults);

        LocalDate reach = last(faults).day();
        List<Need> walked = needs(shares, symbols, reach, fileDay);
        // Before anything is bridged: what a check still needs must not move a figure that is known without it.
        Set<Long> toCome = notIn(walked, prices);
        List<Need> needs = List.copyOf(Stream.concat(walked.stream(), toCheck.stream())
            .collect(Collectors.toMap(Need::securityId, n -> n, Need::with, TreeMap::new)).values());
        Set<Long> unpriced = notIn(needs, prices);
        // Only once a source has answered for every day needed: until then a day may simply not be in yet.
        Map<Long, Bridged> bridged = new HashMap<>();
        bySecurity.forEach((id, own) -> {
            if (!toCome.contains(id)) {
                bridged.put(id, Bridged.of(prices.getOrDefault(id, Prices.NOTHING), own));
            }
        });
        bridged.forEach((id, b) -> prices.put(id, b.prices()));
        firstDayWithoutAPrice(shares, symbols, prices, toCome, reach, fileDay).ifPresent(faults::add);

        Fault stopped = last(faults);
        // A dollar either way, as for cash on the way back.
        boolean emptyBefore = stopped.stop() == Stop.START
            && shares.values().stream().allMatch(s -> s.firstEntry().getValue().signum() == 0)
            && moves.stream().map(Move::cash).reduce(cash, BigDecimal::subtract).abs().compareTo(BigDecimal.ONE) <= 0;
        List<OwnPrices> byItsOwn = needs.stream()
            .filter(n -> prices.getOrDefault(n.securityId(), Prices.NOTHING).own())
            .map(n -> new OwnPrices(n.symbol(), prices.get(n.securityId()).closes().headMap(fileDay, false).size()))
            .filter(o -> o.days() > 0).sorted(Comparator.comparing(OwnPrices::symbol)).toList();
        return new Walk(account.id(), fileDay, stopped.day(), stopped.stop(), stopped.because(), needs, unpriced, names,
            emptyBefore, byItsOwn, skipped(bridged, shares, symbols, stopped.day(), fileDay),
            earlierTickers(account, stopped.day()), day -> worth(day, shares, cashFrom, prices));
    }

    /** Needed securities with days no source has answered for yet. */
    private static Set<Long> notIn(List<Need> needs, Map<Long, Prices> prices) {
        return needs.stream().filter(n -> {
            Prices p = prices.getOrDefault(n.securityId(), Prices.NOTHING);
            return !p.settled() && !(p.covers(n.from()) && p.covers(n.to()));
        }).map(Need::securityId).collect(Collectors.toSet());
    }

    /** Why the walk stops at something said that is not confirmed. Adds the closes that would settle it. */
    private Fault unchecked(Account account, Match said, LocalDate day, Map<Long, Prices> known, List<Need> toCheck) {
        Need need = said.cash() ? null : toCheck(account, said);
        Prices its = known.getOrDefault(said.securityId(), Prices.NOTHING);
        if (need != null) {
            toCheck.add(need);
            if (!its.settled() && !(its.covers(need.from()) && its.covers(need.to()))) {
                return new Fault(day, Stop.PRICES_TO_COME, "closing prices for " + said.symbol()
                    + " are still to be filled in");
            }
        }
        return fault(day, "\"" + said.called() + "\" in its trade history was said to be "
            + (said.ofTicker() ? "an earlier ticker of " : "") + said.symbol() + ", and that could not be checked");
    }

    /** Those the days from {@code from} on rest on. */
    private static List<EarlierTicker> earlierTickers(Account account, LocalDate from) {
        return account.matches().stream()
            .filter(x -> x.ofTicker() && x.confirmed()
                && account.called(x.kind(), x.called()).stream().anyMatch(m -> !m.day().isBefore(from)))
            .map(x -> new EarlierTicker(x.called(), x.symbol(), x.saidOn()))
            .sorted(Comparator.comparing(EarlierTicker::ticker)).toList();
    }

    /** The days something stood in for a price that a figure in {@code [from, fileDay)} is worked out with. */
    private static List<Skipped> skipped(Map<Long, Bridged> bridged,
            Map<Long, NavigableMap<LocalDate, BigDecimal>> shares, Map<Long, String> symbols,
            LocalDate from, LocalDate fileDay) {
        var skipped = new ArrayList<Skipped>();
        bridged.forEach((id, b) -> {
            var own = new TreeSet<LocalDate>();
            var held = new TreeSet<LocalDate>();
            if (b.own().isEmpty() && b.held().isEmpty()) {
                return;
            }
            for (LocalDate day = from; day.isBefore(fileDay); day = day.plusDays(1)) {
                if (shares.get(id).floorEntry(day).getValue().signum() != 0) {
                    LocalDate used = b.prices().closes().floorKey(day);
                    if (b.own().contains(used)) {
                        own.add(used);
                    } else if (b.held().contains(used)) {
                        held.add(used);
                    }
                }
            }
            if (!own.isEmpty() || !held.isEmpty()) {
                skipped.add(new Skipped(symbols.get(id), List.copyOf(own), List.copyOf(held)));
            }
        });
        return skipped.stream().sorted(Comparator.comparing(Skipped::symbol)).toList();
    }

    /** The latest one is where the walk stopped. On one day a fault says more than a history's start. */
    private static Fault last(List<Fault> faults) {
        return faults.stream().max(Comparator.comparing(Fault::day).thenComparing(f -> f.stop().ordinal()))
            .orElseThrow();
    }

    private static Fault fault(LocalDate day, String because) {
        return new Fault(day, Stop.FAULT, because);
    }

    private static LocalDate later(LocalDate a, LocalDate b) {
        return a.isAfter(b) ? a : b;
    }

    /** "the name "X" in its trade history is waiting to be matched to a symbol", as a clause. */
    private static String waiting(List<String> names) {
        return (names.size() == 1 ? "the name \"" + names.getFirst() + "\" in its trade history is"
            : "\"" + names.getFirst() + "\" and " + (names.size() - 1) + " more "
                + (names.size() == 2 ? "name" : "names") + " in its trade history are")
            + " waiting to be matched to a symbol";
    }

    /** The closes that would settle what was said; null when no row it is about has a price. */
    private Need toCheck(Account account, Match said) {
        List<LocalDate> days = account.called(said.kind(), said.called()).stream()
            .filter(m -> m.paid() != null).map(Move::day).sorted().toList();
        return days.isEmpty() ? null
            : new Need(said.securityId(), said.symbol(), days.getFirst().minusDays(LOOK_BACK), upTo(days.getLast()));
    }

    /** A day has no close until it is over, and New York's is the one that counts. */
    private LocalDate upTo(LocalDate day) {
        LocalDate yesterday = LocalDate.now(clock.withZone(NEW_YORK)).minusDays(1);
        return day.isAfter(yesterday) ? yesterday : day;
    }

    /**
     * What was held at the end of a day. Years of rows, each rounded to a thousandth, come back a few
     * thousandths off. That is nothing where it would be less than nothing, and nothing before the first
     * row; anywhere else it is a small holding.
     */
    static BigDecimal sharesOn(LocalDate day, List<Move> moves, BigDecimal atFile) {
        BigDecimal shares = atFile;
        BigDecimal rounding = ROUNDING;
        boolean toTheStart = true;
        for (Move m : moves) {
            if (m.day().isAfter(day)) {
                shares = shares.subtract(m.quantity());
                int decimals = m.quantity().stripTrailingZeros().scale();
                if (decimals > 0 && decimals <= 3) {
                    rounding = rounding.add(ROUNDING);
                }
            } else {
                toTheStart = false;
            }
        }
        boolean nothing = shares.abs().compareTo(NO_SHARES) < 0
            || (shares.signum() < 0 || toTheStart) && shares.abs().compareTo(rounding) <= 0;
        return nothing ? BigDecimal.ZERO : shares;
    }

    /**
     * The history's splits against the price source's. One that both have is moved to the first day
     * at the new price, since a broker may date its row some days off and the shares and the price
     * have to change together. One that only one of them has is where the walk stops.
     */
    private static List<Move> withSplits(List<Move> own, BigDecimal atFile, LocalDate fileDay, Prices prices,
                                         String symbol, List<Fault> faults) {
        var moves = new ArrayList<>(own);
        var matched = new ArrayList<Move>();
        for (var e : prices.closes().headMap(fileDay, true).entrySet()) {
            LocalDate day = e.getKey();
            BigDecimal factor = e.getValue().splitFactor();
            if (factor == null || factor.compareTo(BigDecimal.ONE) == 0) {
                continue;
            }
            var lined = new ArrayList<Move>();
            var candidates = new ArrayList<Move>();
            for (Move m : moves) {
                boolean near = !"trade".equals(m.kind())
                    && Math.abs(ChronoUnit.DAYS.between(m.day(), day)) <= SPLIT_DAYS;
                Move placed = near ? m.on(day) : m;
                lined.add(placed);
                if (near) {
                    candidates.add(placed);
                }
            }
            BigDecimal before = sharesOn(day.minusDays(1), lined, atFile);
            BigDecimal came = candidates.stream().map(Move::quantity).reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal due = before.multiply(factor.subtract(BigDecimal.ONE));
            // A fraction of a share is paid out in cash, and a factor may be worked out from prices.
            BigDecimal slack = due.abs().multiply(new BigDecimal("0.02")).max(BigDecimal.ONE);
            if (!candidates.isEmpty() && came.subtract(due).abs().compareTo(slack) <= 0) {
                moves = lined;
                matched.addAll(candidates);
            } else if (sharesOn(day.minusDays(1), moves, atFile).signum() != 0) {
                faults.add(fault(day, symbol + " split on " + Dates.date(day)
                    + " and its trade history has no row that matches"));
            }
        }
        for (Move m : moves) {
            BigDecimal before = sharesOn(m.day().minusDays(1), moves, atFile);
            if ("split".equals(m.kind()) && !matched.contains(m) && before.signum() > 0
                    && m.quantity().abs().compareTo(before.multiply(SMALL_SPLIT)) >= 0
                    && prices.covers(m.day()) && saysSplits(prices, m.day())) {
                faults.add(fault(m.day(), "its trade history has a split of " + symbol + " on "
                    + Dates.date(m.day()) + " that the prices do not show"));
            }
        }
        return moves;
    }

    private static boolean saysSplits(Prices prices, LocalDate day) {
        return prices.closes().subMap(day.minusDays(SPLIT_DAYS), true, day.plusDays(SPLIT_DAYS), true).values()
            .stream().allMatch(c -> c.splitFactor() != null);
    }

    /** Shares held, by the first day of each stretch they were held in. */
    private static NavigableMap<LocalDate, BigDecimal> sharesBack(List<Move> moves, BigDecimal atFile,
                                                                  String symbol, List<Fault> faults) {
        var from = new TreeMap<LocalDate, BigDecimal>();
        from.put(LocalDate.MIN, BigDecimal.ZERO);
        for (LocalDate day : moves.stream().map(Move::day).distinct().sorted(Comparator.reverseOrder()).toList()) {
            from.put(day, sharesOn(day, moves, atFile));
            BigDecimal before = sharesOn(day.minusDays(1), moves, atFile);
            from.put(LocalDate.MIN, before);
            if (before.signum() < 0) {
                faults.add(fault(day, "its trade history brings in more shares of " + symbol + " on "
                    + Dates.date(day) + " than it can account for after that"));
                return from;
            }
        }
        if (moves.isEmpty()) {
            from.put(LocalDate.MIN, atFile);
        }
        return from;
    }

    private static NavigableMap<LocalDate, BigDecimal> cashBack(List<Move> moves, BigDecimal atFile,
                                                                List<Fault> faults) {
        var byDay = new TreeMap<LocalDate, BigDecimal>();
        moves.forEach(m -> byDay.merge(m.day(), m.cash(), BigDecimal::add));
        var from = new TreeMap<LocalDate, BigDecimal>();
        BigDecimal cash = atFile;
        LocalDate shortUntil = null;
        for (var e : byDay.descendingMap().entrySet()) {
            LocalDate day = e.getKey();
            from.put(day, cash);
            if (cash.compareTo(BigDecimal.ONE.negate()) >= 0) {
                shortUntil = null;
            } else if (shortUntil != null && ChronoUnit.DAYS.between(day, shortUntil) > CASH_SHORT_DAYS) {
                faults.add(fault(shortUntil, "its trade history leaves its cash below zero for more than a week before "
                    + Dates.date(shortUntil) + ", so rows are missing"));
                return from;
            }
            cash = cash.subtract(e.getValue());
            if (cash.compareTo(BigDecimal.ONE.negate()) < 0 && shortUntil == null) {
                shortUntil = day;
            }
        }
        return from;
    }

    private static boolean agrees(Held h, Prices prices, LocalDate fileDay) {
        if (prices.own()) {
            var last = prices.closes().floorEntry(fileDay);
            return last == null || last.getKey().isBefore(fileDay.minusDays(STILL_COMPARABLE))
                || h.quantity().signum() == 0 || near(last.getValue().price(), h);
        }
        LocalDate day = prices.to() != null && prices.to().isBefore(fileDay) ? prices.to() : fileDay;
        BigDecimal close = day.isBefore(fileDay.minusDays(LONGEST_CLOSURE)) ? null : prices.on(day);
        if (close == null || h.quantity().signum() == 0) {
            return true;
        }
        return near(close, h);
    }

    private static boolean near(BigDecimal close, Held h) {
        BigDecimal said = h.price() != null && h.price().signum() > 0 ? h.price()
            : h.value().divide(h.quantity(), 6, RoundingMode.HALF_UP);
        return said.signum() > 0 && close.subtract(said).abs().compareTo(said.multiply(new BigDecimal("0.25"))) <= 0;
    }

    private List<Need> needs(Map<Long, NavigableMap<LocalDate, BigDecimal>> shares, Map<Long, String> symbols,
                             LocalDate reach, LocalDate fileDay) {
        var needs = new ArrayList<Need>();
        shares.forEach((id, stretches) -> {
            LocalDate first = null;
            LocalDate last = null;
            for (var e : stretches.entrySet()) {
                LocalDate next = stretches.higherKey(e.getKey());
                LocalDate from = e.getKey().isBefore(reach) ? reach : e.getKey();
                LocalDate to = next == null || next.isAfter(fileDay) ? fileDay : next.minusDays(1);
                if (e.getValue().signum() > 0 && !from.isAfter(to) && from.isBefore(fileDay)) {
                    first = first == null ? from : first;
                    last = to;
                }
            }
            if (first != null) {
                needs.add(new Need(id, symbols.get(id), first.minusDays(LOOK_BACK), upTo(last)));
            }
        });
        return needs;
    }

    private static Optional<Fault> firstDayWithoutAPrice(
            Map<Long, NavigableMap<LocalDate, BigDecimal>> shares, Map<Long, String> symbols,
            Map<Long, Prices> prices, Set<Long> unpriced, LocalDate reach, LocalDate fileDay) {
        for (LocalDate day = fileDay.minusDays(1); !day.isBefore(reach); day = day.minusDays(1)) {
            for (var e : shares.entrySet()) {
                if (e.getValue().floorEntry(day).getValue().signum() == 0) {
                    continue;
                }
                Prices p = prices.getOrDefault(e.getKey(), Prices.NOTHING);
                if (p.on(day) != null) {
                    continue;
                }
                String symbol = symbols.get(e.getKey());
                LocalDate known = day.plusDays(1);
                if (unpriced.contains(e.getKey())) {
                    return Optional.of(new Fault(known, Stop.PRICES_TO_COME,
                        "closing prices for " + symbol + " are still to be filled in"));
                }
                if (p.own()) {
                    return Optional.of(fault(known, "no price source carries " + symbol
                        + ", and its own history has no price for it before that day"));
                }
                if (p.settled()) {
                    return Optional.of(fault(known, "none".equals(p.outcome())
                        ? "no price source carries " + symbol
                        : "no price source has closing prices for " + symbol + " that far back"));
                }
                LocalDate until = day;
                LocalDate gap = p.missing().stream().filter(m -> !m.isAfter(until)).max(Comparator.naturalOrder())
                    .orElse(day);
                return Optional.of(fault(known, "there is no closing price for " + symbol + " on "
                    + Dates.date(gap)));
            }
        }
        return Optional.empty();
    }

    private static BigDecimal worth(LocalDate day, Map<Long, NavigableMap<LocalDate, BigDecimal>> shares,
                                    NavigableMap<LocalDate, BigDecimal> cashFrom, Map<Long, Prices> prices) {
        BigDecimal worth = cashFrom.floorEntry(day).getValue();
        for (var e : shares.entrySet()) {
            BigDecimal held = e.getValue().floorEntry(day).getValue();
            if (held.signum() != 0) {
                // To the cent for each holding, as the positions file does it.
                worth = worth.add(held.multiply(prices.get(e.getKey()).on(day)).setScale(2, RoundingMode.HALF_UP));
            }
        }
        return worth;
    }

    // ---------- what is on record ----------

    private Map<Long, List<Held>> held(Long userId) {
        Map<Long, List<Held>> held = new HashMap<>();
        jdbc.query("""
            SELECT h.account_id, h.security_id, s.symbol, s.name, s.is_cash, h.quantity, h.market_value, h.last_price
            FROM holding h JOIN security s ON s.id = h.security_id
            WHERE h.user_id = ? AND h.as_of = (SELECT MIN(f.as_of) FROM holding f WHERE f.account_id = h.account_id)
            """, rs -> {
                String symbol = rs.getString("symbol");
                boolean cash = rs.getBoolean("is_cash") || UNSETTLED.equals(symbol) || Symbols.moneyFund(symbol);
                held.computeIfAbsent(rs.getLong("account_id"), k -> new ArrayList<>()).add(
                    new Held(rs.getLong("security_id"), symbol, rs.getString("name"), cash,
                        rs.getBigDecimal("quantity"), rs.getBigDecimal("market_value"), rs.getBigDecimal("last_price")));
            }, userId);
        return held;
    }

    private Map<Long, List<Move>> moves(Long userId) {
        Map<Long, List<Move>> moves = new HashMap<>();
        jdbc.query("""
            SELECT m.account_id, m.trade_date, m.security_id, s.symbol, m.security_name, m.kind,
                   m.quantity, m.cash, m.stated_value, m.price, m.readable, m.description
            FROM security_movement m LEFT JOIN security s ON s.id = m.security_id
            WHERE m.user_id = ? ORDER BY m.trade_date, m.id
            """, rs -> {
                moves.computeIfAbsent(rs.getLong("account_id"), k -> new ArrayList<>()).add(
                    new Move(rs.getObject("trade_date", LocalDate.class), rs.getObject("security_id", Long.class),
                        rs.getString("symbol"), rs.getString("security_name"), rs.getString("kind"),
                        rs.getBigDecimal("quantity"), rs.getBigDecimal("cash"),
                        rs.getBigDecimal("stated_value"), rs.getBigDecimal("price"), rs.getBoolean("readable"),
                        rs.getString("description")));
            }, userId);
        return moves;
    }

    private Map<Long, List<Match>> matches(Long userId) {
        return jdbc.query("""
            SELECT n.id, n.account_id, n.kind, n.called, n.security_id, s.symbol, s.is_cash, n.status, n.evidence,
                   n.created_at
            FROM security_name_match n JOIN security s ON s.id = n.security_id
            WHERE n.user_id = ? ORDER BY n.id
            """,
            (rs, i) -> new Match(rs.getLong("id"), rs.getLong("account_id"), rs.getString("kind"),
                rs.getString("called"), rs.getLong("security_id"), rs.getString("symbol"),
                rs.getBoolean("is_cash") || Symbols.moneyFund(rs.getString("symbol")), rs.getString("status"),
                rs.getString("evidence"),
                rs.getObject("created_at", OffsetDateTime.class).atZoneSameInstant(clock.getZone()).toLocalDate()),
            userId).stream().collect(Collectors.groupingBy(Match::accountId));
    }

    /**
     * Accounts whose imported files list money and nothing else. Every brokerage row keeps the
     * file's word for what it was in {@code source_type}; a date, a description and an amount has none.
     * One with a share-level history beside those has shares, whichever days they are from.
     */
    private Set<Long> moneyOnly(Long userId) {
        return new TreeSet<>(jdbc.queryForList("""
            SELECT account_id FROM transaction t
            WHERE user_id = ? AND source = 'file_import' AND deleted_at IS NULL
              AND NOT EXISTS (SELECT 1 FROM security_movement m WHERE m.account_id = t.account_id AND m.quantity <> 0)
            GROUP BY account_id HAVING bool_and(source_type IS NULL)
            """, Long.class, userId));
    }

    Map<Long, Prices> prices(Long userId) {
        Map<Long, NavigableMap<LocalDate, Close>> closes = new HashMap<>();
        jdbc.query("SELECT security_id, close_date, close, split_factor, source FROM daily_close WHERE user_id = ?", rs -> {
            closes.computeIfAbsent(rs.getLong("security_id"), k -> new TreeMap<>()).put(
                rs.getObject("close_date", LocalDate.class),
                new Close(rs.getBigDecimal("close"), rs.getBigDecimal("split_factor"), rs.getString("source")));
        }, userId);
        Map<Long, Prices> prices = new HashMap<>();
        jdbc.query("""
            SELECT security_id, outcome, covered_from, covered_to, missing FROM close_backfill WHERE user_id = ?
            """, rs -> {
                long id = rs.getLong("security_id");
                var missing = Arrays.stream((Date[]) rs.getArray("missing").getArray()).map(Date::toLocalDate)
                    .collect(Collectors.toSet());
                prices.put(id, new Prices(rs.getString("outcome"), rs.getObject("covered_from", LocalDate.class),
                    rs.getObject("covered_to", LocalDate.class), missing, closes.getOrDefault(id, new TreeMap<>()), false));
            }, userId);
        return prices;
    }
}
