package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import llc.feelingfroggy.finances.ai.AiServiceClient;
import llc.feelingfroggy.finances.ai.BacktestClient;
import llc.feelingfroggy.finances.ai.BacktestClient.WireBacktestRequest;
import llc.feelingfroggy.finances.ai.BacktestClient.WireStrategyInfo;
import llc.feelingfroggy.finances.ai.BacktestClient.WireStrategyParam;
import llc.feelingfroggy.finances.ai.BacktestClient.WireUniverse;
import llc.feelingfroggy.finances.ai.BrokerClient;
import llc.feelingfroggy.finances.ai.MarketDataClient;
import llc.feelingfroggy.finances.service.Notifier;
import llc.feelingfroggy.finances.support.ApiClient;
import llc.feelingfroggy.finances.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;

/**
 * Day studies over many symbols (D-19), with the Python service mocked at the wire. The same mocks
 * and properties as {@link StrategyTest}, so the two share one Spring context.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"finances.trading.enabled=true", "finances.trading.daily-notional-cap=100000.00"})
@DisplayName("Day studies")
class StudyTest extends PostgresIntegrationTest {

    @Autowired private JdbcTemplate jdbc;
    @MockitoBean private BacktestClient backtests;
    @MockitoBean private BrokerClient broker;
    @MockitoBean private MarketDataClient marketData;
    @MockitoBean private Notifier notifier;
    @LocalServerPort private int port;

    private ApiClient api;

    @BeforeEach
    void setUp() {
        cleanDatabase(jdbc);
        api = new ApiClient(port);
        api.primeCsrf();
        api.postJson("/api/v1/setup", Map.of("email", "owner@finances.invalid",
            "displayName", "Owner", "password", "a-long-enough-passphrase"));
        api.login("owner@finances.invalid", "a-long-enough-passphrase");
        when(backtests.catalog()).thenReturn(List.of(
            new WireStrategyInfo("sma_cross", "Moving-average crossover", "", false, false, null,
                false, null, List.of(), null),
            new WireStrategyInfo("close_overnight_agree", "Close and overnight agree", "", true, true, null,
                false, null, List.of(
                new WireStrategyParam("close_reading", "", "choice", "", "1", "1", "2", List.of()),
                new WireStrategyParam("after_hours", "", "choice", "", "1", "1", "2", List.of())), null),
            new WireStrategyInfo("trend_200", "Hold above the 200-day average", "", false, true, "1Day", false,
                new BigDecimal("10000"), List.of(
                    new WireStrategyParam("average", "", "int", "", "200", "2", "400", List.of())), null),
            new WireStrategyInfo("momentum_rotation", "Momentum rotation", "", false, true, "1Day", true,
                new BigDecimal("1000000"), List.of(
                    new WireStrategyParam("top", "", "int", "", "5", "1", "25", List.of()),
                    new WireStrategyParam("lookback", "", "int", "", "12", "2", "24", List.of())), null),
            new WireStrategyInfo("volatility_managed", "Volatility-managed holding", "", false, true, "1Day", true,
                new BigDecimal("1000000"), List.of(
                    new WireStrategyParam("target", "", "decimal", "", "12", "1", "100", List.of()),
                    new WireStrategyParam("window", "", "int", "", "21", "5", "252", List.of())),
                List.of("SPY", "BIL"))));
        when(backtests.universes()).thenReturn(List.of(
            new WireUniverse("traded_2026", "Two", LocalDate.of(2026, 12, 24), "how", "caution",
                List.of("AAPL", "MSFT"), null),
            new WireUniverse("funds_2016", "Two funds", LocalDate.of(2026, 12, 25), "how", "caution",
                List.of("SPY", "MSFT"), "funds")));
    }

    /** No study may outlive its test: the next one empties the tables under it. */
    @AfterEach
    void settled() {
        if (api.get("/api/v1/studies/current").status() == 200) {
            finished();
        }
    }

    private static String slice(int trades, String gross, String net, String total, String hold, String everyDay) {
        return """
            {"label":"Whole period","days":250,"trades":%d,"avg_gross_pct":"%s","avg_cost_pct":"0.100",
             "avg_net_pct":"%s","win_rate_pct":"50.00","total_return_pct":"%s","benchmark_return_pct":"%s",
             "every_day_trades":250,"every_day_avg_gross_pct":"0.000","every_day_avg_net_pct":"%s",
             "every_day_return_pct":"-20.00"}""".formatted(trades, gross, net, total, hold, everyDay);
    }

    private static BacktestClient.Backtest result(String provider, String slice) {
        return BacktestClient.Backtest.of("""
            {"provider":"%s","metrics":{"bars":16000,"trades":100,"total_return_pct":"5.00",
              "benchmark_return_pct":"10.00","max_drawdown_pct":"3.00","sharpe":0.2,"final_equity":"10500.00",
              "day_trades":100},"warnings":["Each fill is assumed."],
             "study":{"rule":"Buy the open.","slippage_bps":"5","whole":%s,"in_sample":null,
              "out_of_sample":%s,"years":[%s],"readings":[]}}
            """.formatted(provider, slice, slice, slice.replace("Whole period", "2026")));
    }

    private static final String AAPL = slice(100, "0.100", "0.000", "5.00", "10.00", "-0.080");
    private static final String MSFT = slice(300, "0.020", "-0.080", "-20.00", "30.00", "-0.100");

    private void answer(String provider, String aapl, String msft) {
        doAnswer(call -> {
            WireBacktestRequest asked = call.getArgument(0);
            return result(provider, "AAPL".equals(asked.symbol()) ? aapl : msft);
        }).when(backtests).study(any());
    }

    private Map<String, Object> body(Object... extra) {
        var body = new HashMap<String, Object>(Map.of("kind", "close_overnight_agree",
            "start", "2016-01-04", "end", "2026-12-23"));
        for (int i = 0; i < extra.length; i += 2) {
            body.put((String) extra[i], extra[i + 1]);
        }
        return body;
    }

    private JsonNode finished() {
        var deadline = Instant.now().plus(Duration.ofSeconds(20));
        while (Instant.now().isBefore(deadline)) {
            var now = api.get("/api/v1/studies/current").json();
            if (!"running".equals(now.get("state").asString())) {
                return now;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError("the study did not finish");
    }

    private JsonNode study(Object... extra) {
        var started = api.postJson("/api/v1/studies", body(extra));
        assertThat(started.status()).as(started.body()).isEqualTo(202);
        return finished();
    }

    @Test
    @DisplayName("the whole list runs in the background, and each symbol is kept as a backtest")
    void runsTheList() {
        answer("alpaca", AAPL, MSFT);

        var done = study("params", Map.of("after_hours", "2.0"));

        assertThat(done.get("state").asString()).isEqualTo("finished");
        assertThat(done.get("total").asInt()).isEqualTo(2);
        assertThat(done.get("done")).hasSize(2);
        assertThat(done.get("failed")).isEmpty();
        assertThat(done.get("finishedAt").isNull()).isFalse();
        var sent = ArgumentCaptor.forClass(WireBacktestRequest.class);
        verify(backtests, times(2)).study(sent.capture());
        var first = sent.getAllValues().getFirst();
        assertThat(first.symbol()).isEqualTo("AAPL");
        assertThat(first.timeframe()).isEqualTo("15Min");
        // Defaults filled in, and one way of writing a number, so the question is always the same text.
        assertThat(first.params()).containsExactlyInAnyOrderEntriesOf(Map.of("after_hours", "2", "close_reading", "1"));
        assertThat(first.slippageBps()).isEqualTo("5");

        long runId = done.get("done").get(0).get("runId").asLong();
        var kept = api.get("/api/v1/backtests/" + runId).json();
        assertThat(kept.get("symbol").asString()).isEqualTo("AAPL");
        assertThat(kept.get("result").get("study").get("rule").asString()).isEqualTo("Buy the open.");
        // A study proposes nothing.
        assertThat(api.get("/api/v1/orders").json()).isEmpty();
    }

    @Test
    @DisplayName("the summary weighs each symbol by its trades, against figures worked out by hand")
    void summary() {
        answer("alpaca", AAPL, MSFT);
        long runId = study().get("done").get(1).get("runId").asLong();

        var summary = api.get("/api/v1/studies/summary/" + runId).json();

        var whole = summary.get("whole");
        assertThat(whole.get("symbols").asInt()).isEqualTo(2);
        assertThat(whole.get("trades").asInt()).isEqualTo(400);
        // (100 x 0.100 + 300 x 0.020) / 400
        assertThat(new BigDecimal(whole.get("avgGrossPct").asString())).isEqualByComparingTo("0.040");
        // (100 x 0.000 + 300 x -0.080) / 400
        assertThat(new BigDecimal(whole.get("avgNetPct").asString())).isEqualByComparingTo("-0.060");
        // 250 mornings each: (-0.080 + -0.100) / 2
        assertThat(new BigDecimal(whole.get("everyDayAvgNetPct").asString())).isEqualByComparingTo("-0.090");
        assertThat(whole.get("madeMoney").asInt()).isEqualTo(1);
        assertThat(whole.get("beatHold").asInt()).isZero();
        assertThat(whole.get("beatEveryDay").asInt()).isEqualTo(2);
        assertThat(summary.get("inSample").isNull()).isTrue();
        assertThat(summary.get("years").get(0).get("label").asString()).isEqualTo("2026");
        assertThat(summary.get("symbols").get(0).get("symbol").asString()).isEqualTo("AAPL");
        assertThat(summary.get("warnings").toString())
            .contains("does not cover its cost: the average trade moved 0.040% before costs, and costs took 0.100%")
            .contains("400 trades over 2 symbols are worth far fewer")
            .contains("5 bps worse")
            .doesNotContain("adds nothing").doesNotContain("fake");
    }

    @Test
    @DisplayName("a signal that does not beat buying every morning is said to add nothing")
    void signalAddsNothing() {
        String worse = slice(100, "0.100", "0.000", "5.00", "10.00", "0.020");
        answer("fake", worse, worse);
        long runId = study().get("done").get(0).get("runId").asLong();

        assertThat(api.get("/api/v1/studies/summary/" + runId).json().get("warnings").toString())
            .contains("The signal adds nothing: its trades averaged 0.000% after costs")
            .contains("These bars are fake");
    }

    @Test
    @DisplayName("starting the same study again asks only for what is missing, unless told to ask again")
    void carriesOn() {
        when(backtests.study(any())).thenAnswer(call -> {
            if ("MSFT".equals(((WireBacktestRequest) call.getArgument(0)).symbol())) {
                throw new AiServiceClient.AiServiceException("Alpaca answered 503, 4 times running");
            }
            return result("alpaca", AAPL);
        });
        var first = study();
        assertThat(first.get("state").asString()).isEqualTo("finished");
        assertThat(first.get("failed").get(0).get("symbol").asString()).isEqualTo("MSFT");
        assertThat(first.get("failed").get(0).get("reason").asString()).contains("4 times running");
        assertThat(api.get("/api/v1/backtests").json()).hasSize(1);

        answer("alpaca", AAPL, MSFT);
        var second = study();
        assertThat(second.get("done").get(0).get("kept").asBoolean()).isTrue();
        assertThat(second.get("done").get(1).get("kept").asBoolean()).isFalse();
        verify(backtests, times(3)).study(any());
        assertThat(api.get("/api/v1/backtests").json()).hasSize(2);

        // A different question shares nothing with it.
        study("symbols", List.of("aapl"), "slippageBps", "10");
        verify(backtests, times(4)).study(any());
        study("symbols", List.of("aapl"), "again", true);
        verify(backtests, times(5)).study(any());
    }

    @Test
    @DisplayName("a result on fake bars never stands in for a real one")
    void fakeIsNotKept() {
        answer("fake", AAPL, MSFT);
        study("symbols", List.of("AAPL"));
        study("symbols", List.of("AAPL"));
        verify(backtests, times(2)).study(any());
    }

    @Test
    @DisplayName("three failures in a row stop the study, and so does market data being off")
    void stops() {
        when(backtests.study(any())).thenThrow(new AiServiceClient.AiServiceException("Alpaca answered 403"));
        var stopped = study("symbols", List.of("SPY", "QQQ", "IWM", "DIA"));
        assertThat(stopped.get("state").asString()).isEqualTo("stopped");
        assertThat(stopped.get("note").asString()).contains("3 symbols in a row failed");
        assertThat(stopped.get("failed")).hasSize(3);

        doThrow(new MarketDataClient.MarketDataOff("MARKET_DATA_PROVIDER is 'none'."))
            .when(backtests).study(any());
        var off = study("symbols", List.of("SPY", "QQQ"));
        assertThat(off.get("state").asString()).isEqualTo("stopped");
        assertThat(off.get("note").asString()).contains("MARKET_DATA_PROVIDER");
    }

    @Test
    @DisplayName("one study at a time, and stopping it keeps what is finished")
    void oneAtATimeAndCancel() throws InterruptedException {
        var reading = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(backtests.study(any())).thenAnswer(call -> {
            reading.countDown();
            release.await(20, TimeUnit.SECONDS);
            return result("alpaca", AAPL);
        });
        try {
            assertThat(api.postJson("/api/v1/studies", body()).json().get("state").asString()).isEqualTo("running");
            assertThat(reading.await(20, TimeUnit.SECONDS)).isTrue();
            assertThat(api.get("/api/v1/studies/current").json().get("current").asString()).isEqualTo("AAPL");

            var second = api.postJson("/api/v1/studies", body());
            assertThat(second.status()).isEqualTo(422);
            assertThat(second.body()).contains("already running");
            assertThat(api.delete("/api/v1/studies/current").body()).contains("Stopping after");
        } finally {
            release.countDown();
        }
        var done = finished();
        assertThat(done.get("state").asString()).isEqualTo("cancelled");
        assertThat(done.get("done")).hasSize(1);
        verify(backtests, times(1)).study(any());
        assertThat(api.delete("/api/v1/studies/current").body()).contains("No study is running");
    }

    @Test
    @DisplayName("what cannot be studied is a sentence, before anything is asked")
    void refusals() {
        assertThat(api.postJson("/api/v1/studies", body("kind", "sma_cross")).body()).contains("runs as a backtest");
        assertThat(api.postJson("/api/v1/studies", body("kind", "nope")).body()).contains("No strategy called");
        assertThat(api.postJson("/api/v1/studies", body("timeframe", "1Hour")).body()).contains("15Min gives the same");
        assertThat(api.postJson("/api/v1/studies", body("params", Map.of("speed", "1"))).body())
            .contains("has no parameter 'speed'");
        assertThat(api.postJson("/api/v1/studies", body("params", Map.of("after_hours", "late"))).body())
            .contains("after_hours must be a number");
        assertThat(api.postJson("/api/v1/studies", body("end", "2015-01-01")).body()).contains("before the start");
        assertThat(api.postJson("/api/v1/studies", body("symbols", List.of("not a symbol"))).body())
            .contains("is not a ticker symbol");
        verify(backtests, never()).study(any());
    }

    @Test
    @DisplayName("a study's rule cannot be saved to run live")
    void notLive() {
        var saved = api.postJson("/api/v1/strategies", Map.of("name", "Live", "kind", "close_overnight_agree",
            "symbol", "AAPL", "timeframe", "15Min", "quantity", "1"));
        assertThat(saved.status()).isEqualTo(422);
        assertThat(saved.body()).contains("can be studied but not switched on");
    }

    @Test
    @DisplayName("an ordinary backtest has no study to summarize")
    void ordinaryRunHasNoSummary() {
        when(backtests.run(any())).thenReturn(BacktestClient.Backtest.of("""
            {"provider":"fake","metrics":{"bars":1,"trades":0,"total_return_pct":"0","benchmark_return_pct":"0",
             "max_drawdown_pct":"0","final_equity":"1","day_trades":0},"warnings":[],"study":null}"""));
        long id = api.postJson("/api/v1/backtests", Map.of("kind", "sma_cross", "symbol", "AAPL", "timeframe",
            "1Day", "start", "2026-01-05", "end", "2026-09-25")).json().get("id").asLong();
        var summary = api.get("/api/v1/studies/summary/" + id);
        assertThat(summary.status()).isEqualTo(422);
        assertThat(summary.body()).contains("not part of a study");
    }

    private ApiClient.Response remove(long id, String kind, int symbols) {
        return api.delete("/api/v1/studies/" + id + "?kind=" + kind + "&symbols=" + symbols);
    }

    @Test
    @DisplayName("a study is removed whole, once its rule and its number of symbols are said back")
    void removesAStudy() {
        answer("alpaca", AAPL, MSFT);
        study("slippageBps", "10");
        study();
        // Asked again, so AAPL has two runs of one question. Both go.
        long id = study("symbols", List.of("AAPL"), "again", true).get("done").get(0).get("runId").asLong();
        assertThat(api.get("/api/v1/backtests").json()).hasSize(5);

        var wrongCount = remove(id, "close_overnight_agree", 50);
        assertThat(wrongCount.status()).isEqualTo(422);
        assertThat(wrongCount.json().get("detail").asString()).isEqualTo("That study is close_overnight_agree on "
            + "2 symbols, which is not what was confirmed. Nothing was removed.");
        assertThat(remove(id, "ibs_dip", 2).status()).isEqualTo(422);
        assertThat(api.get("/api/v1/backtests").json()).hasSize(5);

        assertThat(remove(id, "close_overnight_agree", 2).status()).isEqualTo(204);
        var left = api.get("/api/v1/backtests").json();
        // The other question, at 10 bps, is another study.
        assertThat(left).hasSize(2);
        assertThat(left).allSatisfy(run ->
            assertThat(new BigDecimal(run.get("slippageBps").asString())).isEqualByComparingTo("10"));
        assertThat(remove(id, "close_overnight_agree", 2).body()).contains("No such backtest");
    }

    @Test
    @DisplayName("a study still running is not removed from under itself")
    void runningIsNotRemoved() throws InterruptedException {
        answer("alpaca", AAPL, MSFT);
        long id = study().get("done").get(0).get("runId").asLong();
        var reading = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(call -> {
            reading.countDown();
            release.await(20, TimeUnit.SECONDS);
            return result("alpaca", AAPL);
        }).when(backtests).study(any());
        try {
            api.postJson("/api/v1/studies", body("again", true));
            assertThat(reading.await(20, TimeUnit.SECONDS)).isTrue();
            assertThat(remove(id, "close_overnight_agree", 2).body()).contains("still running. Stop it first.");
        } finally {
            release.countDown();
        }
        finished();
        assertThat(remove(id, "close_overnight_agree", 2).status()).isEqualTo(204);
    }

    @Test
    @DisplayName("an ordinary backtest, or somebody else's, is not removed as a study")
    void onlyAStudyIsRemoved() {
        when(backtests.run(any())).thenReturn(BacktestClient.Backtest.of("""
            {"provider":"fake","metrics":{"bars":1,"trades":0,"total_return_pct":"0","benchmark_return_pct":"0",
             "max_drawdown_pct":"0","final_equity":"1","day_trades":0},"warnings":[],"study":null}"""));
        long id = api.postJson("/api/v1/backtests", Map.of("kind", "sma_cross", "symbol", "AAPL", "timeframe",
            "1Day", "start", "2026-01-05", "end", "2026-09-25")).json().get("id").asLong();
        assertThat(remove(id, "sma_cross", 1).body()).contains("not part of a study");
        assertThat(remove(id + 1000, "sma_cross", 1).body()).contains("No such backtest");
        assertThat(api.get("/api/v1/backtests").json()).hasSize(1);
    }

    /** A daily rule's slice: no every-day baseline, and what it did not show on its own. */
    private static String daily(String gross, String total, String in, String drop, String holdDrop) {
        return """
            {"label":"Whole period","days":250,"trades":10,"avg_gross_pct":"0.300","avg_cost_pct":"0.100",
             "avg_net_pct":"0.200","win_rate_pct":"50.00","total_return_pct":"%s","benchmark_return_pct":"50.00",
             "total_gross_return_pct":"%s","exposure_pct":"%s","max_drawdown_pct":"%s",
             "benchmark_max_drawdown_pct":"%s"}""".formatted(total, gross, in, drop, holdDrop);
    }

    private static BacktestClient.Backtest told(String slice, String extra) {
        return BacktestClient.Backtest.of("""
            {"provider":"alpaca","metrics":{"bars":2700,"trades":10,"total_return_pct":"30.00",
              "benchmark_return_pct":"50.00","max_drawdown_pct":"12.00","sharpe":0.2,"final_equity":"13000.00",
              "day_trades":0},"warnings":["The 50 names were written down in 2026.","Holding SPY alone."],
             "study":{"rule":"The rule.","slippage_bps":"5","whole":%s,"in_sample":null,"out_of_sample":null,
              "years":[],"readings":[],"cautions":["It claims smaller losses."]%s}}""".formatted(slice, extra));
    }

    @Test
    @DisplayName("a daily rule reads daily bars, and its summary says how long it was in and how far each side fell")
    void dailyRule() {
        doAnswer(call -> "AAPL".equals(((WireBacktestRequest) call.getArgument(0)).symbol())
            ? told(daily("6.00", "-1.00", "60.00", "10.00", "30.00"), "")
            : told(daily("9.00", "4.00", "71.00", "15.01", "40.00"), "")).when(backtests).study(any());

        var done = study("kind", "trend_200");

        var sent = ArgumentCaptor.forClass(WireBacktestRequest.class);
        verify(backtests, times(2)).study(sent.capture());
        assertThat(sent.getValue().timeframe()).isEqualTo("1Day");
        assertThat(sent.getValue().params()).isEqualTo(Map.of("average", "200"));
        assertThat(done.get("portfolio").asBoolean()).isFalse();
        var summary = api.get("/api/v1/studies/summary/" + done.get("done").get(0).get("runId").asLong()).json();
        var whole = summary.get("whole");
        // Halfway between the two symbols: 65.50, 12.505 kept to two places, 35.00.
        assertThat(new BigDecimal(whole.get("exposurePct").asString())).isEqualByComparingTo("65.50");
        assertThat(new BigDecimal(whole.get("maxDrawdownPct").asString())).isEqualByComparingTo("12.51");
        assertThat(new BigDecimal(whole.get("holdMaxDrawdownPct").asString())).isEqualByComparingTo("35.00");
        assertThat(whole.get("madeMoneyBeforeCosts").asInt()).isEqualTo(2);
        assertThat(whole.get("madeMoney").asInt()).isEqualTo(1);
        assertThat(summary.get("portfolio").isNull()).isTrue();
        assertThat(new BigDecimal(summary.get("symbols").get(1).get("maxDrawdownPct").asString()))
            .isEqualByComparingTo("15.01");
        assertThat(summary.get("warnings").toString())
            .contains("Before costs it made money on 2 of 2 symbols, and after costs on 1.")
            .contains("It held shares on 65.50% of the days on the middle symbol")
            .contains("The largest drop from a high was 12.51% on the middle symbol, against 35.00% for buy and hold")
            .contains("It claims smaller losses.")
            .contains("Do not pick one from this table");
    }

    @Test
    @DisplayName("a study kept before these were measured says nothing about them, and not zero")
    void olderResults() {
        answer("alpaca", AAPL, MSFT);
        long runId = study().get("done").get(0).get("runId").asLong();
        var summary = api.get("/api/v1/studies/summary/" + runId).json();
        assertThat(summary.get("whole").get("exposurePct").isNull()).isTrue();
        assertThat(summary.get("whole").get("madeMoneyBeforeCosts").isNull()).isTrue();
        assertThat(summary.get("warnings").toString()).doesNotContain("largest drop").doesNotContain("held shares");
    }

    @Test
    @DisplayName("a portfolio rule is one request and one run under SPY, with its own starting cash")
    void portfolio() {
        String slice = daily("35.00", "30.00", "100.00", "12.00", "25.00")
            .replace("}", ",\"spy_return_pct\":\"44.00\",\"spy_max_drawdown_pct\":\"33.00\"}");
        doAnswer(call -> told(slice, ",\"portfolio\":{\"size\":50,\"top\":5,\"picks\":[]}"))
            .when(backtests).study(any());

        var done = study("kind", "momentum_rotation");

        assertThat(done.get("total").asInt()).isEqualTo(1);
        assertThat(done.get("portfolio").asBoolean()).isTrue();
        var sent = ArgumentCaptor.forClass(WireBacktestRequest.class);
        verify(backtests, times(1)).study(sent.capture());
        assertThat(sent.getValue().symbol()).isEqualTo("SPY");
        assertThat(sent.getValue().timeframe()).isEqualTo("1Day");
        assertThat(sent.getValue().initialCash()).isEqualTo("1000000");

        long runId = done.get("done").get(0).get("runId").asLong();
        var summary = api.get("/api/v1/studies/summary/" + runId).json();
        var held = summary.get("portfolio");
        assertThat(held.get("size").asInt()).isEqualTo(50);
        assertThat(held.get("top").asInt()).isEqualTo(5);
        assertThat(new BigDecimal(held.get("returnPct").asString())).isEqualByComparingTo("30.00");
        assertThat(new BigDecimal(held.get("returnBeforeCostsPct").asString())).isEqualByComparingTo("35.00");
        assertThat(new BigDecimal(held.get("wholeListReturnPct").asString())).isEqualByComparingTo("50.00");
        assertThat(new BigDecimal(held.get("marketReturnPct").asString())).isEqualByComparingTo("44.00");
        assertThat(new BigDecimal(held.get("marketMaxDrawdownPct").asString())).isEqualByComparingTo("33.00");
        // The run's own warnings, in its own order.
        assertThat(summary.get("warnings").get(0).asString()).startsWith("The 50 names were written down");

        var question = api.get("/api/v1/backtests/questions").json().get(0);
        assertThat(question.get("symbols").asInt()).isEqualTo(1);
        assertThat(question.get("portfolio").get("size").asInt()).isEqualTo(50);
        assertThat(question.get("portfolio").get("top").asInt()).isEqualTo(5);
        assertThat(new BigDecimal(question.get("portfolio").get("marketReturnPct").asString())).isEqualByComparingTo("44.00");

        assertThat(remove(runId, "momentum_rotation", 1).status()).isEqualTo(204);
    }

    private List<JsonNode> questions() {
        return java.util.stream.StreamSupport.stream(
            api.get("/api/v1/backtests/questions").json().spliterator(), false).toList();
    }

    @Test
    @DisplayName("a rule with its own funds is one run, takes no list, and is compared with what it says")
    void ownFunds() {
        // It returned less than SPY and fell less, which is what it is for.
        doAnswer(call -> told(daily("35.00", "30.00", "100.00", "12.00", "25.00"),
            ",\"portfolio\":{\"size\":1,\"top\":1,\"held\":\"SPY and BIL\",\"against\":\"SPY alone\",\"picks\":[]}"))
            .when(backtests).study(any());
        for (Object[] extra : List.of(new Object[] {"universe", "traded_2026"}, new Object[] {"symbols", List.of("SPY")})) {
            assertThat(api.postJson("/api/v1/studies", body("kind", "volatility_managed", extra[0], extra[1])).body())
                .contains("Volatility-managed holding always trades its own funds, SPY, BIL, so it takes no symbols and "
                    + "no list.");
        }
        verify(backtests, never()).study(any());

        var done = study("kind", "volatility_managed");
        assertThat(done.get("total").asInt()).isEqualTo(1);
        var sent = ArgumentCaptor.forClass(WireBacktestRequest.class);
        verify(backtests, times(1)).study(sent.capture());
        assertThat(sent.getValue().symbol()).isEqualTo("SPY");
        assertThat(sent.getValue().universe()).isNull();
        assertThat(sent.getValue().initialCash()).isEqualTo("1000000");
        assertThat(sent.getValue().params()).isEqualTo(Map.of("target", "12", "window", "21"));

        var question = questions().get(0);
        assertThat(question.get("symbols").asInt()).isEqualTo(1);
        assertThat(question.get("beatHold").asInt()).as("30 against 50").isZero();
        var asked = question.get("portfolio");
        assertThat(asked.get("held").asString()).isEqualTo("SPY and BIL");
        assertThat(asked.get("against").asString()).isEqualTo("SPY alone");
        assertThat(asked.get("marketReturnPct").isNull()).isTrue();
        assertThat(new BigDecimal(asked.get("maxDrawdownPct").asString())).isEqualByComparingTo("12.00");
        assertThat(new BigDecimal(asked.get("holdMaxDrawdownPct").asString())).isEqualByComparingTo("25.00");

        var held = api.get("/api/v1/studies/summary/" + question.get("runId").asLong()).json().get("portfolio");
        assertThat(held.get("against").asString()).isEqualTo("SPY alone");
        assertThat(held.get("marketReturnPct").isNull()).isTrue();

        // Other settings are another question, and each is counted by itself.
        study("kind", "volatility_managed", "params", Map.of("target", "15"));
        assertThat(questions()).hasSize(2);
    }

    @Test
    @DisplayName("a portfolio on the two lists is two questions, and only the other list is named in its settings")
    void portfolioOnTwoLists() {
        doAnswer(call -> {
            boolean funds = "funds_2016".equals(((WireBacktestRequest) call.getArgument(0)).universe());
            return told(daily("35.00", "30.00", "100.00", "12.00", "25.00"), funds
                ? ",\"universe\":\"funds_2016\",\"portfolio\":{\"size\":21,\"top\":5,\"holds\":\"funds\",\"picks\":[]}"
                : ",\"portfolio\":{\"size\":50,\"top\":5,\"picks\":[]}");
        }).when(backtests).study(any());

        long old = study("kind", "momentum_rotation").get("done").get(0).get("runId").asLong();
        // Naming the default is the same as not naming it, so the kept run is its answer.
        var named = study("kind", "momentum_rotation", "universe", "traded_2026");
        assertThat(named.get("done").get(0).get("kept").asBoolean()).isTrue();
        assertThat(named.get("done").get(0).get("runId").asLong()).isEqualTo(old);
        var funds = study("kind", "momentum_rotation", "universe", "funds_2016");
        assertThat(funds.get("done").get(0).get("kept").asBoolean()).isFalse();
        long other = funds.get("done").get(0).get("runId").asLong();

        var sent = ArgumentCaptor.forClass(WireBacktestRequest.class);
        verify(backtests, times(2)).study(sent.capture());
        assertThat(sent.getAllValues()).extracting("universe").containsExactly(null, "funds_2016");
        // The name goes in its own field, because the service reads settings as numbers.
        assertThat(sent.getAllValues()).allSatisfy(asked -> {
            assertThat(asked.params()).isEqualTo(Map.of("lookback", "12", "top", "5"));
            assertThat(asked.symbol()).isEqualTo("SPY");
        });

        var asked = questions();
        assertThat(asked).hasSize(2);
        assertThat(asked.get(0).get("params").get("universe").asString()).isEqualTo("funds_2016");
        assertThat(asked.get(0).get("portfolio").get("size").asInt()).isEqualTo(21);
        assertThat(asked.get(0).get("portfolio").get("holds").asString()).isEqualTo("funds");
        assertThat(asked.get(1).get("params").has("universe")).isFalse();
        assertThat(asked.get(1).get("portfolio").get("holds").isNull()).isTrue();
        assertThat(jdbc.queryForObject("SELECT params FROM backtest_run WHERE id = ?", String.class, old))
            .isEqualTo("{\"lookback\":\"12\",\"top\":\"5\"}");

        var summary = api.get("/api/v1/studies/summary/" + other).json();
        assertThat(summary.get("universe").asString()).isEqualTo("funds_2016");
        assertThat(summary.get("portfolio").get("holds").asString()).isEqualTo("funds");
        assertThat(api.get("/api/v1/studies/summary/" + old).json().get("universe").isNull()).isTrue();
        // Removing one leaves the other.
        assertThat(remove(other, "momentum_rotation", 1).status()).isEqualTo(204);
        assertThat(questions()).singleElement().satisfies(q -> assertThat(q.get("runId").asLong()).isEqualTo(old));
    }

    @Test
    @DisplayName("a rule asked one symbol at a time runs the whole of the named list, apart from the default one")
    void symbolsOfANamedList() {
        doAnswer(call -> told(daily("6.00", "4.00", "60.00", "10.00", "30.00"),
            ((WireBacktestRequest) call.getArgument(0)).universe() == null ? "" : ",\"universe\":\"funds_2016\""))
            .when(backtests).study(any());

        long old = study("kind", "trend_200").get("done").get(0).get("runId").asLong();
        var done = study("kind", "trend_200", "universe", "funds_2016").get("done");

        // MSFT is on both lists and is asked again: it is another question there.
        assertThat(done).extracting(d -> d.get("symbol").asString()).containsExactly("SPY", "MSFT");
        assertThat(done).allSatisfy(d -> assertThat(d.get("kept").asBoolean()).isFalse());
        assertThat(questions()).hasSize(2).allSatisfy(q -> assertThat(q.get("symbols").asInt()).isEqualTo(2));
        String picked = "picked knowing they lasted until now";
        assertThat(api.get("/api/v1/studies/summary/" + old).body()).contains(picked);
        // The other list says in its own caution how it was chosen.
        assertThat(api.get("/api/v1/studies/summary/" + done.get(0).get("runId").asLong()).body())
            .doesNotContain(picked).contains("It claims smaller losses.");
    }

    @Test
    @DisplayName("a list is named and never written out, and one that does not exist is a sentence")
    void listRefusals() {
        assertThat(api.postJson("/api/v1/studies", body("kind", "momentum_rotation", "universe", "winners")).body())
            .contains("There is no list called 'winners'. The lists are traded_2026, funds_2016.");
        assertThat(api.postJson("/api/v1/studies", body("universe", "funds_2016", "symbols", List.of("SPY"))).body())
            .contains("Name a list or name symbols, not both.");
        assertThat(api.postJson("/api/v1/studies", body("params", Map.of("universe", "funds_2016"))).body())
            .contains("has no parameter 'universe'");
        verify(backtests, never()).study(any());
        assertThat(api.get("/api/v1/studies/universes").json()).extracting(u -> u.get("key").asString())
            .containsExactly("traded_2026", "funds_2016");
    }

    @Test
    @DisplayName("a daily rule refuses other bars, and a portfolio refuses a list of symbols")
    void newRefusals() {
        assertThat(api.postJson("/api/v1/studies", body("kind", "trend_200", "timeframe", "15Min")).body())
            .contains("Hold above the 200-day average reads 1Day bars.");
        assertThat(api.postJson("/api/v1/studies", body("kind", "momentum_rotation", "symbols",
            List.of("AAPL", "MSFT"))).body()).contains("Choosing the list would be choosing the result.");
        verify(backtests, never()).study(any());
        assertThat(api.postJson("/api/v1/strategies", Map.of("name", "Live", "kind", "trend_200", "symbol", "AAPL",
            "timeframe", "1Day", "quantity", "1")).body()).contains("this one has no live form");
    }
}
