package llc.feelingfroggy.finances.service;

import java.sql.Date;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import llc.feelingfroggy.finances.ai.AiServiceClient;
import llc.feelingfroggy.finances.ai.MarketDataClient;
import llc.feelingfroggy.finances.ai.MarketDataClient.ResultsFilings;
import llc.feelingfroggy.finances.domain.Dates;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The days companies reported results, back to 2016 (V53, M13d), for {@link EventStudyService} and nothing
 * else. It is history: it is in no brief, on no list of what needs a look and on no symbol's page, and
 * {@link FilingService} neither reads it nor is read by it.
 *
 * <p>A study leaves a request and never fetches. The scheduled run fills in a few after the ordinary look at
 * filings, and a company with a great many filings takes several runs, each going on from the day the last
 * one reached.
 *
 * <p>"The SEC does not list it" and "it reported none" are answers. "Could not ask" is not one: what is kept
 * stands, and it is tried again in an hour.
 */
@Service
public class ResultsHistoryService {

    /** About where the closing prices to measure them with begin. */
    static final LocalDate FROM = LocalDate.of(2016, 1, 1);
    static final int PER_RUN = 2;

    private static final Logger log = LoggerFactory.getLogger(ResultsHistoryService.class);
    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");

    private final SymbolService symbols;
    private final MarketDataClient marketData;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final TransactionTemplate each;

    public ResultsHistoryService(SymbolService symbols, MarketDataClient marketData, JdbcTemplate jdbc, Clock clock,
                                 PlatformTransactionManager transactions) {
        this.symbols = symbols;
        this.marketData = marketData;
        this.jdbc = jdbc;
        this.clock = clock;
        this.each = new TransactionTemplate(transactions);
    }

    /** How a company's results days stand. */
    enum Standing { IN, NONE, NOT_LISTED, WAITING, COULD_NOT_ASK, NOT_FOLLOWED, NOT_A_COMPANY }

    /**
     * @param first the first results day the SEC lists; null unless {@code standing} is {@code IN}
     * @param failure why it could not be asked, with when it is tried again; null unless it could not
     */
    record Older(String symbol, Standing standing, LocalDate first, String failure) {

        /** Whether another run of the study may have more in it. */
        boolean coming() {
            return standing == Standing.WAITING || standing == Standing.COULD_NOT_ASK;
        }
    }

    // ---------- asking for it ----------

    /** Leaves a request for each that has no answer yet, and says how each stands. Nothing is fetched. */
    List<Older> want(Long userId, Collection<String> names) {
        return names.stream().map(symbol -> want(userId, symbol)).toList();
    }

    private Older want(Long userId, String symbol) {
        Long id = symbols.find(userId, symbol).map(s -> s.getId()).orElse(null);
        // What was answered stands, whether or not the share is still held or watched.
        boolean settled = id != null && !jdbc.queryForList(
            "SELECT 1 FROM results_history WHERE security_id = ? AND outcome IS NOT NULL", Integer.class, id).isEmpty();
        if (settled) {
            return standing(symbol, id);
        }
        // The ordinary look at filings asks about the same ones and no others.
        String kind = id == null ? null : jdbc.queryForList(
            "SELECT kind FROM v_followed_security WHERE user_id = ? AND security_id = ?", String.class, userId, id)
            .stream().findFirst().orElse(null);
        if (kind == null) {
            return new Older(symbol, Standing.NOT_FOLLOWED, null, null);
        }
        if (!FilingService.asksAbout(symbol, kind)) {
            return new Older(symbol, Standing.NOT_A_COMPANY, null, null);
        }
        jdbc.update("""
            INSERT INTO results_history (user_id, security_id, wanted_from) VALUES (?, ?, ?)
            ON CONFLICT (security_id) DO NOTHING
            """, userId, id, Date.valueOf(FROM));
        return standing(symbol, id);
    }

    private Older standing(String symbol, Long id) {
        return jdbc.queryForObject("""
            SELECT outcome, failure, ask_again_at,
                   (SELECT min(filed_on) FROM results_filing f WHERE f.security_id = h.security_id) AS first
            FROM results_history h WHERE security_id = ?
            """, (rs, i) -> {
                String outcome = rs.getString("outcome");
                String failure = rs.getString("failure");
                if (outcome != null) {
                    return switch (outcome) {
                        case "found" -> new Older(symbol, Standing.IN, rs.getObject("first", LocalDate.class), null);
                        case "nothing_in_range" -> new Older(symbol, Standing.NONE, null, null);
                        default -> new Older(symbol, Standing.NOT_LISTED, null, null);
                    };
                }
                return failure == null ? new Older(symbol, Standing.WAITING, null, null)
                    : new Older(symbol, Standing.COULD_NOT_ASK, null, failure + " It is tried again after "
                        + Dates.moment(rs.getObject("ask_again_at", OffsetDateTime.class).toInstant(), clock.getZone())
                        + ".");
            }, id);
    }

