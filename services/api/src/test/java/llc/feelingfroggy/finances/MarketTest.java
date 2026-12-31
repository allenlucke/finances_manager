package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import llc.feelingfroggy.finances.ai.MarketDataClient;
import llc.feelingfroggy.finances.ai.MarketDataClient.MarketStatus;
import llc.feelingfroggy.finances.ai.MarketDataClient.QuotesResponse;
import llc.feelingfroggy.finances.ai.MarketDataClient.WireQuote;
import llc.feelingfroggy.finances.domain.Holding;
import llc.feelingfroggy.finances.domain.Security;
import llc.feelingfroggy.finances.repo.AccountRepository;
import llc.feelingfroggy.finances.repo.HoldingRepository;
import llc.feelingfroggy.finances.repo.SecurityRepository;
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
 * Watching the market (M7a), as the browser and the MCP tools drive it. The vendor is stubbed at
 * the client; everything on this side of it — storing, deduping, the alert edge detector, the
 * holdings-at-market view — is real.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("Watching the market")
class MarketTest extends PostgresIntegrationTest {

    @Autowired private JdbcTemplate jdbc;
    @Autowired private SecurityRepository securities;
    @Autowired private HoldingRepository holdings;
    @Autowired private AccountRepository accounts;
    @MockitoBean private MarketDataClient marketData;
    @LocalServerPort private int port;

    private ApiClient api;
    private long userId;
    private long brokerageId;

    @BeforeEach
    void setUp() {
        cleanDatabase(jdbc);
        api = new ApiClient(port);
        api.primeCsrf();
        api.postJson("/api/v1/setup", Map.of("email", "owner@finances.invalid",
            "displayName", "Owner", "password", "a-long-enough-passphrase"));
        api.login("owner@finances.invalid", "a-long-enough-passphrase");
        userId = jdbc.queryForObject("SELECT id FROM app_user", Long.class);
        long entityId = api.get("/api/v1/entities").json().get(0).get("id").asLong();
        brokerageId = api.postJson("/api/v1/accounts", Map.of("name", "Brokerage",
            "accountType", "BROKERAGE", "ledgerEntityId", entityId)).id();
        when(marketData.status()).thenReturn(new MarketStatus("fake", true, null));
    }

    private static WireQuote quote(String symbol, String price, String previousClose, String asOf) {
        return new WireQuote(symbol, new BigDecimal(price),
            previousClose == null ? null : new BigDecimal(previousClose), Instant.parse(asOf), null, "fake");
    }

    private void vendorAnswers(WireQuote... quotes) {
        when(marketData.quotes(any(), any())).thenReturn(new QuotesResponse("fake", List.of(quotes), List.of(), null, List.of()));
    }

    private ApiClient.Response refresh() {
        return api.postJson("/api/v1/market/quotes/refresh", Map.of());
    }

