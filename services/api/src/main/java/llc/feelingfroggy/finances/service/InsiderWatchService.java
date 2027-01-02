package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import llc.feelingfroggy.finances.ai.AiServiceClient.AiServiceException;
import llc.feelingfroggy.finances.ai.MarketDataClient;
import llc.feelingfroggy.finances.ai.MarketDataClient.InsiderFiling;
import llc.feelingfroggy.finances.ai.MarketDataClient.ListedFiling;
import llc.feelingfroggy.finances.ai.MarketDataClient.ListedFilings;
import llc.feelingfroggy.finances.ai.MarketDataClient.LiveQuote;
import llc.feelingfroggy.finances.ai.MarketDataClient.MarketDataOff;
import llc.feelingfroggy.finances.ai.MarketDataClient.MarketSession;
import llc.feelingfroggy.finances.ai.MarketDataClient.OfficialClose;
import llc.feelingfroggy.finances.config.InsiderWatchProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * How soon an insider's filing can be seen after the SEC accepts it, and what a buyer would have paid then
 * (V57, M13l). It keeps a record and nothing else: no order, draft, alert or brief comes of it, and nothing
 * that makes one may read it. {@link InsiderWatchReport} is what shows it.
 *
 * <p>{@link #look} reads the SEC's list during the regular session and notes what is new on it.
 * {@link #work} reads each new filing, and takes the quotes that are due. {@link InsiderWatchScheduler} runs
 * them, each on a thread of its own so that reading a filing never holds up the next look.
 * {@link #fillCloses} runs with the price refreshes.
 *
 * <p>Refused by the SEC, nothing is sent to it until the time it was given, here or after a restart. Any
 * other trouble waits longer each time, up to a minute. Both are kept, because a stretch that was not
 * watched must not look like a quiet one.
 */
@Service
public class InsiderWatchService {

    private static final Logger log = LoggerFactory.getLogger(InsiderWatchService.class);
    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
    private static final LocalTime OPENS = LocalTime.of(9, 30);
    private static final LocalTime SHUTS = LocalTime.of(16, 0);
    /** When an official close is out, as {@code closed_day} in the market-data service has it. */
    private static final LocalTime CLOSES_OUT = LocalTime.of(20, 16);

    static final String MARKET = "SPY";
    /** Longer than this between two looks, and the filing may have been there to see for that long. */
    static final int STEADY_SECONDS = 10;
    /** One found this old after such a gap is not read: what its share costs by now answers nothing. */
    static final Duration TOO_LATE = Duration.ofMinutes(10);
    /** A quote due longer ago than this is not that moment's any more. */
    static final Duration GRACE = Duration.ofSeconds(30);
    private static final Duration WHILE_OFF = Duration.ofMinutes(5);
    private static final int MOST_WAIT = 60;
    private static final int TRIES = 4;
    private static final int OLDER_CLOSES_PER_RUN = 5;
    private static final Duration GIVE_UP_ON_A_CLOSE = Duration.ofDays(10);

    private final MarketDataClient marketData;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final InsiderWatchProperties settings;
    private final TransactionTemplate together;
    private final TransactionTemplate apart;

    private volatile MarketSession session;
    /** Nothing is asked before this. */
    private volatile Instant quietUntil;
    private volatile boolean troubled = true;
    private int failures;
    private LocalDate resumed;
    private Instant lastLook;
    private Set<String> onTheList = Set.of();

    public InsiderWatchService(MarketDataClient marketData, JdbcTemplate jdbc, Clock clock,
                               InsiderWatchProperties settings, PlatformTransactionManager transactions) {
        this.marketData = marketData;
        this.jdbc = jdbc;
        this.clock = clock;
        this.settings = settings;
        this.together = new TransactionTemplate(transactions);
        this.apart = new TransactionTemplate(transactions);
        this.apart.setPropagationBehavior(Propagation.REQUIRES_NEW.value());
    }

    // ---------- looking ----------

    /** @return how many filings were new on the list */
    public int look(Long userId) {
        Instant now = clock.instant();
        if (!settings.enabled() || quiet(now)) {
            return 0;
        }
        MarketSession open = openSession(userId, now);
        if (open == null) {
            return 0;
        }
        if (!open.day().equals(resumed)) {
            resume(userId, open, now);
            if (quiet(now)) {
                return 0;
            }
        }
        ListedFilings answer;
        try {
            answer = marketData.insiderNewest();
        } catch (MarketDataOff off) {
            // A state and not a failure. The report names the setting.
            quietUntil = now.plus(WHILE_OFF);
            return 0;
        } catch (AiServiceException e) {
            failed(userId, "The part of this app that reads filings did not answer.", null);
            return 0;
        }
        if (answer == null || !"found".equals(answer.outcome())) {
            failed(userId, answer == null ? null : answer.detail(), answer == null ? null : answer.quietSeconds());
            return 0;
        }
        Instant seen = clock.instant();
        int added = 0;
        for (ListedFiling filing : answer.safeFilings()) {
            if (!onTheList.contains(filing.accessionNumber())) {
                added += note(userId, open, filing, seen, answer.answeredAt());
            }
        }
        boolean overran = answer.full() && lastLook != null && added > 0 && added == answer.safeFilings().size();
        onTheList = answer.safeFilings().stream().map(ListedFiling::accessionNumber)
            .collect(Collectors.toCollection(HashSet::new));
        jdbc.update("""
            INSERT INTO insider_watch_day (user_id, day, opens_at, closes_at, first_look_at, last_look_at)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT (user_id, day) DO UPDATE
            SET looks = insider_watch_day.looks + 1, last_look_at = EXCLUDED.last_look_at
            """, userId, Date.valueOf(open.day()), at(open.opensAt()), at(open.closesAt()), at(seen), at(seen));
        lastLook = seen;
        answered(userId, seen);
        if (overran) {
            apart.executeWithoutResult(t -> jdbc.update("""
                INSERT INTO insider_watch_trouble (user_id, kind, detail, began_at, last_at, ended_at)
                VALUES (?, 'overran', 'Every filing on a full list was new, so some before them may have been missed.',
                        ?, ?, ?)
                """, userId, at(seen), at(seen), at(seen)));
        }
        if (added > 0) {
            log.info("insider filings new={}", added);
        }
        return added;
    }

    /** Whether there can be anything to do at this hour. Asks nobody, so the timers cost nothing at night. */
    boolean awake() {
        var there = clock.instant().atZone(NEW_YORK);
        return settings.enabled() && there.getDayOfWeek() != DayOfWeek.SATURDAY
            && there.getDayOfWeek() != DayOfWeek.SUNDAY && !there.toLocalTime().isBefore(OPENS)
            && there.toLocalTime().isBefore(SHUTS.plus(TOO_LATE));
    }

    private boolean quiet(Instant now) {
        Instant until = quietUntil;
        return until != null && now.isBefore(until);
    }

    /** Today's session while it is on, or null. Outside a weekday's ordinary hours not even the calendar is asked. */
    private MarketSession openSession(Long userId, Instant now) {
        var there = now.atZone(NEW_YORK);
        if (there.getDayOfWeek() == DayOfWeek.SATURDAY || there.getDayOfWeek() == DayOfWeek.SUNDAY
            || there.toLocalTime().isBefore(OPENS) || !there.toLocalTime().isBefore(SHUTS)) {
            return null;
        }
        if (session == null || !session.day().equals(there.toLocalDate())) {
            MarketSession answer = null;
            try {
                answer = marketData.session(there.toLocalDate());
            } catch (MarketDataOff | AiServiceException e) {
                log.warn("the market's hours could not be had: {}", e.getMessage());
            }
            if (answer == null) {
                failed(userId, "The part of this app that reads filings did not answer.", null);
                return null;
            }
            session = answer;
        }
        boolean open = session.opensAt() != null && !now.isBefore(session.opensAt()) && now.isBefore(session.closesAt());
        return open ? session : null;
    }

    /** The first look of a day, or the first since this app started: where the last one left off. */
    private void resume(Long userId, MarketSession open, Instant now) {
        lastLook = jdbc.query("SELECT last_look_at FROM insider_watch_day WHERE user_id = ? AND day = ?",
            (rs, i) -> rs.getObject("last_look_at", OffsetDateTime.class).toInstant(), userId,
            Date.valueOf(open.day())).stream().findFirst().orElse(null);
        onTheList = Set.of();
        jdbc.update("UPDATE insider_filing_seen SET verdict = 'not_read' WHERE user_id = ? AND verdict IS NULL "
            + "AND session_day < ?", userId, Date.valueOf(open.day()));
        jdbc.query("""
            SELECT max(asks_again_at) AS until FROM insider_watch_trouble
            WHERE user_id = ? AND kind = 'refused' AND ended_at IS NULL
            """, rs -> {
                var until = rs.getObject("until", OffsetDateTime.class);
                if (until != null && until.toInstant().isAfter(now)) {
                    quietUntil = until.toInstant();
                }
            }, userId);
        troubled = true;
        resumed = open.day();
    }

    private int note(Long userId, MarketSession open, ListedFiling filing, Instant seen, Instant secClock) {
        Duration since = lastLook == null ? null : Duration.between(lastLook, seen);
        boolean steady = since != null && since.compareTo(Duration.ofSeconds(STEADY_SECONDS)) <= 0;
        Instant accepted = filing.acceptedAt();
        String verdict = !"4".equals(filing.form()) ? "amendment"
            : accepted == null ? null
            : accepted.isBefore(open.opensAt()) ? "before_open"
            : !steady && Duration.between(accepted, seen).compareTo(TOO_LATE) > 0 ? "seen_too_late" : null;
        return jdbc.update("""
            INSERT INTO insider_filing_seen (user_id, accession_number, form, session_day, kept_under_cik, issuer_cik,
                                             listed_accepted_at, first_seen_at, since_last_look, sec_clock_at, verdict)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (user_id, accession_number) DO NOTHING
            """, userId, filing.accessionNumber(), filing.form(), Date.valueOf(open.day()), filing.cik(),
            filing.issuerCik(), at(accepted), at(seen), since == null ? null : BigDecimal.valueOf(since.toMillis(), 3),
            at(secClock), verdict);
    }

    // ---------- trouble ----------

    /** @param quietSeconds set when the SEC asked to be left alone for that long */
    private synchronized void failed(Long userId, String why, Integer quietSeconds) {
        Instant now = clock.instant();
        int wait = quietSeconds != null ? quietSeconds : Math.min(MOST_WAIT, 5 << Math.min(failures, 4));
        failures++;
        quietUntil = now.plusSeconds(wait);
        troubled = true;
        String kind = quietSeconds != null ? "refused" : "could_not_ask";
        String said = FilingService.sentence(why);
        log.warn("insider filings: {}", said);
        // In a transaction of its own: what went wrong is the thing to keep when the rest is undone.
        apart.executeWithoutResult(t -> {
            int open = jdbc.update("""
                UPDATE insider_watch_trouble SET times = times + 1, last_at = ?, asks_again_at = ?, detail = ?
                WHERE user_id = ? AND kind = ? AND ended_at IS NULL
                """, at(now), at(quietUntil), said, userId, kind);
            if (open == 0) {
                jdbc.update("""
                    INSERT INTO insider_watch_trouble (user_id, kind, detail, began_at, last_at, asks_again_at)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """, userId, kind, said, at(now), at(now), at(quietUntil));
            }
        });
    }

    private synchronized void answered(Long userId, Instant now) {
        failures = 0;
        // One that was refused while this look was under way is not over.
        if (troubled && !quiet(now)) {
            jdbc.update("UPDATE insider_watch_trouble SET ended_at = ? WHERE user_id = ? AND ended_at IS NULL", at(now),
                userId);
            troubled = false;
        }
    }

    // ---------- reading what is new, and the quotes ----------

    private record Waiting(long id, String accession, long cik, Instant acceptedAt, Instant seen, int tries) {
    }

    /** Only ever run by one thread at a time. */
    public void work(Long userId) {
        Instant now = clock.instant();
        MarketSession today = session;
        // For the quotes that are due just after the close there is a little time left.
        if (!settings.enabled() || today == null || today.opensAt() == null
            || now.isAfter(today.closesAt().plus(TOO_LATE))) {
            return;
        }
        takeQuotes(userId);
        if (!now.isBefore(today.closesAt())) {
            jdbc.update("UPDATE insider_filing_seen SET verdict = 'not_read' WHERE user_id = ? AND verdict IS NULL",
                userId);
            return;
        }
        for (Waiting filing : waiting(userId, now)) {
            if (quiet(clock.instant()) || !read(userId, today, filing)) {
                return;
            }
            takeQuotes(userId);
        }
    }

    private List<Waiting> waiting(Long userId, Instant now) {
        return jdbc.query("""
            SELECT id, accession_number, kept_under_cik, listed_accepted_at, first_seen_at, tries FROM insider_filing_seen
            WHERE user_id = ? AND verdict IS NULL AND (try_again_at IS NULL OR try_again_at <= ?)
            ORDER BY tries, id LIMIT 50
            """, (rs, i) -> new Waiting(rs.getLong("id"), rs.getString("accession_number"), rs.getLong("kept_under_cik"),
                instant(rs.getObject("listed_accepted_at", OffsetDateTime.class)),
                instant(rs.getObject("first_seen_at", OffsetDateTime.class)), rs.getInt("tries")), userId, at(now));
    }

    /** @return whether the next may be read */
    private boolean read(Long userId, MarketSession today, Waiting filing) {
        InsiderFiling answer;
        try {
            answer = marketData.insiderFiling(filing.cik(), filing.accession());
        } catch (MarketDataOff off) {
            return false;
        } catch (AiServiceException e) {
            log.warn("an insider filing could not be asked for: {}", e.getMessage());
            answer = null;
        }
        if (answer != null && answer.quietSeconds() != null) {
            // The filing waits. It was not its fault.
            failed(userId, answer.detail(), answer.quietSeconds());
            return false;
        }
        if (answer == null || "could_not_ask".equals(answer.outcome())) {
            int tries = filing.tries() + 1;
            jdbc.update("UPDATE insider_filing_seen SET tries = ?, try_again_at = ?, verdict = ? WHERE id = ?", tries,
                at(clock.instant().plusSeconds(2L << (2 * filing.tries()))), tries < TRIES ? null : "not_read", filing.id());
            return true;
        }
        keep(userId, today, filing, answer);
        return true;
    }

    private void keep(Long userId, MarketSession today, Waiting filing, InsiderFiling answer) {
        boolean repeated = answer.issuerCik() != null && !jdbc.queryForList("""
            SELECT 1 FROM insider_purchase p JOIN insider_filing_seen f ON f.id = p.filing_id
            WHERE p.user_id = ? AND p.issuer_cik = ? AND f.first_seen_at > ? LIMIT 1
            """, Integer.class, userId, answer.issuerCik(),
            at(filing.seen().minus(Duration.ofDays(InsiderPurchaseRules.DAYS_APART)))).isEmpty();
        Instant accepted = answer.acceptedAt() == null ? filing.acceptedAt() : answer.acceptedAt();
        var judged = "unreadable".equals(answer.outcome()) ? null : InsiderPurchaseRules.judge(answer, repeated);
        String verdict = judged == null ? "unreadable"
            : accepted != null && accepted.isBefore(today.opensAt()) ? "before_open" : judged.verdict();
        String ticker = InsiderPurchaseRules.ticker(answer.symbol());
        together.executeWithoutResult(t -> {
            jdbc.update("""
                UPDATE insider_filing_seen SET accepted_at = ?, issuer_cik = COALESCE(?, issuer_cik), symbol = ?,
                                               verdict = ?, try_again_at = NULL
                WHERE id = ?
                """, at(answer.acceptedAt()), answer.issuerCik(), ticker, verdict, filing.id());
            if (!"recorded".equals(verdict)) {
                return;
            }
            Long purchase = jdbc.queryForObject("""
                INSERT INTO insider_purchase (user_id, filing_id, session_day, issuer_cik, issuer_name, relationship,
                                              dollars, lowest_price, close_not_had)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
                """, Long.class, userId, filing.id(), Date.valueOf(today.day()), answer.issuerCik(), answer.issuerName(),
                judged.relationship(), judged.dollars(), judged.lowestPrice(),
                ticker == null ? "The filing names no ticker." : null);
            due(userId, purchase, "sight", clock.instant(), ticker, today);
            due(userId, purchase, "minute_1", filing.seen().plusSeconds(60), ticker, today);
            due(userId, purchase, "minute_5", filing.seen().plusSeconds(300), ticker, today);
        });
    }

    private void due(Long userId, Long purchase, String moment, Instant when, String ticker, MarketSession today) {
        String outcome = ticker == null ? "no_ticker" : when.isBefore(today.closesAt()) ? null : "closed";
        jdbc.update("""
            INSERT INTO insider_purchase_quote (user_id, purchase_id, moment, due_at, outcome) VALUES (?, ?, ?, ?, ?)
            """, userId, purchase, moment, at(when), outcome);
    }

    private record Due(long id, String symbol, Instant when) {
    }

    /** Every quote due now, with SPY's in the same answer. One that could not be had says so and stays empty. */
    private void takeQuotes(Long userId) {
        Instant now = clock.instant();
        List<Due> due = jdbc.query("""
            SELECT q.id, f.symbol, q.due_at FROM insider_purchase_quote q JOIN insider_purchase p ON p.id = q.purchase_id
            JOIN insider_filing_seen f ON f.id = p.filing_id
            WHERE q.user_id = ? AND q.outcome IS NULL AND q.due_at <= ? ORDER BY q.due_at, q.id
            """, (rs, i) -> new Due(rs.getLong("id"), rs.getString("symbol"),
                instant(rs.getObject("due_at", OffsetDateTime.class))), userId, at(now));
        List<Due> ask = due.stream().filter(d -> !now.isAfter(d.when().plus(GRACE))).toList();
        for (Due late : due) {
            if (!ask.contains(late)) {
                without(late, "missed", null, null);
            }
        }
        if (ask.isEmpty()) {
            return;
        }
        Map<String, LiveQuote> found = new HashMap<>();
        try {
            var answer = marketData.liveQuotes(
                Stream.concat(ask.stream().map(Due::symbol), Stream.of(MARKET)).distinct().toList());
            if (answer == null || answer.quotes() == null) {
                throw new AiServiceException("The market-data service returned nothing.");
            }
            answer.quotes().forEach(q -> found.put(q.symbol(), q));
        } catch (MarketDataOff | AiServiceException e) {
            log.warn("quotes for the insider record could not be asked for: {}", e.getMessage());
            ask.forEach(d -> without(d, "could_not_ask", e.getMessage(), now));
            return;
        }
        LiveQuote spy = found.get(MARKET);
        for (Due d : ask) {
            LiveQuote q = found.get(d.symbol());
            if (q == null || !q.any()) {
                without(d, "no_quote", null, now);
                continue;
            }
            jdbc.update("""
                UPDATE insider_purchase_quote
                SET outcome = 'had', asked_at = ?, bid = ?, ask = ?, quoted_at = ?, price = ?, traded_at = ?,
                    spy_bid = ?, spy_ask = ?, spy_quoted_at = ?, spy_price = ?, spy_traded_at = ?, source = ?, feed = ?
                WHERE id = ?
                """, at(now), q.bid(), q.ask(), at(q.quotedAt()), q.price(), at(q.tradedAt()),
                spy == null ? null : spy.bid(), spy == null ? null : spy.ask(), spy == null ? null : at(spy.quotedAt()),
                spy == null ? null : spy.price(), spy == null ? null : at(spy.tradedAt()), q.source(), q.feed(), d.id());
        }
    }

    private void without(Due d, String outcome, String why, Instant asked) {
        jdbc.update("UPDATE insider_purchase_quote SET outcome = ?, detail = ?, asked_at = ? WHERE id = ?", outcome, why,
            at(asked), d.id());
    }

    // ---------- the close of the day ----------

    private record NoClose(long id, String symbol, LocalDate day) {
    }

    /**
     * The closes missing, once they are out: each again in an hour when it did not come. The official one
     * while that day is the newest finished one, and after that the price source's daily close.
     */
    public void fillCloses(Long userId) {
        Instant now = clock.instant();
        var there = now.atZone(NEW_YORK);
        LocalDate over = there.toLocalTime().isBefore(CLOSES_OUT) ? there.toLocalDate().minusDays(1) : there.toLocalDate();
        jdbc.update("""
            UPDATE insider_purchase SET close_not_had = 'No price source had it in the days after.'
            WHERE user_id = ? AND close IS NULL AND close_not_had IS NULL AND session_day < ?
            """, userId, Date.valueOf(over.minusDays(GIVE_UP_ON_A_CLOSE.toDays())));
        List<NoClose> lacking = jdbc.query("""
            SELECT p.id, f.symbol, p.session_day FROM insider_purchase p JOIN insider_filing_seen f ON f.id = p.filing_id
            WHERE p.user_id = ? AND p.close IS NULL AND p.close_not_had IS NULL AND p.session_day <= ?
              AND (p.close_ask_again_at IS NULL OR p.close_ask_again_at <= ?)
            ORDER BY p.session_day, p.id LIMIT 100
            """, (rs, i) -> new NoClose(rs.getLong("id"), rs.getString("symbol"),
                rs.getObject("session_day", LocalDate.class)), userId, Date.valueOf(over), at(now));
        if (lacking.isEmpty()) {
            return;
        }
        // First, or a failure would be asked for again with every refresh.
        jdbc.batchUpdate("UPDATE insider_purchase SET close_ask_again_at = ? WHERE id = ?",
            lacking.stream().map(p -> new Object[] {at(now.plus(OfficialCloseService.AGAIN)), p.id()}).toList());
        try {
            var official = marketData.officialCloses(
                Stream.concat(lacking.stream().map(NoClose::symbol), Stream.of(MARKET)).distinct().toList());
            if (official == null) {
                return;
            }
            Map<String, BigDecimal> closes = official.closes().stream().filter(c -> c.close() != null)
                .collect(Collectors.toMap(OfficialClose::symbol, OfficialClose::close, (a, b) -> a));
            int older = 0;
            for (NoClose p : lacking) {
                if (p.day().equals(official.day())) {
                    closed(p, closes.get(p.symbol()), closes.get(MARKET), "official");
                } else if (p.day().isBefore(official.day()) && older++ < OLDER_CLOSES_PER_RUN) {
                    closed(p, daily(p.symbol(), p.day()), daily(MARKET, p.day()), "daily");
                }
            }
        } catch (MarketDataOff | AiServiceException e) {
            log.warn("closes for the insider record could not be asked for: {}", e.getMessage());
        }
    }

    private BigDecimal daily(String symbol, LocalDate day) {
        // Never one of the second source's requests: those are counted, and are for what is held.
        var answer = marketData.closes(symbol, day, day, false);
        return answer == null || answer.closes() == null ? null : answer.closes().stream()
            .filter(c -> day.equals(c.date())).map(MarketDataClient.WireClose::close).findFirst().orElse(null);
    }

    private void closed(NoClose p, BigDecimal close, BigDecimal spy, String from) {
        if (close != null && spy != null && close.signum() > 0 && spy.signum() > 0) {
            jdbc.update("""
                UPDATE insider_purchase SET close = ?, spy_close = ?, close_from = ?, close_ask_again_at = NULL WHERE id = ?
                """, close, spy, from, p.id());
        }
    }

    private static OffsetDateTime at(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(OffsetDateTime at) {
        return at == null ? null : at.toInstant();
    }
}
