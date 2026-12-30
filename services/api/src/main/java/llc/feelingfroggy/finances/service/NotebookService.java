package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import llc.feelingfroggy.finances.domain.Dates;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import llc.feelingfroggy.finances.domain.TradeOrder;
import llc.feelingfroggy.finances.repo.TradeOrderRepository;
import llc.feelingfroggy.finances.service.SessionReturns.Prices;
import llc.feelingfroggy.finances.service.SessionReturns.Reason;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The notebook of ideas, the person's and the assistant's (V52, M13g, D-19): what was claimed, what was
 * said back, what the share did afterwards beside SPY, and how often each author was right.
 *
 * <p>An idea is not an order. Nothing here drafts, confirms or sends one, and nothing reads or writes a
 * balance. An idea is never edited, which the database holds to as well: a change of mind is a new entry
 * that points at the old one, and both are scored.
 *
 * <p>Returns come from {@link SessionReturns}, as an event study's do: kept closes only, SPY over the same
 * sessions, never across a split, and a close that is missing waits and says so.
 */
@Service
public class NotebookService {

    /** Finished ideas an author needs before a rate is shown. */
    static final int ENOUGH = 10;
    private static final int LONGEST_TEXT = 2000;
    private static final int LONGEST_WHY = 500;
    private static final int FARTHEST_YEARS = 10;
    /** What one pass writes down at most. The rest is there for the next. */
    private static final int PER_PASS = 20;
    /** Days asked for before the start, so that the session it is on is known. */
    private static final int DAYS_BEFORE = 10;
    private static final LocalTime OPENS = LocalTime.of(9, 30);
    private static final String HORIZON = "horizon";
    private static final List<String> SURENESS = List.of("hunch", "fairly", "very");

    private final JdbcTemplate jdbc;
    private final MarketService market;
    private final MarketEventService symbols;
    private final TradeOrderRepository orders;
    private final SessionReturns returns;
    private final Clock clock;

    public NotebookService(JdbcTemplate jdbc, MarketService market, MarketEventService symbols,
                           TradeOrderRepository orders, CloseHistoryService closeHistory, Clock clock) {
        this.jdbc = jdbc;
        this.market = market;
        this.symbols = symbols;
        this.orders = orders;
        this.returns = new SessionReturns(jdbc, closeHistory);
        this.clock = clock;
    }

    // ---------- what is sent ----------

    /**
     * One idea as it was sent.
     *
     * @param author {@code person} or {@code assistant}
     * @param hadRead what the assistant had read; required for its own ideas
     * @param horizon a day as 2026-06-02, as text so that one nobody can read is refused in words
     * @param revises the idea this one is a change of mind about, or null
     */
    public record NewIdea(String author, String claim, String hadRead, String symbol, String direction,
                          String horizon, String sureness, Long revises) {
    }

    // ---------- what is said ----------

    public record Reply(Long id, String author, String kind, String text, Instant writtenAt) {
    }

    /**
     * What had happened by one day, written down once.
     *
     * @param mark {@code month_1}, {@code months_3}, {@code year_1} or {@code horizon}
     * @param right whether the share had moved the way the idea said
     * @param beatIndex whether it did better than SPY, or worse for one that said down; null for SPY itself
     * @param notMeasured why there are no returns, or null when there are
     */
    public record Mark(String mark, LocalDate dueOn, LocalDate measuredOn, BigDecimal shareReturn,
                       BigDecimal indexReturn, Boolean right, Boolean beatIndex, boolean fake, String notMeasured) {
    }

    /** How an open idea stands at the newest close kept of both. It is not a result. */
    public record SoFar(LocalDate on, BigDecimal shareReturn, BigDecimal indexReturn, boolean right,
                        Boolean beatIndex, boolean fake) {
    }

    /** @param what {@code order} or {@code not} */
    public record Acted(String what, Long orderId, String order, String orderStatus, String why, Instant saidAt) {
    }

    /**
     * @param state {@code open}, {@code passed} once its horizon is over, or {@code withdrawn} before that
     * @param notScoreable what it lacks, in a sentence, or null when it can be scored
     * @param start the price it is measured from and what that is, in words; null while it is not known
     * @param soFar for one that is not over; {@code outcome} for one that is
     * @param waiting why there is no {@code soFar} or {@code outcome}, in a sentence, or null
     * @param bought the purchase it was written about, in words, or null
     */
    public record Idea(Long id, String author, String claim, String hadRead, String symbol, String direction,
                       LocalDate horizon, String sureness, Instant writtenAt, Long revises, List<Long> revisedBy,
                       String state, Instant withdrawnAt, boolean scoreable, String notScoreable,
                       BigDecimal startPrice, LocalDate startOn, String start, SoFar soFar, Mark outcome,
                       List<Mark> marks, String waiting, String bought, Acted acted, boolean objected,
                       List<Reply> replies) {
    }

