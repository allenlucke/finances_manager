package llc.feelingfroggy.finances.service;

import java.sql.Date;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;
import llc.feelingfroggy.finances.ai.AiServiceClient;
import llc.feelingfroggy.finances.ai.MarketDataClient;
import llc.feelingfroggy.finances.ai.MarketDataClient.ClosesResponse;
import llc.feelingfroggy.finances.service.HoldingsWalkService.Need;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Fills in what past days closed at ({@code daily_close}, V26), a few symbols at a time.
 *
 * <p>Runs with a quote refresh, and never inside the request that draws the graph. One symbol is one
 * request to a source however many years it covers, and each is kept as it arrives, so a run that
 * stops part way loses nothing and the next one goes on from there.
 *
 * <p>What is filled in is what the accounts' histories need, and what somebody looking at a symbol
 * asked for ({@code close_request}, V33).
 *
 * <p>"Could not ask" is not an answer about the symbol: it is tried again in an hour, and nothing
 * that was already covered is forgotten.
 */
@Service
public class CloseHistoryService {

    static final int PER_RUN = 5;
    /** Requests an hour kept back from the shared allowance, so today's prices come first. */
    static final int LEFT_FOR_QUOTES = 10;
    /** Past this the rest wait for the next run: a person may be watching this one. */
    private static final Duration LONGEST_RUN = Duration.ofSeconds(15);

    private static final Logger log = LoggerFactory.getLogger(CloseHistoryService.class);

    private final HoldingsWalkService walks;
    private final SecurityNameService names;
    private final PriceLookupService lookups;
    private final MarketDataClient marketData;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate each;
    private final Clock clock;
    /** The timer and a person can both start a run, and two at once would ask for the same symbols. */
    private final ReentrantLock running = new ReentrantLock();

    public CloseHistoryService(HoldingsWalkService walks, SecurityNameService names, PriceLookupService lookups,
                               MarketDataClient marketData, JdbcTemplate jdbc, PlatformTransactionManager transactions, Clock clock) {
        this.walks = walks;
        this.names = names;
        this.lookups = lookups;
        this.marketData = marketData;
        this.jdbc = jdbc;
        this.each = new TransactionTemplate(transactions);
        this.each.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.clock = clock;
    }

    /**
     * @param warnings what could not be asked for, and what the new prices showed to be wrong, in
     *     sentences. A clean no is not one.
     */
    public record Filled(int asked, List<String> warnings) {
    }

    private record State(String outcome, LocalDate from, LocalDate to, boolean gaps, Instant askAgainAt) {
        boolean covers(Need need) {
            return from != null && !from.isAfter(need.from()) && !to.isBefore(need.to());
        }
    }

    public Filled fill(Long userId) {
        if (!running.tryLock()) {
            return new Filled(0, List.of());
        }
        try {
            Filled filled = run(userId);
            // What was said about a name can wait for exactly these prices.
            var warnings = new ArrayList<>(filled.warnings());
            warnings.addAll(names.check(userId));
            return new Filled(filled.asked(), warnings);
        } finally {
            running.unlock();
        }
    }

    private Filled run(Long userId) {
        Instant started = Instant.now(clock);
        long began = System.nanoTime();
        var warnings = new ArrayList<String>();
        int asked = 0;
        boolean secondRefused = false;
        for (Need need : due(userId, started)) {
            if (!Symbols.askable(need.symbol())) {
                each.executeWithoutResult(t -> no(userId, need, "none", null, started));
                continue;
            }
            if (asked == PER_RUN || Duration.ofNanos(System.nanoTime() - began).compareTo(LONGEST_RUN) > 0) {
                break;
            }
            boolean second = !secondRefused && lookups.leftThisHour(started) > LEFT_FOR_QUOTES;
            ClosesResponse answer;
            try {
                answer = marketData.closes(need.symbol(), need.from(), need.to(), second);
            } catch (MarketDataClient.MarketDataOff off) {
                // A state and not a failure: nothing was asked, so there is nothing to remember.
                break;
            } catch (AiServiceClient.AiServiceException e) {
                // The service itself, so the next symbol would fare no better.
                each.executeWithoutResult(t -> failed(userId, need, null, started));
                warnings.add("Past closing prices could not be asked for: " + e.getMessage());
                break;
            }
            asked++;
            Instant spent = answer.secondAsked() ? started : null;
            each.executeWithoutResult(t -> keep(userId, need, answer, spent, started));
            if ("could_not_ask".equals(answer.outcome())) {
                secondRefused |= answer.secondAsked();
                warnings.add("Past closing prices for " + need.symbol() + " will be asked for again: "
                    + answer.detail() + ".");
            }
        }
        if (asked > 0) {
            log.info("close history asked={} could_not_ask={}", asked, warnings.size());
        }
        return new Filled(asked, warnings);
    }

