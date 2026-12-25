package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.stream.StreamSupport;
import llc.feelingfroggy.finances.ai.BacktestClient;
import llc.feelingfroggy.finances.ai.BrokerClient;
import llc.feelingfroggy.finances.ai.MarketDataClient;
import llc.feelingfroggy.finances.service.Notifier;
import llc.feelingfroggy.finances.support.ApiClient;
import llc.feelingfroggy.finances.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;

/**
 * What has been tested (D-19), against figures worked out by hand. The mocks and properties are
 * {@link StrategyTest}'s, so no new Spring context is made; nothing here calls them.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"finances.trading.enabled=true", "finances.trading.daily-notional-cap=100000.00"})
@DisplayName("What has been tested")
class BacktestQuestionTest extends PostgresIntegrationTest {

    private static final String QUESTIONS = "/api/v1/backtests/questions";
    private static final String FAST_5 = "{\"fast\":\"5\",\"slow\":\"20\"}";
    private static final String FAST_10 = "{\"fast\":\"10\",\"slow\":\"20\"}";

    @Autowired private JdbcTemplate jdbc;
    @MockitoBean private BacktestClient backtests;
    @MockitoBean private BrokerClient broker;
    @MockitoBean private MarketDataClient marketData;
    @MockitoBean private Notifier notifier;
    @LocalServerPort private int port;

    private ApiClient api;
    private long owner;

    @BeforeEach
    void setUp() {
        cleanDatabase(jdbc);
        api = new ApiClient(port);
        api.primeCsrf();
        api.postJson("/api/v1/setup", Map.of("email", "owner@finances.invalid",
            "displayName", "Owner", "password", "a-long-enough-passphrase"));
        api.login("owner@finances.invalid", "a-long-enough-passphrase");
        owner = jdbc.queryForObject("SELECT id FROM app_user", Long.class);
    }

    /** {@code minute} is when it was run: a later one is newer. */
    private long run(long user, String symbol, String params, String provider, int minute, int trades,
                     String strategy, String hold) {
        jdbc.update("INSERT INTO security (user_id, symbol, security_type) VALUES (?, ?, 'unknown') "
            + "ON CONFLICT (user_id, symbol) DO NOTHING", user, symbol);
        return jdbc.queryForObject("""
            INSERT INTO backtest_run (user_id, kind, params, security_id, timeframe, start_date, end_date,
                initial_cash, slippage_bps, commission, out_of_sample_fraction, provider, bars, trades,
                day_trades, total_return_pct, benchmark_return_pct, max_drawdown_pct, final_equity,
                out_of_sample_return_pct, warnings, result, created_at)
            VALUES (?, 'sma_cross', ?, (SELECT id FROM security WHERE user_id = ? AND symbol = ?), '1Day',
                '2016-01-04', '2026-12-23', 10000, 5, 0, 0.30, ?, 2700, ?, 0, ?, ?, 1.00, 10000, -1.80,
                E'Doubt one.\\nDoubt two.', '{}', ?)
            RETURNING id
            """, Long.class, user, params, user, symbol, provider, trades, new BigDecimal(strategy),
            new BigDecimal(hold), OffsetDateTime.parse("2026-12-24T10:00:00Z").plusMinutes(minute));
    }

    private long run(String symbol, String params, int minute, int trades, String strategy, String hold) {
        return run(owner, symbol, params, "alpaca", minute, trades, strategy, hold);
    }

    private static BigDecimal number(JsonNode node, String field) {
        return new BigDecimal(node.get(field).asString());
    }

    private static List<String> symbols(JsonNode runs) {
        return StreamSupport.stream(runs.spliterator(), false).map(r -> r.get("symbol").asString()).toList();
    }

    @Test
    @DisplayName("a symbol asked twice counts once, by its newest run, and the medians are the middle of the rest")
    void newestRunOfEachSymbol() {
        // Superseded: made money and beat hold, with 99 trades. None of it may count.
        run("AAPL", FAST_5, 0, 99, "500.00", "1.00");
        run("MSFT", FAST_5, 1, 10, "12.00", "10.00");
        run("SPY", FAST_5, 2, 20, "4.01", "30.00");
        run("QQQ", FAST_5, 3, 30, "-8.00", "20.01");
        long newest = run("AAPL", FAST_5, 4, 40, "-2.00", "50.00");

        var rows = api.get(QUESTIONS).json();

        assertThat(rows).hasSize(1);
        var q = rows.get(0);
        assertThat(q.get("runId").asLong()).isEqualTo(newest);
        assertThat(q.get("createdAt").asString()).startsWith("2026-12-24T10:04:00");
        assertThat(q.get("symbols").asInt()).isEqualTo(4);
        assertThat(q.get("runs").asInt()).isEqualTo(5);
        // MSFT and SPY.
        assertThat(q.get("madeMoney").asInt()).isEqualTo(2);
        // MSFT alone: 12.00 against 10.00.
        assertThat(q.get("beatHold").asInt()).isEqualTo(1);
        // -8.00, -2.00, 4.01, 12.00: halfway from -2.00 to 4.01 is 1.005, kept to two places.
        assertThat(number(q, "medianReturnPct")).isEqualByComparingTo("1.01");
        // 10.00, 20.01, 30.00, 50.00: halfway from 20.01 to 30.00 is 25.005.
        assertThat(number(q, "medianBenchmarkReturnPct")).isEqualByComparingTo("25.01");
        // 10 + 20 + 30 + 40
        assertThat(q.get("trades").asInt()).isEqualTo(100);
        assertThat(q.get("params").get("fast").asString()).isEqualTo("5");
        assertThat(q.get("start").asString()).isEqualTo("2016-01-04");
        // These belong to one run, and this is four symbols.
        assertThat(q.get("symbol").isNull()).isTrue();
        assertThat(q.get("outOfSampleReturnPct").isNull()).isTrue();
        assertThat(q.get("warnings").isNull()).isTrue();
    }

    @Test
    @DisplayName("an odd number of symbols has a middle one, and matching buy and hold is not beating it")
    void middleOfThree() {
        run("AAPL", FAST_5, 0, 1, "7.00", "7.00");
        run("MSFT", FAST_5, 1, 1, "0.00", "-3.00");
        run("SPY", FAST_5, 2, 1, "90.00", "100.00");

        var q = api.get(QUESTIONS).json().get(0);

        assertThat(number(q, "medianReturnPct")).isEqualByComparingTo("7.00");
        assertThat(number(q, "medianBenchmarkReturnPct")).isEqualByComparingTo("7.00");
        // MSFT made nothing, which beat a loss and is not making money.
        assertThat(q.get("madeMoney").asInt()).isEqualTo(2);
        assertThat(q.get("beatHold").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("other settings are another question; the same settings in another order are not")
    void settingsKeptApart() {
        long five = run("AAPL", FAST_5, 0, 1, "1.00", "2.00");
        run("MSFT", "{\"slow\":\"20\", \"fast\":\"5\"}", 1, 1, "3.00", "2.00");
        long ten = run("AAPL", FAST_10, 2, 7, "9.00", "2.00");

        var rows = api.get(QUESTIONS).json();

        assertThat(rows).hasSize(2);
        // The newest first, and one symbol keeps its run's own figures.
        assertThat(rows.get(0).get("runId").asLong()).isEqualTo(ten);
        assertThat(rows.get(0).get("symbol").asString()).isEqualTo("AAPL");
        assertThat(number(rows.get(0), "medianReturnPct")).isEqualByComparingTo("9.00");
        assertThat(number(rows.get(0), "outOfSampleReturnPct")).isEqualByComparingTo("-1.80");
        assertThat(rows.get(0).get("warnings")).hasSize(2);
        assertThat(rows.get(1).get("symbols").asInt()).isEqualTo(2);
        assertThat(symbols(api.get(QUESTIONS + "/" + five + "/runs").json())).containsExactly("AAPL", "MSFT");
    }

    @Test
    @DisplayName("a run on fake bars never stands in for a real one, however new it is")
    void fakeBarsKeptApart() {
        run("AAPL", FAST_5, 0, 1, "1.00", "2.00");
        run(owner, "AAPL", FAST_5, "fake", 1, 1, "900.00", "2.00");

        var rows = api.get(QUESTIONS).json();

        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).get("provider").asString()).isEqualTo("fake");
        assertThat(number(rows.get(1), "medianReturnPct")).isEqualByComparingTo("1.00");
    }

    @Test
    @DisplayName("sixty newer runs of one question do not hide the one before it, and all sixty count")
    void nothingIsCutOff() {
        run("SPY", FAST_10, 0, 1, "1.00", "2.00");
        for (int i = 1; i <= 60; i++) {
            run("T" + i, FAST_5, i, 1, i + ".00", "30.00");
        }
        // The list of runs, for contrast: its page holds one question only.
        assertThat(symbols(api.get("/api/v1/backtests").json())).hasSize(50).doesNotContain("SPY");

        var rows = api.get(QUESTIONS).json();

        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).get("symbols").asInt()).isEqualTo(60);
        assertThat(rows.get(0).get("madeMoney").asInt()).isEqualTo(60);
        // 31 to 60.
        assertThat(rows.get(0).get("beatHold").asInt()).isEqualTo(30);
        assertThat(number(rows.get(0), "medianReturnPct")).isEqualByComparingTo("30.50");
        assertThat(rows.get(1).get("symbol").asString()).isEqualTo("SPY");
        assertThat(api.get(QUESTIONS + "/" + rows.get(0).get("runId").asLong() + "/runs").json()).hasSize(60);
    }

    @Test
    @DisplayName("the runs of a question are the newest of each symbol, reached from any run of it")
    void runsOfOneQuestion() {
        long old = run("MSFT", FAST_5, 0, 1, "500.00", "1.00");
        long aapl = run("AAPL", FAST_5, 1, 1, "3.00", "4.00");
        long msft = run("MSFT", FAST_5, 2, 1, "5.00", "6.00");
        run("SPY", FAST_10, 3, 1, "1.00", "2.00");

        // Asked by the superseded run, which is not in the answer.
        var runs = api.get(QUESTIONS + "/" + old + "/runs").json();

        assertThat(symbols(runs)).containsExactly("AAPL", "MSFT");
        assertThat(runs.get(0).get("id").asLong()).isEqualTo(aapl);
        assertThat(runs.get(1).get("id").asLong()).isEqualTo(msft);
        assertThat(number(runs.get(1), "totalReturnPct")).isEqualByComparingTo("5.00");
        assertThat(runs.get(1).get("result").isNull()).isTrue();
    }

    @Test
    @DisplayName("nothing kept is an empty list, and a run that is not there is a 404 with a sentence")
    void nothingThere() {
        assertThat(api.get(QUESTIONS).json()).isEmpty();
        var missing = api.get(QUESTIONS + "/999999/runs");
        assertThat(missing.status()).isEqualTo(404);
        assertThat(missing.json().get("detail").asString()).isEqualTo("There is no such backtest.");
    }

    @Test
    @DisplayName("somebody else's runs are in no count, and theirs cannot be opened")
    void somebodyElses() {
        // One user is a database fact (V6), so a second one needs that index out of the way.
        jdbc.execute("DROP INDEX ux_app_user_single");
        try {
            long other = jdbc.queryForObject("INSERT INTO app_user (email, display_name, password_hash) "
                + "VALUES ('other@finances.invalid', 'Other', 'x') RETURNING id", Long.class);
            run("AAPL", FAST_5, 0, 1, "1.00", "2.00");
            long theirs = run(other, "MSFT", FAST_5, "alpaca", 1, 1, "50.00", "2.00");

            var rows = api.get(QUESTIONS).json();

            assertThat(rows).hasSize(1);
            assertThat(rows.get(0).get("symbols").asInt()).isEqualTo(1);
            assertThat(rows.get(0).get("symbol").asString()).isEqualTo("AAPL");
            var refused = api.get(QUESTIONS + "/" + theirs + "/runs");
            assertThat(refused.status()).isEqualTo(404);
            assertThat(refused.json().get("detail").asString()).isEqualTo("There is no such backtest.");
        } finally {
            cleanDatabase(jdbc);
            jdbc.execute("CREATE UNIQUE INDEX ux_app_user_single ON app_user ((true))");
        }
    }
}
