package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.sql.Date;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;
import llc.feelingfroggy.finances.config.MarketProperties;
import llc.feelingfroggy.finances.domain.Dates;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import llc.feelingfroggy.finances.domain.Security;
import llc.feelingfroggy.finances.repo.SecurityRepository;
import llc.feelingfroggy.finances.service.HoldingsWalkService.Match;
import llc.feelingfroggy.finances.service.HoldingsWalkService.Move;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * One symbol's own page (V33): what it closed at over the years, and what is owned of it.
 *
 * <p>Everything here is read from what is already kept. Closing prices that are not in are asked for
 * through {@link CloseHistoryService} and come in with the price refreshes, never here. What a source
 * says about the symbol besides its price is {@link SymbolProfileService}'s.
 *
 * <p>A price is not money. The value of a holding is what its positions file said, and its value at
 * the latest quote stands beside it and never in its place.
 */
@Service
public class SymbolService {

    /** How far back closes are asked for: the start of this many calendar years ago. */
    static final int YEARS = 10;

    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
    private static final DateTimeFormatter HOUR = DateTimeFormatter.ofPattern("h:mm a", Locale.US);
    /** The longest the exchange has shut for. A close older than this is not the close before a day. */
    private static final int LONGEST_CLOSURE = 7;

    private final SecurityRepository securities;
    private final CloseHistoryService closeHistory;
    private final MarketProperties properties;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final UnusualMoveService unusualMoves;

