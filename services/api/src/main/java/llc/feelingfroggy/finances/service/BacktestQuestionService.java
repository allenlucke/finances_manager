package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import llc.feelingfroggy.finances.domain.BacktestRun;
import llc.feelingfroggy.finances.repo.BacktestRunRepository;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * What has been tested (D-19): every kept backtest, one row per question asked.
 *
 * <p>Read from {@code v_backtest_question}, with no page size. A list of runs with one shows
 * whichever question was put to fifty symbols last, and nothing says the rest is missing.
 */
@Service
public class BacktestQuestionService {

    private final JdbcTemplate jdbc;
    private final BacktestRunRepository runs;
    private final StrategyService strategies;

    public BacktestQuestionService(JdbcTemplate jdbc, BacktestRunRepository runs, StrategyService strategies) {
        this.jdbc = jdbc;
        this.runs = runs;
        this.strategies = strategies;
    }

    /**
     * One question. Counts, medians and trades are over the newest run of each symbol; {@code runs}
     * is every run kept. {@code symbol}, {@code outOfSampleReturnPct} and {@code warnings} belong to
     * one run, so they are null when the question was put to more than one symbol. {@code portfolio}
     * is there only when the one run held many symbols at once: then {@code symbol} is what it is kept
     * under and not what it traded, and "hold" is the whole list held equally, or what {@code against} says.
     */
    public record Question(Long runId, String kind, Map<String, String> params, String timeframe,
                           LocalDate start, LocalDate end, BigDecimal initialCash, BigDecimal slippageBps,
                           BigDecimal commission, BigDecimal outOfSampleFraction, String provider,
                           int symbols, int runs, int madeMoney, int beatHold, BigDecimal medianReturnPct,
                           BigDecimal medianBenchmarkReturnPct, long trades, Instant createdAt,
                           String symbol, BigDecimal outOfSampleReturnPct, List<String> warnings,
                           Portfolio portfolio) {
    }

    /**
     * How many were held out of how many, and what SPY alone returned over the same days. {@code holds}
     * is what the list is made of, as "funds", or null for the default list. {@code held} is what a rule
     * with its own funds holds, as "SPY and BIL", and null for one that ranks a list. {@code against} is
     * what it is compared with, as "SPY alone", and null for all of the list held equally; with SPY alone
     * there is no {@code marketReturnPct}, because it is the hold return. The drops are positive.
     */
    public record Portfolio(int size, int top, String holds, String held, String against, BigDecimal marketReturnPct,
                            BigDecimal maxDrawdownPct, BigDecimal holdMaxDrawdownPct) {
    }

    /** Every question ever kept, the one asked last first. */
    public List<Question> all(Long userId) {
        return jdbc.query("""
            SELECT q.*,
                   (one.study #>> '{portfolio,size}')::int            AS portfolio_size,
                   (one.study #>> '{portfolio,top}')::int             AS portfolio_top,
                   (one.study #>> '{portfolio,holds}')                AS portfolio_holds,
                   (one.study #>> '{portfolio,held}')                 AS portfolio_held,
                   (one.study #>> '{portfolio,against}')              AS portfolio_against,
                   (one.study #>> '{whole,spy_return_pct}')::numeric  AS market_return_pct,
                   (one.study #>> '{whole,max_drawdown_pct}')::numeric           AS portfolio_drop,
                   (one.study #>> '{whole,benchmark_max_drawdown_pct}')::numeric AS portfolio_hold_drop
            FROM v_backtest_question q
            LEFT JOIN LATERAL (SELECT r.result::jsonb -> 'study' AS study FROM backtest_run r
                               WHERE r.id = q.newest_run_id AND q.symbols = 1) one ON true
            WHERE q.user_id = ?
            ORDER BY q.newest_at DESC, q.newest_run_id DESC
            """, (rs, n) -> question(rs), userId);
    }

