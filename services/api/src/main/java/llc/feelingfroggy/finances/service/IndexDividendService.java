package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import llc.feelingfroggy.finances.ai.AiServiceClient;
import llc.feelingfroggy.finances.ai.MarketDataClient;
import llc.feelingfroggy.finances.ai.MarketDataClient.Dividend;
import llc.feelingfroggy.finances.ai.MarketDataClient.SymbolActions;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * What SPY paid out ({@code index_dividend}, V56), for {@link PerformanceService}. Read with a price refresh
 * and never by the request that draws the screen, which only leaves the days it needs.
 *
 * <p>A list with a dividend missing looks like any other list, and would make the index look worse than it
 * did. The first source does not say how far back it goes, and leaves out what it has not processed. But SPY
 * pays every quarter, and a buyer stops getting it on the third Friday of March, June, September and
 * December. So the list is held against those days, and it is good only for the stretch in which each of
 * them has one. When the first source's has a hole, the second is asked for the whole list instead.
 */
@Service
public class IndexDividendService {

    /** How far from the third Friday a quarter's day can be: a holiday moves it by one. */
    private static final int NEAR = 7;

    private final PriceLookupService lookups;
    private final MarketDataClient marketData;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final Clock clock;

    public IndexDividendService(PriceLookupService lookups, MarketDataClient marketData, JdbcTemplate jdbc,
                                PlatformTransactionManager transactions, Clock clock) {
        this.lookups = lookups;
        this.marketData = marketData;
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactions);
        this.clock = clock;
    }

    /**
     * What is kept.
     *
     * @param from the first day the list is good for, and {@code to} the last; both null when it is good for none
     * @param toCome days further back have been wanted since it was last asked for
     * @param failure why there is no newer answer; null when there is nothing to say
     */
    record Kept(NavigableMap<LocalDate, BigDecimal> paid, LocalDate from, LocalDate to, String failure,
                Instant askAgainAt, boolean toCome, boolean madeUp) {
    }

    private record Covered(LocalDate from, LocalDate to) {
        boolean all(LocalDate since, LocalDate today) {
            return from != null && !from.isAfter(since) && !to.isBefore(today);
        }

        /** Reaching a later day counts first, then an earlier one. */
        boolean betterThan(Covered other) {
            return from != null && (other.from == null || to.isAfter(other.to)
                || to.equals(other.to) && from.isBefore(other.from));
        }
    }

    /** Leaves a request for the days from {@code from} on. Nothing is fetched here. */
    void want(Long userId, long securityId, LocalDate from) {
        jdbc.update("""
            INSERT INTO index_dividend_lookup (user_id, security_id, wanted_from) VALUES (?, ?, ?)
            ON CONFLICT (security_id) DO UPDATE SET wanted_from = EXCLUDED.wanted_from
            WHERE EXCLUDED.wanted_from < index_dividend_lookup.wanted_from
            """, userId, securityId, Date.valueOf(from));
    }

    Kept kept(long securityId) {
        var paid = new TreeMap<LocalDate, BigDecimal>();
        var sources = new ArrayList<String>();
        jdbc.query("SELECT ex_date, amount, source FROM index_dividend WHERE security_id = ?", rs -> {
            paid.put(rs.getObject("ex_date", LocalDate.class), rs.getBigDecimal("amount"));
            sources.add(rs.getString("source"));
        }, securityId);
        return jdbc.query("""
            SELECT covered_from, covered_to, failure, ask_again_at,
                   asked_from IS NULL OR wanted_from < asked_from AS to_come FROM index_dividend_lookup WHERE security_id = ?
            """, (rs, i) -> new Kept(paid, rs.getObject("covered_from", LocalDate.class),
                rs.getObject("covered_to", LocalDate.class), rs.getString("failure"),
                instant(rs.getObject("ask_again_at", OffsetDateTime.class)), rs.getBoolean("to_come"), sources.contains("fake")), securityId)
            .stream().findFirst().orElse(new Kept(paid, null, null, null, null, true, false));
    }

    /**
     * Reads the list when it is asked for and due, which is once a day.
     *
     * @return what could not be asked, in a sentence; usually empty
     */
    public List<String> fill(Long userId) {
        Instant now = Instant.now(clock);
        record Due(long securityId, String symbol, LocalDate from) {
        }
        Due due = jdbc.query("""
            SELECT l.security_id, s.symbol, l.wanted_from
            FROM index_dividend_lookup l JOIN security s ON s.id = l.security_id
            WHERE l.user_id = ? AND (l.ask_again_at IS NULL OR l.ask_again_at <= ?
                                     OR (l.wanted_from < l.asked_from AND l.failure IS NULL))
            """, (rs, i) -> new Due(rs.getLong("security_id"), rs.getString("symbol"),
                rs.getObject("wanted_from", LocalDate.class)), userId, at(now)).stream().findFirst().orElse(null);
        if (due == null) {
            return List.of();
        }
        LocalDate today = now.atZone(SessionReturns.NEW_YORK).toLocalDate();
        SymbolActions answer;
        Covered covered;
        Instant spent = null;
        try {
            answer = marketData.dividends(due.symbol(), due.from(), false);
            covered = covered(answer, due.from(), today);
            if (!covered.all(due.from(), today)
                    && lookups.leftThisHour(now) > CloseHistoryService.LEFT_FOR_QUOTES) {
                SymbolActions other = marketData.dividends(due.symbol(), due.from(), true);
                spent = other.secondAsked() ? now : null;
                Covered whole = covered(other, due.from(), today);
                if (whole.betterThan(covered)) {
                    answer = other;
                    covered = whole;
                }
            }
        } catch (MarketDataClient.MarketDataOff off) {
            // A state and not a failure: nothing was asked, so there is nothing to remember.
            return List.of();
        } catch (AiServiceClient.AiServiceException e) {
            return List.of(failed(due.securityId(), e.getMessage(), null, now));
        }
        if (!"found".equals(answer.outcome())) {
            return List.of(failed(due.securityId(), answer.detail() == null
                ? "No source here has them." : answer.detail(), spent, now));
        }
        SymbolActions list = answer;
        Covered days = covered;
        Instant second = spent;
        transaction.executeWithoutResult(t -> keep(userId, due.securityId(), due.from(), list, days, second, now, today));
        return List.of();
    }

    private void keep(Long userId, long securityId, LocalDate from, SymbolActions list, Covered covered, Instant spent,
                      Instant now, LocalDate today) {
        // One list, whole, in place of the last: two sources can put one dividend on two days.
        jdbc.update("DELETE FROM index_dividend WHERE security_id = ?", securityId);
        byDay(list, today).forEach((day, amount) -> jdbc.update("""
            INSERT INTO index_dividend (user_id, security_id, ex_date, amount, source) VALUES (?, ?, ?, ?, ?)
            """, userId, securityId, Date.valueOf(day), amount, list.source()));
        jdbc.update("""
            UPDATE index_dividend_lookup
            SET asked_from = ?, covered_from = ?, covered_to = ?, failure = NULL, ask_again_at = ?,
                second_asked_at = COALESCE(?, second_asked_at)
            WHERE security_id = ?
            """, Date.valueOf(from), covered.from() == null ? null : Date.valueOf(covered.from()),
            covered.to() == null ? null : Date.valueOf(covered.to()),
            // The next day in New York, or sooner while a quarter is missing.
            at(covered.all(from, today) ? today.plusDays(1).atStartOfDay(SessionReturns.NEW_YORK).toInstant()
                : now.plus(Duration.ofHours(6))), at(spent), securityId);
    }

    private String failed(long securityId, String why, Instant spent, Instant now) {
        String said = why == null || why.isBlank() ? "The source could not be asked." : why.strip();
        jdbc.update("""
            UPDATE index_dividend_lookup SET failure = ?, ask_again_at = ?, second_asked_at = COALESCE(?, second_asked_at)
            WHERE security_id = ?
            """, said.endsWith(".") ? said : said + ".", at(now.plus(Duration.ofHours(1))), at(spent), securityId);
        return "The dividends of the S&P 500 fund will be asked for again: " + said + (said.endsWith(".") ? "" : ".");
    }

    /** What went ex by today. The same one listed twice is one; a regular one and a special one are two. */
    private static TreeMap<LocalDate, BigDecimal> byDay(SymbolActions list, LocalDate today) {
        record One(LocalDate day, BigDecimal amount) {
        }
        return list.dividends().stream().filter(d -> !d.exDate().isAfter(today))
            .map((Dividend d) -> new One(d.exDate(), d.amount().stripTrailingZeros())).distinct()
            .collect(Collectors.toMap(One::day, One::amount, BigDecimal::add, TreeMap::new));
    }

    /** The newest stretch of days in which every quarter has its dividend. */
    private static Covered covered(SymbolActions list, LocalDate since, LocalDate today) {
        if (!"found".equals(list.outcome())) {
            return new Covered(null, null);
        }
        var paid = byDay(list, today);
        // Newest first, those whose day has come.
        List<LocalDate> quarters = Stream.iterate(since.withDayOfMonth(1), d -> !d.isAfter(today), d -> d.plusMonths(1))
            .filter(d -> d.getMonthValue() % 3 == 0)
            .map(d -> d.with(TemporalAdjusters.dayOfWeekInMonth(3, DayOfWeek.FRIDAY)))
            .filter(d -> !d.isBefore(since) && !d.isAfter(today)).sorted(Comparator.reverseOrder()).toList();
        LocalDate to = today;
        for (LocalDate quarter : quarters) {
            if (!paid.subMap(quarter.minusDays(NEAR), true, quarter.plusDays(NEAR), true).isEmpty()) {
                continue;
            }
            if (to.equals(today) && quarters.stream().noneMatch(q -> q.isAfter(quarter)
                    && !paid.subMap(q.minusDays(NEAR), true, q.plusDays(NEAR), true).isEmpty())) {
                // The newest is not listed yet, so the list is good until just before it.
                to = quarter.minusDays(NEAR + 1L);
                continue;
            }
            return new Covered(quarter.plusDays(NEAR + 1L), to);
        }
        return to.isBefore(since) ? new Covered(null, null) : new Covered(since, to);
    }

    private static OffsetDateTime at(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }
}
