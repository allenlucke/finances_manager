package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import llc.feelingfroggy.finances.ai.AiServiceClient;
import llc.feelingfroggy.finances.ai.BacktestClient;
import llc.feelingfroggy.finances.config.AiServiceProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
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
            LocalDate.of(2016, 1, 4), LocalDate.of(2026, 12, 23), "10000", "5", "0", "0.30");
    }

    @Test
    @DisplayName("the catalog carries the choices and which rules are studies")
    void catalog() throws IOException {
        var catalog = clientFor(200, """
            [{"kind":"close_overnight_agree","label":"L","description":"D","intraday":true,"study":true,
              "params":[{"name":"after_hours","label":"After hours","type":"choice","default":"1","min":"1",
                "max":"2","description":"d","options":[{"value":"1","label":"Morning"},{"value":"2","label":"Evening"}]}]}]
            """).catalog();

        assertThat(catalog.getFirst().study()).isTrue();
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
    @DisplayName("the universe arrives with its date and its caution")
    void universe() throws IOException {
        var universe = clientFor(200, """
            {"name":"50","chosen_on":"2026-12-24","how":"h","caution":"c","symbols":["SPY","AAPL"]}
            """).universe();

        assertThat(universe.chosenOn()).isEqualTo(LocalDate.of(2026, 12, 24));
        assertThat(universe.symbols()).containsExactly("SPY", "AAPL");
    }
}
