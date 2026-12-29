package llc.feelingfroggy.finances.service;

import java.sql.Date;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import llc.feelingfroggy.finances.ai.AiServiceClient.AiServiceException;
import llc.feelingfroggy.finances.ai.MarketDataClient;
import llc.feelingfroggy.finances.ai.MarketDataClient.MarketDataOff;
import llc.feelingfroggy.finances.ai.MarketDataClient.QuotesResponse;
import llc.feelingfroggy.finances.domain.Dates;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * What each share officially closed at, once its day is over (V45, D-18).
 *
 * <p>Runs on the quote refresh and asks only for what it lacks: each share once for a day, all in one
 * request to the first source, and again in an hour for what did not come. The second source, whose
 * requests are counted, is never asked. Nothing here touches {@code quote}, so an alert still reads the last
 * trade; {@code v_latest_quote} decides which of the two is shown.
 *
 * <p>Not getting a close says nothing about the share. Its last trade stays, with its time.
 */
@Service
public class OfficialCloseService {

    private static final Logger log = LoggerFactory.getLogger(OfficialCloseService.class);
    static final Duration AGAIN = Duration.ofHours(1);

    private final MarketDataClient marketData;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final TransactionTemplate apart;

    public OfficialCloseService(MarketDataClient marketData, JdbcTemplate jdbc, Clock clock,
                                org.springframework.transaction.PlatformTransactionManager transactions) {
        this.marketData = marketData;
        this.jdbc = jdbc;
        this.clock = clock;
        this.apart = new TransactionTemplate(transactions);
        this.apart.setPropagationBehavior(Propagation.REQUIRES_NEW.value());
    }

    /** Fills in the closes missing for the shares these quotes are trades of. Returns what to tell the person. */
    public List<String> fill(Long userId, QuotesResponse quotes) {
        if (quotes.closedDay() == null) {
            return List.of();
        }
        var trades = quotes.quotes().stream()
            .filter(q -> q.closeDate() == null && !Symbols.crypto(q.symbol()))
            .map(MarketDataClient.WireQuote::symbol).toArray(String[]::new);
        Instant now = Instant.now(clock);
        Date day = Date.valueOf(quotes.closedDay());
        var lacking = jdbc.queryForList("""
            SELECT s.symbol FROM security s JOIN price_lookup p ON p.security_id = s.id
            WHERE s.user_id = ? AND s.symbol = ANY (?)
              AND (p.official_asked_at IS NULL OR p.official_asked_at <= ? OR p.official_asked_for < ?)
              AND NOT EXISTS (SELECT 1 FROM official_close c WHERE c.security_id = s.id AND c.close_date >= ?)
            ORDER BY s.symbol
            """, String.class, userId, trades, now.minus(AGAIN).atOffset(ZoneOffset.UTC), day, day);
        if (lacking.isEmpty()) {
            return List.of();
        }
        // Kept whatever happens to the rest of the refresh, or a failure would be asked for every five minutes.
        apart.executeWithoutResult(t -> jdbc.update("""
            UPDATE price_lookup p SET official_asked_at = ?, official_asked_for = ? FROM security s
            WHERE s.id = p.security_id AND s.user_id = ? AND s.symbol = ANY (?)
            """, now.atOffset(ZoneOffset.UTC), day, userId, lacking.toArray(String[]::new)));
        MarketDataClient.OfficialCloses found;
        try {
            found = marketData.officialCloses(lacking);
        } catch (AiServiceException | MarketDataOff e) {
            log.warn("official closes could not be asked for: {}", e.getMessage());
            return List.of("The official closes of " + Dates.date(quotes.closedDay())
                + " could not be asked for, so last trades are shown. They are asked for again in an hour. "
                + e.getMessage());
        }
        if (found == null) {
            return List.of();
        }
        int kept = 0;
        for (var c : found.closes()) {
            if (c.close() != null && c.close().signum() > 0) {
                kept += jdbc.update("""
                    INSERT INTO official_close (user_id, security_id, close_date, as_of, price, previous_close, source)
                    SELECT user_id, id, ?, ?, ?, ?, ? FROM security WHERE user_id = ? AND symbol = ?
                    ON CONFLICT (security_id, close_date) DO NOTHING
                    """, Date.valueOf(found.day()), found.asOf().atOffset(ZoneOffset.UTC), c.close(), c.previousClose(),
                    c.source(), userId, c.symbol());
            }
        }
        // Counts only, as for quotes.
        log.info("official closes asked={} kept={}", lacking.size(), kept);
        return found.warnings() == null ? List.of() : new ArrayList<>(found.warnings());
    }
}
