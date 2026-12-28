package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.stream.StreamSupport;
import llc.feelingfroggy.finances.ai.AiServiceClient.AiServiceException;
import llc.feelingfroggy.finances.ai.MarketDataClient;
import llc.feelingfroggy.finances.ai.MarketDataClient.ClosesResponse;
import llc.feelingfroggy.finances.ai.MarketDataClient.Dividend;
import llc.feelingfroggy.finances.ai.MarketDataClient.Headline;
import llc.feelingfroggy.finances.ai.MarketDataClient.MarketStatus;
import llc.feelingfroggy.finances.ai.MarketDataClient.QuotesResponse;
import llc.feelingfroggy.finances.ai.MarketDataClient.SymbolAbout;
import llc.feelingfroggy.finances.ai.MarketDataClient.SymbolActions;
import llc.feelingfroggy.finances.ai.MarketDataClient.SymbolNews;
import llc.feelingfroggy.finances.ai.MarketDataClient.WireClose;
import llc.feelingfroggy.finances.ai.MarketDataClient.WireQuote;
import llc.feelingfroggy.finances.service.CloseHistoryService;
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
import tools.jackson.databind.JsonNode;

/**
 * A symbol's own page (V33), as the browser and the MCP tool read it. The vendor is stubbed at the
 * client, with the same mock as {@code MarketTest}. Every figure is worked out by hand.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("A symbol's own page")
class SymbolPageTest extends PostgresIntegrationTest {

    private static final String AT = "/api/v1/market/symbols";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private CloseHistoryService closeHistory;
    @MockitoBean private MarketDataClient marketData;
    @LocalServerPort private int port;

    private final LocalDate today = LocalDate.now(ZoneId.of("America/New_York"));
    private ApiClient api;
    private long user;
    private long books;

    @BeforeEach
    void setUp() {
        cleanDatabase(jdbc);
        api = new ApiClient(port);
        api.primeCsrf();
        api.postJson("/api/v1/setup", Map.of("email", "owner@finances.invalid",
            "displayName", "Owner", "password", "a-long-enough-passphrase"));
        api.login("owner@finances.invalid", "a-long-enough-passphrase");
        user = jdbc.queryForObject("SELECT id FROM app_user", Long.class);
        books = StreamSupport.stream(api.get("/api/v1/entities").json().spliterator(), false)
            .filter(e -> "personal".equals(e.get("kind").asString())).findFirst().orElseThrow().get("id").asLong();
        when(marketData.status()).thenReturn(new MarketStatus("fake", true, null));
        when(marketData.quotes(any(), any())).thenReturn(
            new QuotesResponse("fake", List.of(), List.of(), null, List.of()));
    }

    // ---------- made-up facts ----------

    private long security(String symbol) {
        return jdbc.queryForObject("""
            INSERT INTO security (user_id, symbol, name) VALUES (?, ?, ?)
            ON CONFLICT (user_id, symbol) DO UPDATE SET symbol = EXCLUDED.symbol RETURNING id
            """, Long.class, user, symbol, symbol + " NAME");
    }

    private void close(String symbol, LocalDate day, String price, String split, String source) {
        jdbc.update("""
            INSERT INTO daily_close (user_id, security_id, close_date, close, split_factor, source)
            VALUES (?, ?, ?, ?::numeric, ?::numeric, ?)
            """, user, security(symbol), day, price, split, source);
    }

    private void quote(String symbol, String price, String source) {
        jdbc.update("""
            INSERT INTO quote (user_id, security_id, as_of, price, previous_close, source)
            VALUES (?, ?, now(), ?::numeric, 10, ?)
            """, user, security(symbol), price, source);
    }

    private long account(String name, long in) {
        return api.postJson("/api/v1/accounts", Map.of("ledgerEntityId", in, "name", name,
            "accountType", "brokerage")).id();
    }

    private void held(long account, String symbol, String quantity, String value, String cost) {
        jdbc.update("""
            INSERT INTO holding (user_id, account_id, security_id, as_of, quantity, last_price, market_value, cost_basis)
            VALUES (?, ?, ?, ?, ?::numeric, 10, ?::numeric, ?::numeric)
            """, user, account, security(symbol), today.minusDays(5), quantity, value, cost);
    }

    private void moved(long account, int daysAgo, String kind, String symbol, String name, String quantity, String cash) {
        jdbc.update("""
            INSERT INTO security_movement (user_id, account_id, security_id, security_name, trade_date, kind,
                                           quantity, cash, description, dedupe_key)
            VALUES (?, ?, ?, ?, ?, ?, ?::numeric, ?::numeric, 'made up', gen_random_uuid()::text)
            """, user, account, symbol == null ? null : security(symbol), name, today.minusDays(daysAgo), kind,
            quantity, cash);
    }

    private JsonNode read(String part, String symbol) {
        var response = api.get(AT + "/" + part + "?symbol=" + symbol.replace("/", "%2F"));
        assertThat(response.status()).as(response.body()).isEqualTo(200);
        return response.json();
    }

    private static BigDecimal number(JsonNode node, String field) {
        return node.get(field).isNull() ? null : new BigDecimal(node.get(field).asString());
    }

    private static JsonNode range(JsonNode prices, String key) {
        return StreamSupport.stream(prices.get("ranges").spliterator(), false)
            .filter(r -> key.equals(r.get("key").asString())).findFirst().orElseThrow();
    }

    private static SymbolAbout about(String outcome, String source, boolean second, String detail) {
        return new SymbolAbout(outcome, source, second, detail, "found".equals(outcome) ? "Example Company" : null,
            null, null, null, null, null, null, null, null);
    }

    // ---------- the price over time ----------

    @Test
    @DisplayName("a split is not drawn as a fall, and each change names the two closes it is between")
    void pricesInTodaysShares() {
        close("ZZTEST", today.minusDays(400), "100", "1", "alpaca");
        close("ZZTEST", today.minusDays(200), "150", "1", "alpaca");
        close("ZZTEST", today.minusDays(100), "12", "10", "tiingo");
        close("ZZTEST", today.minusDays(2), "18", "1", "alpaca");
        quote("ZZTEST", "19.5", "alpaca");

        var prices = read("prices", "zztest");

        assertThat(prices.get("symbol").asString()).isEqualTo("ZZTEST");
        // Ten for one: 100 and 150 were 10 and 15 in today's shares.
        assertThat(StreamSupport.stream(prices.get("points").spliterator(), false).map(p -> number(p, "close")))
            .usingElementComparator(BigDecimal::compareTo)
            .containsExactly(new BigDecimal("10"), new BigDecimal("15"), new BigDecimal("12"), new BigDecimal("18"));
        // All: 10 to 18 is 80%. Six months: no close near its first day, so it is from the first inside, 12 to 18.
        assertThat(number(range(prices, "all"), "changePct")).isEqualByComparingTo("80");
        assertThat(range(prices, "all").get("whole").asBoolean()).isTrue();
        assertThat(number(range(prices, "6m"), "changePct")).isEqualByComparingTo("50");
        assertThat(range(prices, "6m").get("whole").asBoolean()).isFalse();
        assertThat(range(prices, "1m").get("changePct").isNull()).as("one close is not a change").isTrue();
        // The year's extremes leave out the close from 400 days ago, and the quote is not a close.
        assertThat(number(prices.get("low"), "close")).isEqualByComparingTo("12");
        assertThat(number(prices.get("high"), "close")).isEqualByComparingTo("18");
        assertThat(prices.get("yearIsWhole").asBoolean()).isFalse();
        assertThat(number(prices.get("latest"), "price")).isEqualByComparingTo("19.5");
        assertThat(prices.get("latest").get("behind").asString()).contains("when it was asked");
        assertThat(prices.get("sources").toString()).contains("alpaca", "tiingo");
        assertThat(prices.get("notes").toString()).contains("because it split");
        verify(marketData, never()).closes(any(), any(), any(), anyBoolean());
    }

    @Test
    @DisplayName("a symbol with no closes says so, asks once for ten years, and a refresh brings them in")
    void noClosesYet() {
        api.postJson("/api/v1/market/watchlist", Map.of("symbol", "ZZTEST"));
        var before = read("prices", "ZZTEST");
        assertThat(before.get("points")).isEmpty();
        assertThat(before.get("history").asString()).isEqualTo("No past closing prices are kept for this yet.");
        assertThat(before.get("wantsMore").asBoolean()).isTrue();

        var asked = api.postJson(AT + "/closes", Map.of("symbol", "ZZTEST")).json();

        assertThat(asked.get("history").asString()).contains("have been asked for, back to Jan 1, " + (today.getYear() - 10))
            .contains("come in with the price refreshes");
        assertThat(asked.get("wantsMore").asBoolean()).isFalse();
        // Asking is a note to the refreshes. The page itself never asks a source.
        verify(marketData, never()).closes(any(), any(), any(), anyBoolean());

        LocalDate listed = today.minusYears(2);
        when(marketData.closes(eq("ZZTEST"), any(), any(), anyBoolean())).thenAnswer(call -> new ClosesResponse(
            "ZZTEST", List.of(new WireClose(listed, new BigDecimal("8"), BigDecimal.ONE, "fake"),
                new WireClose(today.minusDays(1), new BigDecimal("12"), BigDecimal.ONE, "fake")),
            "found", List.of(listed.minusDays(1)), false, null));
        closeHistory.fill(user);

        var from = ArgumentCaptor.forClass(LocalDate.class);
        var to = ArgumentCaptor.forClass(LocalDate.class);
        verify(marketData).closes(eq("ZZTEST"), from.capture(), to.capture(), anyBoolean());
        assertThat(from.getValue()).isEqualTo(LocalDate.of(today.getYear() - 10, 1, 1));
        assertThat(to.getValue()).isBefore(today);
        assertThat(to.getValue().getDayOfWeek()).isNotIn(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY);

        var after = read("prices", "ZZTEST");
        assertThat(after.get("points")).hasSize(2);
        assertThat(after.get("history").asString()).contains("no source has any before that");
        assertThat(after.get("wantsMore").asBoolean()).isFalse();
        assertThat(after.get("sources").get(0).asString()).isEqualTo("fake");
        // In hand, so the next refresh spends nothing on it.
        clearInvocations(marketData);
        closeHistory.fill(user);
        verify(marketData, never()).closes(any(), any(), any(), anyBoolean());
    }

    @Test
    @DisplayName("closes nobody carries are not asked for again, and ones that could not be asked for are")
    void noAndCouldNotAskForCloses() {
        for (String symbol : List.of("ZZNONE", "ZZFAIL")) {
            api.postJson("/api/v1/market/watchlist", Map.of("symbol", symbol));
            api.postJson(AT + "/closes", Map.of("symbol", symbol));
        }
        when(marketData.closes(eq("ZZNONE"), any(), any(), anyBoolean())).thenReturn(
            new ClosesResponse("ZZNONE", List.of(), "not_carried", List.of(), false, null));
        when(marketData.closes(eq("ZZFAIL"), any(), any(), anyBoolean())).thenReturn(
            new ClosesResponse("ZZFAIL", List.of(), "could_not_ask", List.of(), false, "Alpaca refused the API key"));

        closeHistory.fill(user);

        assertThat(read("prices", "ZZNONE").get("history").asString())
            .isEqualTo("No price source carries past prices for this.");
        assertThat(read("prices", "ZZFAIL").get("history").asString())
            .contains("could not be asked").contains("tried again after").doesNotContain("No price source");
    }

    @Test
    @DisplayName("a symbol nothing here has named is said to be new, and looking does not keep it")
    void unknownSymbol() {
        var prices = read("prices", "NEWONE");
        assertThat(prices.get("known").asBoolean()).isFalse();
        assertThat(prices.get("history").asString()).contains("Watch it");
        assertThat(read("owned", "NEWONE").get("positions")).isEmpty();
        assertThat(read("tested", "NEWONE")).isEmpty();
        assertThat(read("news", "NEWONE").get("outcome").asString()).isEqualTo("not_asked");
        assertThat(api.postJson(AT + "/closes", Map.of("symbol", "NEWONE")).status()).isEqualTo(422);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM security", Integer.class)).isZero();
        verify(marketData, never()).news(any());
    }

    @Test
    @DisplayName("a crypto pair is found through its slash, and its day ends when its source says")
    void cryptoPair() {
        api.postJson("/api/v1/market/watchlist", Map.of("symbol", "BTC/USD"));
        jdbc.update("""
            INSERT INTO daily_close (user_id, security_id, close_date, close, split_factor, source, closes_at)
            VALUES (?, ?, '2026-12-20', 100, 1, 'alpaca', '2026-12-21T06:00:00Z')
            """, user, security("BTC/USD"));
        doReturn(about("found", "alpaca", false, null)).when(marketData).about(eq("BTC/USD"), anyBoolean());

        var prices = read("prices", "BTC/USD");

        assertThat(prices.get("symbol").asString()).isEqualTo("BTC/USD");
        assertThat(prices.get("crypto").asBoolean()).isTrue();
        assertThat(prices.get("notes").toString()).contains("before 1:00 AM New York time the next day");
        assertThat(read("about", "BTC/USD").get("notProvided").asString()).contains("a coin's market value");
        // Nothing is asked about what a coin does not have.
        assertThat(read("actions", "BTC/USD").get("outcome").asString()).isEqualTo("not_applicable");
        verify(marketData, never()).actions(any(), anyBoolean());
        api.postJson(AT + "/closes", Map.of("symbol", "BTC/USD"));
        assertThat(jdbc.queryForObject("SELECT wanted_to FROM close_request", LocalDate.class))
            .as("a coin has no weekend").isEqualTo(today.minusDays(1));
    }

    @Test
    @DisplayName("an account's own history is asked for by itself before anything wider is")
    void historyComesBeforeTheWiderAsk() {
        long brokerage = account("Example brokerage", books);
        held(brokerage, "ZZTEST", "30", "300", null);
        moved(brokerage, 40, "cash", null, null, "0", "500");
        moved(brokerage, 30, "trade", "ZZTEST", null, "30", "-270");
        api.postJson(AT + "/closes", Map.of("symbol", "ZZTEST"));
        when(marketData.closes(any(), any(), any(), anyBoolean())).thenAnswer(call -> new ClosesResponse(
            "ZZTEST", List.of(new WireClose(call.getArgument(1), BigDecimal.TEN, BigDecimal.ONE, "fake")),
            "found", List.of(), false, null));

        closeHistory.fill(user);
        closeHistory.fill(user);

        var from = ArgumentCaptor.forClass(LocalDate.class);
        verify(marketData, times(2)).closes(eq("ZZTEST"), from.capture(), any(), anyBoolean());
        assertThat(from.getAllValues().getFirst()).isAfter(today.minusDays(60));
        assertThat(from.getAllValues().getLast()).isEqualTo(LocalDate.of(today.getYear() - 10, 1, 1));
    }

    // ---------- what is owned ----------

    @Test
    @DisplayName("what is owned is the file's value, the live one stands beside it, and others' books are apart")
    void owned() {
        long first = account("First", books);
        long second = account("Second", books);
        long kept = account("Kept", api.postJson("/api/v1/entities",
            Map.of("name", "Kept for another", "kind", "held")).id());
        held(first, "ZZTEST", "30", "300", "260");
        held(second, "ZZTEST", "5", "50", null);
        held(kept, "ZZTEST", "7", "70", null);
        quote("ZZTEST", "12", "fake");
        moved(first, 50, "trade", "ZZTEST", null, "4", "-200");
        moved(first, 40, "split", "ZZTEST", null, "36", "0");
        moved(first, 30, "trade", "ZZTEST", null, "-10", "120");
        moved(second, 30, "trade", null, "ZZTEST NAME", "2", "-20");
        moved(second, 29, "trade", null, "SOMETHING ELSE", "9", "-90");
        moved(kept, 20, "in_kind", "ZZTEST", null, "7", "0");

        var owned = read("owned", "ZZTEST");

        assertThat(owned.get("positions")).hasSize(2);
        var big = owned.get("positions").get(0);
        assertThat(number(big, "snapshotValue")).isEqualByComparingTo("300");
        assertThat(number(big, "liveValue")).isEqualByComparingTo("360");
        assertThat(big.get("quoteSource").asString()).isEqualTo("fake");
        assertThat(number(big, "costBasis")).isEqualByComparingTo("260");
        // 4 bought for 200, ten for one makes 40, 10 sold for 120: 30, which is what it holds.
        assertThat(number(big, "paid")).isEqualByComparingTo("200");
        assertThat(number(big, "received")).isEqualByComparingTo("120");
        assertThat(big.get("historyIsWhole").asBoolean()).isTrue();
        // Its history has 2 of its 5, by the holding's own name, and the other fund's row is not it.
        var small = owned.get("positions").get(1);
        assertThat(number(small, "paid")).isEqualByComparingTo("20");
        assertThat(number(small, "historyShares")).isEqualByComparingTo("2");
        assertThat(small.get("historyIsWhole").asBoolean()).isFalse();
        // 300 + 50, and never the 70 kept for somebody else.
        assertThat(number(owned.get("total"), "snapshotValue")).isEqualByComparingTo("350");
        assertThat(number(owned.get("total"), "quantity")).isEqualByComparingTo("35");
        assertThat(number(owned.get("total"), "liveValue")).isEqualByComparingTo("420");
        assertThat(owned.get("heldForOthers")).hasSize(1);
        assertThat(number(owned.get("heldForOthers").get(0), "snapshotValue")).isEqualByComparingTo("70");

        var trades = owned.get("trades");
        assertThat(StreamSupport.stream(trades.spliterator(), false).map(t -> t.get("kind").asString()))
            .containsExactly("in", "buy", "sell", "split", "buy");
        assertThat(trades.get(0).get("heldForOthers").asBoolean()).isTrue();
        assertThat(trades.get(0).get("price").isNull()).as("shares that came in kind had no price").isTrue();
        assertThat(number(trades.get(2), "price")).isEqualByComparingTo("12");
        assertThat(number(trades.get(4), "price")).as("as it was that day").isEqualByComparingTo("50");
    }

    @Test
    @DisplayName("shares its history lists under an earlier ticker are here once that is confirmed, and each says so")
    void ownedUnderAnEarlierTicker() {
        long id = account("First", books);
        held(id, "NEWX", "5", "50", null);
        moved(id, 50, "trade", "OLDX", null, "3", "-24");
        moved(id, 30, "trade", "NEWX", null, "2", "-18");
        jdbc.update("""
            INSERT INTO security_name_match (user_id, account_id, kind, called, security_id, status, evidence, said_by)
            VALUES (?, ?, 'ticker', 'OLDX', ?, 'waiting', '', 'person')
            """, user, id, security("NEWX"));
        assertThat(read("owned", "NEWX").get("trades")).hasSize(1);

        jdbc.update("UPDATE security_name_match SET status = 'confirmed'");

        var owned = read("owned", "NEWX");
        assertThat(owned.get("trades")).hasSize(2);
        assertThat(owned.get("trades").get(0).get("listedAs").isNull()).isTrue();
        assertThat(owned.get("trades").get(1).get("listedAs").asString()).isEqualTo("OLDX");
        // 24 + 18 for 3 + 2 shares, which is all it holds.
        assertThat(number(owned.get("positions").get(0), "paid")).isEqualByComparingTo("42");
        assertThat(owned.get("positions").get(0).get("historyIsWhole").asBoolean()).isTrue();
    }

    // ---------- what was tested ----------

    @Test
    @DisplayName("each test is beside holding, the newest run counts, and a portfolio is not a test of SPY")
    void tested() {
        run("SPY", "{\"fast\":\"5\"}", "1.00", "9.00", "{}", 1);
        long newest = run("SPY", "{\"fast\":\"5\"}", "2.00", "8.00", "{}", 2);
        run("SPY", "{\"top\":\"3\"}", "30.00", "8.00", "{\"study\":{\"portfolio\":{\"size\":50,\"top\":3}}}", 3);
        run("QQQ", "{\"fast\":\"5\"}", "4.00", "7.00", "{}", 4);

        var tested = read("tested", "SPY");

        assertThat(tested).hasSize(1);
        assertThat(tested.get(0).get("runId").asLong()).isEqualTo(newest);
        assertThat(number(tested.get(0), "returnPct")).isEqualByComparingTo("2");
        assertThat(number(tested.get(0), "holdReturnPct")).isEqualByComparingTo("8");
        assertThat(tested.get(0).get("provider").asString()).isEqualTo("fake");
    }

    private long run(String symbol, String params, String strategy, String hold, String result, int minute) {
        return jdbc.queryForObject("""
            INSERT INTO backtest_run (user_id, kind, params, security_id, timeframe, start_date, end_date,
                initial_cash, slippage_bps, commission, out_of_sample_fraction, provider, bars, trades,
                day_trades, total_return_pct, benchmark_return_pct, max_drawdown_pct, final_equity, result, created_at)
            VALUES (?, 'sma_cross', ?, ?, '1Day', '2016-01-04', '2026-12-23', 10000, 5, 0, 0.30, 'fake', 2700, 12,
                0, ?::numeric, ?::numeric, 1.00, 10000, ?, '2026-12-24T10:00:00Z'::timestamptz + make_interval(mins => ?))
            RETURNING id
            """, Long.class, user, params, security(symbol), strategy, hold, result, minute);
    }

    // ---------- what a source says ----------

    @Test
    @DisplayName("an answer is kept and labelled with its source, and the next look does not ask again")
    void answersAreKept() {
        security("ZZTEST");
        when(marketData.about(eq("ZZTEST"), anyBoolean())).thenReturn(about("found", "fake", false, null));
        when(marketData.actions(eq("ZZTEST"), anyBoolean())).thenReturn(new SymbolActions("found", "alpaca", false,
            null, today.minusYears(5), List.of(new Dividend(today.minusDays(9), new BigDecimal("0.125"), null, false)),
            List.of()));
        when(marketData.news("ZZTEST")).thenReturn(new SymbolNews("nothing_in_range", "alpaca", false, null,
            today.minusDays(30), List.of()));

        for (int look = 0; look < 2; look++) {
            var told = read("about", "ZZTEST");
            assertThat(told.get("outcome").asString()).isEqualTo("found");
            assertThat(told.get("answer").get("source").asString()).isEqualTo("fake");
            assertThat(told.get("answer").get("tradable").isNull()).as("not said is not a no").isTrue();
            assertThat(told.get("says").isNull()).isTrue();
            assertThat(told.get("answeredAt").isNull()).isFalse();
            assertThat(told.get("notProvided").asString())
                .startsWith("Alpaca's free plan does not provide: fundamentals such as earnings, P/E");
            assertThat(number(read("actions", "ZZTEST").get("answer").get("dividends").get(0), "amount"))
                .isEqualByComparingTo("0.125");
            assertThat(read("news", "ZZTEST").get("outcome").asString()).isEqualTo("nothing_in_range");
        }
        verify(marketData, times(1)).about(any(), anyBoolean());
        verify(marketData, times(1)).actions(any(), anyBoolean());
        verify(marketData, times(1)).news(any());
        // A share is not priced by the second source, so none of its requests may be spent on dividends.
        verify(marketData).actions("ZZTEST", false);
    }

    @Test
    @DisplayName("a refusal is not a no: the earlier answer stands with its date, and it is asked again in an hour")
    void aRefusalKeepsWhatWasKnown() {
        security("ZZTEST");
        when(marketData.news("ZZTEST")).thenReturn(new SymbolNews("found", "alpaca", false, null, today.minusDays(30),
            List.of(new Headline("Example words", "example wire", Instant.parse("2026-12-23T15:02:10Z"),
                "https://news.example/1"))));
        read("news", "ZZTEST");
        jdbc.update("UPDATE symbol_profile SET ask_again_at = now() - INTERVAL '1 minute'");
        when(marketData.news("ZZTEST")).thenReturn(new SymbolNews("could_not_ask", null, false,
            "Alpaca refused the API key", today.minusDays(30), List.of()));

        var told = read("news", "ZZTEST");

        assertThat(told.get("outcome").asString()).isEqualTo("found");
        assertThat(told.get("answer").get("articles").get(0).get("headline").asString()).isEqualTo("Example words");
        assertThat(told.get("says").asString()).startsWith("This is from ").endsWith("Alpaca refused the API key.");

        // And with nothing known before, it is said to be a failure and never "there is none".
        when(marketData.about(eq("ZZTEST"), anyBoolean())).thenReturn(
            about("could_not_ask", null, false, "Alpaca refused the API key"));
        var about = read("about", "ZZTEST");
        assertThat(about.get("outcome").asString()).isEqualTo("could_not_ask");
        assertThat(about.get("says").asString()).startsWith("Alpaca refused the API key. It is tried again after");
        assertThat(about.get("notProvided").asString()).contains("does not provide");
        assertThat(jdbc.queryForObject("""
            SELECT ask_again_at BETWEEN now() + INTERVAL '55 minutes' AND now() + INTERVAL '61 minutes'
            FROM symbol_profile WHERE part = 'about'
            """, Boolean.class)).isTrue();
    }

    @Test
    @DisplayName("no, not in the plan, switched off and unreachable each have their own words")
    void eachKindOfNothingIsItsOwn() {
        security("ZZTEST");
        doReturn(about("not_carried", null, false, null)).when(marketData).about(anyString(), anyBoolean());
        doReturn(new SymbolNews("not_in_plan", null, false, null, today, List.of())).when(marketData).news(any());
        doThrow(new MarketDataClient.MarketDataOff("MARKET_DATA_PROVIDER is 'none'.")).when(marketData)
            .actions(any(), anyBoolean());

        assertThat(read("about", "ZZTEST").get("says").asString()).startsWith("No source here has details");
        assertThat(read("news", "ZZTEST").get("says").asString()).contains("plan does not cover news");
        var off = read("actions", "ZZTEST");
        assertThat(off.get("outcome").asString()).isEqualTo("off");
        assertThat(off.get("says").asString()).contains("Market data is off").contains("MARKET_DATA_PROVIDER");

        doThrow(new AiServiceException("The market-data service could not be reached.")).when(marketData)
            .actions(any(), anyBoolean());
        assertThat(read("actions", "ZZTEST").get("outcome").asString()).isEqualTo("could_not_ask");
        // Neither was an answer from a source, so neither is remembered.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM symbol_profile WHERE part = 'actions'", Integer.class))
            .isZero();
    }

    @Test
    @DisplayName("a fund is asked of the second source inside the hourly allowance everything shares")
    void fundsShareTheAllowance() {
        long fund = security("VFINX");
        jdbc.update("""
            INSERT INTO price_lookup (user_id, security_id, outcome, second_asked_at, ask_again_at)
            VALUES (?, ?, 'close', now(), now() + INTERVAL '6 hours')
            """, user, fund);
        when(marketData.about(any(), anyBoolean())).thenReturn(about("found", "tiingo", true, null));
        when(marketData.actions(any(), anyBoolean())).thenReturn(new SymbolActions("nothing_in_range", "tiingo", true,
            null, today.minusYears(5), List.of(), List.of()));

        assertThat(read("about", "VFINX").get("notProvided").asString()).contains("mutual funds").contains("Tiingo");
        read("actions", "VFINX");
        verify(marketData).about("VFINX", true);
        verify(marketData).actions("VFINX", true);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM symbol_profile WHERE second_asked_at IS NOT NULL",
            Integer.class)).isEqualTo(2);

        // 3 are spent. 27 more is 30 of the 40, and the last 10 are kept for today's prices.
        for (int i = 0; i < 27; i++) {
            jdbc.update("""
                INSERT INTO symbol_profile (user_id, security_id, part, failure, second_asked_at, ask_again_at)
                VALUES (?, ?, 'about', 'made up', now(), now())
                """, user, security("ZZ" + (char) ('A' + i / 26) + (char) ('A' + i % 26)));
        }
        security("ZZLAST");
        read("about", "ZZLAST");
        verify(marketData).about("ZZLAST", false);
    }

    @Test
    @DisplayName("everything at once, for the assistant, with the line cut to its last month")
    void detail() {
        close("ZZTEST", today.minusDays(300), "10", "1", "fake");
        close("ZZTEST", today.minusDays(3), "12", "1", "fake");
        api.postJson("/api/v1/market/alerts", Map.of("symbol", "ZZTEST", "rule", "above", "threshold", "20"));
        api.postJson("/api/v1/market/alerts", Map.of("symbol", "OTHER", "rule", "above", "threshold", "20"));
        when(marketData.about(any(), anyBoolean())).thenReturn(about("found", "fake", false, null));
        when(marketData.actions(any(), anyBoolean())).thenThrow(new AiServiceException("Down."));
        when(marketData.news(any())).thenReturn(new SymbolNews("nothing_in_range", "fake", false, null, today, List.of()));

        var detail = read("detail", "ZZTEST");

        assertThat(detail.get("prices").get("points")).hasSize(1);
        assertThat(number(range(detail.get("prices"), "all"), "changePct")).isEqualByComparingTo("20");
        assertThat(detail.get("alerts")).hasSize(1);
        assertThat(detail.get("alerts").get(0).get("symbol").asString()).isEqualTo("ZZTEST");
        assertThat(detail.get("owned").get("positions")).isEmpty();
        assertThat(detail.get("about").get("outcome").asString()).isEqualTo("found");
        assertThat(detail.get("actions").get("outcome").asString()).isEqualTo("could_not_ask");
    }
}
