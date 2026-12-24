package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import llc.feelingfroggy.finances.ai.MarketDataClient;
import llc.feelingfroggy.finances.config.AiServiceProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

@DisplayName("The market-data client")
class MarketDataClientTest {

    private static MarketDataClient clientFor(int status, String body) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
            server.stop(0);
        });
        server.start();
        return new MarketDataClient(new AiServiceProperties(
            "http://localhost:" + server.getAddress().getPort(), Duration.ofSeconds(5)), RestClient.builder());
    }

    @Test
    @DisplayName("quotes arrive as decimals with the vendor's own timestamp")
    void parsesQuotes() throws IOException {
        var client = clientFor(200, """
            {"provider":"alpaca","quotes":[{"symbol":"AAPL","price":"189.30","previous_close":"187.10",
             "as_of":"2026-09-25T19:59:58Z","source":"alpaca"}],"warnings":["NOPE: no quote from Alpaca"]}
            """);

        var response = client.quotes(List.of("AAPL", "NOPE"), List.of());

        assertThat(response.provider()).isEqualTo("alpaca");
        assertThat(response.quotes()).hasSize(1);
        assertThat(response.quotes().getFirst().price()).isEqualByComparingTo(new BigDecimal("189.30"));
        assertThat(response.quotes().getFirst().asOf()).isEqualTo(Instant.parse("2026-09-25T19:59:58Z"));
        assertThat(response.safeWarnings()).containsExactly("NOPE: no quote from Alpaca");
    }

    @Test
    @DisplayName("a 503 is 'market data is off', carrying the service's sentence")
    void offIsAState() throws IOException {
        var client = clientFor(503, "{\"detail\":\"MARKET_DATA_PROVIDER is 'none'. Set it to 'alpaca' …\"}");

        assertThatThrownBy(() -> client.quotes(List.of("AAPL"), List.of()))
            .isInstanceOf(MarketDataClient.MarketDataOff.class)
            .hasMessageContaining("MARKET_DATA_PROVIDER");
    }

    @Test
    @DisplayName("a vendor refusal relayed as 502 is a fault with the service's sentence")
    void refusalIsAFault() throws IOException {
        var client = clientFor(502, "{\"detail\":\"Alpaca refused the API key\"}");

        assertThatThrownBy(() -> client.quotes(List.of("AAPL"), List.of()))
            .isInstanceOf(llc.feelingfroggy.finances.ai.AiServiceClient.AiServiceException.class)
            .hasMessage("Alpaca refused the API key");
    }

    @Test
    @DisplayName("a closing price, what nobody carries, and the fund source all cross the wire")
    void parsesTheSecondSource() throws IOException {
        var response = clientFor(200, """
            {"provider":"alpaca","quotes":[{"symbol":"VFINX","price":"141.92","previous_close":"141.07",
             "as_of":"2026-12-23T21:00:00Z","close_date":"2026-12-23","source":"tiingo"}],"warnings":[],
             "second_source":"tiingo","not_carried":["PLANTRUST"]}
            """).quotes(List.of("VFINX", "PLANTRUST"), List.of("VFINX", "PLANTRUST"));

        assertThat(response.quotes().getFirst().closeDate()).isEqualTo("2026-12-23");
        assertThat(response.quotes().getFirst().source()).isEqualTo("tiingo");
        assertThat(response.secondSource()).isEqualTo("tiingo");
        assertThat(response.safeNotCarried()).containsExactly("PLANTRUST");

        var status = clientFor(200, """
            {"provider":"alpaca","available":true,"detail":null,"fund_source":"tiingo",
             "fund_source_detail":"Mutual funds are priced by Tiingo, once a day at the close."}
            """).status();
        assertThat(status.fundSource()).isEqualTo("tiingo");
        assertThat(status.fundSourceDetail()).startsWith("Mutual funds are priced by Tiingo");
    }

    @Test
    @DisplayName("daily closes cross the wire with the split, the gaps and why nobody could be asked")
    void parsesCloses() throws IOException {
        var answer = clientFor(200, """
            {"symbol":"ZZTEST","source":"alpaca","closes":[{"date":"2025-06-10","close":"9.90",
             "split_factor":"10","source":"alpaca","closes_at":"2025-06-11T05:00:00Z"}],"outcome":"could_not_ask","missing":["2025-06-11"],
             "second_asked":true,"detail":"Tiingo's request limit is used up for now"}
            """).closes("ZZTEST", LocalDate.of(2025, 6, 10), LocalDate.of(2025, 6, 11), true);

        assertThat(answer.outcome()).isEqualTo("could_not_ask");
        assertThat(answer.secondAsked()).isTrue();
        assertThat(answer.missing()).containsExactly(LocalDate.of(2025, 6, 11));
        assertThat(answer.detail()).startsWith("Tiingo");
        var close = answer.closes().getFirst();
        assertThat(close.date()).isEqualTo("2025-06-10");
        assertThat(close.close()).isEqualByComparingTo("9.90");
        assertThat(close.splitFactor()).isEqualByComparingTo("10");
        assertThat(close.source()).isEqualTo("alpaca");
        assertThat(close.closesAt().toInstant()).isEqualTo("2025-06-11T05:00:00Z");
    }
}
