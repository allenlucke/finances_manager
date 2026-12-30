package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import llc.feelingfroggy.finances.ai.AiServiceClient.AiServiceException;
import llc.feelingfroggy.finances.ai.BrokerClient;
import llc.feelingfroggy.finances.ai.BrokerClient.OptionContract;
import llc.feelingfroggy.finances.ai.BrokerClient.OptionContractAnswer;
import llc.feelingfroggy.finances.ai.BrokerClient.OptionContracts;
import llc.feelingfroggy.finances.ai.BrokerClient.PaperAccount;
import llc.feelingfroggy.finances.ai.BrokerClient.PaperPosition;
import llc.feelingfroggy.finances.ai.BrokerClient.WireBrokerStatus;
import llc.feelingfroggy.finances.ai.BrokerClient.WireOrder;
import llc.feelingfroggy.finances.ai.MarketDataClient;
import llc.feelingfroggy.finances.ai.MarketDataClient.QuotesResponse;
import llc.feelingfroggy.finances.ai.MarketDataClient.WireQuote;
import llc.feelingfroggy.finances.ai.MarketDataClient.OptionQuote;
import llc.feelingfroggy.finances.domain.Dates;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import llc.feelingfroggy.finances.domain.OptionTerms;
import llc.feelingfroggy.finances.domain.Security;
import llc.feelingfroggy.finances.domain.TradeOrder;
import llc.feelingfroggy.finances.support.ApiClient;
import llc.feelingfroggy.finances.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * Orders (M7b, D-18) with trading ON and a $1,000 cap, so every gate after the confirmation is
 * exercised. {@link TradingOffTest} covers the default, which is off.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"finances.trading.enabled=true", "finances.trading.daily-notional-cap=1000.00"})
@DisplayName("Orders, with trading on")
class TradingTest extends PostgresIntegrationTest {

