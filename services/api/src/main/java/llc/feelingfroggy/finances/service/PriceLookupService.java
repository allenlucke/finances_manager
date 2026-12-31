package llc.feelingfroggy.finances.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import llc.feelingfroggy.finances.ai.MarketDataClient;
import llc.feelingfroggy.finances.ai.MarketDataClient.QuotesResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Which price source to ask about which symbol, and when (D-18, {@code price_lookup}).
 *
 * <p>The first source answers for every symbol in one request, so it can be asked every five
 * minutes. The second is a free plan: 50 requests an hour, 1,000 a day, one request per symbol.
 * Its prices are daily closes, so asking four times a day is plenty. Six funds are 24 requests a
 * day and never more than 6 in an hour. {@link #PER_HOUR} holds whatever is held: each symbol is
 * asked at most once in any hour, so the symbols asked in the last hour are the requests spent.
 *
 * <p>A crypto pair is the first source's alone. It never goes to the second and never spends one of
 * its requests, and the first source's no about it is the whole answer.
 */
@Service
public class PriceLookupService {

    static final Duration AFTER_CLOSE = Duration.ofHours(6);
    static final Duration AFTER_FAILURE = Duration.ofHours(1);
    /** Pushed forward by every answer, so it passes only if the first source stops answering. */
    static final Duration AFTER_TRADE = Duration.ofDays(7);
    static final int PER_REFRESH = 10;
    static final int PER_HOUR = 40;

    private final MarketDataClient marketData;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public PriceLookupService(MarketDataClient marketData, JdbcTemplate jdbc, Clock clock) {
        this.marketData = marketData;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /**
     * @param ask every symbol worth a request now
     * @param second those of them that may go to the second source if the first has nothing. With
     *     no second source they are the ones the first source's no is taken as final for.
     */
    public record Plan(List<String> ask, List<String> second) {
    }

    /** @param secondAsked whether the second source has ever been sent it */
    private record Known(String outcome, Instant askAgainAt, boolean secondAsked) {
    }

    @Transactional(readOnly = true)
    public Plan plan(Long userId, List<String> symbols) {
        Instant now = Instant.now(clock);
        Map<String, Known> known = new HashMap<>();
        jdbc.query("""
            SELECT s.symbol, p.outcome, p.ask_again_at, p.second_asked_at IS NOT NULL AS second_asked
            FROM price_lookup p JOIN security s ON s.id = p.security_id WHERE p.user_id = ?
            """,
            rs -> {
                known.put(rs.getString("symbol"), new Known(rs.getString("outcome"),
                    rs.getObject("ask_again_at", OffsetDateTime.class).toInstant(),
                    rs.getBoolean("second_asked") || Symbols.crypto(rs.getString("symbol"))));
            },
            userId);
        int allowance = Math.min(PER_REFRESH, leftThisHour(now));

        // A no from the first source alone is not the last word once there is a second one, so
        // adding it takes effect at the next refresh. Asked about only when it could matter.
        boolean secondIsNews = known.values().stream()
            .anyMatch(k -> "none".equals(k.outcome()) && !k.secondAsked())
            && marketData.status().fundSource() != null;

        var ask = new ArrayList<String>();
        var second = new ArrayList<String>();
        for (String symbol : symbols) {
            Known row = known.get(symbol);
            boolean due = row == null || !now.isBefore(row.askAgainAt())
                || (secondIsNews && "none".equals(row.outcome()) && !row.secondAsked());
            boolean settled = row != null && ("close".equals(row.outcome()) || "none".equals(row.outcome()));
            if (!Symbols.askable(symbol) || (settled && !due)) {
                continue;
            }
            ask.add(symbol);
            if (due && !Symbols.crypto(symbol) && second.size() < allowance) {
                second.add(symbol);
            }
        }
        return new Plan(ask, second);
    }

    /**
     * Requests the second source has left this hour, over everything that asks it: these quotes and
     * the past closes ({@code close_backfill}), what a fund is ({@code symbol_profile}) and the index's dividends
     * ({@code index_dividend_lookup}). Every person on this install spends the same token, so the count is not
     * per person.
     */
    int leftThisHour(Instant now) {
        OffsetDateTime since = at(now.minus(Duration.ofHours(1)));
        Integer spent = jdbc.queryForObject("""
            SELECT (SELECT count(*) FROM price_lookup WHERE second_asked_at > ?)
                 + (SELECT count(*) FROM close_backfill WHERE second_asked_at > ?)
                 + (SELECT count(*) FROM symbol_profile WHERE second_asked_at > ?)
                 + (SELECT count(*) FROM index_dividend_lookup WHERE second_asked_at > ?)
            """, Integer.class, since, since, since, since);
        return PER_HOUR - (spent == null ? 0 : spent);
    }

    /**
     * Keeps what one answer said about each symbol. In its own transaction: the requests are spent
     * whether or not the rest of the refresh commits, and a refresh that kept failing afterwards
     * would otherwise ask for the same symbols every five minutes.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void record(Long userId, Plan plan, QuotesResponse response) {
        Instant now = Instant.now(clock);
        var answered = new HashSet<String>();
        for (var quote : response.quotes()) {
            answered.add(quote.symbol());
            if (quote.closeDate() == null) {
                save(userId, quote.symbol(), "trade", null, now.plus(AFTER_TRADE));
            } else {
                save(userId, quote.symbol(), "close", now, now.plus(AFTER_CLOSE));
            }
        }
        var notCarried = new HashSet<>(response.safeNotCarried());
        for (String symbol : notCarried) {
            none(userId, symbol, now, response.secondSource() != null && !Symbols.crypto(symbol));
        }
        if (response.secondSource() != null) {
            for (String symbol : plan.second()) {
                if (!answered.contains(symbol) && !notCarried.contains(symbol)) {
                    failed(userId, symbol, now);
                }
            }
        }
    }

    /** A name no vendor could be asked about is a holding nobody prices, and needs no request. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordUnaskable(Long userId, List<String> symbols) {
        for (String symbol : symbols) {
            if (!Symbols.askable(symbol)) {
                jdbc.update("""
                    INSERT INTO price_lookup (user_id, security_id, outcome, misses, ask_again_at)
                    SELECT user_id, id, 'none', 1, ? FROM security WHERE user_id = ? AND symbol = ?
                    ON CONFLICT (security_id) DO NOTHING
                    """, at(Instant.now(clock)), userId, symbol);
            }
        }
    }

    private void save(Long userId, String symbol, String outcome, Instant secondAskedAt, Instant askAgainAt) {
        jdbc.update("""
            INSERT INTO price_lookup (user_id, security_id, outcome, second_asked_at, ask_again_at)
            SELECT user_id, id, ?, ?, ? FROM security WHERE user_id = ? AND symbol = ?
            ON CONFLICT (security_id) DO UPDATE
            SET outcome = EXCLUDED.outcome, misses = 0, ask_again_at = EXCLUDED.ask_again_at,
                second_asked_at = COALESCE(EXCLUDED.second_asked_at, price_lookup.second_asked_at)
            """, outcome, secondAskedAt == null ? null : at(secondAskedAt), at(askAgainAt), userId, symbol);
    }

    /** A day after the first no, a week after the second, then monthly. */
    private void none(Long userId, String symbol, Instant now, boolean secondAsked) {
        jdbc.update("""
            INSERT INTO price_lookup (user_id, security_id, outcome, misses, second_asked_at, ask_again_at)
            SELECT user_id, id, 'none', 1, ?, ? FROM security WHERE user_id = ? AND symbol = ?
            ON CONFLICT (security_id) DO UPDATE
            SET outcome = 'none', misses = price_lookup.misses + 1,
                second_asked_at = COALESCE(EXCLUDED.second_asked_at, price_lookup.second_asked_at),
                ask_again_at = ?::timestamptz
                    + CASE price_lookup.misses WHEN 0 THEN INTERVAL '1 day'
                                               WHEN 1 THEN INTERVAL '7 days'
                                               ELSE INTERVAL '30 days' END
            """, secondAsked ? at(now) : null, at(now.plus(Duration.ofDays(1))), userId, symbol, at(now));
    }

    /** Could not ask is not a no: what was known before stays known, and it is tried in an hour. */
    private void failed(Long userId, String symbol, Instant now) {
        jdbc.update("""
            INSERT INTO price_lookup (user_id, security_id, outcome, second_asked_at, ask_again_at)
            SELECT user_id, id, 'failed', ?, ? FROM security WHERE user_id = ? AND symbol = ?
            ON CONFLICT (security_id) DO UPDATE
            SET outcome = CASE WHEN price_lookup.outcome IN ('close', 'none') THEN price_lookup.outcome
                               ELSE 'failed' END,
                second_asked_at = EXCLUDED.second_asked_at, ask_again_at = EXCLUDED.ask_again_at
            """, at(now), at(now.plus(AFTER_FAILURE)), userId, symbol);
    }

    private static OffsetDateTime at(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
