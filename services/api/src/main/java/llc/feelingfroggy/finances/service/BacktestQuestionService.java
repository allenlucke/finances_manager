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
     * one run, so they are null when the question was put to more than one symbol.
     */
    public record Question(Long runId, String kind, Map<String, String> params, String timeframe,
                           LocalDate start, LocalDate end, BigDecimal initialCash, BigDecimal slippageBps,
                           BigDecimal commission, BigDecimal outOfSampleFraction, String provider,
                           int symbols, int runs, int madeMoney, int beatHold, BigDecimal medianReturnPct,
                           BigDecimal medianBenchmarkReturnPct, long trades, Instant createdAt,
                           String symbol, BigDecimal outOfSampleReturnPct, List<String> warnings) {
    }

    /** Every question ever kept, the one asked last first. */
    public List<Question> all(Long userId) {
        return jdbc.query("""
            SELECT * FROM v_backtest_question
            WHERE user_id = ?
            ORDER BY newest_at DESC, newest_run_id DESC
            """, (rs, n) -> question(rs), userId);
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
            !one ? null : warnings == null || warnings.isBlank() ? List.of() : List.of(warnings.split("\n")));
    }
}