    /** What one rule did on one symbol, beside holding it. Never one without the other. */
    public record Answer(Long runId, String kind, Map<String, String> params, String timeframe, LocalDate start,
                         LocalDate end, String provider, long trades, BigDecimal returnPct,
                         BigDecimal holdReturnPct, BigDecimal outOfSampleReturnPct, Instant createdAt) {
    }

    /**
     * Everything put to one symbol, its newest run of each question, the last asked first. A portfolio
     * is left out: the symbol it is kept under is not what it traded.
     */
    public List<Answer> on(Long userId, long securityId) {
        return jdbc.query("""
            SELECT r.id, r.kind, r.params, r.timeframe, r.start_date, r.end_date, r.provider, a.trades,
                   a.total_return_pct, a.benchmark_return_pct, r.out_of_sample_return_pct, r.created_at
            FROM v_backtest_answer a JOIN backtest_run r ON r.id = a.run_id
            WHERE a.user_id = ? AND a.security_id = ? AND a.counts
              AND (r.result::jsonb #> '{study,portfolio,size}') IS NULL
            ORDER BY r.created_at DESC, r.id DESC
            """, (rs, n) -> new Answer(rs.getLong("id"), rs.getString("kind"),
                strategies.paramsOf(rs.getString("params")), rs.getString("timeframe"),
                rs.getObject("start_date", LocalDate.class), rs.getObject("end_date", LocalDate.class),
                rs.getString("provider"), rs.getLong("trades"), rs.getBigDecimal("total_return_pct"),
                rs.getBigDecimal("benchmark_return_pct"), rs.getBigDecimal("out_of_sample_return_pct"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant()), userId, securityId);
    }

    /** The newest run of each symbol for the question this run belongs to, by symbol. */
    public List<BacktestRun> runsLike(Long userId, Long runId) {
        var ids = jdbc.queryForList("""
            SELECT a.run_id FROM v_backtest_answer a
            WHERE a.user_id = ? AND a.counts
              AND a.question_id = (SELECT mine.question_id FROM v_backtest_answer mine
                                   WHERE mine.user_id = ? AND mine.run_id = ?)
            """, Long.class, userId, userId, runId);
        if (ids.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "There is no such backtest.");
        }
        return runs.findAllForUser(userId, ids);
    }

    private Question question(ResultSet rs) throws SQLException {
        boolean one = rs.getInt("symbols") == 1;
        String warnings = rs.getString("warnings");
        return new Question(rs.getLong("newest_run_id"), rs.getString("kind"),
            strategies.paramsOf(rs.getString("params")), rs.getString("timeframe"),
            rs.getObject("start_date", LocalDate.class), rs.getObject("end_date", LocalDate.class),
            rs.getBigDecimal("initial_cash"), rs.getBigDecimal("slippage_bps"), rs.getBigDecimal("commission"),
            rs.getBigDecimal("out_of_sample_fraction"), rs.getString("provider"), rs.getInt("symbols"),
            rs.getInt("runs"), rs.getInt("made_money"), rs.getInt("beat_hold"),
            rs.getBigDecimal("median_return_pct"), rs.getBigDecimal("median_benchmark_return_pct"),
            rs.getLong("trades"), rs.getObject("newest_at", OffsetDateTime.class).toInstant(),
            rs.getString("symbol"), rs.getBigDecimal("out_of_sample_return_pct"),
            !one ? null : warnings == null || warnings.isBlank() ? List.of() : List.of(warnings.split("\n")),
            rs.getObject("portfolio_size") == null ? null : new Portfolio(rs.getInt("portfolio_size"),
                rs.getInt("portfolio_top"), rs.getString("portfolio_holds"), rs.getString("portfolio_held"),
                rs.getString("portfolio_against"), rs.getBigDecimal("market_return_pct"),
                rs.getBigDecimal("portfolio_drop"), rs.getBigDecimal("portfolio_hold_drop")));
    }
}