    /**
     * How many of some finished ideas were right and beat SPY.
     *
     * @param beatOf how many could beat it: all but those about SPY itself
     * @param rightRate a whole percent, or null under {@value #ENOUGH}; {@code beatRate} the same
     */
    public record Score(int finished, int right, int beat, int beatOf, Integer rightRate, Integer beatRate) {
    }

    public record BySureness(String sureness, Score score) {
    }

    /**
     * One author's ideas whose horizon has passed. The two authors are never added together.
     *
     * @param notMeasured passed as well, with no return: a split, or a close still to come
     * @param objected those somebody objected to before the horizon passed
     * @param noReason the person's purchases marked as having no particular reason; null for the assistant
     */
    public record AuthorRecord(String author, boolean tooFew, String says, Score all, List<BySureness> bySureness,
                               Score objected, Score notObjected, int notMeasured, Integer noReason) {
    }

    // ---------- writing ----------

    /** Keeps an idea, with the price the app has at this moment when it has one. */
    @Transactional
    public Idea add(Long userId, NewIdea idea) {
        return one(userId, write(userId, idea, null)).orElseThrow();
    }

    /** What a purchase gives an idea: the day, and what a share cost, or null when nobody said. */
    record Paid(LocalDate on, BigDecimal price) {
    }

    /** @param paid the purchase it is about, whose price it then starts from; null for any other idea */
    Long write(Long userId, NewIdea idea, Paid paid) {
        boolean assistants = "assistant".equals(author(idea.author()));
        String claim = text(idea.claim(), "The idea");
        if (claim == null) {
            throw new DomainRuleViolation("Write the idea in a sentence or more.");
        }
        String hadRead = text(idea.hadRead(), "What was read");
        if (assistants && hadRead == null) {
            throw new DomainRuleViolation("An idea of the assistant's has to say what it had read.");
        }
        String sureness = idea.sureness() == null ? "" : idea.sureness().strip();
        if (!SURENESS.contains(sureness)) {
            throw new DomainRuleViolation("Say how sure: hunch, fairly or very.");
        }
        String direction = blank(idea.direction()) ? null : idea.direction().strip();
        if (direction != null && !List.of("up", "down").contains(direction)) {
            throw new DomainRuleViolation("The direction is up or down, or left out.");
        }
        if (idea.revises() != null) {
            String before = jdbc.queryForList("SELECT author FROM idea WHERE user_id = ? AND id = ?", String.class,
                userId, idea.revises()).stream().findFirst()
                .orElseThrow(() -> new DomainRuleViolation("There is no such idea to change your mind about."));
            if (!before.equals(idea.author())) {
                throw new DomainRuleViolation("A change of mind is by the same author. Reply to somebody else's idea instead.");
            }
        }
        Instant now = Instant.now(clock);
        LocalDate today = newYork(now);
        LocalDate horizon = horizon(idea.horizon(), today);
        Long security = blank(idea.symbol()) ? null
            : market.securityFor(userId, symbols.shareOrMarket(userId, idea.symbol())).getId();
        LocalDate from = paid == null ? today : paid.on();
        Start start = security == null ? null : paid == null ? kept(security, now)
            : paid.price() == null ? null : new Start(paid.price(), paid.on(), "purchase", null, null);
        Long id = jdbc.queryForObject("""
            INSERT INTO idea (user_id, author, claim, had_read, security_id, direction, horizon_on, sureness, revises_id,
                              written_at, start_from, start_price, start_on, start_kind, start_at, start_source)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
            """, Long.class, userId, idea.author(), claim, hadRead, security, direction, horizon, sureness,
            idea.revises(), at(now), from, start == null ? null : start.price(), start == null ? null : start.on(),
            start == null ? null : start.kind(), start == null ? null : at(start.at()),
            start == null ? null : start.source());
        if (security != null) {
            LocalDate last = SessionReturns.lastThatCanHaveClosed(now);
            Row row = mustBe(userId, id);
            ask(userId, row, closes(userId, List.of(row), last), last);
        }
        return id;
    }