    @Autowired private JdbcTemplate jdbc;
    @MockitoBean private MarketDataClient marketData;
    @MockitoBean private BrokerClient broker;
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
        when(broker.status()).thenReturn(new WireBrokerStatus("fake", true, true, true,
            new BigDecimal("100000"), new BigDecimal("100000"), null));
        // A quote for AAPL at 190, so a market order can be sized.
        api.postJson("/api/v1/market/watchlist", Map.of("symbol", "AAPL"));
        when(marketData.quotes(any(), any())).thenReturn(new QuotesResponse("fake", List.of(
            new WireQuote("AAPL", new BigDecimal("190.00"), new BigDecimal("188.00"),
                Instant.parse("2026-09-26T15:00:00Z"), null, "fake")), List.of(), null, List.of()));
        api.postJson("/api/v1/market/quotes/refresh", Map.of());
    }

    private long propose(String quantity) {
        var response = api.postJson("/api/v1/orders", Map.of("symbol", "AAPL", "venue", "paper",
            "side", "buy", "quantity", quantity, "orderType", "market", "proposedBy", "assistant",
            "rationale", "test"));
        assertThat(response.status()).isEqualTo(201);
        return response.json().get("id").asLong();
    }

    private ApiClient.Response confirm(long id, String quantity) {
        return api.postJson("/api/v1/orders/" + id + "/confirm",
            Map.of("symbol", "AAPL", "side", "buy", "quantity", quantity, "actor", "person"));
    }

    @Test
    @DisplayName("a confirmed order is sent with our own id, and learns its fill on sync")
    void confirmSubmitFill() {
        when(broker.submit(any())).thenReturn(new WireOrder("fake", "b-1", "accepted", "new",
            Instant.parse("2026-09-26T15:01:00Z"), null, BigDecimal.ZERO, null));
        long id = propose("2");

        var confirmed = confirm(id, "2");

        assertThat(confirmed.status()).isEqualTo(200);
        assertThat(confirmed.json().get("status").asText()).isEqualTo("accepted");
        assertThat(confirmed.json().get("brokerOrderId").asText()).isEqualTo("b-1");
        assertThat(new BigDecimal(confirmed.json().get("notionalEstimate").asText()))
            .isEqualByComparingTo("380.00");
        var sent = ArgumentCaptor.forClass(BrokerClient.OrderRequest.class);
        verify(broker).submit(sent.capture());
        assertThat(sent.getValue().clientOrderId()).startsWith("fm-");
        assertThat(sent.getValue().quantity()).isEqualTo("2");
        assertThat(sent.getValue().symbol()).isEqualTo("AAPL");

        when(broker.lookup("b-1")).thenReturn(new WireOrder("fake", "b-1", "filled", "filled",
            Instant.parse("2026-09-26T15:01:00Z"), Instant.parse("2026-09-26T15:02:00Z"),
            new BigDecimal("2"), new BigDecimal("189.95")));
        var synced = api.postJson("/api/v1/orders/sync", Map.of());
        assertThat(synced.json().get("changed").asInt()).isEqualTo(1);

        var order = api.get("/api/v1/orders").json().get(0);
        assertThat(order.get("status").asText()).isEqualTo("filled");
        assertThat(new BigDecimal(order.get("filledAvgPrice").asText())).isEqualByComparingTo("189.95");

        // The audit trail: who did what.
        var events = api.get("/api/v1/orders/" + id + "/events").json();
        assertThat(events).extracting(e -> e.get("toStatus").asText())
            .containsExactly("draft", "confirmed", "accepted", "filled");
        assertThat(events).extracting(e -> e.get("actor").asText())
            .containsExactly("assistant", "person", "broker", "broker");
        // And nothing entered the ledger.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM transaction", Integer.class)).isZero();
    }

    @Test
    @DisplayName("a confirmation that does not restate the draft confirms nothing")
    void mismatchedEchoIsRefused() {
        long id = propose("2");

        var wrongQuantity = confirm(id, "3");
        var wrongSide = api.postJson("/api/v1/orders/" + id + "/confirm",
            Map.of("symbol", "AAPL", "side", "sell", "quantity", "2"));

        assertThat(wrongQuantity.status()).isEqualTo(422);
        assertThat(wrongQuantity.body()).contains("does not match the draft");
        assertThat(wrongQuantity.body()).contains("buy 2 AAPL at market");
        assertThat(wrongSide.status()).isEqualTo(422);
        verify(broker, never()).submit(any());
        assertThat(api.get("/api/v1/orders").json().get(0).get("status").asText()).isEqualTo("draft");
    }

    @Test
    @DisplayName("the daily cap refuses the order that would cross it, with the numbers")
    void dailyCapIsEnforced() {
        when(broker.submit(any())).thenReturn(new WireOrder("fake", "b-1", "accepted", "new",
            null, null, BigDecimal.ZERO, null));
        long first = propose("4");      // 760
        var firstConfirm = confirm(first, "4");
        assertThat(firstConfirm.status()).as(firstConfirm.body()).isEqualTo(200);
        long second = propose("2");     // 380 → 1140 > 1000

        var refused = confirm(second, "2");

        assertThat(refused.status()).isEqualTo(422);
        assertThat(refused.body()).contains("Over the daily cap");
        assertThat(refused.body()).contains("760");
        assertThat(refused.body()).contains("1000");
        verify(broker, org.mockito.Mockito.times(1)).submit(any());
        // The refused order is cancelled with the reason on record, and the first is untouched.
        var all = api.get("/api/v1/orders").json();
        assertThat(all.get(0).get("status").asText()).isEqualTo("cancelled");
        assertThat(all.get(1).get("status").asText()).isEqualTo("accepted");
        assertThat(api.get("/api/v1/orders/" + second + "/events").json())
            .extracting(e -> e.get("actor").asText()).containsExactly("assistant", "person", "system");
        var status = api.get("/api/v1/orders/status").json();
        assertThat(new BigDecimal(status.get("usedToday").asText())).isEqualByComparingTo("760.00");
        assertThat(new BigDecimal(status.get("remainingToday").asText())).isEqualByComparingTo("240.00");
        assertThat(status.get("enabled").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("a broker refusal marks the order failed with the broker's sentence")
    void brokerRefusalIsRecorded() {
        when(broker.submit(any())).thenThrow(
            new llc.feelingfroggy.finances.ai.AiServiceClient.AiServiceException("Alpaca rejected the order: insufficient buying power"));
        long id = propose("1");

        var refused = confirm(id, "1");

        assertThat(refused.status()).isEqualTo(422);
        assertThat(refused.body()).contains("insufficient buying power");
        var order = api.get("/api/v1/orders").json().get(0);
        assertThat(order.get("status").asText()).isEqualTo("failed");
        assertThat(order.get("lastError").asText()).contains("insufficient buying power");
    }

    @Test
    @DisplayName("an open order is cancelled through the broker; a draft is cancelled here")
    void cancelling() {
        when(broker.submit(any())).thenReturn(new WireOrder("fake", "b-9", "accepted", "new",
            null, null, BigDecimal.ZERO, null));
        when(broker.cancel("b-9")).thenReturn(new WireOrder("fake", "b-9", "cancelled", "canceled",
            null, null, BigDecimal.ZERO, null));
        long open = propose("1");
        confirm(open, "1");
        long draft = propose("1");

        assertThat(api.postJson("/api/v1/orders/" + open + "/cancel", Map.of()).json()
            .get("status").asText()).isEqualTo("cancelled");
        verify(broker).cancel("b-9");
        assertThat(api.postJson("/api/v1/orders/" + draft + "/cancel", Map.of()).json()
            .get("status").asText()).isEqualTo("cancelled");
        verify(broker, org.mockito.Mockito.times(1)).cancel(anyString());
    }

    @Test
    @DisplayName("a manual ticket stops at confirmed, goes to Fidelity by hand, and is marked placed")
    void manualTicket() {
        var proposed = api.postJson("/api/v1/orders", Map.of("symbol", "AAPL", "venue", "manual",
            "side", "sell", "quantity", "3", "orderType", "limit", "limitPrice", "195.00"));
        long id = proposed.json().get("id").asLong();
        assertThat(new BigDecimal(proposed.json().get("notionalEstimate").asText()))
            .isEqualByComparingTo("585.00");

        var confirmed = api.postJson("/api/v1/orders/" + id + "/confirm",
            Map.of("symbol", "aapl", "side", "sell", "quantity", "3", "limitPrice", "195"));
        assertThat(confirmed.json().get("status").asText()).isEqualTo("confirmed");
        verify(broker, never()).submit(any());

        var placed = api.postJson("/api/v1/orders/" + id + "/placed", Map.of("fillPrice", "195.10"));
        assertThat(placed.json().get("status").asText()).isEqualTo("placed_manually");
        assertThat(new BigDecimal(placed.json().get("filledAvgPrice").asText())).isEqualByComparingTo("195.10");
        // A manual ticket does not count against the paper cap.
        assertThat(new BigDecimal(api.get("/api/v1/orders/status").json().get("usedToday").asText()))
            .isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("a market order with no quote cannot be sized, and says what to do")
    void unsizedOrderIsRefused() {
        var response = api.postJson("/api/v1/orders", Map.of("symbol", "ZZZQ", "venue", "paper",
            "side", "buy", "quantity", "1", "orderType", "market"));

        assertThat(response.status()).isEqualTo(422);
        assertThat(response.body()).contains("Refresh quotes first, or make it a limit order");
    }

    @Test
    @DisplayName("an order is a market order or a limit order, never half of each")
    void anOrderIsOneThing() {
        var both = api.postJson("/api/v1/orders", Map.of("symbol", "AAPL", "venue", "paper",
            "side", "buy", "quantity", "1", "orderType", "market", "limitPrice", "185.00"));
        assertThat(both.status()).isEqualTo(422);
        assertThat(both.json().get("detail").asText()).isEqualTo(
            "A market order has no limit price. Leave the limit empty, or make it a limit order.");

        // With no type given it is a market order, so a limit is refused there too.
        var untyped = api.postJson("/api/v1/orders", Map.of("symbol", "AAPL", "venue", "paper",
            "side", "buy", "quantity", "1", "limitPrice", "185.00"));
        assertThat(untyped.status()).isEqualTo(422);
        assertThat(untyped.json().get("detail").asText()).startsWith("A market order has no limit price.");

        var neither = api.postJson("/api/v1/orders", Map.of("symbol", "AAPL", "venue", "paper",
            "side", "buy", "quantity", "1", "orderType", "limit"));
        assertThat(neither.status()).isEqualTo(422);
        assertThat(neither.json().get("detail").asText()).isEqualTo("A limit order needs a positive limit price");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM trade_order", Integer.class)).isZero();

        // A limit order is still confirmed only by restating its limit.
        long id = api.postJson("/api/v1/orders", Map.of("symbol", "AAPL", "venue", "manual",
            "side", "buy", "quantity", "1", "orderType", "limit", "limitPrice", "185.00")).json().get("id").asLong();
        assertThat(confirm(id, "1").status()).isEqualTo(422);
        assertThat(api.postJson("/api/v1/orders/" + id + "/confirm", Map.of("symbol", "AAPL", "side", "buy",
            "quantity", "1", "limitPrice", "185")).status()).isEqualTo(200);
    }

    // ---------- options on paper (M13f) ----------

    private static final LocalDate TODAY = LocalDate.now(ZoneId.of("America/New_York"));
    private static final LocalDate EXPIRES = TODAY.plusDays(16);

    private static String contract(String kind, String strike, LocalDate expiresOn) {
        return "AAPL" + expiresOn.format(DateTimeFormatter.ofPattern("yyMMdd")) + ("call".equals(kind) ? "C" : "P")
            + String.format("%08d", new BigDecimal(strike).movePointRight(3).longValueExact());
    }

    private static PaperPosition shares(String symbol, String held, String available, String cost) {
        return new PaperPosition(symbol, "us_equity", new BigDecimal(held), new BigDecimal(available),
            cost == null ? null : new BigDecimal(cost), null, null, null, null);
    }

    private static PaperPosition sold(String kind, String strike, int contracts, String price) {
        return new PaperPosition(contract(kind, strike, EXPIRES), "us_option", new BigDecimal(-contracts),
            new BigDecimal(-contracts), new BigDecimal(price), "AAPL", kind, EXPIRES, new BigDecimal(strike));
    }

    /** The paper account, and a broker that has every contract it is asked about. */
    private void paperAccount(int level, String buyingPower, PaperPosition... positions) {
        doReturn(new PaperAccount("alpaca_paper", level, new BigDecimal(buyingPower),
            new BigDecimal(buyingPower), List.of(positions))).when(broker).paperAccount();
        listed("active", true, 100);
    }

    private void listed(String status, boolean tradable, int shares) {
        doAnswer(asked -> {
            String kind = asked.getArgument(1);
            LocalDate expiresOn = asked.getArgument(2);
            BigDecimal strike = asked.getArgument(3);
            return new OptionContractAnswer(new OptionContract(contract(kind, strike.toPlainString(), expiresOn),
                "AAPL", kind, expiresOn, strike, status, tradable, shares, null, null, null));
        }).when(broker).optionContract(any(), any(), any(), any());
    }

    private Map<String, Object> option(String intent, String kind, String strike, int contracts, String limit) {
        return new HashMap<>(Map.of("symbol", "AAPL", "intent", intent, "kind", kind, "expiresOn", EXPIRES.toString(),
            "strike", strike, "contracts", contracts, "limitPrice", limit));
    }

    private ApiClient.Response draft(Map<String, Object> option) {
        return api.postJson("/api/v1/orders/options", option);
    }

    private ApiClient.Response call(String strike, int contracts) {
        return draft(option("covered_call", "call", strike, contracts, "0.50"));
    }

    private ApiClient.Response put(String strike, int contracts) {
        return draft(option("cash_secured_put", "put", strike, contracts, "0.50"));
    }

    private static String said(ApiClient.Response refused) {
        assertThat(refused.status()).as(refused.body()).isEqualTo(422);
        return refused.json().get("detail").asText();
    }

    private static Map<String, Object> restated(Map<String, Object> draft) {
        return new HashMap<>(Map.of("symbol", draft.get("symbol"),
            "side", "buy_to_close".equals(draft.get("intent")) ? "buy" : "sell",
            "quantity", draft.get("contracts"), "limitPrice", draft.get("limitPrice"),
            "option", new HashMap<>(Map.of("intent", draft.get("intent"), "expiresOn", draft.get("expiresOn"),
                "strike", draft.get("strike"), "kind", draft.get("kind")))));
    }

    /** Written down and confirmed. */
    private ApiClient.Response send(Map<String, Object> option) {
        var drafted = draft(option);
        assertThat(drafted.status()).as(drafted.body()).isEqualTo(201);
        return api.postJson("/api/v1/orders/" + drafted.id() + "/confirm", restated(option));
    }

    private void brokerFills(String id, int contracts, String price) {
        when(broker.submit(any())).thenReturn(new WireOrder("alpaca_paper", id, "accepted", "new", null, null,
            BigDecimal.ZERO, null));
        when(broker.lookup(id)).thenReturn(new WireOrder("alpaca_paper", id, "filled", "filled", null, null,
            new BigDecimal(contracts), new BigDecimal(price)));
    }

    /** A fill is not held against the broker's positions until it is a few minutes old. */
    private void later() {
        jdbc.update("UPDATE trade_order SET closed_at = closed_at - interval '1 hour'");
    }

    @Test
    @DisplayName("an option order is one of three things, whole contracts at a limit, and never half of a share order")
    void anOptionOrderIsOneThing() {
        paperAccount(1, "100000", shares("AAPL", "1000", "1000", "100"));
        record Wrong(String field, Object value, String says) {
        }
        for (var wrong : List.of(
            new Wrong("intent", "buy_call", "Nothing else can be written down."),
            new Wrong("intent", "cash_secured_put", "A cash-secured put is a put. This says call."),
            new Wrong("kind", "put", "A covered call is a call. This says put."),
            new Wrong("kind", "both", "An option is a call or a put"),
            new Wrong("kind", null, "An option is a call or a put"),
            new Wrong("orderType", "market", "An option order needs a limit price. The bid and ask here are "
                + "estimates and can be far apart, so a market order could fill a long way from them."),
            new Wrong("limitPrice", null, "needs a limit price above zero"),
            new Wrong("limitPrice", "0", "needs a limit price above zero"),
            new Wrong("limitPrice", "0.505", "whole cents"),
            new Wrong("contracts", "1.5", "Contracts are whole numbers, 1 or more. Each one is 100 shares."),
            new Wrong("contracts", "0", "Contracts are whole numbers"),
            new Wrong("contracts", null, "Contracts are whole numbers"),
            new Wrong("strike", null, "needs a strike above zero"),
            new Wrong("strike", "-5", "needs a strike above zero"),
            new Wrong("expiresOn", null, "needs the day the contract expires"),
            new Wrong("symbol", "BTC/USD", "is not a ticker symbol"))) {
            var body = option("covered_call", "call", "350", 1, "3.10");
            body.put(wrong.field(), wrong.value());
            assertThat(said(draft(body))).as(wrong.toString()).contains(wrong.says());
        }
        assertThat(said(draft(option("cash_secured_put", "put", "5", 1, "5.00"))))
            .isEqualTo("The limit is the premium for one share, and a put is never worth as much as its strike. "
                + "$5.00 is not below $5.00.");
        // None of it was worth asking the broker about.
        verify(broker, never()).optionContract(any(), any(), any(), any());

        // What no request can say, the order itself refuses.
        var security = new Security(1L, "AAPL", null, "unknown", false);
        var terms = new OptionTerms("covered_call", contract("call", "350", EXPIRES), EXPIRES, new BigDecimal("350"),
            "call", null);
        assertThatThrownBy(() -> order(security, "paper", "buy", "day", terms))
            .isInstanceOf(DomainRuleViolation.class).hasMessageContaining("are sold. This says buy.");
        assertThatThrownBy(() -> order(security, "manual", "sell", "day", terms))
            .hasMessageContaining("goes to the paper broker only");
        assertThatThrownBy(() -> order(security, "paper", "sell", "gtc", terms))
            .hasMessageContaining("good for the day only");
        assertThatThrownBy(() -> order(security, "paper", "sell", "day", new OptionTerms("buy_to_close",
            terms.contract(), EXPIRES, terms.strike(), "call", null))).hasMessageContaining("Buying back is a buy.");
        // The name that is sent and what a person reads are one contract.
        assertThatThrownBy(() -> order(security, "paper", "sell", "day", new OptionTerms("covered_call",
            contract("call", "360", EXPIRES), EXPIRES, terms.strike(), "call", null)))
            .hasMessageContaining("is not the AAPL $350.00 call that expires on " + Dates.date(EXPIRES));
        assertThat(order(security, "paper", "sell", "day", terms).describe()).isEqualTo("sell 1 covered AAPL "
            + "$350.00 call that expires on " + Dates.date(EXPIRES) + ", at a limit of $3.10 a share (paper)");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM trade_order", Integer.class)).isZero();
    }

    private static TradeOrder order(Security security, String venue, String side, String goodFor, OptionTerms terms) {
        return new TradeOrder(1L, security, venue, side, BigDecimal.ONE, "limit", new BigDecimal("3.10"), goodFor,
            "person", null, terms);
    }

    @Test
    @DisplayName("a contract the broker does not have, or that cannot be traded, is refused with the reason")
    void theContractIsChecked() {
        paperAccount(1, "100000", shares("AAPL", "1000", "1000", "100"));
        String it = "AAPL $350.00 call that expires on " + Dates.date(EXPIRES);

        listed("inactive", false, 100);
        assertThat(said(call("350", 1))).isEqualTo("The " + it + " cannot be traded now. The broker lists it as inactive.");
        listed("active", false, 100);
        assertThat(said(call("350", 1))).endsWith("lists it as not tradable.");
        listed("active", true, 150);
        assertThat(said(call("350", 1))).contains("is for 150 shares, changed by a merger or a split");
        doReturn(new OptionContractAnswer(null)).when(broker).optionContract(any(), any(), any(), any());
        assertThat(said(call("350", 1))).isEqualTo("The broker has no " + it + ". Pick one from its list.");
        doThrow(new AiServiceException("Alpaca answered 500")).when(broker).optionContract(any(), any(), any(), any());
        assertThat(said(call("350", 1))).isEqualTo("The paper broker could not be asked: Alpaca answered 500.");

        listed("active", true, 100);
        var late = option("covered_call", "call", "350", 1, "3.10");
        late.put("expiresOn", TODAY.toString());
        assertThat(said(draft(late))).endsWith("and this one expires today.");
        late.put("expiresOn", TODAY.minusDays(1).toString());
        assertThat(said(draft(late))).endsWith("expired on " + Dates.date(TODAY.minusDays(1)) + ".");
        assertThat(call("350", 1).status()).isEqualTo(201);
    }

    @Test
    @DisplayName("a call is covered by shares in the paper account that nothing else has a claim on")
    void coverIsCounted() {
        paperAccount(1, "0", shares("AAPL", "100", "100", "100"));
        assertThat(said(call("350", 2)))
            .isEqualTo("2 contracts need 200 shares of AAPL in the paper account, and it has 100 that are free.");
        paperAccount(1, "0", shares("AAPL", "199", "199", "100"));
        assertThat(call("350", 2).status()).isEqualTo(422);
        paperAccount(1, "0", shares("MSFT", "900", "900", "100"));
        assertThat(said(call("350", 1)))
            .isEqualTo("1 contract needs 100 shares of AAPL in the paper account, and it has 0 that are free.");

        // 500 shares, less 100 behind a call already sold there. A put sold has no claim on them.
        paperAccount(1, "0", shares("AAPL", "500", "500", "100"), sold("call", "360", 1, "2"), sold("put", "300", 3, "2"));
        assertThat(call("350", 5).status()).isEqualTo(422);
        // The same whether or not the broker has taken it off what is available already.
        paperAccount(1, "0", shares("AAPL", "500", "400", "100"), sold("call", "360", 1, "2"));
        assertThat(call("350", 5).status()).isEqualTo(422);
        // 200 of the 400 go to this draft, and 50 to a draft that sells shares.
        assertThat(call("350", 2).status()).isEqualTo(201);
        assertThat(call("350", 2).status()).isEqualTo(201);
        var cancelled = api.get("/api/v1/orders").json().get(0).get("id").asLong();
        assertThat(said(call("350", 1))).isEqualTo("1 contract needs 100 shares of AAPL in the paper account, and it "
            + "has 0 that are free. It holds 500, and the rest are promised to calls already sold or to other orders.");
        api.postJson("/api/v1/orders/" + cancelled + "/cancel", Map.of());
        api.postJson("/api/v1/orders", Map.of("symbol", "AAPL", "side", "sell", "quantity", "50"));
        assertThat(said(call("350", 2))).contains("and it has 150 that are free.");
        assertThat(call("350", 1).status()).isEqualTo(201);
    }

    @Test
    @DisplayName("an order at work has a claim on the shares too, for what has not filled of it")
    void coverCountsOrdersAtWork() {
        paperAccount(1, "0", shares("AAPL", "400", "400", "4"));
        when(broker.submit(any())).thenReturn(new WireOrder("alpaca_paper", "b-1", "accepted", "new", null, null,
            BigDecimal.ZERO, null));
        when(broker.lookup("b-1")).thenReturn(new WireOrder("alpaca_paper", "b-1", "partially_filled",
            "partially_filled", null, null, BigDecimal.ONE, new BigDecimal("0.50")));
        assertThat(send(option("covered_call", "call", "5", 2, "0.50")).status()).isEqualTo(200);
        // One of the two filled a moment ago: it is a position now, and only the other is still an order.
        paperAccount(1, "0", shares("AAPL", "400", "400", "4"), sold("call", "5", 1, "0.50"));

        assertThat(said(call("350", 3))).contains("and it has 200 that are free.");
        assertThat(call("350", 2).status()).isEqualTo(201);
    }

    @Test
    @DisplayName("a put needs its strike times its shares in buying power that other puts here have not taken")
    void cashIsCounted() {
        paperAccount(1, "59999.99");
        assertThat(said(put("300", 2))).isEqualTo("2 contracts need $60,000.00 set aside in the paper account, and it "
            + "has $59,999.99 free for options.");
        paperAccount(1, "60000");
        assertThat(put("300", 2).status()).isEqualTo(201);

        paperAccount(1, "90000");
        assertThat(said(put("300.50", 1))).isEqualTo("1 contract needs $30,050.00 set aside in the paper account, and "
            + "it has $30,000.00 free for options. Its options buying power is $90,000.00, and other puts written "
            + "down here take $60,000.00 of it.");
        assertThat(put("300", 1).status()).isEqualTo(201);
    }

    @Test
    @DisplayName("an account at options level 0 is refused with its level, and one that does not say is not called 0")
    void theLevelIsChecked() {
        paperAccount(0, "100000", shares("AAPL", "1000", "1000", "100"));
        String no = "The paper account's options level is 0. Selling a covered call or a cash-secured put needs level 1.";
        assertThat(said(call("350", 1))).isEqualTo(no);
        assertThat(said(put("300", 1))).isEqualTo(no);

        doReturn(new PaperAccount("alpaca_paper", null, null, null, List.of())).when(broker).paperAccount();
        assertThat(said(put("300", 1))).isEqualTo("The broker did not say which options level the paper account has.");
        doReturn(new PaperAccount("alpaca_paper", 1, null, null, List.of())).when(broker).paperAccount();
        assertThat(said(put("300", 1))).startsWith("The broker did not say how much options buying power");
    }

    @Test
    @DisplayName("shares in the app's own books, at another broker, never cover a call")
    void theirOwnHoldingsNeverCount() {
        long user = jdbc.queryForObject("SELECT id FROM app_user", Long.class);
        long books = jdbc.queryForObject("SELECT id FROM ledger_entity WHERE kind = 'personal'", Long.class);
        long account = api.postJson("/api/v1/accounts", Map.of("ledgerEntityId", books, "name", "Elsewhere",
            "accountType", "brokerage")).id();
        long security = jdbc.queryForObject("SELECT id FROM security WHERE symbol = 'AAPL'", Long.class);
        jdbc.update("""
            INSERT INTO holding (user_id, account_id, security_id, as_of, quantity, market_value)
            VALUES (?, ?, ?, ?, 500, 95000)
            """, user, account, security, java.sql.Date.valueOf(TODAY));
        paperAccount(1, "0");

        assertThat(said(call("350", 1)))
            .isEqualTo("1 contract needs 100 shares of AAPL in the paper account, and it has 0 that are free.");
    }

    @Test
    @DisplayName("every part of an option is restated, and a mismatch in any one confirms nothing")
    void eachRestatedFieldMustMatch() {
        paperAccount(1, "100000");
        var put = option("cash_secured_put", "put", "5", 2, "0.50");
        long id = draft(put).id();
        String confirm = "/api/v1/orders/" + id + "/confirm";
        record Slip(String field, Object value, boolean inTheOption) {
        }
        for (var slip : List.of(new Slip("symbol", "MSFT", false), new Slip("side", "buy", false),
                new Slip("quantity", "1", false), new Slip("limitPrice", "0.51", false),
                new Slip("intent", "covered_call", true), new Slip("expiresOn", EXPIRES.plusDays(7).toString(), true),
                new Slip("strike", "5.50", true), new Slip("kind", "call", true))) {
            var echo = restated(put);
            if (slip.inTheOption()) {
                @SuppressWarnings("unchecked")
                var part = (Map<String, Object>) echo.get("option");
                part.put(slip.field(), slip.value());
            } else {
                echo.put(slip.field(), slip.value());
            }
            assertThat(said(api.postJson(confirm, echo))).as(slip.toString()).isEqualTo("The confirmation does not "
                + "match the draft: it is sell 2 cash-secured AAPL $5.00 puts that expire on " + Dates.date(EXPIRES)
                + ", at a limit of $0.50 a share (paper). Restate exactly that to confirm it.");
        }
        // Restated as if it were for shares, and a share order restated as if it were an option.
        assertThat(api.postJson(confirm, Map.of("symbol", "AAPL", "side", "sell", "quantity", "2", "limitPrice", "0.50"))
            .status()).isEqualTo(422);
        long forShares = api.postJson("/api/v1/orders", Map.of("symbol", "AAPL", "side", "sell", "quantity", "2",
            "orderType", "limit", "limitPrice", "0.50")).id();
        assertThat(api.postJson("/api/v1/orders/" + forShares + "/confirm", restated(put)).status()).isEqualTo(422);
        verify(broker, never()).submit(any());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM trade_order WHERE status <> 'draft'", Integer.class)).isZero();
    }

    @Test
    @DisplayName("the daily cap counts what an option promises, its strike times its shares, and not its premium")
    void theCapCountsWhatIsPromised() {
        paperAccount(1, "100000", shares("AAPL", "1000", "1000", "4"));
        when(broker.submit(any())).thenReturn(new WireOrder("alpaca_paper", "b-1", "accepted", "new", null, null,
            BigDecimal.ZERO, null));
        when(broker.lookup("b-1")).thenReturn(new WireOrder("alpaca_paper", "b-1", "accepted", "new", null, null,
            BigDecimal.ZERO, null));

        // One put at $5 is $500, for a premium of $50. One call at $5 is $500 more: exactly the cap of $1,000.
        var first = send(option("cash_secured_put", "put", "5", 1, "0.50"));
        assertThat(first.status()).as(first.body()).isEqualTo(200);
        assertThat(new BigDecimal(first.json().get("notionalEstimate").asText())).isEqualByComparingTo("500");
        assertThat(send(option("covered_call", "call", "5", 1, "0.50")).status()).isEqualTo(200);
        assertThat(new BigDecimal(api.get("/api/v1/orders/status").json().get("usedToday").asText()))
            .isEqualByComparingTo("1000");

        assertThat(said(send(option("cash_secured_put", "put", "0.50", 1, "0.01")))).startsWith("Over the daily cap: ")
            .contains("this order adds 50.0000, and the cap is 1000.00 (TRADING_DAILY_CAP).")
            .contains("counts at its strike times its shares, not at its premium");
        verify(broker, org.mockito.Mockito.times(2)).submit(any());
    }

    @Test
    @DisplayName("just over the cap on its own is refused too")
    void justOverTheCap() {
        paperAccount(1, "100000");
        assertThat(said(send(option("cash_secured_put", "put", "10.01", 1, "0.50")))).startsWith("Over the daily cap: ");
        verify(broker, never()).submit(any());
    }

    @Test
    @DisplayName("an option order is sent by its contract's name, its events name who, and its fill is no money of ours")
    void anOptionFills() {
        paperAccount(1, "100000");
        var before = api.get("/api/v1/reports/net-worth").body();
        brokerFills("b-1", 1, "0.55");
        var put = option("cash_secured_put", "put", "5", 1, "0.50");
        put.put("proposedBy", "assistant");

        var sent = send(put);

        assertThat(sent.json().get("status").asText()).isEqualTo("accepted");
        var asked = ArgumentCaptor.forClass(BrokerClient.OrderRequest.class);
        verify(broker).submit(asked.capture());
        var order = asked.getValue();
        assertThat(List.of(order.symbol(), order.side(), order.quantity(), order.orderType(), order.limitPrice(),
            order.timeInForce())).containsExactly(contract("put", "5", EXPIRES), "sell", "1", "limit", "0.5", "day");
        assertThat(api.postJson("/api/v1/orders/sync", Map.of()).json().get("changed").asInt()).isEqualTo(1);
        var events = api.get("/api/v1/orders/" + sent.id() + "/events").json();
        assertThat(events).extracting(e -> e.get("toStatus").asText())
            .containsExactly("draft", "confirmed", "accepted", "filled");
        assertThat(events).extracting(e -> e.get("actor").asText())
            .containsExactly("assistant", "person", "broker", "broker");

        assertThat(jdbc.queryForObject("SELECT count(*) FROM transaction", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM holding", Integer.class)).isZero();
        assertThat(api.get("/api/v1/reports/net-worth").body()).isEqualTo(before);
    }

    @Test
    @DisplayName("a refusal by the broker is passed on in its words")
    void theBrokersOwnNo() {
        paperAccount(1, "100000");
        when(broker.submit(any())).thenThrow(new AiServiceException("Alpaca rejected the order: not enough of it"));
        assertThat(said(send(option("cash_secured_put", "put", "5", 1, "0.50"))))
            .isEqualTo("The broker refused the order: Alpaca rejected the order: not enough of it");
        var order = api.get("/api/v1/orders").json().get(0);
        assertThat(order.get("status").asText()).isEqualTo("failed");
        assertThat(order.get("lastError").asText()).contains("not enough of it");
    }

    @Test
    @DisplayName("the account is asked again before anything is sent, and could not ask is not a no")
    void checkedAgainBeforeSending() {
        paperAccount(1, "100000", shares("AAPL", "100", "100", "4"));
        var call = option("covered_call", "call", "5", 1, "0.50");
        long id = draft(call).id();
        doThrow(new AiServiceException("Alpaca rate limit reached; try again shortly")).when(broker).paperAccount();

        assertThat(said(api.postJson("/api/v1/orders/" + id + "/confirm", restated(call)))).isEqualTo(
            "The paper broker could not be asked: Alpaca rate limit reached; try again shortly. The order stays "
                + "confirmed and was not sent.");
        assertThat(api.get("/api/v1/orders").json().get(0).get("status").asText()).isEqualTo("confirmed");

        org.mockito.Mockito.reset(broker);
        paperAccount(1, "100000", shares("AAPL", "99", "99", "4"));
        assertThat(said(api.postJson("/api/v1/orders/" + id + "/confirm", restated(call)))).endsWith(
            "and it has 99 that are free. The order is cancelled and was not sent.");
        verify(broker, never()).submit(any());
        var events = api.get("/api/v1/orders/" + id + "/events").json();
        assertThat(events).extracting(e -> e.get("toStatus").asText())
            .containsExactly("draft", "confirmed", "confirmed", "confirmed", "cancelled");
        assertThat(events).extracting(e -> e.get("actor").asText())
            .containsExactly("person", "person", "system", "person", "system");
    }

    @Test
    @DisplayName("only a contract sold here is bought back, never more than is short, and never twice")
    void boughtBack() {
        // Two sold by hand at the broker. This app did not sell them.
        paperAccount(1, "100000", sold("put", "4", 2, "0.40"));
        var back = option("buy_to_close", "put", "4", 1, "0.20");
        assertThat(said(draft(back))).isEqualTo("This app did not sell the AAPL $4.00 put that expires on "
            + Dates.date(EXPIRES) + ", so it does not buy it back.");
        var open = api.get("/api/v1/orders/options/open").json().get("open").get(0);
        assertThat(open.get("description").asText()).isEqualTo("2 AAPL $4.00 puts");
        assertThat(open.get("closable").asInt()).isZero();

        // Two sold here at $0.55.
        brokerFills("b-1", 2, "0.55");
        assertThat(send(option("cash_secured_put", "put", "4", 2, "0.50")).status()).isEqualTo(200);
        api.postJson("/api/v1/orders/sync", Map.of());
        paperAccount(1, "100000", sold("put", "4", 4, "0.55"));
        open = api.get("/api/v1/orders/options/open").json().get("open").get(0);
        assertThat(new BigDecimal(open.get("takenIn").asText())).isEqualByComparingTo("220.00");
        assertThat(open.get("closable").asInt()).isEqualTo(2);
        back.put("contracts", 3);
        assertThat(said(draft(back))).startsWith("There are 2 of the AAPL $4.00 put that expires on ")
            .endsWith("left to buy back, and this order is for 3. Buying more than was sold would be a new purchase.");
        // One was assigned since: the account is short one, whatever was sold.
        paperAccount(1, "100000", sold("put", "4", 1, "0.55"));
        back.put("contracts", 2);
        assertThat(said(draft(back))).startsWith("There is 1 of the ");

        // No level and no cash is needed to end a promise.
        paperAccount(0, "0", sold("put", "4", 2, "0.55"));
        back.put("contracts", 1);
        var drafted = draft(back);
        assertThat(drafted.status()).as(drafted.body()).isEqualTo(201);
        assertThat(drafted.json().get("side").asText()).isEqualTo("buy");
        // It counts at what it can cost: $0.20 for 100 shares.
        assertThat(new BigDecimal(drafted.json().get("notionalEstimate").asText())).isEqualByComparingTo("20");
        assertThat(drafted.json().get("option").get("meaning").get("says")).extracting(s -> s.asText()).containsExactly(
            "You pay at most $20.00: $0.20 a share for 100 shares.",
            "It brought in $55.00 when sold, so at this limit the two together make $35.00.",
            "Once it is bought back, nothing more is owed on it.");
        // The draft has a claim on one of the two.
        back.put("contracts", 2);
        assertThat(said(draft(back))).startsWith("There is 1 of the ");

        // Gone before it was confirmed: a buy then would be a new purchase, so it is not sent.
        paperAccount(1, "100000");
        back.put("contracts", 1);
        assertThat(said(api.postJson("/api/v1/orders/" + drafted.id() + "/confirm", restated(back))))
            .contains("There are 0 of the ").endsWith("The order is cancelled and was not sent.");
        verify(broker, org.mockito.Mockito.times(1)).submit(any());
    }

    @Test
    @DisplayName("what the paper account no longer has is said once, from its positions, and guessed at by nobody")
    void whatBecameOfIt() {
        paperAccount(1, "100000", shares("AAPL", "200", "200", "4"));
        brokerFills("b-1", 2, "0.55");
        send(option("covered_call", "call", "5", 2, "0.50"));
        api.postJson("/api/v1/orders/sync", Map.of());
        // Filled a moment ago and not among the positions yet: nothing is said.
        api.postJson("/api/v1/orders/sync", Map.of());
        assertThat(outcomes()).isEmpty();
        later();
        paperAccount(1, "100000", shares("AAPL", "200", "200", "4"), sold("call", "5", 2, "0.55"));
        api.postJson("/api/v1/orders/sync", Map.of());
        assertThat(outcomes()).isEmpty();
        // Could not ask is not gone.
        doThrow(new AiServiceException("Alpaca answered 500")).when(broker).paperAccount();
        api.postJson("/api/v1/orders/sync", Map.of());
        assertThat(outcomes()).isEmpty();
        assertThat(api.get("/api/v1/orders/options/open").json().get("failure").asText())
            .isEqualTo("The paper broker could not be asked: Alpaca answered 500.");

        // One is gone, 16 days early, and so are 100 shares.
        org.mockito.Mockito.reset(broker);
        paperAccount(1, "100000", shares("AAPL", "100", "100", "4"), sold("call", "5", 1, "0.55"));
        api.postJson("/api/v1/orders/sync", Map.of());
        api.postJson("/api/v1/orders/sync", Map.of());
        assertThat(outcomes()).containsExactly("The paper account no longer has 1 AAPL $5.00 call sold here. Its last "
            + "day is " + Dates.date(EXPIRES) + ", so it was assigned early or closed outside this app. If assigned, "
            + "100 shares were sold at $5.00 each. The account now holds 100 shares of AAPL.");

        // The other ran to its last day.
        LocalDate over = TODAY.minusDays(1);
        jdbc.update("UPDATE trade_order SET option_expires_on = ?", java.sql.Date.valueOf(over));
        paperAccount(1, "100000", shares("AAPL", "100", "100", "4"));
        api.postJson("/api/v1/orders/sync", Map.of());
        assertThat(outcomes()).hasSize(2).first().isEqualTo("The paper account no longer has 1 AAPL $5.00 call sold "
            + "here. Its last day was " + Dates.date(over) + ". If assigned, 100 shares were sold at $5.00 each. If "
            + "not, it expired and no shares changed hands. The account now holds 100 shares of AAPL.");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM transaction", Integer.class)).isZero();
    }

    private List<String> outcomes() {
        var notes = new ArrayList<String>();
        api.get("/api/v1/orders/options/open").json().get("outcomes").forEach(o -> notes.add(o.get("note").asText()));
        return notes;
    }

    @Test
    @DisplayName("strikes come nearest the share's price first, and what could not be asked says so")
    void whatThereIsToPick() {
        List<OptionContract> listed = List.of("185", "190", "195", "200").stream()
            .map(s -> new OptionContract(contract("call", s, EXPIRES), "AAPL", "call", EXPIRES, new BigDecimal(s),
                "active", true, 100, null, null, null)).toList();
        when(broker.optionContracts("AAPL", "call", EXPIRES)).thenReturn(new OptionContracts(listed, true));
        when(broker.optionContracts("MSFT", "call", EXPIRES)).thenReturn(new OptionContracts(listed.reversed(), true));
        String strikes = "/api/v1/orders/options/strikes?kind=call&expiresOn=" + EXPIRES + "&symbol=";

        // The share is at $190.00.
        var near = api.get(strikes + "aapl").json();
        assertThat(near.get("strikes")).extracting(s -> s.get("strike").asInt()).containsExactly(190, 185, 195, 200);
        assertThat(near.get("sharePrice").decimalValue()).isEqualByComparingTo("190");
        // Nobody has a price for this one, so they begin with the lowest.
        var far = api.get(strikes + "MSFT").json();
        assertThat(far.get("sharePrice").isNull()).isTrue();
        assertThat(far.get("strikes")).extracting(s -> s.get("strike").asInt()).containsExactly(185, 190, 195, 200);

        when(broker.optionExpirations("AAPL", "put")).thenThrow(new BrokerClient.BrokerOff("TRADING_BROKER is 'none'."));
        var off = api.get("/api/v1/orders/options/expirations?symbol=AAPL&kind=put").json();
        assertThat(off.get("failure").asText()).isEqualTo("TRADING_BROKER is 'none'.");

        String estimate = "/api/v1/orders/options/estimate?symbol=AAPL&kind=call&strike=190&expiresOn=" + EXPIRES;
        when(marketData.optionQuote(any(), any(), any(), any())).thenReturn(new OptionQuote("x", "found",
            new BigDecimal("3.0"), null, Instant.parse("2026-12-30T15:00:00Z"), null));
        assertThat(api.get(estimate).json().get("bid").decimalValue()).isEqualByComparingTo("3");
        assertThat(api.get(estimate).json().get("ask").isNull()).isTrue();
        doThrow(new MarketDataClient.MarketDataOff("It is off.")).when(marketData).optionQuote(any(), any(), any(), any());
        assertThat(api.get(estimate).json().get("failure").asText()).isEqualTo("It is off.");
    }

    @Test
    @DisplayName("the database refuses an option half written, and one with a strategy on it")
    void theDatabaseSaysSoToo() {
        paperAccount(1, "100000");
        put("300", 2);
        for (String wrong : List.of("strategy_id = 1", "option_strike = NULL", "venue = 'manual'", "quantity = 1.5",
                "side = 'buy'", "option_kind = 'call'", "order_type = 'market'")) {
            assertThatThrownBy(() -> jdbc.update("UPDATE trade_order SET " + wrong)).as(wrong)
                .hasMessageContaining("ck_trade_order_option");
        }
    }

    @Test
    @DisplayName("a draft for an option that waits is named under Needs a look by its contract")
    void namedUnderNeedsALook() {
        paperAccount(1, "100000");
        put("300", 2);
        jdbc.update("UPDATE trade_order SET created_at = created_at - interval '3 days'");
        assertThat(api.get("/api/v1/digest/preview").body()).contains("(sell 2 AAPL $300.00 puts) has waited 72 hours");
    }
}
