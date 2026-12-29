package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import llc.feelingfroggy.finances.ai.AiServiceClient;
import llc.feelingfroggy.finances.config.AiServiceProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

/**
 * No database, no Spring context — this runs anywhere, including CI without Postgres.
 *
 * <p>The refusal cases drive the client against the JDK's own HTTP server answering as FastAPI
 * does, so what is asserted is what production receives — not a mocked exception carrying the
 * sentence the test wants to see, which is how the parser's reasons went unshown for two weeks.
 */
class AiServiceClientTest {

    private static final byte[] A_FILE = "Date,Description,Amount\n".getBytes(StandardCharsets.UTF_8);

    /** A parser that answers every upload with one fixed status and body. */
    private static AiServiceClient parserAnswering(int status, String body) throws IOException {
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
        var properties = new AiServiceProperties(
            "http://localhost:" + server.getAddress().getPort(), Duration.ofSeconds(5));
        return new AiServiceClient(properties, RestClient.builder());
    }

    @Test
    @DisplayName("a parser's 422 verdict is the exception message, word for word")
    void aRefusalCarriesTheParsersOwnSentence() throws IOException {
        var client = parserAnswering(422,
            "{\"detail\":\"The columns of this CSV are not ones that can be read here, so nothing was imported.\"}");

        assertThatThrownBy(() -> client.parseCsv(A_FILE, "x.csv", "1"))
            .isInstanceOf(AiServiceClient.AiServiceException.class)
            .hasMessage("The columns of this CSV are not ones that can be read here, so nothing was imported.");
    }

    @Test
    @DisplayName("rows the parser sends apart because their shares were rounded to 0 arrive, and are none when it sends none")
    void roundedRowsArrive() throws IOException {
        var parsed = parserAnswering(200, """
            {"source_format": "share_history", "transactions": [], "warnings": [], "movements": [],
             "rounded_to_zero": [{"trade_date": "2025-06-10", "description": "Rebalance PLAN01", "symbol": "PLAN01",
              "security_name": "Plan Fund", "quantity": "0", "cash": "0", "kind": "cash", "readable": false}]}
            """).parseCsv("x".getBytes(StandardCharsets.UTF_8), "plan.csv", "ref");
        assertThat(parsed.safeRoundedToZero()).singleElement().satisfies(row -> {
            assertThat(row.description()).isEqualTo("Rebalance PLAN01");
            assertThat(row.readable()).isFalse();
        });
        var without = parserAnswering(200, """
            {"source_format": "share_history", "transactions": [], "warnings": []}
            """).parseCsv("x".getBytes(StandardCharsets.UTF_8), "plan.csv", "ref");
        assertThat(without.safeRoundedToZero()).isEmpty();
    }

    @Test
    @DisplayName("a positions refusal is passed through the same way")
    void aPositionsRefusalCarriesTheParsersOwnSentence() throws IOException {
        var client = parserAnswering(422,
            "{\"detail\":\"This is not a list of what an account holds (a positions file): it has no column named Symbol.\"}");

        assertThatThrownBy(() -> client.parsePositions(A_FILE, "x.csv"))
            .isInstanceOf(AiServiceClient.AiServiceException.class)
            .hasMessageStartingWith("This is not a list of what an account holds");
    }

    @Test
    @DisplayName("a PDF goes to its own parser byte for byte, and what the parser says comes back")
    void aPdfReachesItsOwnParser() throws IOException {
        // Bytes that are not text in any encoding: a PDF is mostly these.
        byte[] pdf = {'%', 'P', 'D', 'F', '-', '1', '.', '4', '\n', (byte) 0xff, 0, (byte) 0x80, '\r', '\n'};
        var path = new java.util.concurrent.atomic.AtomicReference<String>();
        var received = new java.util.concurrent.atomic.AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            path.set(exchange.getRequestURI().toString());
            received.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1));
            byte[] body = """
                {"source_format":"pdf","warnings":["Checked: it adds up."],
                 "transactions":[{"transaction_date":"2026-12-14","description":"SHOP","amount":"84.31",
                                  "direction":"debit","dedupe_key":"k","is_probable_transfer":false,
                                  "is_probable_refund":false}],
                 "statement":{"period_start":"2026-12-12","period_end":"2027-01-11",
                              "opening_balance":"1000.00","closing_balance":"915.69"}}"""
                .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var client = new AiServiceClient(new AiServiceProperties(
                "http://localhost:" + server.getAddress().getPort(), Duration.ofSeconds(5)), RestClient.builder());

            var result = client.parsePdf(pdf, "january.pdf", "7");

            assertThat(path.get()).isEqualTo("/parse/pdf?account_ref=7");
            assertThat(received.get()).contains(new String(pdf, StandardCharsets.ISO_8859_1));
            assertThat(result.warnings()).containsExactly("Checked: it adds up.");
            assertThat(result.transactions()).hasSize(1);
            assertThat(result.statement().openingBalance()).isEqualByComparingTo("1000.00");
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("a refused PDF carries the parser's own sentence")
    void aPdfRefusalCarriesTheParsersOwnSentence() throws IOException {
        var client = parserAnswering(422, "{\"detail\":\"This PDF is locked with a password.\"}");

        assertThatThrownBy(() -> client.parsePdf(A_FILE, "x.pdf", "1"))
            .isInstanceOf(AiServiceClient.AiServiceException.class)
            .hasMessage("This PDF is locked with a password.");
    }

    @Test
    @DisplayName("a server fault gets the fixed sentence, never the body")
    void aFaultGetsTheFixedSentence() throws IOException {
        var client = parserAnswering(500, "{\"detail\":\"Traceback (most recent call last) …\"}");

        assertThatThrownBy(() -> client.parseCsv(A_FILE, "x.csv", "1"))
            .isInstanceOf(AiServiceClient.AiServiceException.class)
            .hasMessage("The statement could not be parsed.");
    }

    @Test
    @DisplayName("FastAPI's validation list is not a sentence and is not echoed")
    void aValidationListGetsTheFixedSentence() throws IOException {
        var client = parserAnswering(422,
            "{\"detail\":[{\"loc\":[\"body\",\"file\"],\"msg\":\"field required\"}]}");

        assertThatThrownBy(() -> client.parseCsv(A_FILE, "x.csv", "1"))
            .isInstanceOf(AiServiceClient.AiServiceException.class)
            .hasMessage("The statement could not be parsed.");
    }

    @Test
    @DisplayName("a detail longer than a verdict is cut, not shown whole")
    void aLongDetailIsCut() {
        String verdict = AiServiceClient.detailOf("{\"detail\":\"" + "x".repeat(1000) + "\"}");

        assertThat(verdict).hasSize(AiServiceClient.MAX_DETAIL_LENGTH);
        assertThat(verdict).endsWith("…");
    }

    @Test
    void reportsUnreachableWhenAiServiceIsDown() {
        var properties = new AiServiceProperties("http://localhost:59999", Duration.ofMillis(250));
        var client = new AiServiceClient(properties, RestClient.builder());

        assertThat(client.health()).isEqualTo("unreachable");
    }

    @Test
    void appliesDefaultsForBlankConfiguration() {
        var properties = new AiServiceProperties("  ", null);

        assertThat(properties.baseUrl()).isEqualTo("http://localhost:8000");
        assertThat(properties.timeout()).isEqualTo(Duration.ofSeconds(30));
    }
}