    /** Leaves the days it needs so far, for the share and for SPY, for the refreshes to bring in. */
    private void ask(Long userId, Row row, Closes closes, LocalDate last) {
        LocalDate first = row.first().minusDays(DAYS_BEFORE);
        LocalDate until = row.horizon() == null || row.horizon().isAfter(last) ? last : row.horizon();
        returns.ask(userId, row.securityId(), closes.of(row.securityId()), first, until, last);
        if (!SessionReturns.MARKET.equals(row.symbol())) {
            returns.ask(userId, market.securityFor(userId, SessionReturns.MARKET).getId(), closes.spy(), first, until, last);
        }
    }

    @Transactional
    public Idea reply(Long userId, Long ideaId, String author, String kind, String said) {
        mustBe(userId, ideaId);
        author(author);
        if (kind == null || !List.of("agreement", "objection", "evidence").contains(kind)) {
            throw new DomainRuleViolation("A reply is an agreement, an objection or evidence.");
        }
        String body = text(said, "The reply");
        if (body == null) {
            throw new DomainRuleViolation("Write the reply.");
        }
        jdbc.update("""
            INSERT INTO idea_reply (user_id, idea_id, author, kind, body, written_at) VALUES (?, ?, ?, ?, ?, ?)
            """, userId, ideaId, author, kind, body, at(Instant.now(clock)));
        return one(userId, ideaId).orElseThrow();
    }

    /** It stays, marked, and is still scored. */
    @Transactional
    public Idea withdraw(Long userId, Long ideaId) {
        Row row = mustBe(userId, ideaId);
        Instant now = Instant.now(clock);
        if (row.withdrawnAt() != null) {
            throw new DomainRuleViolation("It was withdrawn already, on " + Dates.date(newYork(row.withdrawnAt())) + ".");
        }
        if (row.passed(newYork(now))) {
            throw new DomainRuleViolation("Its horizon has passed, so there is nothing left to withdraw.");
        }
        jdbc.update("UPDATE idea SET withdrawn_at = ? WHERE user_id = ? AND id = ?", at(now), userId, ideaId);
        return one(userId, ideaId).orElseThrow();
    }

    /** Links an order that is already there. It has to be of the idea's own symbol, and none is made here. */
    @Transactional
    public Idea actedOn(Long userId, Long ideaId, Long orderId) {
        Row row = mustBe(userId, ideaId);
        TradeOrder order = orders.findForUser(orderId, userId)
            .orElseThrow(() -> new DomainRuleViolation("There is no such order."));
        if (!order.getSecurity().getId().equals(row.securityId())) {
            throw new DomainRuleViolation(row.symbol() == null
                ? "The idea names no symbol, so no order can have come of it."
                : "That order is for " + order.getSecurity().getSymbol() + " and the idea is about " + row.symbol() + ".");
        }
        jdbc.update("""
            UPDATE idea SET acted = 'order', acted_order_id = ?, not_acted_why = NULL, acted_said_at = ?
            WHERE user_id = ? AND id = ?
            """, orderId, at(Instant.now(clock)), userId, ideaId);
        return one(userId, ideaId).orElseThrow();
    }

    @Transactional
    public Idea notActedOn(Long userId, Long ideaId, String why) {
        mustBe(userId, ideaId);
        String reason = blank(why) ? null : why.strip();
        if (reason != null && reason.length() > LONGEST_WHY) {
            throw new DomainRuleViolation("The reason is longer than " + LONGEST_WHY + " characters.");
        }
        jdbc.update("""
            UPDATE idea SET acted = 'not', acted_order_id = NULL, not_acted_why = ?, acted_said_at = ?
            WHERE user_id = ? AND id = ?
            """, reason, at(Instant.now(clock)), userId, ideaId);
        return one(userId, ideaId).orElseThrow();
    }

    private Row mustBe(Long userId, Long ideaId) {
        return rows("AND i.id = ?", userId, ideaId).stream().findFirst()
            .orElseThrow(() -> new DomainRuleViolation("There is no such idea."));
    }

    // ---------- the starting price ----------

    private record Start(BigDecimal price, LocalDate on, String kind, Instant at, String source) {
    }