    /**
     * Asks for a security's closes over these days, on top of whatever an account's history needs. No
     * request is made here: the refreshes work through it. Asking again only ever widens it.
     */
    public void want(Long userId, long securityId, LocalDate from, LocalDate to) {
        jdbc.update("""
            INSERT INTO close_request (user_id, security_id, wanted_from, wanted_to) VALUES (?, ?, ?, ?)
            ON CONFLICT (security_id) DO UPDATE
            SET wanted_from = LEAST(close_request.wanted_from, EXCLUDED.wanted_from),
                wanted_to = GREATEST(close_request.wanted_to, EXCLUDED.wanted_to)
            """, userId, securityId, Date.valueOf(from), Date.valueOf(to));
    }

    /** What the accounts' histories need and somebody asked to see, and is not in yet, less what was
     * asked about too recently. */
    private List<Need> due(Long userId, Instant now) {
        Map<Long, Need> needs = walks.walks(userId).stream().flatMap(w -> w.needs().stream())
            .collect(Collectors.toMap(Need::securityId, n -> n, Need::with));
        List<Need> wanted = jdbc.query("""
            SELECT r.security_id, s.symbol, r.wanted_from, r.wanted_to
            FROM close_request r JOIN security s ON s.id = r.security_id WHERE r.user_id = ?
            """, (rs, i) -> new Need(rs.getLong("security_id"), rs.getString("symbol"),
                rs.getObject("wanted_from", LocalDate.class), rs.getObject("wanted_to", LocalDate.class)), userId);
        if (needs.isEmpty() && wanted.isEmpty()) {
            return List.of();
        }
        Map<Long, State> known = new HashMap<>();
        jdbc.query("""
            SELECT security_id, outcome, covered_from, covered_to, cardinality(missing) > 0 AS gaps, ask_again_at
            FROM close_backfill WHERE user_id = ?
            """, rs -> {
                known.put(rs.getLong("security_id"), new State(rs.getString("outcome"),
                    rs.getObject("covered_from", LocalDate.class), rs.getObject("covered_to", LocalDate.class),
                    rs.getBoolean("gaps"), rs.getObject("ask_again_at", OffsetDateTime.class).toInstant()));
            }, userId);
        // An account's history first and by itself: ten years of a share can need the second source
        // where the days it was held did not, and net worth must not wait for that.
        for (Need want : wanted) {
            Need held = needs.get(want.securityId());
            State state = known.get(want.securityId());
            if (held == null) {
                needs.put(want.securityId(), want);
            } else if (state != null && (state.covers(held) || "empty".equals(state.outcome()))) {
                needs.put(want.securityId(), held.with(want));
            }
        }
        return needs.values().stream()
            .filter(need -> {
                State state = known.get(need.securityId());
                if (state == null) {
                    return true;
                }
                boolean found = "found".equals(state.outcome());
                if (found && !state.covers(need)) {
                    // Days nobody has asked about. The wait was for the gaps in the days that were.
                    return true;
                }
                return !(found && !state.gaps()) && !now.isBefore(state.askAgainAt());
            })
            // Over what is covered already as well, so a new answer never covers less than the last.
            .map(need -> {
                State state = known.get(need.securityId());
                return state == null || state.from() == null ? need
                    : need.with(new Need(need.securityId(), need.symbol(), state.from(), state.to()));
            })
            // Never asked before asked and refused, so one that keeps failing cannot hold up the rest.
            .sorted(Comparator.comparing((Need n) -> known.containsKey(n.securityId()))
                .thenComparing(Need::symbol))
            .toList();
    }