    public SymbolService(SecurityRepository securities, CloseHistoryService closeHistory,
                         MarketProperties properties, JdbcTemplate jdbc, Clock clock,
                         UnusualMoveService unusualMoves) {
        this.unusualMoves = unusualMoves;
        this.securities = securities;
        this.closeHistory = closeHistory;
        this.properties = properties;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /**
     * The security a symbol names, or empty when nothing here has ever named it. Looking never creates
     * one. A holding can be called anything, so its own spelling is tried before the rule for tickers.
     */
    @Transactional(readOnly = true)
    public Optional<Security> find(Long userId, String raw) {
        String symbol = raw == null ? "" : raw.strip();
        return securities.findByUserIdAndSymbol(userId, symbol)
            .or(() -> securities.findByUserIdAndSymbol(userId, symbol.toUpperCase(Locale.ROOT)));
    }

    // ---------- the price over time ----------

    /** @param close what a share closed at, in today's shares: divided by every split since */
    public record Point(LocalDate date, BigDecimal close) {
    }

    /**
     * The move over a stretch, from one close to another, each with its day.
     *
     * @param whole false when the closes kept do not reach the stretch's beginning
     * @param changePct null when there are not two closes to compare
     */
    public record Range(String key, String label, Point from, Point to, BigDecimal changePct, boolean whole) {
    }

    /**
     * The newest quote: a moment, never one of the closes.
     *
     * @param closeDate the day it is the closing price of; null for a trade
     * @param behind how far behind it can be, in a sentence
     */
    public record Latest(BigDecimal price, BigDecimal previousClose, Instant previousCloseAt, BigDecimal changePct,
                         Instant asOf, LocalDate closeDate, String source, String behind) {
    }

    /**
     * @param known whether anything here has named the symbol: a watchlist, a holding, an alert, a test
     * @param noQuote why there is no quote, once every source has said it has none; otherwise null
     * @param sources who gave the closes
     * @param low the lowest close of the last year, and its day; null with no closes in it
     * @param yearIsWhole whether the closes kept reach a full year back
     * @param history how far back the closes go and what is still to come, in sentences
     * @param notes what a reader of the line should know: splits, gaps, when a coin's day ends
     * @param wantsMore whether more could be asked for and has not been
     * @param move whether the latest move is unusual for it, or why nobody can say; null with nothing here
     */
    public record Prices(String symbol, boolean known, String name, boolean crypto, boolean cash, Latest latest,
                         String noQuote, List<Point> points, List<String> sources, List<Range> ranges, Point high,
                         Point low, boolean yearIsWhole, String history, List<String> notes, boolean wantsMore,
                         UnusualMoveService.Verdict move) {

        /** The same with only the last month of the line, for a reader that does not draw. */
        public Prices lastMonthOnly() {
            LocalDate from = points.isEmpty() ? null : points.getLast().date().minusMonths(1);
            return new Prices(symbol, known, name, crypto, cash, latest, noQuote,
                points.stream().filter(p -> !p.date().isBefore(from)).toList(), sources, ranges, high, low,
                yearIsWhole, history, notes, wantsMore, move);
        }
    }

    private record Close(LocalDate date, BigDecimal close, BigDecimal split, String source, OffsetDateTime closesAt) {
    }

    private record Backfill(String outcome, LocalDate from, LocalDate to, List<LocalDate> missing,
                            Instant askAgainAt) {
    }

    private record Wanted(LocalDate from, LocalDate to) {
    }

    @Transactional(readOnly = true)
    public Prices prices(Long userId, String raw) {
        var found = find(userId, raw);
        if (found.isEmpty()) {
            return new Prices(raw == null ? "" : raw.strip().toUpperCase(Locale.ROOT), false, null, false, false,
                null, null, List.of(), List.of(), List.of(), null, null, false,
                "Nothing here has this symbol yet. Watch it, and its prices are asked for.", List.of(), false, null);
        }
        Security security = found.get();
        List<Close> closes = closes(security.getId());
        List<Point> points = inTodaysShares(closes);
        LocalDate today = LocalDate.now(clock.withZone(NEW_YORK));
        Backfill backfill = backfill(security.getId());
        Wanted wanted = wanted(security.getId());
        Wanted full = full(security, today);

        List<Point> year = points.stream().filter(p -> !p.date().isBefore(today.minusYears(1))).toList();
        List<Range> ranges = points.isEmpty() ? List.of() : List.of(
            range("1m", "1 month", points, today.minusMonths(1)),
            range("6m", "6 months", points, today.minusMonths(6)),
            range("1y", "1 year", points, today.minusYears(1)),
            range("5y", "5 years", points, today.minusYears(5)),
            range("all", "All", points, points.getFirst().date()));
        return new Prices(security.getSymbol(), true, security.getName(), security.isCrypto(), security.isCash(),
            latest(security.getId()), noQuote(security.getId()), points,
            closes.stream().map(Close::source).distinct().toList(), ranges,
            year.stream().max((a, b) -> a.close().compareTo(b.close())).orElse(null),
            year.stream().min((a, b) -> a.close().compareTo(b.close())).orElse(null),
            !points.isEmpty() && ranges.get(2).whole(),
            history(security, points, backfill, wanted, full), notes(security, closes, backfill),
            wantsMore(security, backfill, wanted, full), unusualMoves.of(security.getId()));
    }

    /**
     * Asks for a symbol's closes as far back as they are worth having. The price refreshes work through
     * it. A symbol nothing here has named is refused rather than kept: watching it is how it begins.
     */
    @Transactional
    public Prices askForMore(Long userId, String raw) {
        Security security = find(userId, raw).orElseThrow(() -> new DomainRuleViolation(
            "Nothing here has '" + raw + "' yet. Watch it first."));
        if (canBeAsked(security)) {
            Wanted full = full(security, LocalDate.now(clock.withZone(NEW_YORK)));
            closeHistory.want(userId, security.getId(), full.from(), full.to());
        }
        return prices(userId, security.getSymbol());
    }

    private static boolean canBeAsked(Security security) {
        return !security.isCash() && Symbols.askable(security.getSymbol()) && !Symbols.moneyFund(security.getSymbol());
    }

    /** To the last day that can have closed: today has not. A coin has no weekend. */
    private static Wanted full(Security security, LocalDate today) {
        LocalDate last = today.minusDays(1);
        while (!security.isCrypto() && (last.getDayOfWeek() == DayOfWeek.SATURDAY
                || last.getDayOfWeek() == DayOfWeek.SUNDAY)) {
            last = last.minusDays(1);
        }
        return new Wanted(LocalDate.of(today.getYear() - YEARS, 1, 1), last);
    }

    private boolean wantsMore(Security security, Backfill backfill, Wanted wanted, Wanted full) {
        if (!canBeAsked(security) || (settled(backfill) && Instant.now(clock).isBefore(backfill.askAgainAt()))) {
            return false;
        }
        return wanted == null || wanted.from().isAfter(full.from()) || wanted.to().isBefore(full.to());
    }

    private static boolean settled(Backfill backfill) {
        return backfill != null && ("none".equals(backfill.outcome()) || "empty".equals(backfill.outcome()));
    }

    /**
     * Each close over every split since, so that ten for one is not drawn as a fall of nine tenths. A
     * factor nobody stated is taken as no split.
     */
    private static List<Point> inTodaysShares(List<Close> closes) {
        var points = new ArrayList<Point>(closes.size());
        BigDecimal since = BigDecimal.ONE;
        for (Close c : closes.reversed()) {
            points.add(new Point(c.date(), since.compareTo(BigDecimal.ONE) == 0 ? c.close()
                : c.close().divide(since, 6, RoundingMode.HALF_UP)));
            if (c.split() != null) {
                since = since.multiply(c.split(), MathContext.DECIMAL64);
            }
        }
        Collections.reverse(points);
        return points;
    }

    /** From the last close on or before the day it starts, as "over a month" is measured. */
    private static Range range(String key, String label, List<Point> points, LocalDate start) {
        NavigableMap<LocalDate, Point> byDay = new TreeMap<>(
            points.stream().collect(Collectors.toMap(Point::date, Function.identity())));
        var before = byDay.floorEntry(start);
        boolean whole = before != null && !before.getKey().isBefore(start.minusDays(LONGEST_CLOSURE));
        var first = whole ? before : byDay.ceilingEntry(start);
        if (first == null) {
            return new Range(key, label, null, null, null, false);
        }
        Point from = first.getValue();
        Point to = points.getLast();
        BigDecimal change = from.date().equals(to.date()) ? null : to.close().subtract(from.close())
            .multiply(BigDecimal.valueOf(100)).divide(from.close(), 2, RoundingMode.HALF_UP);
        return new Range(key, label, from, to, change, whole);
    }

    private String history(Security security, List<Point> points, Backfill backfill, Wanted wanted, Wanted full) {
        if (security.isCash() || Symbols.moneyFund(security.getSymbol())) {
            return "This is cash. A dollar of it is a dollar, so there is no price to draw.";
        }
        if (!Symbols.askable(security.getSymbol())) {
            return "No price source could be asked about this. It is not a ticker or a crypto pair.";
        }
        String has = points.isEmpty() ? "" : "Closing prices are kept from " + Dates.date(points.getFirst().date())
            + " to " + Dates.date(points.getLast().date()) + ". ";
        if (settled(backfill)) {
            return has + ("none".equals(backfill.outcome()) ? "No price source carries past prices for this."
                : "No price source has closing prices for this in the years asked about.");
        }
        boolean failed = backfill != null && "failed".equals(backfill.outcome());
        String again = failed ? " The last time, the source could not be asked. It is tried again after "
            + Dates.moment(backfill.askAgainAt(), clock.getZone()) + "." : "";
        if (wanted == null) {
            return (points.isEmpty() ? "No past closing prices are kept for this yet." : has.strip()) + again;
        }
        boolean allIn = backfill != null && backfill.from() != null && !backfill.from().isAfter(wanted.from())
            && !backfill.to().isBefore(wanted.to());
        if (allIn && !points.isEmpty()) {
            return points.getFirst().date().isAfter(wanted.from().plusDays(LONGEST_CLOSURE))
                ? has + "They were asked for from " + Dates.date(wanted.from())
                    + ", and no source has any before that." : has.strip();
        }
        return has + (points.isEmpty() ? "Past closing prices have been asked for, back to " : "More have been asked for, back to ")
            + Dates.date(wanted.from())
            + ". They come in with the price refreshes, a few symbols at a time." + again;
    }

    private static List<String> notes(Security security, List<Close> closes, Backfill backfill) {
        var notes = new ArrayList<String>();
        // On the first day kept there is nothing before it to change.
        List<Close> splits = closes.stream().skip(1)
            .filter(c -> c.split() != null && c.split().compareTo(BigDecimal.ONE) != 0).toList();
        if (!splits.isEmpty()) {
            notes.add("Prices before " + Dates.date(splits.getLast().date())
                + " are written in today's shares, because it split. A dividend is not counted in a change.");
        } else if (!closes.isEmpty() && !security.isCrypto()) {
            notes.add("A dividend is not counted in a change.");
        }
        if (backfill != null && !closes.isEmpty()) {
            LocalDate first = closes.getFirst().date();
            LocalDate last = closes.getLast().date();
            long gaps = backfill.missing().stream().filter(d -> d.isAfter(first) && d.isBefore(last)).count();
            if (gaps > 0) {
                notes.add("No source has a price for " + gaps + (gaps == 1 ? " day" : " days")
                    + " in between, and the line runs straight across.");
            }
        }
        closes.stream().filter(c -> c.closesAt() != null).reduce((a, b) -> b).ifPresent(c -> {
            var ends = c.closesAt().atZoneSameInstant(NEW_YORK);
            notes.add("A day's price is its last one before " + ends.format(HOUR) + " New York time"
                + (ends.toLocalDate().equals(c.date()) ? "." : " the next day."));
        });
        return notes;
    }

    private Latest latest(Long securityId) {
        return jdbc.query("""
            SELECT price, previous_close, previous_close_at, change_pct, as_of, close_date, source, official
            FROM v_latest_quote WHERE security_id = ?
            """, (rs, i) -> new Latest(rs.getBigDecimal("price"), rs.getBigDecimal("previous_close"),
                instant(rs.getObject("previous_close_at", OffsetDateTime.class)), rs.getBigDecimal("change_pct"),
                instant(rs.getObject("as_of", OffsetDateTime.class)), rs.getObject("close_date", LocalDate.class),
                rs.getString("source"), behind(rs.getString("source"), rs.getObject("close_date") != null, rs.getBoolean("official"))),
            securityId).stream().findFirst().orElse(null);
    }

    private String behind(String source, boolean close, boolean official) {
        if ("fake".equals(source)) {
            return "Made up by the stand-in for a stack with no price source.";
        }
        if (official) {
            return "The official close, from every US exchange's trades. Once the market opens again it is the last trade.";
        }
        if (close) {
            return "One price a day, set after the close.";
        }
        long minutes = properties.refreshEvery().toMinutes();
        return "The last trade its source had seen when it was asked."
            + (properties.scheduled() && minutes > 0 ? " It is asked every " + (minutes == 1 ? "minute"
                : minutes + " minutes") + ", so this can be that far behind." : " It is asked when somebody refreshes.");
    }

    private String noQuote(Long securityId) {
        return jdbc.queryForList("""
            SELECT 1 FROM price_lookup p WHERE p.security_id = ? AND p.outcome = 'none'
              AND NOT EXISTS (SELECT 1 FROM quote q WHERE q.security_id = p.security_id)
            """, Integer.class, securityId).isEmpty() ? null : "No price source carries this.";
    }

    private List<Close> closes(Long securityId) {
        return jdbc.query("""
            SELECT close_date, close, split_factor, source, closes_at FROM daily_close
            WHERE security_id = ? ORDER BY close_date
            """, (rs, i) -> new Close(rs.getObject("close_date", LocalDate.class), rs.getBigDecimal("close"),
                rs.getBigDecimal("split_factor"), rs.getString("source"),
                rs.getObject("closes_at", OffsetDateTime.class)), securityId);
    }

    private Backfill backfill(Long securityId) {
        return jdbc.query("""
            SELECT outcome, covered_from, covered_to, missing, ask_again_at FROM close_backfill WHERE security_id = ?
            """, (rs, i) -> new Backfill(rs.getString("outcome"), rs.getObject("covered_from", LocalDate.class),
                rs.getObject("covered_to", LocalDate.class),
                Arrays.stream((Date[]) rs.getArray("missing").getArray()).map(Date::toLocalDate).toList(),
                rs.getObject("ask_again_at", OffsetDateTime.class).toInstant()), securityId)
            .stream().findFirst().orElse(null);
    }

    private Wanted wanted(Long securityId) {
        return jdbc.query("SELECT wanted_from, wanted_to FROM close_request WHERE security_id = ?",
            (rs, i) -> new Wanted(rs.getObject("wanted_from", LocalDate.class),
                rs.getObject("wanted_to", LocalDate.class)), securityId).stream().findFirst().orElse(null);
    }

    // ---------- what is owned ----------

    /**
     * One account's position. The money figure is {@code snapshotValue}; the live one is a moment.
     *
     * @param costBasis what the positions file says was paid; null when it does not say
     * @param paid what the history's purchases cost, and {@code received} what its sales brought
     * @param historyShares the shares its history adds up to by the day of the positions file
     * @param historyIsWhole whether those are all the shares it holds, so {@code paid} is all of it
     */
    public record Position(Long accountId, String accountName, LocalDate snapshotAsOf, BigDecimal quantity,
                           BigDecimal snapshotValue, BigDecimal costBasis, BigDecimal livePrice,
                           BigDecimal liveValue, Instant quoteAsOf, LocalDate quoteCloseDate, String quoteSource,
                           BigDecimal paid, BigDecimal received, LocalDate historyFrom, BigDecimal historyShares,
                           boolean historyIsWhole) {
    }

    /** Null in either figure when an account does not have it: a sum of some is not the sum. */
    public record Total(BigDecimal quantity, BigDecimal snapshotValue, BigDecimal liveValue) {
    }

    /**
     * One row of a brokerage history that moved shares of it, as they were counted that day.
     *
     * @param kind {@code buy}, {@code sell}, {@code in}, {@code out} or {@code split}
     * @param price what each share went for; null when no cash moved
     * @param heldForOthers in books kept for someone else
     * @param listedAs the earlier ticker the file has it under; null when that is this symbol
     */
    public record Trade(LocalDate date, Long accountId, String accountName, String kind, BigDecimal quantity,
                        BigDecimal cash, BigDecimal price, boolean heldForOthers, String listedAs) {
    }

    /**
     * @param positions the household's
     * @param heldForOthers someone else's money, tracked here and in no total
     * @param total over {@code positions} only; null when there are none
     * @param unreadable rows of the histories about it that could not be read, so are not in the trades
     */
    public record Owned(List<Position> positions, List<Position> heldForOthers, Total total, List<Trade> trades,
                        int unreadable) {
    }

    private record Row(long accountId, String accountName, boolean others, Move move, String listedAs) {
    }

    private record Snapshot(long accountId, boolean others, Position position) {
    }

    @Transactional(readOnly = true)
    public Owned owned(Long userId, String raw) {
        Security security = find(userId, raw).orElse(null);
        if (security == null) {
            return new Owned(List.of(), List.of(), null, List.of(), 0);
        }
        List<Row> rows = movements(userId, security);
        Map<Long, List<Row>> byAccount = rows.stream().collect(
            Collectors.groupingBy(Row::accountId, LinkedHashMap::new, Collectors.toList()));
        var mine = new ArrayList<Position>();
        var others = new ArrayList<Position>();
        for (Snapshot s : snapshots(userId, security.getId())) {
            Position whole = withHistory(s.position(), byAccount.getOrDefault(s.accountId(), List.of()));
            (s.others() ? others : mine).add(whole);
        }
        List<Trade> trades = rows.stream().filter(r -> r.move().movesShares()).map(SymbolService::trade).toList()
            .reversed();
        return new Owned(mine, others, mine.isEmpty() ? null : new Total(sum(mine, Position::quantity),
            sum(mine, Position::snapshotValue), sum(mine, Position::liveValue)), trades,
            (int) rows.stream().filter(r -> !r.move().readable()).count());
    }

    private static BigDecimal sum(List<Position> positions, Function<Position, BigDecimal> figure) {
        var figures = positions.stream().map(figure).toList();
        return figures.stream().anyMatch(Objects::isNull) ? null
            : figures.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static Position withHistory(Position p, List<Row> rows) {
        List<Move> moves = rows.stream().map(Row::move).filter(m -> !m.day().isAfter(p.snapshotAsOf())).toList();
        if (moves.isEmpty()) {
            return p;
        }
        BigDecimal shares = moves.stream().map(Move::quantity).reduce(BigDecimal.ZERO, BigDecimal::add);
        boolean whole = moves.stream().allMatch(Move::readable) && p.quantity() != null
            && shares.subtract(p.quantity()).abs().compareTo(new BigDecimal("0.001")) <= 0;
        return new Position(p.accountId(), p.accountName(), p.snapshotAsOf(), p.quantity(), p.snapshotValue(),
            p.costBasis(), p.livePrice(), p.liveValue(), p.quoteAsOf(), p.quoteCloseDate(), p.quoteSource(),
            cash(moves, 1), cash(moves, -1), moves.getFirst().day(), shares, whole);
    }

    /** What purchases cost (1) or sales brought in (-1), as a magnitude. */
    private static BigDecimal cash(List<Move> moves, int direction) {
        return moves.stream().filter(m -> m.movesShares() && "trade".equals(m.kind())
                && m.quantity().signum() == direction)
            .map(m -> m.cash().abs()).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static Trade trade(Row row) {
        Move m = row.move();
        boolean in = m.quantity().signum() > 0;
        String kind = switch (m.kind()) {
            case "split" -> "split";
            case "trade" -> in ? "buy" : "sell";
            default -> in ? "in" : "out";
        };
        boolean paid = m.cash().signum() != 0 && !"split".equals(kind);
        return new Trade(m.day(), row.accountId(), row.accountName(), kind, m.quantity(), m.cash(),
            paid ? m.cash().abs().divide(m.quantity().abs(), 4, RoundingMode.HALF_UP) : null, row.others(),
            row.listedAs());
    }

    private List<Snapshot> snapshots(Long userId, Long securityId) {
        return jdbc.query("""
            SELECT v.*, h.cost_basis, e.kind = 'held' AS others
            FROM v_holding_live_value v
            JOIN holding h ON h.account_id = v.account_id AND h.security_id = v.security_id
                          AND h.as_of = v.snapshot_as_of
            JOIN account a ON a.id = v.account_id
            JOIN ledger_entity e ON e.id = a.ledger_entity_id
            WHERE v.user_id = ? AND v.security_id = ?
            ORDER BY v.snapshot_value DESC, v.account_name
            """, (rs, i) -> new Snapshot(rs.getLong("account_id"), rs.getBoolean("others"),
                new Position(rs.getLong("account_id"), rs.getString("account_name"),
                    rs.getObject("snapshot_as_of", LocalDate.class), rs.getBigDecimal("quantity"),
                    rs.getBigDecimal("snapshot_value"), rs.getBigDecimal("cost_basis"),
                    rs.getBigDecimal("live_price"), rs.getBigDecimal("live_value"),
                    instant(rs.getObject("quote_as_of", OffsetDateTime.class)),
                    rs.getObject("quote_close_date", LocalDate.class), rs.getString("quote_source"),
                    null, null, null, null, false)), userId, securityId);
    }

    /**
     * Every row about this security, oldest first. A row says which one it is by its symbol, by the name
     * of the one holding in its account called that, or because somebody matched what it is called and
     * its prices agreed (V27), an earlier ticker of it included (V43). A match still waiting moves no figure, here as everywhere.
     */
    private List<Row> movements(Long userId, Security security) {
        Map<Long, List<Match>> said = jdbc.query("""
            SELECT id, account_id, kind, called, evidence, created_at FROM security_name_match
            WHERE user_id = ? AND security_id = ? AND status = 'confirmed'
            """, (rs, i) -> new Match(rs.getLong("id"), rs.getLong("account_id"),
                rs.getString("kind"), rs.getString("called"), security.getId(),
                security.getSymbol(), security.isCash(), "confirmed", rs.getString("evidence"),
                rs.getObject("created_at", OffsetDateTime.class).atZoneSameInstant(clock.getZone()).toLocalDate()),
            userId, security.getId()).stream().collect(Collectors.groupingBy(Match::accountId));
        return jdbc.query("""
            SELECT m.account_id, a.name AS account_name, e.kind = 'held' AS others, m.trade_date, m.security_id,
                   s.symbol, m.security_name, m.kind, m.quantity, m.cash, m.stated_value, m.price, m.readable, m.description,
                   m.security_id IS NULL AND 1 = (
                       SELECT COUNT(DISTINCT h.security_id) FROM holding h JOIN security n ON n.id = h.security_id
                       WHERE h.account_id = m.account_id AND lower(n.name) = lower(m.security_name))
                   AND EXISTS (
                       SELECT 1 FROM holding h JOIN security n ON n.id = h.security_id
                       WHERE h.account_id = m.account_id AND h.security_id = ?
                         AND lower(n.name) = lower(m.security_name)) AS by_name
            FROM security_movement m
            JOIN account a ON a.id = m.account_id
            JOIN ledger_entity e ON e.id = a.ledger_entity_id
            LEFT JOIN security s ON s.id = m.security_id
            WHERE m.user_id = ?
              AND (m.security_id = ? OR m.security_id IS NULL
                   OR m.account_id IN (SELECT account_id FROM security_name_match
                                       WHERE security_id = ? AND status = 'confirmed'))
            ORDER BY m.trade_date, m.id
            """, (rs, i) -> {
                var move = new Move(rs.getObject("trade_date", LocalDate.class),
                    rs.getObject("security_id", Long.class), rs.getString("symbol"), rs.getString("security_name"),
                    rs.getString("kind"), rs.getBigDecimal("quantity"), rs.getBigDecimal("cash"),
                    rs.getBigDecimal("stated_value"), rs.getBigDecimal("price"), rs.getBoolean("readable"), rs.getString("description"));
                boolean itself = security.getId().equals(move.securityId()) || rs.getBoolean("by_name");
                Match match = itself ? null : said.getOrDefault(rs.getLong("account_id"), List.of()).stream()
                    .filter(x -> x.is(move)).findFirst().orElse(null);
                return itself || match != null ? new Row(rs.getLong("account_id"), rs.getString("account_name"),
                    rs.getBoolean("others"), move, match != null && match.ofTicker() ? match.called() : null) : null;
            }, security.getId(), userId, security.getId(), security.getId())
            .stream().filter(Objects::nonNull).toList();
    }

    private static Instant instant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }
}