    /**
     * The newest price kept, when it is still the price: of today, or of the last session with none opened
     * since. An older one would give the idea a move that had already happened when it was written.
     */
    private Start kept(long securityId, Instant now) {
        var found = new ArrayList<Start>();
        jdbc.query("SELECT price, as_of, close_date, source FROM v_latest_quote WHERE security_id = ?", rs -> {
            Instant as = instant(rs, "as_of");
            LocalDate closed = rs.getObject("close_date", LocalDate.class);
            // A trade before the open has a whole session after it that SPY's close of that day would not have.
            if (closed != null || !as.atZone(SessionReturns.NEW_YORK).toLocalTime().isBefore(OPENS)) {
                found.add(new Start(rs.getBigDecimal("price"), closed == null ? newYork(as) : closed,
                    closed == null ? "trade" : "close", closed == null ? as : null, rs.getString("source")));
            }
        }, securityId);
        jdbc.query("""
            SELECT close, close_date, source FROM daily_close WHERE security_id = ? ORDER BY close_date DESC LIMIT 1
            """, rs -> {
                found.add(new Start(rs.getBigDecimal("close"), rs.getObject("close_date", LocalDate.class), "close",
                    null, rs.getString("source")));
            }, securityId);
        return found.stream().filter(s -> noneOpenedSince(s.on(), now))
            .reduce((a, b) -> b.on().isAfter(a.on()) ? b : a).orElse(null);
    }

    private static boolean noneOpenedSince(LocalDate day, Instant now) {
        var there = now.atZone(SessionReturns.NEW_YORK);
        LocalDate today = there.toLocalDate();
        // Through yesterday, and today as well once it has opened.
        LocalDate until = there.toLocalTime().isBefore(OPENS) ? today : today.plusDays(1);
        return day.equals(today)
            || day.isBefore(today) && day.plusDays(1).datesUntil(until).allMatch(SessionReturns::weekend);
    }

    // ---------- tracking ----------

    /**
     * Writes down what is due: a starting price that was not known, and each mark whose day is over and
     * whose closes are kept. Run on the timer. It fetches nothing and leaves requests for what is missing.
     *
     * @return how many marks were written
     */
    @Transactional
    public int track(Long userId) {
        List<Row> rows = rows("""
            AND i.security_id IS NOT NULL AND i.direction IS NOT NULL AND i.horizon_on IS NOT NULL
            AND NOT EXISTS (SELECT 1 FROM idea_mark m WHERE m.idea_id = i.id AND m.mark = 'horizon')
            """, userId);
        if (rows.isEmpty()) {
            return 0;
        }
        Instant now = Instant.now(clock);
        LocalDate today = newYork(now);
        LocalDate last = SessionReturns.lastThatCanHaveClosed(now);
        Closes closes = closes(userId, rows, last);
        int written = 0;
        for (Row row : rows) {
            ask(userId, row, closes, last);
            Row known = row.startPrice() == null ? started(row, closes, last) : row;
            if (known.startPrice() == null) {
                continue;
            }
            for (var due : known.due().entrySet()) {
                if (written == PER_PASS) {
                    return written;
                }
                if (due.getValue().isBefore(today) && write(userId, known, due.getKey(), due.getValue(), closes, last, now)) {
                    written++;
                }
            }
        }
        return written;
    }

    /** The first close on or after the day it was written, which is one its author could have had. */
    private Row started(Row row, Closes closes, LocalDate last) {
        Prices share = closes.of(row.securityId());
        if (row.startFrom().isAfter(last)) {
            return row;
        }
        for (LocalDate day : SessionReturns.sessions(closes.spy(), row.startFrom(), last)) {
            if (share.has(day) && closes.spy().has(day)) {
                jdbc.update("""
                    UPDATE idea SET start_price = ?, start_on = ?, start_kind = 'close', start_source = ? WHERE id = ?
                    """, share.at(day), Date.valueOf(day), share.closes().get(day).source(), row.id());
                return row.startingAt(share.at(day), day);
            }
            // A session nobody has a price for is passed over. One not asked about yet is waited for.
            if (!share.known(day) || !closes.spy().known(day)) {
                return row;
            }
        }
        return row;
    }

    private boolean write(Long userId, Row row, String mark, LocalDate due, Closes closes, LocalDate last, Instant now) {
        Object found = measure(row, closes, due, last);
        if (found instanceof Reason reason && !List.of("split", "no_session").contains(reason.why())) {
            return false;
        }
        Measured m = found instanceof Measured measured ? measured : null;
        return jdbc.update("""
            INSERT INTO idea_mark (user_id, idea_id, mark, due_on, measured_on, share_return, index_return, went_right,
                                   beat_index, fake, not_measured, recorded_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (idea_id, mark) DO NOTHING
            """, userId, row.id(), mark, due, m == null ? null : m.on(), m == null ? null : m.share(),
            m == null ? null : m.index(), m == null ? null : m.right(), m == null ? null : m.beat(),
            m != null && m.fake(), found instanceof Reason reason ? reason.says() : null, at(now)) > 0;
    }

    // ---------- the arithmetic ----------

    private record Measured(LocalDate on, BigDecimal share, BigDecimal index, boolean right, Boolean beat, boolean fake) {
    }