    /** Why nothing can be asked for at all, in a sentence, or null. Asked of the service on this machine. */
    String off() {
        var status = marketData.status();
        return status == null ? null : status.filingsOff();
    }

    // ---------- filling it in ----------

    private record Due(long securityId, String symbol, LocalDate from, LocalDate reached) {
    }

    /** @return how many companies were asked about */
    public int fill(Long userId) {
        Instant now = Instant.now(clock);
        int asked = 0;
        for (Due due : due(userId, now)) {
            LocalDate until = due.reached() == null ? now.atZone(NEW_YORK).toLocalDate() : due.reached().minusDays(1);
            ResultsFilings answer;
            try {
                answer = marketData.resultsFilings(due.symbol(), due.from(), until);
            } catch (MarketDataClient.MarketDataOff off) {
                // A state and not a failure: nothing was asked, so there is nothing to remember.
                break;
            } catch (AiServiceClient.AiServiceException e) {
                // Remembered, unlike the ordinary look: one that always takes too long must not be first for good.
                log.warn("results days could not be asked for: {}", e.getMessage());
                failed(due, "The part of this app that reads filings did not answer.", now);
                break;
            }
            if (answer == null) {
                break;
            }
            asked++;
            if ("could_not_ask".equals(answer.outcome())) {
                log.warn("results days: {}", answer.detail());
                failed(due, FilingService.sentence(answer.detail()), now);
                break;
            }
            each.executeWithoutResult(t -> keep(userId, due, answer, now));
        }
        if (asked > 0) {
            log.info("results days asked={}", asked);
        }
        return asked;
    }

    /** Never asked first, then the one asked longest ago. A ticker the SEC did not list may be one next month. */
    private List<Due> due(Long userId, Instant now) {
        var out = new ArrayList<Due>();
        jdbc.query("""
            SELECT h.security_id, f.symbol, f.kind, h.wanted_from, h.covered_from
            FROM results_history h JOIN v_followed_security f ON f.security_id = h.security_id
            WHERE h.user_id = ? AND (h.outcome IS NULL OR h.outcome = 'not_carried')
              AND (h.ask_again_at IS NULL OR h.ask_again_at <= ?)
            ORDER BY h.last_asked_at NULLS FIRST, f.symbol
            """, rs -> {
                if (out.size() < PER_RUN && FilingService.asksAbout(rs.getString("symbol"), rs.getString("kind"))) {
                    out.add(new Due(rs.getLong("security_id"), rs.getString("symbol"),
                        rs.getObject("wanted_from", LocalDate.class), rs.getObject("covered_from", LocalDate.class)));
                }
            }, userId, at(now));
        return out;
    }

    private void keep(Long userId, Due due, ResultsFilings answer, Instant now) {
        boolean listed = !"not_carried".equals(answer.outcome());
        if (listed) {
            jdbc.batchUpdate("""
                INSERT INTO results_filing (user_id, security_id, accession_number, filed_on, accepted_at)
                VALUES (?, ?, ?, ?, ?) ON CONFLICT (security_id, accession_number) DO NOTHING
                """, answer.safeFilings().stream().map(f -> new Object[] {userId, due.securityId(), f.accessionNumber(),
                    Date.valueOf(f.filedOn()), f.acceptedAt() == null ? null : at(f.acceptedAt())}).toList());
        }
        boolean whole = !listed || !answer.since().isAfter(due.from());
        boolean any = !jdbc.queryForList("SELECT 1 FROM results_filing WHERE security_id = ? LIMIT 1", Integer.class,
            due.securityId()).isEmpty();
        String outcome = !whole ? null : !listed ? "not_carried" : any ? "found" : "nothing_in_range";
        jdbc.update("""
            UPDATE results_history SET outcome = ?, answered_at = ?, covered_from = ?, failure = NULL,
                                       last_asked_at = ?, ask_again_at = ?
            WHERE security_id = ?
            """, outcome, whole ? at(now) : null, listed ? Date.valueOf(answer.since()) : null, at(now),
            at(listed ? now : now.plus(FilingService.AFTER_NO)), due.securityId());
    }

    private void failed(Due due, String why, Instant now) {
        jdbc.update("""
            UPDATE results_history SET failure = ?, last_asked_at = ?, ask_again_at = ? WHERE security_id = ?
            """, why, at(now), at(now.plus(FilingService.AGAIN)), due.securityId());
    }

    private static OffsetDateTime at(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