    @Test
    @DisplayName("watching a symbol, refreshing, and reading the quote back with today's move")
    void watchRefreshRead() {
        var watched = api.postJson("/api/v1/market/watchlist", Map.of("symbol", " aapl ", "note", "maybe"));
        assertThat(watched.status()).isEqualTo(201);
        assertThat(watched.json().get("symbol").asText()).isEqualTo("AAPL");
        vendorAnswers(quote("AAPL", "189.30", "187.10", "2026-09-25T19:59:58Z"));

        var first = refresh();

        assertThat(first.status()).isEqualTo(200);
        assertThat(first.json().get("fetched").asInt()).isEqualTo(1);
        assertThat(first.json().get("stored").asInt()).isEqualTo(1);
        var captor = ArgumentCaptor.forClass(List.class);
        org.mockito.Mockito.verify(marketData).quotes(captor.capture(), any());
        assertThat(captor.getValue()).containsExactly("AAPL");

        var rows = api.get("/api/v1/market/quotes").json();
        assertThat(rows).hasSize(1);
        var aapl = rows.get(0);
        assertThat(new BigDecimal(aapl.get("price").asText())).isEqualByComparingTo("189.30");
        // (189.30 - 187.10) / 187.10 = 1.1758%
        assertThat(new BigDecimal(aapl.get("changePct").asText())).isEqualByComparingTo("1.1758");
        assertThat(aapl.get("source").asText()).isEqualTo("fake");
        assertThat(aapl.get("watched").asBoolean()).isTrue();
        assertThat(aapl.get("held").asBoolean()).isFalse();

        // Polling between trades re-reads the same last trade: one row per moment, not per poll.
        var again = refresh();
        assertThat(again.json().get("stored").asInt()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM quote", Integer.class)).isEqualTo(1);
    }

    @Test
    @DisplayName("held symbols are refreshed too, and a holding is valued at the quote beside its snapshot")
    void holdingsAtMarket() {
        var fund = securities.save(new Security(userId, "FXAIX", "Fidelity 500 Index", "mutual_fund", false));
        var cash = securities.save(new Security(userId, "SPAXX", "Government Money Market", "money_market", true));
        var account = accounts.findById(brokerageId).orElseThrow();
        var position = new Holding(userId, account, fund, LocalDate.of(2026, 8, 27), new BigDecimal("2000.00"));
        position.setQuantity(new BigDecimal("10"));
        position.setLastPrice(new BigDecimal("200.00"));
        holdings.save(position);
        holdings.save(new Holding(userId, account, cash, LocalDate.of(2026, 8, 27), new BigDecimal("900.00")));
        vendorAnswers(quote("FXAIX", "201.44", "200.90", "2026-09-25T20:00:00Z"));

        refresh();
        var captor = ArgumentCaptor.forClass(List.class);
        org.mockito.Mockito.verify(marketData).quotes(captor.capture(), any());
        // The fund is asked for; the cash sweep is not — a dollar is worth a dollar.
        assertThat(captor.getValue()).containsExactly("FXAIX");

        var rows = api.get("/api/v1/market/holdings").json();
        assertThat(rows).hasSize(2);
        var fundRow = rows.get(0).get("symbol").asText().equals("FXAIX") ? rows.get(0) : rows.get(1);
        var cashRow = fundRow == rows.get(0) ? rows.get(1) : rows.get(0);
        assertThat(new BigDecimal(fundRow.get("snapshotValue").asText())).isEqualByComparingTo("2000.00");
        assertThat(new BigDecimal(fundRow.get("liveValue").asText())).isEqualByComparingTo("2014.40");
        assertThat(fundRow.get("quoteSource").asText()).isEqualTo("fake");
        assertThat(new BigDecimal(cashRow.get("liveValue").asText())).isEqualByComparingTo("900.00");
        assertThat(cashRow.get("livePrice").isNull()).isTrue();

        // The rule that matters: a quote never replaces the snapshot in the balance or net worth.
        assertThat(jdbc.queryForObject("SELECT balance FROM v_account_balance WHERE account_id = ?",
            BigDecimal.class, brokerageId)).isEqualByComparingTo("2900.00");
        assertThat(api.get("/api/v1/market/quotes").json().get(0).get("held").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("an alert fires once on the crossing, stays quiet while the condition holds, and re-arms")
    void alertFiresOnTheEdge() {
        var created = api.postJson("/api/v1/market/alerts", Map.of("symbol", "AAPL", "rule", "above",
            "threshold", "190", "note", "take profit"));
        assertThat(created.status()).isEqualTo(201);
        assertThat(created.json().get("armed").asBoolean()).isTrue();

        vendorAnswers(quote("AAPL", "189.00", "187.10", "2026-09-25T15:00:00Z"));
        assertThat(refresh().json().get("alertsFired").asInt()).isZero();

        vendorAnswers(quote("AAPL", "191.00", "187.10", "2026-09-25T15:05:00Z"));
        assertThat(refresh().json().get("alertsFired").asInt()).isEqualTo(1);
        // Still above: quiet.
        vendorAnswers(quote("AAPL", "192.00", "187.10", "2026-09-25T15:10:00Z"));
        assertThat(refresh().json().get("alertsFired").asInt()).isZero();
        // Back below: re-armed, no event.
        vendorAnswers(quote("AAPL", "185.00", "187.10", "2026-09-25T15:15:00Z"));
        assertThat(refresh().json().get("alertsFired").asInt()).isZero();
        assertThat(api.get("/api/v1/market/alerts").json().get(0).get("armed").asBoolean()).isTrue();
        // Crosses again: fires again.
        vendorAnswers(quote("AAPL", "195.00", "187.10", "2026-09-25T15:20:00Z"));
        assertThat(refresh().json().get("alertsFired").asInt()).isEqualTo(1);

        var events = api.get("/api/v1/market/alerts/events").json();
        assertThat(events).hasSize(2);
        assertThat(events.get(0).get("message").asText()).isEqualTo("AAPL is above 190: 195");
        assertThat(new BigDecimal(events.get(0).get("price").asText())).isEqualByComparingTo("195");
        // No channel configured in tests: the firing is recorded, and it is kept here, which is no failure.
        assertThat(events.get(0).get("delivered").asBoolean()).isFalse();
        assertThat(events.get(0).get("noChannel").asBoolean()).isTrue();
        assertThat(events.get(0).get("deliveryError").isNull()).isTrue();
        assertThat(api.get("/api/v1/digest/preview").json().toString()).doesNotContain("could not be delivered");
    }

    @Test
    @DisplayName("a percent-move alert re-arms on a new trading day")
    void percentMoveReArmsDaily() {
        api.postJson("/api/v1/market/alerts", Map.of("symbol", "MSFT", "rule", "pct_move", "threshold", "3"));

        vendorAnswers(quote("MSFT", "412.00", "400.00", "2026-09-25T15:00:00Z")); // +3.0%
        assertThat(refresh().json().get("alertsFired").asInt()).isEqualTo(1);
        vendorAnswers(quote("MSFT", "413.00", "400.00", "2026-09-25T15:05:00Z")); // still that day
        assertThat(refresh().json().get("alertsFired").asInt()).isZero();
        vendorAnswers(quote("MSFT", "400.00", "412.50", "2026-09-26T15:00:00Z")); // -3.03% next day
        assertThat(refresh().json().get("alertsFired").asInt()).isEqualTo(1);

        var events = api.get("/api/v1/market/alerts/events").json();
        assertThat(events).hasSize(2);
        assertThat(events.get(0).get("message").asText()).contains("moved more than 3% today");
    }

    @Test
    @DisplayName("a paused alert does not fire, and resuming it re-arms it")
    void pausedAlertIsQuiet() {
        long id = api.postJson("/api/v1/market/alerts", Map.of("symbol", "AAPL", "rule", "below",
            "threshold", "100")).json().get("id").asLong();
        api.putJson("/api/v1/market/alerts/" + id + "/active", Map.of("active", false));
        vendorAnswers(quote("AAPL", "90.00", "95.00", "2026-09-25T15:00:00Z"));
        assertThat(refresh().json().get("alertsFired").asInt()).isZero();

        var resumed = api.putJson("/api/v1/market/alerts/" + id + "/active", Map.of("active", true));
        assertThat(resumed.json().get("armed").asBoolean()).isTrue();
        vendorAnswers(quote("AAPL", "89.00", "95.00", "2026-09-25T15:05:00Z"));
        assertThat(refresh().json().get("alertsFired").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("market data being off is a 503 with the sentence, not a fault")
    void marketDataOffIsAState() {
        api.postJson("/api/v1/market/watchlist", Map.of("symbol", "AAPL"));
        when(marketData.quotes(any(), any())).thenThrow(
            new MarketDataClient.MarketDataOff("MARKET_DATA_PROVIDER is 'none'. Set it to 'alpaca' …"));
        when(marketData.status()).thenReturn(new MarketStatus("none", false, "MARKET_DATA_PROVIDER is 'none'."));

        var response = refresh();

        assertThat(response.status()).isEqualTo(503);
        assertThat(response.body()).contains("MARKET_DATA_PROVIDER");
        var status = api.get("/api/v1/market/status").json();
        assertThat(status.get("available").asBoolean()).isFalse();
        assertThat(status.get("provider").asText()).isEqualTo("none");
        assertThat(status.get("notifierConfigured").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("what is not a ticker is refused before it reaches a vendor URL")
    void nonTickersAreRefused() {
        for (String bad : List.of("../etc", "AAPL MSFT", "", "toolongtobeaticker123")) {
            var response = api.postJson("/api/v1/market/watchlist", Map.of("symbol", bad));
            assertThat(response.status()).as(bad).isIn(400, 422);
        }
        var alert = api.postJson("/api/v1/market/alerts", Map.of("symbol", "AAPL", "rule", "sideways",
            "threshold", "1"));
        assertThat(alert.status()).isEqualTo(422);
        assertThat(alert.body()).contains("above, below or pct_move");
    }

    @Test
    @DisplayName("a refresh with nothing watched or held does not call the vendor")
    void nothingToRefresh() {
        var response = refresh();

        assertThat(response.status()).isEqualTo(200);
        assertThat(response.json().get("fetched").asInt()).isZero();
        org.mockito.Mockito.verify(marketData, org.mockito.Mockito.never()).quotes(any(), any());
    }

    // ---------- the second price source (D-18) ----------

    /** What the service sends back when the first source has {@code trades} and the second the rest. */
    private void bothSourcesAnswer(List<WireQuote> quotes, List<String> notCarried, String... warnings) {
        // Like the real service, it answers only about what it was asked, by whom it may ask.
        // doAnswer, because re-stubbing with when() would run the earlier answer with no arguments.
        doAnswer(call -> {
            List<String> ask = call.getArgument(0);
            List<String> second = call.getArgument(1);
            return new QuotesResponse("alpaca",
                quotes.stream().filter(q -> (q.closeDate() == null ? ask : second).contains(q.symbol())).toList(),
                List.of(warnings), "tiingo", notCarried.stream().filter(second::contains).toList());
        }).when(marketData).quotes(any(), any());
    }

    private static WireQuote trade(String symbol, String price) {
        return new WireQuote(symbol, new BigDecimal(price), null,
            Instant.parse("2026-12-24T15:00:00Z"), null, "alpaca");
    }

    private static WireQuote close(String symbol, String price, String previous, LocalDate day) {
        return new WireQuote(symbol, new BigDecimal(price), new BigDecimal(previous),
            day.atTime(21, 0).toInstant(java.time.ZoneOffset.UTC), day, "tiingo");
    }

    private void hold(String symbol, String quantity, String value) {
        var security = securities.save(new Security(userId, symbol, symbol + " fund", "mutual_fund", false));
        var position = new Holding(userId, accounts.findById(brokerageId).orElseThrow(), security,
            LocalDate.of(2026, 12, 1), new BigDecimal(value));
        position.setQuantity(new BigDecimal(quantity));
        holdings.save(position);
    }

    @SuppressWarnings("unchecked")
    private List<List<String>> lastAsked() {
        var ask = ArgumentCaptor.forClass(List.class);
        var second = ArgumentCaptor.forClass(List.class);
        verify(marketData).quotes(ask.capture(), second.capture());
        clearInvocations(marketData);
        return List.of(ask.getValue(), second.getValue());
    }

    private void hoursPass(int hours) {
        jdbc.update("""
            UPDATE price_lookup SET ask_again_at = ask_again_at - make_interval(hours => ?),
                                    second_asked_at = second_asked_at - make_interval(hours => ?)
            """, hours, hours);
    }

    private tools.jackson.databind.JsonNode row(String path, String symbol) {
        for (var row : api.get(path).json()) {
            if (row.get("symbol").asText().equals(symbol)) {
                return row;
            }
        }
        throw new AssertionError(symbol + " is not in " + path);
    }

    @Test
    @DisplayName("a closing price carries its day and its source, and a trade carries no day")
    void closesAreLabelled() {
        hold("VFINX", "10", "1400.00");
        hold("AAPL", "2", "20.00");
        bothSourcesAnswer(List.of(trade("AAPL", "10.50"),
            close("VFINX", "141.92", "141.07", LocalDate.of(2026, 12, 23))), List.of());

        assertThat(refresh().json().get("provider").asText()).isEqualTo("alpaca and tiingo");

        var fund = row("/api/v1/market/holdings", "VFINX");
        assertThat(fund.get("quoteCloseDate").asText()).isEqualTo("2026-12-23");
        assertThat(fund.get("quoteSource").asText()).isEqualTo("tiingo");
        assertThat(new BigDecimal(fund.get("liveValue").asText())).isEqualByComparingTo("1419.20");
        assertThat(fund.get("noPriceNote").isNull()).isTrue();
        var stock = row("/api/v1/market/holdings", "AAPL");
        assertThat(stock.get("quoteCloseDate").isNull()).isTrue();
        assertThat(stock.get("quoteSource").asText()).isEqualTo("alpaca");
        assertThat(row("/api/v1/market/quotes", "VFINX").get("closeDate").asText()).isEqualTo("2026-12-23");
        assertThat(row("/api/v1/market/quotes", "AAPL").get("closeDate").isNull()).isTrue();
        // Still not money: the balance is what the file said.
        assertThat(jdbc.queryForObject("SELECT balance FROM v_account_balance WHERE account_id = ?",
            BigDecimal.class, brokerageId)).isEqualByComparingTo("1420.00");
    }

    @Test
    @DisplayName("a fund is asked for a few times a day and a stock every time, without the second source")
    void eachSymbolGoesToTheSourceThatHasIt() {
        hold("VFINX", "10", "1400.00");
        hold("AAPL", "2", "20.00");
        bothSourcesAnswer(List.of(trade("AAPL", "10.50"),
            close("VFINX", "141.92", "141.07", LocalDate.of(2026, 12, 23))), List.of());

        refresh();
        // Nothing is known yet, so either may turn out to need the second source.
        assertThat(lastAsked()).containsExactly(List.of("AAPL", "VFINX"), List.of("AAPL", "VFINX"));

        refresh();
        assertThat(lastAsked()).containsExactly(List.of("AAPL"), List.of());
        hoursPass(5);
        refresh();
        assertThat(lastAsked()).containsExactly(List.of("AAPL"), List.of());
        hoursPass(1);
        refresh();
        assertThat(lastAsked()).containsExactly(List.of("AAPL", "VFINX"), List.of("VFINX"));
    }

    @Test
    @DisplayName("what nobody prices says so, keeps its value from the file, is left alone, and is no failure")
    void nobodyPricesIt() {
        hold("PLANTRUST", "3", "300.00");
        bothSourcesAnswer(List.of(), List.of("PLANTRUST"), "PLANTRUST: no price source carries this");
        // Before anyone has been asked there is no quote yet, which is a different thing.
        assertThat(row("/api/v1/market/holdings", "PLANTRUST").get("noPriceNote").isNull()).isTrue();

        assertThat(refresh().json().get("warnings").get(0).asText())
            .isEqualTo("PLANTRUST: no price source carries this");
        assertThat(lastAsked().get(1)).containsExactly("PLANTRUST");

        var holding = row("/api/v1/market/holdings", "PLANTRUST");
        assertThat(holding.get("noPriceNote").asText())
            .isEqualTo("No price source carries this. Its value comes from the last positions file.");
        assertThat(new BigDecimal(holding.get("snapshotValue").asText())).isEqualByComparingTo("300.00");
        assertThat(holding.get("liveValue").isNull()).isTrue();
        assertThat(row("/api/v1/market/quotes", "PLANTRUST").get("noPriceNote").asText())
            .startsWith("No price source carries this.");
        assertThat(api.get("/api/v1/digest/preview").body()).doesNotContain("PLANTRUST").doesNotContain("price");

        // Left alone: a day after the first no, a week after the second, then a month.
        for (int days : new int[] {1, 7, 30}) {
            hoursPass(days * 24 - 1);
            assertThat(refresh().json().get("warnings").get(0).asText()).startsWith("Nothing to ask for.");
            verify(marketData, never()).quotes(any(), any());
            hoursPass(1);
            refresh();
            assertThat(lastAsked().get(1)).as("after %d days", days).containsExactly("PLANTRUST");
        }
    }

    @Test
    @DisplayName("a watched symbol nobody prices does not claim a value from a file")
    void watchedOnlySaysOnlyThat() {
        api.postJson("/api/v1/market/watchlist", Map.of("symbol", "NOPEX"));
        bothSourcesAnswer(List.of(), List.of("NOPEX"));
        refresh();
        assertThat(row("/api/v1/market/quotes", "NOPEX").get("noPriceNote").asText())
            .isEqualTo("No price source carries this.");
    }

    @Test
    @DisplayName("a source that could not be asked is not a no, and is tried again in an hour")
    void aRefusalIsNotANo() {
        hold("VFINX", "10", "1400.00");
        bothSourcesAnswer(List.of(), List.of(), "Tiingo's request limit is used up for now, so VFINX will be asked again later");
        refresh();
        assertThat(lastAsked().get(1)).containsExactly("VFINX");
        assertThat(row("/api/v1/market/holdings", "VFINX").get("noPriceNote").isNull()).isTrue();

        refresh();
        assertThat(lastAsked().get(1)).isEmpty();
        hoursPass(1);
        refresh();
        assertThat(lastAsked().get(1)).containsExactly("VFINX");
    }

    @Test
    @DisplayName("with one source its no is the answer, until a second is added, which takes effect at once")
    void noSecondSource() {
        hold("VFINX", "10", "1400.00");
        when(marketData.quotes(any(), any())).thenReturn(new QuotesResponse("alpaca", List.of(),
            List.of("VFINX: no price source carries this"), null, List.of("VFINX")));
        refresh();
        clearInvocations(marketData);
        assertThat(row("/api/v1/market/holdings", "VFINX").get("noPriceNote").asText())
            .startsWith("No price source carries this.");
        refresh();
        verify(marketData, never()).quotes(any(), any());

        when(marketData.status()).thenReturn(new MarketStatus("alpaca", true, null, "tiingo", "Priced by Tiingo."));
        bothSourcesAnswer(List.of(close("VFINX", "141.92", "141.07", LocalDate.of(2026, 12, 23))), List.of());
        refresh();
        assertThat(lastAsked().get(1)).containsExactly("VFINX");
        var priced = row("/api/v1/market/holdings", "VFINX");
        assertThat(priced.get("noPriceNote").isNull()).isTrue();
        assertThat(priced.get("quoteSource").asText()).isEqualTo("tiingo");
    }

    @Test
    @DisplayName("a provider that refuses is a sentence for the person, not a bare 500")
    void aProviderFailureIsWorded() {
        api.postJson("/api/v1/market/watchlist", Map.of("symbol", "AAPL"));
        when(marketData.quotes(any(), any())).thenThrow(
            new llc.feelingfroggy.finances.ai.AiServiceClient.AiServiceException("Alpaca refused the API key"));

        var response = refresh();

        assertThat(response.status()).isEqualTo(502);
        assertThat(response.json().get("detail").asText()).isEqualTo("Alpaca refused the API key");
    }

    @Test
    @DisplayName("a large new account stays under the free plan's hourly limit")
    void theHourlyLimitHolds() {
        for (int i = 10; i < 70; i++) {
            hold("F" + i + "X", "1", "1.00");
        }
        when(marketData.quotes(any(), any())).thenAnswer(call -> {
            List<String> second = call.getArgument(1);
            return new QuotesResponse("alpaca", second.stream()
                .map(s -> close(s, "1.10", "1.00", LocalDate.of(2026, 12, 23))).toList(), List.of(), "tiingo", List.of());
        });
        int asked = 0;
        for (int i = 0; i < 12; i++) {
            refresh();
            int now = lastAsked().get(1).size();
            assertThat(now).isLessThanOrEqualTo(10);
            asked += now;
        }
        assertThat(asked).as("twelve refreshes are an hour").isEqualTo(40);
        hoursPass(1);
        refresh();
        assertThat(lastAsked().get(1)).hasSize(10);
    }

    @Test
    @DisplayName("a holding named with something that is no ticker never reaches a vendor")
    void unaskableNames() {
        hold("PLAN FUND, CLASS 2", "3", "300.00");
        refresh();
        verify(marketData, never()).quotes(any(), any());
        assertThat(row("/api/v1/market/holdings", "PLAN FUND, CLASS 2").get("noPriceNote").asText())
            .startsWith("No price source carries this.");
    }

    /** Monday December 28, 2026, 4:00 pm in New York. */
    private static final Instant BELL = Instant.parse("2026-12-28T21:00:00Z");
    private static final LocalDate MONDAY = LocalDate.of(2026, 12, 28);

    private void vendorSays(LocalDate closedDay, WireQuote... quotes) {
        when(marketData.quotes(any(), any())).thenReturn(
            new QuotesResponse("alpaca", List.of(quotes), List.of(), null, List.of(), closedDay));
    }

    private static WireQuote tradeAt(String symbol, String price, String asOf) {
        return new WireQuote(symbol, new BigDecimal(price), new BigDecimal("100.00"), Instant.parse(asOf), null, "alpaca");
    }

    private void officialClose(String symbol, String close, String previous) {
        when(marketData.officialCloses(any())).thenReturn(new MarketDataClient.OfficialCloses(MONDAY, BELL,
            List.of(new MarketDataClient.OfficialClose(symbol, new BigDecimal(close), new BigDecimal(previous), "alpaca")),
            List.of()));
    }

    private String shown(String symbol) {
        var row = row("/api/v1/market/quotes", symbol);
        return new BigDecimal(row.get("price").asText()).stripTrailingZeros().toPlainString() + " "
            + (row.get("closeDate").isNull() ? row.get("asOf").asText() : "close of " + row.get("closeDate").asText());
    }

    @Test
    @DisplayName("a share shows its official close from when the day is over until the next session's first trade")
    void officialCloseOfAShare() {
        hold("AAPL", "2", "200.00");
        // During Monday's session, and after it while its close is not out: the last trade, with its time.
        vendorSays(LocalDate.of(2026, 12, 24), tradeAt("AAPL", "101.00", "2026-12-28T19:34:00Z"));
        when(marketData.officialCloses(any())).thenReturn(new MarketDataClient.OfficialCloses(
            LocalDate.of(2026, 12, 24), Instant.parse("2026-12-24T18:00:00Z"), List.of(
                new MarketDataClient.OfficialClose("AAPL", new BigDecimal("99.90"), new BigDecimal("99.00"), "alpaca")), List.of()));
        refresh();
        assertThat(shown("AAPL")).isEqualTo("101 2026-12-28T19:34:00Z");

        // The evening is over. A trade after the bell is newer than the close and does not push it aside.
        vendorSays(MONDAY, tradeAt("AAPL", "101.40", "2026-12-28T21:37:00Z"));
        officialClose("AAPL", "101.07", "100.00");
        assertThat(refresh().status()).isEqualTo(200);
        assertThat(shown("AAPL")).isEqualTo("101.07 close of 2026-12-28");
        var quote = row("/api/v1/market/quotes", "AAPL");
        assertThat(Instant.parse(quote.get("asOf").asText())).isEqualTo(BELL);
        assertThat(quote.get("source").asText()).isEqualTo("alpaca");
        // Against the close before: 101.07 over 100.00.
        assertThat(new BigDecimal(quote.get("changePct").asText())).isEqualByComparingTo("1.07");
        var holding = row("/api/v1/market/holdings", "AAPL");
        assertThat(holding.get("quoteCloseDate").asText()).isEqualTo("2026-12-28");
        assertThat(new BigDecimal(holding.get("liveValue").asText())).isEqualByComparingTo("202.14");
        assertThat(api.get("/api/v1/market/symbols/prices?symbol=AAPL").body()).contains("The official close, from every US exchange");

        // A price is not money: the balance is the file's.
        assertThat(jdbc.queryForObject("SELECT balance FROM v_account_balance WHERE account_id = ?",
            BigDecimal.class, brokerageId)).isEqualByComparingTo("200.00");

        // 8:00 am the next day is not the session. 9:31 am is.
        vendorSays(MONDAY, tradeAt("AAPL", "102.00", "2026-12-29T13:00:00Z"));
        refresh();
        assertThat(shown("AAPL")).isEqualTo("101.07 close of 2026-12-28");
        vendorSays(MONDAY, tradeAt("AAPL", "102.50", "2026-12-29T14:31:00Z"));
        refresh();
        assertThat(shown("AAPL")).isEqualTo("102.5 2026-12-29T14:31:00Z");
        // Tuesday's close could not be had: the newest trade stays, and never Monday's close again.
        vendorSays(MONDAY, tradeAt("AAPL", "102.70", "2026-12-30T13:00:00Z"));
        refresh();
        assertThat(shown("AAPL")).isEqualTo("102.7 2026-12-30T13:00:00Z");

        // Asked for once for Thursday and once for Monday, over six refreshes.
        verify(marketData, org.mockito.Mockito.times(2)).officialCloses(List.of("AAPL"));
    }

    @Test
    @DisplayName("a close that could not be asked for leaves the last trade, says so once, and is tried again in an hour")
    void officialCloseNotHad() {
        hold("AAPL", "2", "200.00");
        vendorSays(MONDAY, tradeAt("AAPL", "101.00", "2026-12-28T19:34:00Z"));
        when(marketData.officialCloses(any())).thenThrow(
            new llc.feelingfroggy.finances.ai.AiServiceClient.AiServiceException("Alpaca answered 503 for the official closes"));

        assertThat(refresh().json().get("warnings").toString()).contains(
            "The official closes of Dec 28, 2026 could not be asked for, so last trades are shown.", "503");
        assertThat(shown("AAPL")).isEqualTo("101 2026-12-28T19:34:00Z");
        assertThat(row("/api/v1/market/quotes", "AAPL").get("noPriceNote").isNull()).isTrue();
        assertThat(jdbc.queryForObject("SELECT outcome FROM price_lookup", String.class)).isEqualTo("trade");

        assertThat(refresh().json().get("warnings")).isEmpty();
        verify(marketData, org.mockito.Mockito.times(1)).officialCloses(any());
        jdbc.update("UPDATE price_lookup SET official_asked_at = official_asked_at - INTERVAL '1 hour'");
        org.mockito.Mockito.doReturn(new MarketDataClient.OfficialCloses(MONDAY, BELL, List.of(
            new MarketDataClient.OfficialClose("AAPL", new BigDecimal("101.07"), null, "alpaca")), List.of()))
            .when(marketData).officialCloses(any());
        refresh();
        assertThat(shown("AAPL")).isEqualTo("101.07 close of 2026-12-28");
        // No close before it to compare with, as across a split: no move is claimed.
        assertThat(row("/api/v1/market/quotes", "AAPL").get("changePct").isNull()).isTrue();
    }

    @Test
    @DisplayName("a fund and a coin are never asked for an official close, and a fake one says fake")
    void officialCloseIsForShares() {
        hold("VFINX", "10", "1400.00");
        api.postJson("/api/v1/market/watchlist", Map.of("symbol", "ZZC/USD"));
        api.postJson("/api/v1/market/watchlist", Map.of("symbol", "MSFT"));
        vendorSays(MONDAY, close("VFINX", "141.92", "141.07", MONDAY), tradeAt("ZZC/USD", "20.00", "2026-12-29T03:00:00Z"),
            quote("MSFT", "412.05", "415.60", "2026-12-28T19:00:00Z"));
        when(marketData.officialCloses(any())).thenReturn(new MarketDataClient.OfficialCloses(MONDAY, BELL, List.of(
            new MarketDataClient.OfficialClose("MSFT", new BigDecimal("412.20"), new BigDecimal("415.60"), "fake")), List.of()));

        refresh();

        verify(marketData).officialCloses(List.of("MSFT"));
        assertThat(row("/api/v1/market/quotes", "MSFT").get("source").asText()).isEqualTo("fake");
        assertThat(shown("ZZC/USD")).isEqualTo("20 2026-12-29T03:00:00Z");
        assertThat(shown("VFINX")).isEqualTo("141.92 close of 2026-12-28");
        assertThat(row("/api/v1/market/quotes", "VFINX").get("source").asText()).isEqualTo("tiingo");
    }

    @Test
    @DisplayName("an alert still goes by trades: an official close across its line does not fire it")
    void officialCloseFiresNothing() {
        api.postJson("/api/v1/market/alerts", Map.of("symbol", "AAPL", "rule", "above", "threshold", "101.05"));
        vendorSays(MONDAY, tradeAt("AAPL", "101.00", "2026-12-28T20:59:00Z"));
        officialClose("AAPL", "101.07", "100.00");
        assertThat(refresh().json().get("alertsFired").asInt()).isZero();
        assertThat(refresh().json().get("alertsFired").asInt()).isZero();
        vendorSays(MONDAY, tradeAt("AAPL", "101.10", "2026-12-28T21:20:00Z"));
        assertThat(refresh().json().get("alertsFired").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("a corrected close replaces the one published first")
    void correctedClose() {
        hold("VFINX", "10", "1400.00");
        var day = LocalDate.of(2026, 12, 23);
        bothSourcesAnswer(List.of(close("VFINX", "141.92", "141.07", day)), List.of());
        refresh();
        bothSourcesAnswer(List.of(close("VFINX", "141.95", "141.07", day)), List.of());
        hoursPass(6);
        refresh();
        assertThat(jdbc.queryForList("SELECT price FROM quote", BigDecimal.class))
            .singleElement().satisfies(p -> assertThat(p).isEqualByComparingTo("141.95"));
    }

    @Test
    @DisplayName("an alert on a closing price says which day closed there")
    void alertOnAClose() {
        api.postJson("/api/v1/market/alerts", Map.of("symbol", "VFINX", "rule", "above", "threshold", "140"));
        bothSourcesAnswer(List.of(close("VFINX", "141.92", "141.07", LocalDate.of(2026, 12, 23))), List.of());
        assertThat(refresh().json().get("alertsFired").asInt()).isEqualTo(1);
        assertThat(api.get("/api/v1/market/alerts/events").json().get(0).get("message").asText())
            .isEqualTo("VFINX is above 140: 141.92 (close of Dec 23, 2026)");
    }

    @Test
    @DisplayName("the status says whether mutual funds are priced, and what setting would price them")
    void statusNamesTheFundSource() {
        String sentence = "Mutual funds are not priced. Set TIINGO_API_TOKEN to price them at each day's close.";
        when(marketData.status()).thenReturn(new MarketStatus("alpaca", true, null, null, sentence));
        var off = api.get("/api/v1/market/status").json();
        assertThat(off.get("fundSource").isNull()).isTrue();
        assertThat(off.get("fundSourceDetail").asText()).isEqualTo(sentence);

        when(marketData.status()).thenReturn(new MarketStatus("alpaca", true, null, "tiingo", "Priced by Tiingo."));
        assertThat(api.get("/api/v1/market/status").json().get("fundSource").asText()).isEqualTo("tiingo");
    }

    // ---------- crypto ----------

    @Test
    @DisplayName("a held coin is asked for every time, shown as a moment, and moves no balance")
    void cryptoIsQuoted() {
        hold("ZZC/USD", "0.5", "900.00");
        // As it was left by the releases that never asked about a pair.
        jdbc.update("""
            INSERT INTO price_lookup (user_id, security_id, outcome, misses, ask_again_at)
            SELECT user_id, id, 'none', 1, now() FROM security WHERE symbol = 'ZZC/USD'
            """);
        assertThat(row("/api/v1/market/holdings", "ZZC/USD").get("noPriceNote").isNull()).isFalse();
        bothSourcesAnswer(List.of(trade("ZZC/USD", "2000.50")), List.of());

        assertThat(refresh().json().get("stored").asInt()).isEqualTo(1);
        // Never one of the second source's requests.
        assertThat(lastAsked()).containsExactly(List.of("ZZC/USD"), List.of());

        var coin = row("/api/v1/market/holdings", "ZZC/USD");
        assertThat(new BigDecimal(coin.get("liveValue").asText())).isEqualByComparingTo("1000.25");
        assertThat(coin.get("quoteCloseDate").isNull()).isTrue();
        assertThat(coin.get("quoteAsOf").asText()).startsWith("2026-12-24T15:00:00");
        assertThat(coin.get("noPriceNote").isNull()).isTrue();
        assertThat(jdbc.queryForObject("SELECT balance FROM v_account_balance WHERE account_id = ?",
            BigDecimal.class, brokerageId)).isEqualByComparingTo("900.00");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM transaction", Integer.class)).isZero();

        refresh();
        assertThat(lastAsked().getFirst()).containsExactly("ZZC/USD");
    }

    @Test
    @DisplayName("a no about a coin is left alone for a day; could not ask is neither a no nor a request spent")
    void cryptoNoAndCouldNotAsk() {
        hold("ZZC/USD", "0.5", "900.00");
        bothSourcesAnswer(List.of(), List.of(), "ZZC/USD could not be asked about, and will be next time");
        refresh();
        assertThat(lastAsked()).containsExactly(List.of("ZZC/USD"), List.of());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM price_lookup", Integer.class)).isZero();
        assertThat(row("/api/v1/market/holdings", "ZZC/USD").get("noPriceNote").isNull()).isTrue();

        when(marketData.status()).thenReturn(new MarketStatus("alpaca", true, null, "tiingo", "Priced by Tiingo."));
        doAnswer(call -> new QuotesResponse("alpaca", List.of(), List.of(), "tiingo", List.of("ZZC/USD")))
            .when(marketData).quotes(any(), any());
        refresh();
        assertThat(lastAsked().getFirst()).containsExactly("ZZC/USD");
        assertThat(row("/api/v1/market/holdings", "ZZC/USD").get("noPriceNote").asText())
            .startsWith("No price source carries this.");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM price_lookup WHERE second_asked_at IS NOT NULL",
            Integer.class)).isZero();
        // A second source exists and was never asked, which is no news about a coin.
        refresh();
        verify(marketData, never()).quotes(any(), any());
        hoursPass(24);
        refresh();
        assertThat(lastAsked().getFirst()).containsExactly("ZZC/USD");
    }

    @Test
    @DisplayName("a price too small for six places is a warning and costs nothing else its price")
    void tooSmallToKeep() {
        hold("ZZC/USD", "5000", "1.00");
        hold("AAPL", "2", "20.00");
        bothSourcesAnswer(List.of(trade("AAPL", "10.50"), trade("ZZC/USD", "0.0000004")), List.of());
        var refreshed = refresh();
        assertThat(refreshed.status()).as(refreshed.body()).isEqualTo(200);
        assertThat(refreshed.json().get("stored").asInt()).isEqualTo(1);
        assertThat(refreshed.json().get("warnings").toString()).contains("ZZC/USD: its price is too small to keep");
    }

    private static WireQuote coin(String price, String before, String endedAt, String asOf) {
        return new WireQuote("BTC/USD", new BigDecimal(price), new BigDecimal(before),
            endedAt == null ? null : Instant.parse(endedAt), Instant.parse(asOf), null, "alpaca");
    }

    @Test
    @DisplayName("a crypto pair is watched, quoted against the hour its last day ended, and unwatched")
    void watchingCrypto() {
        var watched = api.postJson("/api/v1/market/watchlist", Map.of("symbol", " btc/usd "));
        assertThat(watched.status()).as(watched.body()).isEqualTo(201);
        assertThat(watched.json().get("symbol").asText()).isEqualTo("BTC/USD");
        assertThat(watched.json().get("crypto").asBoolean()).isTrue();
        api.postJson("/api/v1/market/watchlist", Map.of("symbol", "AAPL"));
        bothSourcesAnswer(List.of(trade("AAPL", "10.50"),
            coin("105", "100", "2026-12-24T06:00:00Z", "2026-12-24T15:00:00Z")), List.of());

        assertThat(refresh().json().get("stored").asInt()).isEqualTo(2);

        var row = row("/api/v1/market/quotes", "BTC/USD");
        assertThat(row.get("crypto").asBoolean()).isTrue();
        assertThat(new BigDecimal(row.get("changePct").asText())).isEqualByComparingTo("5");
        assertThat(row.get("previousCloseAt").asText()).startsWith("2026-12-24T06:00:00");
        // A moment, never a day's close.
        assertThat(row.get("closeDate").isNull()).isTrue();
        var share = row("/api/v1/market/quotes", "AAPL");
        assertThat(share.get("crypto").asBoolean()).isFalse();
        assertThat(share.get("previousCloseAt").isNull()).isTrue();

        assertThat(api.delete("/api/v1/market/watchlist/" + watched.id()).status()).isEqualTo(204);
        assertThat(api.get("/api/v1/market/watchlist").json()).hasSize(1);
    }

    @Test
    @DisplayName("an alert on a crypto pair fires, and a percent move says since when")
    void alertsOnCrypto() {
        var above = api.postJson("/api/v1/market/alerts", Map.of("symbol", "BTC/USD", "rule", "above", "threshold", "104"));
        assertThat(above.status()).as(above.body()).isEqualTo(201);
        assertThat(above.json().get("crypto").asBoolean()).isTrue();
        api.postJson("/api/v1/market/alerts", Map.of("symbol", "BTC/USD", "rule", "pct_move", "threshold", "5"));

        bothSourcesAnswer(List.of(coin("105", "100", "2026-12-24T06:00:00Z", "2026-12-24T15:00:00Z")), List.of());
        assertThat(refresh().json().get("alertsFired").asInt()).isEqualTo(2);
        // A Saturday, a day later by its own clock, from a source that did not say the hour.
        bothSourcesAnswer(List.of(coin("90", "100.5", null, "2026-12-26T15:00:00Z")), List.of());
        assertThat(refresh().json().get("alertsFired").asInt()).isEqualTo(1);

        assertThat(jdbc.queryForList("SELECT message FROM alert_event ORDER BY id", String.class)).containsExactly(
            "BTC/USD is above 104: 105",
            "BTC/USD moved more than 5% since its last daily close (Dec 24, 2026, 1:00 AM New York time): 105 against"
                + " a close of 100",
            "BTC/USD moved more than 5% since its last daily close: 90 against a close of 100.5");
    }

    @Test
    @DisplayName("a pair nobody carries says so, a pair written with a dash is told how, and a coin is never ordered")
    void whatIsNotAPair() {
        api.postJson("/api/v1/market/watchlist", Map.of("symbol", "ZZNONE/USD"));
        doAnswer(call -> new QuotesResponse("alpaca", List.of(), List.of(), null, List.of("ZZNONE/USD")))
            .when(marketData).quotes(any(), any());
        refresh();
        assertThat(row("/api/v1/market/quotes", "ZZNONE/USD").get("noPriceNote").asText())
            .isEqualTo("No price source carries this.");

        for (String bad : List.of("BTC/", "/USD", "BTC/USD/X", "../USD", "BTC/US DOLLAR")) {
            var refused = api.postJson("/api/v1/market/watchlist", Map.of("symbol", bad));
            assertThat(refused.status()).as(bad).isEqualTo(422);
            assertThat(refused.json().get("detail").asText()).contains("a crypto pair such as BTC/USD");
        }
        var dashed = api.postJson("/api/v1/market/alerts", Map.of("symbol", "btc-usd", "rule", "above", "threshold", "1"));
        assertThat(dashed.status()).isEqualTo(422);
        assertThat(dashed.json().get("detail").asText()).isEqualTo("Write a crypto pair with a slash: BTC/USD");

        var order = api.postJson("/api/v1/orders", Map.of("symbol", "BTC/USD", "side", "buy", "quantity", "1",
            "orderType", "limit", "limitPrice", "1"));
        assertThat(order.status()).isIn(400, 422);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM trade_order", Integer.class)).isZero();
    }
}