    /** The closes of every share some ideas are about, and SPY's, from before the first of them. */
    private record Closes(Map<Long, Prices> shares, Prices spy) {

        Prices of(Long securityId) {
            return shares.get(securityId);
        }
    }

    private Closes closes(Long userId, Collection<Row> rows, LocalDate last) {
        var shares = new HashMap<Long, Prices>();
        LocalDate first = rows.stream().map(Row::first).reduce(last, (a, b) -> a.isBefore(b) ? a : b).minusDays(DAYS_BEFORE);
        rows.stream().filter(r -> r.securityId() != null).forEach(r -> shares.computeIfAbsent(r.securityId(),
            id -> returns.prices(id, r.symbol(), first, last)));
        Long spy = jdbc.queryForList("SELECT id FROM security WHERE user_id = ? AND symbol = ?", Long.class, userId,
            SessionReturns.MARKET).stream().findFirst().orElse(null);
        return new Closes(shares, spy == null ? new Prices(SessionReturns.MARKET, Map.of(), null, null, false)
            : returns.prices(spy, SessionReturns.MARKET, first, last));
    }

    /** From the starting price to the last session on or before that day: a {@link Measured}, or the {@link Reason} not. */
    private static Object measure(Row row, Closes closes, LocalDate by, LocalDate last) {
        List<LocalDate> sessions = sessions(row, closes, by.isAfter(last) ? last : by);
        return sessions.size() < 2 ? noSession() : measure(row, closes, sessions);
    }

    private static Reason noSession() {
        return new Reason("no_session", "No session had closed after its starting price.");
    }

    /** The session the starting price is of, and those after it. SPY is measured from that session's close. */
    private static List<LocalDate> sessions(Row row, Closes closes, LocalDate until) {
        if (row.startOn().isAfter(until)) {
            return List.of();
        }
        List<LocalDate> all = SessionReturns.sessions(closes.spy(), row.startOn().minusDays(DAYS_BEFORE), until);
        int zero = (int) all.stream().filter(day -> !day.isAfter(row.startOn())).count() - 1;
        return all.subList(Math.max(zero, 0), all.size());
    }

    private static Object measure(Row row, Closes closes, List<LocalDate> sessions) {
        Prices share = closes.of(row.securityId());
        Prices spy = closes.spy();
        LocalDate from = sessions.getFirst();
        LocalDate to = sessions.getLast();
        var waiting = new HashSet<String>();
        for (Reason none : new Reason[] {SessionReturns.missing(share, to, waiting),
                SessionReturns.missing(spy, from, waiting), SessionReturns.missing(spy, to, waiting)}) {
            if (none != null) {
                return none;
            }
        }
        // After the first: a price of that day is already in that day's shares.
        for (Prices prices : List.of(share, spy)) {
            Reason split = SessionReturns.split(prices, sessions.subList(1, sessions.size()));
            if (split != null) {
                return split;
            }
        }
        BigDecimal its = shown(SessionReturns.move(row.startPrice(), share.at(to)));
        boolean market = SessionReturns.MARKET.equals(row.symbol());
        BigDecimal index = market ? its : shown(SessionReturns.move(spy.at(from), spy.at(to)));
        int way = "down".equals(row.direction()) ? -1 : 1;
        boolean fake = "fake".equals(row.startSource()) || "fake".equals(share.closes().get(to).source())
            || "fake".equals(spy.closes().get(to).source());
        return new Measured(to, its, index, its.signum() == way, market ? null : its.compareTo(index) == way, fake);
    }

    private static BigDecimal shown(BigDecimal percent) {
        return percent.setScale(2, RoundingMode.HALF_UP);
    }

    // ---------- reading ----------

    /** Every idea, newest first. @param state one of the three an idea can be in, or null for all */
    @Transactional(readOnly = true)
    public List<Idea> all(Long userId, String state) {
        return told(userId, rows("", userId)).stream().filter(i -> state == null || state.equals(i.state())).toList();
    }

    @Transactional(readOnly = true)
    public Optional<Idea> one(Long userId, Long id) {
        return told(userId, rows("AND i.id = ?", userId, id)).stream().findFirst();
    }