    private void keep(Long userId, Need need, ClosesResponse answer, Instant spent, Instant now) {
        for (var close : answer.closes()) {
            jdbc.update("""
                INSERT INTO daily_close (user_id, security_id, close_date, close, split_factor, source, closes_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (security_id, close_date) DO UPDATE
                SET close = EXCLUDED.close, split_factor = EXCLUDED.split_factor, source = EXCLUDED.source,
                    closes_at = EXCLUDED.closes_at
                WHERE (daily_close.close, daily_close.split_factor, daily_close.source, daily_close.closes_at)
                      IS DISTINCT FROM (EXCLUDED.close, EXCLUDED.split_factor, EXCLUDED.source, EXCLUDED.closes_at)
                """, userId, need.securityId(), close.date(), close.close(), close.splitFactor(), close.source(),
                close.closesAt());
        }
        switch (answer.outcome()) {
            case "found" -> found(userId, need, answer.missing(), spent, now);
            case "not_carried" -> no(userId, need, "none", spent, now);
            case "nothing_in_range" -> no(userId, need, "empty", spent, now);
            default -> failed(userId, need, spent, now);
        }
    }

    private void found(Long userId, Need need, List<LocalDate> missing, Instant spent, Instant now) {
        // Yesterday's price may only be late. An old gap is worth another look now and then.
        boolean late = missing.stream().anyMatch(day -> day.isAfter(need.to().minusDays(3)));
        Instant again = now.plus(missing.isEmpty() ? Duration.ofHours(1)
            : late ? Duration.ofHours(12) : Duration.ofDays(30));
        jdbc.update("""
            INSERT INTO close_backfill (user_id, security_id, outcome, covered_from, covered_to, missing,
                                        second_asked_at, ask_again_at)
            VALUES (?, ?, 'found', ?, ?, ?::date[], ?, ?)
            ON CONFLICT (security_id) DO UPDATE
            SET outcome = 'found', covered_from = EXCLUDED.covered_from, covered_to = EXCLUDED.covered_to,
                missing = EXCLUDED.missing, misses = 0, ask_again_at = EXCLUDED.ask_again_at,
                second_asked_at = COALESCE(EXCLUDED.second_asked_at, close_backfill.second_asked_at)
            """, userId, need.securityId(), Date.valueOf(need.from()), Date.valueOf(need.to()),
            missing.stream().map(LocalDate::toString).collect(Collectors.joining(",", "{", "}")),
            at(spent), at(again));
    }

    /** A day after the first no, a week after the second, then monthly, as for a quote. */
    private void no(Long userId, Need need, String outcome, Instant spent, Instant now) {
        jdbc.update("""
            INSERT INTO close_backfill (user_id, security_id, outcome, misses, second_asked_at, ask_again_at)
            VALUES (?, ?, ?, 1, ?, ?)
            ON CONFLICT (security_id) DO UPDATE
            SET outcome = EXCLUDED.outcome, misses = close_backfill.misses + 1,
                second_asked_at = COALESCE(EXCLUDED.second_asked_at, close_backfill.second_asked_at),
                ask_again_at = ?::timestamptz + CASE close_backfill.misses WHEN 0 THEN INTERVAL '1 day'
                                                                          WHEN 1 THEN INTERVAL '7 days'
                                                                          ELSE INTERVAL '30 days' END
            """, userId, need.securityId(), outcome, at(spent), at(now.plus(Duration.ofDays(1))), at(now));
    }

    private void failed(Long userId, Need need, Instant spent, Instant now) {
        jdbc.update("""
            INSERT INTO close_backfill (user_id, security_id, outcome, second_asked_at, ask_again_at)
            VALUES (?, ?, 'failed', ?, ?)
            ON CONFLICT (security_id) DO UPDATE
            SET outcome = CASE WHEN close_backfill.outcome IN ('none', 'empty') THEN close_backfill.outcome
                               ELSE 'failed' END,
                second_asked_at = COALESCE(EXCLUDED.second_asked_at, close_backfill.second_asked_at),
                ask_again_at = EXCLUDED.ask_again_at
            """, userId, need.securityId(), at(spent), at(now.plus(Duration.ofHours(1))));
    }

    private static OffsetDateTime at(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }
}
