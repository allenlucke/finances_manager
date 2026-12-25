package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import llc.feelingfroggy.finances.ai.AiServiceClient;
import llc.feelingfroggy.finances.ai.BacktestClient;
import llc.feelingfroggy.finances.api.ApiExceptionHandler;
import llc.feelingfroggy.finances.api.CurrentUser;
import llc.feelingfroggy.finances.api.StrategyController;
import llc.feelingfroggy.finances.config.AiServiceProperties;
import llc.feelingfroggy.finances.domain.Security;
import llc.feelingfroggy.finances.service.MarketService;
import llc.feelingfroggy.finances.service.StrategyService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestClient;

@DisplayName("The backtest client, against a real HTTP server")
class BacktestClientTest {

    private final AtomicReference<String> asked = new AtomicReference<>();

    private BacktestClient clientFor(int status, String body) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            asked.set(exchange.getRequestMethod() + " " + exchange.getRequestURI() + " "
                + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
            server.stop(0);
        });
        server.start();
        return new BacktestClient(new AiServiceProperties(
            "http://localhost:" + server.getAddress().getPort(), Duration.ofSeconds(5)), RestClient.builder());
    }

    private static BacktestClient.WireBacktestRequest request() {
        return new BacktestClient.WireBacktestRequest("ibs_dip", Map.of("threshold", "0.2"), "SPY", "15Min",
            LocalDate.of(2016, 1, 4), LocalDate.of(2026, 12, 23), "10000", "5", "0", "0.30", "funds_2016");
    }

    @Test
    @DisplayName("the catalog carries the choices and which rules are studies")
    void catalog() throws IOException {
        var catalog = clientFor(200, """
            [{"kind":"close_overnight_agree","label":"L","description":"D","intraday":true,"study":true,
              "timeframe":null,"portfolio":true,"initial_cash":"1000000","params":[{"name":"after_hours","label":"After hours","type":"choice","default":"1","min":"1",
                "max":"2","description":"d","options":[{"value":"1","label":"Morning"},{"value":"2","label":"Evening"}]}]}]
            """).catalog();

        assertThat(catalog.getFirst().study()).isTrue();
        assertThat(catalog.getFirst().portfolio()).isTrue();
        assertThat(catalog.getFirst().timeframe()).isNull();
        assertThat(catalog.getFirst().initialCash()).isEqualByComparingTo("1000000");
        assertThat(catalog.getFirst().params().getFirst().defaultValue()).isEqualTo("1");
        assertThat(catalog.getFirst().params().getFirst().options()).extracting("label")
            .containsExactly("Morning", "Evening");
    }

    @Test
    @DisplayName("a study goes to its own endpoint, and the service's sentence comes back")
    void study() throws IOException {
        var client = clientFor(502, "{\"detail\":\"Alpaca answered 503 after reading as far as Mar 3, 2019\"}");

        assertThatThrownBy(() -> client.study(request()))
            .isInstanceOf(AiServiceClient.AiServiceException.class)
            .hasMessage("Alpaca answered 503 after reading as far as Mar 3, 2019");
        assertThat(asked.get()).startsWith("POST /studies ").contains("\"slippage_bps\":\"5\"")
            .contains("\"start\":\"2016-01-04\"");
    }

    @Test
    @DisplayName("the lists arrive in order, each with its name, its date and its caution")
    void universes() throws IOException {
        var universes = clientFor(200, """
            [{"key":"traded_2026","name":"50","chosen_on":"2026-12-24","how":"h","caution":"c",
              "symbols":["SPY","AAPL"],"by_rule":false,"holds":null},
             {"key":"funds_2016","name":"21","chosen_on":"2026-12-25","how":"h","caution":"c",
              "symbols":["XLB"],"by_rule":true,"holds":"funds"}]
            """).universes();

        assertThat(universes).extracting("key").containsExactly("traded_2026", "funds_2016");
        assertThat(universes.getFirst().chosenOn()).isEqualTo(LocalDate.of(2026, 12, 24));
        assertThat(universes.getFirst().symbols()).containsExactly("SPY", "AAPL");
        assertThat(universes.getFirst().holds()).isNull();
        assertThat(universes.getLast().holds()).isEqualTo("funds");
    }

    /** The real client, service, controller and handler, with only the Python service's answer made up. */
    private MockMvc backtestsAnswering(int status, String body) throws IOException {
        var market = mock(MarketService.class);
        when(market.securityFor(any(), any())).thenReturn(new Security(1L, "T", null, "unknown", false));
        var service = new StrategyService(null, null, null, market, null, clientFor(status, body), null,
            Clock.systemUTC());
        return MockMvcBuilders.standaloneSetup(new StrategyController(service, null, mock(CurrentUser.class)))
            .setControllerAdvice(new ApiExceptionHandler()).build();
    }

    private void refusedWith(int status, String body, String sentence) throws Exception {
        backtestsAnswering(status, body)
            .perform(post("/api/v1/backtests").contentType("application/json").content("""
                {"kind":"sma_cross","symbol":"T","timeframe":"1Day","start":"2016-01-04","end":"2026-12-22"}"""))
            .andExpect(status().isUnprocessableContent())
            .andExpect(jsonPath("$.detail").value(sentence));
        assertThat(asked.get()).startsWith("POST /backtests ").contains("\"symbol\":\"T\"");
    }

    @Test
    @DisplayName("why a backtest was refused reaches the problem detail, word for word")
    void refusalReachesTheProblemDetail() throws Exception {
        String why = "Only 12 bars for T at 1Day; Moving-average crossover needs at least 33.";
        refusedWith(422, "{\"detail\":\"" + why + "\"}", why);
        refusedWith(502, "{\"detail\":\"Alpaca answered 500 for T bars\"}", "Alpaca answered 500 for T bars");
    }

    @Test
    @DisplayName("a crash is called one, and is not passed off as a refusal")
    void aCrashIsNotARefusal() throws Exception {
        refusedWith(500, "Internal Server Error",
            "The strategy service broke while working on this (500). Its log says why.");
        refusedWith(422, "{\"detail\":[{\"loc\":[\"body\"],\"msg\":\"x\"}]}",
            "The strategy service refused this and did not say why (422).");
    }
}