    private record Row(Long id, String author, String claim, String hadRead, Long securityId, String symbol,
                       String direction, LocalDate horizon, String sureness, Long revises, Instant writtenAt,
                       LocalDate startFrom, BigDecimal startPrice, LocalDate startOn, String startKind, Instant startAt,
                       String startSource, Instant withdrawnAt, String acted, Long orderId, String notActedWhy,
                       Instant actedSaidAt) {

        boolean scoreable() {
            return securityId != null && direction != null && horizon != null;
        }

        boolean passed(LocalDate today) {
            return horizon != null && horizon.isBefore(today);
        }

        LocalDate first() {
            return startOn != null && startOn.isBefore(startFrom) ? startOn : startFrom;
        }

        /** The days it is written down on, in order. One at or past the horizon is the horizon's. */
        Map<String, LocalDate> due() {
            var all = new LinkedHashMap<String, LocalDate>();
            all.put("month_1", startOn.plusMonths(1));
            all.put("months_3", startOn.plusMonths(3));
            all.put("year_1", startOn.plusYears(1));
            all.values().removeIf(day -> !day.isBefore(horizon));
            all.put(HORIZON, horizon);
            return all;
        }

        Row startingAt(BigDecimal price, LocalDate day) {
            return new Row(id, author, claim, hadRead, securityId, symbol, direction, horizon, sureness, revises,
                writtenAt, startFrom, price, day, "close", null, startSource, withdrawnAt, acted, orderId, notActedWhy,
                actedSaidAt);
        }
    }

    private List<Row> rows(String which, Object... args) {
        return jdbc.query("SELECT i.*, s.symbol FROM idea i LEFT JOIN security s ON s.id = i.security_id "
            + "WHERE i.user_id = ? " + which + " ORDER BY i.written_at DESC, i.id DESC",
            (rs, n) -> new Row(rs.getLong("id"), rs.getString("author"), rs.getString("claim"), rs.getString("had_read"),
                rs.getObject("security_id", Long.class), rs.getString("symbol"), rs.getString("direction"),
                rs.getObject("horizon_on", LocalDate.class), rs.getString("sureness"),
                rs.getObject("revises_id", Long.class), instant(rs, "written_at"),
                rs.getObject("start_from", LocalDate.class), rs.getBigDecimal("start_price"),
                rs.getObject("start_on", LocalDate.class), rs.getString("start_kind"), instant(rs, "start_at"),
                rs.getString("start_source"), instant(rs, "withdrawn_at"), rs.getString("acted"),
                rs.getObject("acted_order_id", Long.class), rs.getString("not_acted_why"),
                instant(rs, "acted_said_at")), args);
    }

    private List<Idea> told(Long userId, List<Row> rows) {
        if (rows.isEmpty()) {
            return List.of();
        }
        Instant now = Instant.now(clock);
        LocalDate today = newYork(now);
        LocalDate last = SessionReturns.lastThatCanHaveClosed(now);
        Map<Long, List<Reply>> replies = grouped("""
            SELECT idea_id, id, author, kind, body, written_at FROM idea_reply WHERE user_id = ? ORDER BY written_at, id
            """, userId, rs -> new Reply(rs.getLong("id"), rs.getString("author"), rs.getString("kind"),
                rs.getString("body"), instant(rs, "written_at")));
        Map<Long, List<Mark>> marks = grouped("SELECT * FROM idea_mark WHERE user_id = ? ORDER BY due_on, id", userId,
            rs -> new Mark(rs.getString("mark"), rs.getObject("due_on", LocalDate.class),
                rs.getObject("measured_on", LocalDate.class), rs.getBigDecimal("share_return"),
                rs.getBigDecimal("index_return"), rs.getObject("went_right", Boolean.class),
                rs.getObject("beat_index", Boolean.class), rs.getBoolean("fake"), rs.getString("not_measured")));
        Map<Long, List<Long>> revisedBy = grouped("""
            SELECT revises_id AS idea_id, id FROM idea WHERE user_id = ? AND revises_id IS NOT NULL ORDER BY id
            """, userId, rs -> rs.getLong("id"));
        Map<Long, List<String>> bought = grouped("""
            SELECT p.idea_id, p.bought_on, a.name, o.venue FROM purchase_answer p
            LEFT JOIN account a ON a.id = p.account_id LEFT JOIN trade_order o ON o.id = p.trade_order_id
            WHERE p.user_id = ? AND p.idea_id IS NOT NULL
            """, userId, rs -> "Written for the purchase of " + Dates.date(rs.getObject("bought_on", LocalDate.class))
                + (rs.getString("name") != null ? " in " + rs.getString("name")
                    : "paper".equals(rs.getString("venue")) ? ", which was on paper" : ", an order placed by hand") + ".");
        // Only what is still being measured needs prices read.
        Closes closes = closes(userId, rows.stream().filter(r -> r.scoreable()
            && marks.getOrDefault(r.id(), List.of()).stream().noneMatch(m -> HORIZON.equals(m.mark()))).toList(), last);
        return rows.stream().map(r -> {
            List<Mark> its = marks.getOrDefault(r.id(), List.of());
            Mark outcome = its.stream().filter(m -> HORIZON.equals(m.mark())).findFirst().orElse(null);
            SoFar soFar = null;
            String waiting = null;
            if (r.scoreable() && outcome == null) {
                if (r.startPrice() == null) {
                    waiting = notStarted(r, closes);
                } else {
                    Object found = r.passed(today) ? measure(r, closes, r.horizon(), last) : newest(r, closes, last);
                    if (found instanceof Reason reason) {
                        waiting = reason.says();
                    } else if (r.passed(today)) {
                        waiting = "Its horizon has passed. The outcome is written down with the next price refresh.";
                    } else if (found instanceof Measured m) {
                        soFar = new SoFar(m.on(), m.share(), m.index(), m.right(), m.beat(), m.fake());
                    }
                }
            }
            List<Reply> said = replies.getOrDefault(r.id(), List.of());
            return new Idea(r.id(), r.author(), r.claim(), r.hadRead(), r.symbol(), r.direction(), r.horizon(),
                r.sureness(), r.writtenAt(), r.revises(), revisedBy.getOrDefault(r.id(), List.of()),
                r.passed(today) ? "passed" : r.withdrawnAt() != null ? "withdrawn" : "open", r.withdrawnAt(),
                r.scoreable(), lacks(r), r.startPrice(), r.startOn(), start(r), soFar, outcome, its, waiting,
                bought.getOrDefault(r.id(), List.of()).stream().findFirst().orElse(null), acted(userId, r),
                said.stream().anyMatch(x -> objects(x, r.horizon())), said);
        }).toList();
    }

