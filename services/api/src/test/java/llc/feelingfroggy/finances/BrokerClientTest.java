package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import llc.feelingfroggy.finances.ai.AiServiceClient.AiServiceException;
import llc.feelingfroggy.finances.ai.BrokerClient;
import llc.feelingfroggy.finances.config.AiServiceProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

/** The options questions on the wire (M13f), against a server on this machine. */
@DisplayName("The broker client")
class BrokerClientTest {

    private static final LocalDate JANUARY = LocalDate.of(2027, 1, 15);

    private final List<String> asked = new ArrayList<>();
    private HttpServer server;
    private BrokerClient client;
    private int status = 200;
    private String body;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            asked.add(exchange.getRequestURI().toString());
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        client = new BrokerClient(new AiServiceProperties("http://localhost:" + server.getAddress().getPort(),
            Duration.ofSeconds(5)), RestClient.builder());
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    @DisplayName("one contract is asked for by what it is, and none is an answer")
    void oneContract() {
        body = """
            {"contract":{"symbol":"AAPL270115C00350000","underlying":"AAPL","kind":"call","expires_on":"2027-01-15",
             "strike":"350","status":"active","tradable":true,"shares":100,"close_price":"3.10",
             "close_date":"2026-12-28","open_interest":6}}""";

        var found = client.optionContract("AAPL", "call", JANUARY, new BigDecimal("350.00")).contract();

        assertThat(asked).containsExactly(
            "/broker/options/contract?underlying=AAPL&kind=call&expires_on=2027-01-15&strike=350.00");
        assertThat(found.symbol()).isEqualTo("AAPL270115C00350000");
        assertThat(found.expiresOn()).isEqualTo(JANUARY);
        assertThat(found.tradable()).isTrue();
        assertThat(found.shares()).isEqualTo(100);
        body = "{\"contract\":null}";
        assertThat(client.optionContract("AAPL", "call", JANUARY, BigDecimal.TEN).contract()).isNull();
    }

    @Test
    @DisplayName("what the paper account has, sold ones below zero, and nothing taken for zero")
    void paperAccount() {
        body = """
            {"broker":"alpaca_paper","options_level":1,"options_buying_power":"60000.50","cash":null,"positions":[
             {"symbol":"AAPL","asset_class":"us_equity","quantity":"200","quantity_available":"100",
              "average_entry_price":"300.25","root":null,"kind":null,"expires_on":null,"strike":null},
             {"symbol":"AAPL270115C00350000","asset_class":"us_option","quantity":"-1","quantity_available":null,
              "average_entry_price":"3.05","root":"AAPL","kind":"call","expires_on":"2027-01-15","strike":"350"}]}""";

        var account = client.paperAccount();

        assertThat(account.optionsLevel()).isEqualTo(1);
        assertThat(account.optionsBuyingPower()).isEqualByComparingTo("60000.50");
        assertThat(account.cash()).isNull();
        assertThat(account.positions().getFirst().quantityAvailable()).isEqualByComparingTo("100");
        assertThat(account.positions().getLast().quantity()).isEqualByComparingTo("-1");
        assertThat(account.positions().getLast().expiresOn()).isEqualTo(JANUARY);
    }

    @Test
    @DisplayName("no broker is a state and a refusal is a fault, each with the service's sentence")
    void refusals() {
        status = 503;
        body = "{\"detail\":\"TRADING_BROKER is 'none'.\"}";
        assertThatThrownBy(() -> client.optionExpirations("AAPL", "call"))
            .isInstanceOf(BrokerClient.BrokerOff.class).hasMessage("TRADING_BROKER is 'none'.");
        status = 502;
        body = "{\"detail\":\"Alpaca answered 500\"}";
        assertThatThrownBy(() -> client.optionContracts("AAPL", "call", JANUARY))
            .isInstanceOf(AiServiceException.class).hasMessage("Alpaca answered 500");
    }
}