    /** Where it stands at the newest session both have a close for. The newest of all can still be on its way. */
    private static Object newest(Row row, Closes closes, LocalDate last) {
        List<LocalDate> sessions = sessions(row, closes, last);
        if (sessions.size() < 2) {
            return new Reason("no_session", "No session has closed since its starting price.");
        }
        for (int i = sessions.size(); i > 1; i--) {
            LocalDate day = sessions.get(i - 1);
            if (closes.of(row.securityId()).has(day) && closes.spy().has(day)) {
                return measure(row, closes, sessions.subList(0, i));
            }
        }
        return measure(row, closes, sessions);
    }

    private static String notStarted(Row row, Closes closes) {
        Prices share = closes.of(row.securityId());
        return "Its starting price is not known yet. " + (share.noSource()
            ? SessionReturns.missing(share, row.startFrom(), new HashSet<>()).says()
            : "It will be the first close on or after " + Dates.date(row.startFrom()) + ".");
    }

    /** An objection made once the answer was known is not one that was argued over. */
    private static boolean objects(Reply reply, LocalDate horizon) {
        return "objection".equals(reply.kind()) && (horizon == null || !newYork(reply.writtenAt()).isAfter(horizon));
    }

    private static String lacks(Row row) {
        var lacks = new ArrayList<String>();
        if (row.securityId() == null) {
            lacks.add("symbol");
        }
        if (row.direction() == null) {
            lacks.add("direction");
        }
        if (row.horizon() == null) {
            lacks.add("horizon");
        }
        return lacks.isEmpty() ? null : "Not scoreable: it has no " + (lacks.size() == 1 ? lacks.getFirst()
            : String.join(", no ", lacks.subList(0, lacks.size() - 1)) + " and no " + lacks.getLast()) + ".";
    }

    private String start(Row row) {
        if (row.startPrice() == null) {
            return null;
        }
        return BriefService.price(row.startPrice()) + ", " + switch (row.startKind()) {
            case "trade" -> "its last trade on " + Dates.moment(row.startAt(), clock.getZone());
            case "purchase" -> "what was paid on " + Dates.date(row.startOn());
            default -> "its close of " + Dates.date(row.startOn());
        } + ("fake".equals(row.startSource()) ? ", a fake price" : "");
    }

    private Acted acted(Long userId, Row row) {
        if (row.acted() == null) {
            return null;
        }
        TradeOrder order = row.orderId() == null ? null : orders.findForUser(row.orderId(), userId).orElse(null);
        return new Acted(row.acted(), row.orderId(), order == null ? null : order.describe(),
            order == null ? null : order.getStatus(), row.notActedWhy(), row.actedSaidAt());
    }

    // ---------- the record ----------

    /** One for each author, the person's first. The only place anybody's hit rate is worked out. */
    @Transactional(readOnly = true)
    public List<AuthorRecord> record(Long userId) {
        List<Idea> passed = all(userId, "passed").stream().filter(Idea::scoreable).toList();
        Integer none = jdbc.queryForObject("SELECT count(*) FROM purchase_answer WHERE user_id = ? AND idea_id IS NULL",
            Integer.class, userId);
        return List.of(record("person", passed, none), record("assistant", passed, null));
    }

    private static AuthorRecord record(String author, List<Idea> passed, Integer noReason) {
        List<Idea> theirs = passed.stream().filter(i -> author.equals(i.author())).toList();
        List<Idea> finished = theirs.stream().filter(i -> i.outcome() != null && i.outcome().notMeasured() == null).toList();
        Score all = score(finished, i -> true);
        boolean tooFew = finished.size() < ENOUGH;
        String count = finished.size() + (finished.size() == 1 ? " finished idea" : " finished ideas");
        String says = tooFew
            ? "Too few to say: " + count + ". Under " + ENOUGH + ", how many were right is mostly luck."
            : count + ". " + all.right() + (all.right() == 1 ? " was" : " were") + " right, " + all.rightRate() + "%."
                + (all.beatOf() == 0 ? "" : " " + all.beat() + " of " + all.beatOf() + " beat SPY"
                    + (all.beatRate() == null ? "." : ", " + all.beatRate() + "%."));
        return new AuthorRecord(author, tooFew, says, all,
            SURENESS.stream().map(s -> new BySureness(s, score(finished, i -> s.equals(i.sureness())))).toList(),
            score(finished, Idea::objected), score(finished, i -> !i.objected()), theirs.size() - finished.size(), noReason);
    }

    private static Score score(List<Idea> finished, Predicate<Idea> which) {
        List<Mark> of = finished.stream().filter(which).map(Idea::outcome).toList();
        int right = (int) of.stream().filter(Mark::right).count();
        int beatOf = (int) of.stream().filter(m -> m.beatIndex() != null).count();
        int beat = (int) of.stream().filter(m -> Boolean.TRUE.equals(m.beatIndex())).count();
        return new Score(of.size(), right, beat, beatOf, rate(right, of.size()), rate(beat, beatOf));
    }

    private static Integer rate(int some, int of) {
        return of < ENOUGH ? null
            : BigDecimal.valueOf(some * 100L).divide(BigDecimal.valueOf(of), 0, RoundingMode.HALF_UP).intValue();
    }

    // ---------- small things ----------

    private interface Reader<T> {
        T read(ResultSet rs) throws SQLException;
    }

    private <T> Map<Long, List<T>> grouped(String sql, Long userId, Reader<T> reader) {
        return jdbc.query(sql, (rs, i) -> Map.entry(rs.getLong("idea_id"), reader.read(rs)), userId).stream()
            .collect(Collectors.groupingBy(Map.Entry::getKey,
                Collectors.mapping(Map.Entry::getValue, Collectors.toList())));
    }

    private static LocalDate horizon(String raw, LocalDate today) {
        if (blank(raw)) {
            return null;
        }
        LocalDate day;
        try {
            day = LocalDate.parse(raw.strip());
        } catch (DateTimeParseException e) {
            throw new DomainRuleViolation("'" + raw.strip() + "' is not a day written as 2026-06-02.");
        }
        if (!day.isAfter(today)) {
            throw new DomainRuleViolation("The horizon has to be a day after today.");
        }
        if (day.isAfter(today.plusYears(FARTHEST_YEARS))) {
            throw new DomainRuleViolation("The horizon can be up to " + FARTHEST_YEARS + " years away.");
        }
        return day;
    }

    private static String author(String author) {
        if (!"person".equals(author) && !"assistant".equals(author)) {
            throw new DomainRuleViolation("The author is the person or the assistant.");
        }
        return author;
    }

    /** As it was written, but for the space around it. */
    private static String text(String raw, String what) {
        if (blank(raw)) {
            return null;
        }
        if (raw.strip().length() > LONGEST_TEXT) {
            throw new DomainRuleViolation(what + " is longer than " + LONGEST_TEXT + " characters.");
        }
        return raw.strip();
    }

    private static boolean blank(String text) {
        return text == null || text.isBlank();
    }

    private static LocalDate newYork(Instant at) {
        return at.atZone(SessionReturns.NEW_YORK).toLocalDate();
    }

    private static OffsetDateTime at(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        var at = rs.getObject(column, OffsetDateTime.class);
        return at == null ? null : at.toInstant();
    }
}
