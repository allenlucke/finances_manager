package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.StreamSupport;
import llc.feelingfroggy.finances.ai.AiServiceClient;
import llc.feelingfroggy.finances.ai.MarketDataClient;
import llc.feelingfroggy.finances.ai.MarketDataClient.ClosesResponse;
import llc.feelingfroggy.finances.ai.MarketDataClient.Dividend;
import llc.feelingfroggy.finances.ai.MarketDataClient.MarketStatus;
import llc.feelingfroggy.finances.ai.MarketDataClient.SymbolActions;
import llc.feelingfroggy.finances.ai.MarketDataClient.WireClose;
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
 * The same money in SPY on the same days, worked out by hand.
 *
 * <p>One made-up account, in June 2025, and what SPY is made to have closed at:
 *
 * <pre>
 *           the account                                   SPY    shares of SPY the same money has
 *   Jun  2  1,000.00 put in                               500    1,000 / 500 = 2
 *   Jun  3  bought 10 AAPL at 50.00                       500
 *   Jun  9  500.00 put in                                 400    + 500 / 400 = 1.25            3.25
 *   Jun 12  AAPL pays 5.00                                400
 *   Jun 16  300.00 taken out                              480    - 300 / 480 = 0.625           2.625
 *   Jun 20                                                500    pays 5.00: x (1 + 5 / 500)    2.65125
 *   Jun 24  the file: 10 AAPL at 60.00, 705.00 in cash    600
 *           1,305.00                                             2.65125 x 600 = 1,590.75
 * </pre>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("The investments beside the index")
class PerformanceTest extends PostgresIntegrationTest {

    private static final LocalDate FILE = june(24);

    @Autowired private JdbcTemplate jdbc;
    @MockitoBean private MarketDataClient marketData;
    @LocalServerPort private int port;

    private ApiClient api;
    private Long user;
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
        for (var e : api.get("/api/v1/entities").json()) {
            if ("personal".equals(e.get("kind").asText())) {
                books = e.get("id").asLong();
            }
        }
        when(marketData.status()).thenReturn(new MarketStatus("alpaca", true, null));
        when(marketData.quotes(any(), any())).thenReturn(
            new MarketDataClient.QuotesResponse("alpaca", List.of(), List.of(), null, List.of()));
        closes("SPY", Map.of(1, "500", 9, "400", 16, "480", 20, "500", 24, "600"));
        closes("AAPL", Map.of(1, "50", 24, "60"));
        closes("MSFT", Map.of(1, "100"));
        dividends(paid(null), false);
        when(marketData.closes(eq("AAPL260117C200"), any(), any(), anyBoolean()))
            .thenReturn(new ClosesResponse("AAPL260117C200", List.of(), "not_carried", List.of(), false, null));
    }

    // ---------- the made-up records ----------

    private static LocalDate june(int day) {
        return LocalDate.of(2025, 6, day);
    }

    /** @param from the price from each day of June on; every weekday from May 20 to Jun 30 has a close */
    private void closes(String symbol, Map<Integer, String> from) {
        var prices = new TreeMap<>(from);
        var closes = new ArrayList<WireClose>();
        for (LocalDate day = LocalDate.of(2025, 5, 20); day.isBefore(LocalDate.of(2025, 7, 1)); day = day.plusDays(1)) {
            if (day.getDayOfWeek().getValue() < 6) {
                String price = day.isBefore(june(1)) ? prices.firstEntry().getValue()
                    : prices.floorEntry(day.getDayOfMonth()).getValue();
                closes.add(new WireClose(day, new BigDecimal(price), BigDecimal.ONE, "alpaca"));
            }
        }
        when(marketData.closes(eq(symbol), any(), any(), anyBoolean()))
            .thenReturn(new ClosesResponse(symbol, closes, "found", List.of(), false, null));
    }

    /** 5.00 a share on the third Friday of every quarter from June 2025 to today. */
    private static List<Dividend> paid(LocalDate without) {
        var paid = new ArrayList<Dividend>();
        for (LocalDate month = june(1); !month.isAfter(LocalDate.now()); month = month.plusMonths(3)) {
            LocalDate day = month.with(TemporalAdjusters.dayOfWeekInMonth(3, DayOfWeek.FRIDAY));
            if (!day.equals(without) && !day.isAfter(LocalDate.now())) {
                paid.add(new Dividend(day, new BigDecimal("5.00"), null, false));
            }
        }
        return paid;
    }

    private void dividends(List<Dividend> paid, boolean second) {
        when(marketData.dividends(eq("SPY"), any(), eq(second)))
            .thenReturn(new SymbolActions("found", second ? "tiingo" : "alpaca", second, null, null, paid, List.of()));
        if (!second) {
            when(marketData.dividends(eq("SPY"), any(), eq(true)))
                .thenReturn(new SymbolActions("not_in_plan", null, false, "No second source is set up", null, List.of(), List.of()));
        }
    }

    private long account(String name, long in) {
        return api.postJson("/api/v1/accounts", Map.of("ledgerEntityId", in, "name", name, "accountType", "brokerage")).id();
    }

    private Long security(String symbol) {
        return jdbc.queryForObject("""
            INSERT INTO security (user_id, symbol, name, is_cash) VALUES (?, ?, ?, ?)
            ON CONFLICT (user_id, symbol) DO UPDATE SET symbol = EXCLUDED.symbol RETURNING id
            """, Long.class, user, symbol, symbol + " NAME", "SPAXX".equals(symbol));
    }

    private void held(long account, LocalDate file, String symbol, String quantity, String price, String value) {
        jdbc.update("""
            INSERT INTO holding (user_id, account_id, security_id, as_of, quantity, last_price, market_value)
            VALUES (?, ?, ?, ?, ?::numeric, ?::numeric, ?::numeric)
            """, user, account, security(symbol), file, quantity, price, value);
    }

    private void moved(long account, int day, String kind, String symbol, String quantity, String cash, String stated,
                       String says) {
        jdbc.update("""
            INSERT INTO security_movement (user_id, account_id, security_id, trade_date, kind, quantity, cash,
                                           stated_value, readable, description, dedupe_key)
            VALUES (?, ?, ?, ?, ?, ?::numeric, ?::numeric, ?::numeric, true, ?, gen_random_uuid()::text)
            """, user, account, symbol == null ? null : security(symbol), june(day), kind, quantity, cash, stated, says);
    }

    private void cash(long account, int day, String amount, String says) {
        moved(account, day, "cash", null, "0", amount, null, says);
    }

    private long brokerage(String name, long in) {
        long id = account(name, in);
        held(id, FILE, "AAPL", "10", "60.00", "600.00");
        held(id, FILE, "SPAXX", null, null, "705.00");
        cash(id, 2, "1000", "Electronic Funds Transfer Received (Cash)");
        moved(id, 3, "trade", "AAPL", "10", "-500", null, "YOU BOUGHT APPLE INC (AAPL) (Cash)");
        cash(id, 9, "500", "Electronic Funds Transfer Received (Cash)");
        cash(id, 12, "5", "DIVIDEND RECEIVED APPLE INC (AAPL) (Cash)");
        cash(id, 16, "-300", "Electronic Funds Transfer Paid (Cash)");
        return id;
    }

    private JsonNode performance() {
        var r = api.get("/api/v1/portfolio/performance");
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        return r.json();
    }

    private void refresh() {
        var r = api.postJson("/api/v1/market/quotes/refresh", Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(200);
    }

    /** Asked for, fetched, and asked for again. */
    private JsonNode worked() {
        performance();
        refresh();
        var all = performance();
        assertThat(all.get("waiting").asText("")).isEmpty();
        return all;
    }

    private static JsonNode period(JsonNode all, String key) {
        return StreamSupport.stream(all.get("periods").spliterator(), false)
            .filter(p -> texts(p.get("keys")).contains(key)).findFirst().orElseThrow();
    }

    private static List<String> texts(JsonNode list) {
        return StreamSupport.stream(list.spliterator(), false).map(JsonNode::asText).toList();
    }

    private static void assertMoney(JsonNode figure, String amount) {
        assertThat(new BigDecimal(figure.asText())).isEqualByComparingTo(amount);
    }

    // ---------- the figures ----------

    @Test
    @DisplayName("two deposits, a withdrawal and a dividend, to the cent, on both sides")
    void workedByHand() {
        brokerage("Example brokerage", books);

        var all = worked();
        var since = period(all, "since");
        var ours = since.get("household");

        assertThat(all.get("waiting").isNull()).isTrue();
        assertMoney(ours.get("worth"), "1305.00");
        assertMoney(ours.get("index"), "1590.75");
        assertMoney(ours.get("difference"), "-285.75");
        assertThat(ours.get("verdict").asText()).isEqualTo("$285.75 behind SPY");
        // 1,000 + 500 - 300. The dividend is not money put in, and neither is the purchase.
        assertMoney(ours.get("putIn"), "1200.00");
        // Over the 22 days: 1,000 for all of them, 500 for 15, 300 not there for the last 8.
        assertMoney(ours.get("rate"), "8.5");
        assertMoney(ours.get("indexRate"), "31.9");
        assertThat(ours.get("yearly").asBoolean()).isFalse();
        assertThat(ours.get("from").asText()).isEqualTo("2025-06-02");
        assertThat(ours.get("to").asText()).isEqualTo("2025-06-24");
        assertThat(since.get("sentence").asText()).isEqualTo("This account is worth $1,305.00. The same money put into "
            + "the S&P 500 (SPY) on the same days would be worth $1,590.75.");
        assertThat(texts(all.get("cautions"))).contains("The longest record here covers 22 days. A record of less than a "
            + "year says very little.").noneMatch(c -> c.contains("made up"));

        // The graph starts at one figure for both, and each day after stands on its own.
        var points = since.get("points");
        assertThat(points.get(0).get("asOf").asText()).isEqualTo("2025-06-02");
        assertMoney(points.get(0).get("worth"), "1000.00");
        assertMoney(points.get(0).get("index"), "1000.00");
        var ninth = StreamSupport.stream(points.spliterator(), false)
            .filter(p -> p.get("asOf").asText().equals("2025-06-09")).findFirst().orElseThrow();
        assertMoney(ninth.get("worth"), "1500.00");
        assertMoney(ninth.get("index"), "1300.00");   // 3.25 x 400
        assertMoney(ninth.get("putIn"), "1500.00");
        assertThat(points.get(points.size() - 1).get("asOf").asText()).isEqualTo("2025-06-24");
    }

    @Test
    @DisplayName("an event study asking for SPY years further back does not put the comparison back to waiting")
    void askedForFurtherBackBySomethingElse() {
        brokerage("Example brokerage", books);
        worked();

        // What an event study does: the same request, widened to days no account needs.
        assertThat(jdbc.update("UPDATE close_request SET wanted_from = wanted_from - 3000 WHERE security_id = ?",
            security("SPY"))).isEqualTo(1);

        var all = performance();
        assertThat(all.get("waiting").isNull()).isTrue();
        assertMoney(period(all, "since").get("household").get("worth"), "1305.00");
    }

    @Test
    @DisplayName("a holding: 500 into one share of SPY the day it was bought, and its dividend taken out of both")
    void aHolding() {
        brokerage("Example brokerage", books);

        var holdings = worked().get("holdings");

        // 500 / 500 = 1, less 5 / 400 = 0.0125, then 1.01 for the dividend: 0.9875 x 1.01 x 600 = 598.425.
        assertThat(holdings.get("rows").size()).isEqualTo(1);
        var apple = holdings.get("rows").get(0);
        assertThat(apple.get("symbol").asText()).isEqualTo("AAPL");
        assertMoney(apple.get("comparison").get("worth"), "600.00");
        assertMoney(apple.get("comparison").get("index"), "598.43");
        assertThat(apple.get("comparison").get("verdict").asText()).isEqualTo("$1.57 ahead of SPY");
        assertMoney(apple.get("comparison").get("putIn"), "495.00");
        assertMoney(apple.get("comparison").get("rate"), "21.1");
        assertMoney(apple.get("comparison").get("indexRate"), "20.8");
        assertThat(apple.get("recent").isNull()).isTrue();
        assertThat(holdings.get("cannot").isNull()).isTrue();
        assertThat(holdings.get("leftOut").isNull()).isTrue();
    }

    @Test
    @DisplayName("shares moved in from elsewhere are money put in to the account, and the holding cannot be compared")
    void movedIn() {
        long id = brokerage("Example brokerage", books);
        moved(id, 9, "in_kind", "MSFT", "2", "0", "200", "TRANSFERRED FROM ANOTHER BROKER MICROSOFT (MSFT) (Cash)");
        held(id, FILE, "MSFT", "2", "100.00", "200.00");
        held(id, FILE, "AAPL260117C200", "1", "3.00", "300.00");
        // The option came from nowhere, so the account's own history stops there; the holdings do not care.
        moved(id, 2, "trade", "AAPL260117C200", "1", "-300", null, "YOU BOUGHT CALL (AAPL) (Cash)");
        cash(id, 2, "300", "Electronic Funds Transfer Received (Cash)");

        var all = worked();
        var holdings = all.get("holdings");

        assertThat(holdings.get("cannot").asText()).startsWith("1 holding cannot be compared");
        assertThat(holdings.get("notCompared").get(0).get("symbol").asText()).isEqualTo("MSFT");
        assertThat(holdings.get("notCompared").get(0).get("why").asText()).isEqualTo(
            "shares of it were moved in or out on Jun 9, 2025, and what was paid for them is not on record");
        assertThat(holdings.get("leftOut").asText()).isEqualTo(
            "Options and crypto are not held beside the index, so 1 option is left out.");
    }

    @Test
    @DisplayName("shares that came in without cash count at what the row says they were worth")
    void movedInToTheAccount() {
        long id = brokerage("Example brokerage", books);
        moved(id, 9, "in_kind", "MSFT", "2", "0", "200", "TRANSFERRED FROM ANOTHER BROKER MICROSOFT (MSFT) (Cash)");
        held(id, FILE, "MSFT", "2", "100.00", "200.00");

        var ours = period(worked(), "since").get("household");

        assertMoney(ours.get("worth"), "1505.00");
        assertMoney(ours.get("putIn"), "1400.00");
        // Half a share more from Jun 9: 0.5 x 1.01 x 600 = 303.00.
        assertMoney(ours.get("index"), "1893.75");
    }

    @Test
    @DisplayName("SPY's dividends are asked for once a day")
    void onceADay() {
        brokerage("Example brokerage", books);
        worked();
        refresh();
        verify(marketData, times(1)).dividends(any(), any(), anyBoolean());
    }

    @Test
    @DisplayName("more taken out than the same money in SPY had come to is said, and SPY then has no rate")
    void usedUp() {
        long id = account("Example brokerage", books);
        held(id, FILE, "SPAXX", null, null, "50.00");
        cash(id, 2, "1000", "Electronic Funds Transfer Received (Cash)");
        cash(id, 9, "-950", "Electronic Funds Transfer Paid (Cash)");

        // Two shares at 400 are 800, and 950 was taken out.
        var ours = period(worked(), "since").get("household");
        assertMoney(ours.get("index"), "0.00");
        assertThat(ours.get("note").asText()).isEqualTo(
            "The same money in SPY would have been used up on Jun 9, 2025, so this is only part of the difference.");
        assertThat(ours.get("indexRate").isNull()).isTrue();
        assertMoney(ours.get("rate"), "0.0");
    }

    // ---------- what is not known ----------

    @Test
    @DisplayName("before SPY's prices and dividends are in there is a sentence and no figure, and the screen fetches nothing")
    void notInYet() {
        brokerage("Example brokerage", books);
        when(marketData.dividends(any(), any(), anyBoolean())).thenThrow(new AiServiceClient.AiServiceException("Timed out"));

        var before = performance();
        assertThat(before.get("waiting").asText()).startsWith("SPY's closing prices are not in yet");
        assertThat(before.get("periods").size()).isZero();
        verify(marketData, never()).closes(any(), any(), any(), anyBoolean());
        verify(marketData, never()).dividends(any(), any(), anyBoolean());

        refresh();
        var after = performance();
        assertThat(after.get("waiting").asText()).startsWith("SPY's dividends are not in yet")
            .contains("They could not be asked for: Timed out.");
        assertThat(after.get("periods").size()).isZero();
        assertThat(after.get("holdings").isNull()).isTrue();
    }

    @Test
    @DisplayName("a list with a quarter missing is not used past the hole, and the second source's is when it is whole")
    void aQuarterMissing() {
        brokerage("Example brokerage", books);
        dividends(paid(june(20)), false);

        // Good only from after June, which is after the account's newest file.
        var short_ = worked();
        assertThat(period(short_, "since").get("household").isNull()).isTrue();
        assertThat(texts(short_.get("cautions"))).anyMatch(c -> c.startsWith("SPY's prices and dividends are on record here only"));

        jdbc.update("DELETE FROM index_dividend_lookup");
        dividends(paid(null), true);
        assertMoney(period(worked(), "since").get("household").get("index"), "1590.75");
        assertThat(jdbc.queryForObject("SELECT DISTINCT source FROM index_dividend", String.class)).isEqualTo("tiingo");
    }

    @Test
    @DisplayName("a period an account is not known for leaves it out by name, and never as zero")
    void notKnownForAPeriod() {
        brokerage("Example brokerage", books);

        var fiveYears = period(worked(), "5y");

        assertThat(fiveYears.get("household").isNull()).isTrue();
        assertThat(fiveYears.get("sentence").asText()).isEqualTo("None of the household's accounts can be compared over this.");
        assertThat(texts(fiveYears.get("leftOut"))).containsExactly(
            "Example brokerage is known only from Jun 2, 2025, so it is not in this.");
    }

    @Test
    @DisplayName("an account with no record of money in or out is left out by name")
    void noRecordOfMoney() {
        brokerage("Example brokerage", books);
        long bare = account("Files only", books);
        held(bare, june(10), "MSFT", "1", "100", "100.00");
        held(bare, FILE, "MSFT", "5", "100", "500.00");

        var since = period(worked(), "since");

        assertMoney(since.get("household").get("worth"), "1305.00");
        assertThat(texts(since.get("leftOut"))).containsExactly("Files only has no record of money going in or out, so "
            + "what it earned cannot be told from what was put in.");
    }

    @Test
    @DisplayName("a newer file that holds more than the history explains is not taken as growth")
    void moreThanTheHistoryExplains() {
        long id = brokerage("Example brokerage", books);
        held(id, june(27), "AAPL", "10", "61.00", "610.00");
        held(id, june(27), "SPAXX", null, null, "1705.00");

        var all = worked();
        assertMoney(period(all, "since").get("household").get("worth"), "1305.00");
        assertThat(texts(all.get("notes"))).containsExactly("The positions file of Example brokerage from Jun 27, 2025 holds "
            + "$1,000.00 more than its history explains, so it is counted up to Jun 24, 2025. Bringing in its history for "
            + "those days settles it.");

        // The deposit comes in with the history, and the newer file counts.
        cash(id, 26, "1000", "Electronic Funds Transfer Received (Cash)");
        all = performance();
        assertThat(all.get("notes").size()).isZero();
        assertMoney(period(all, "since").get("household").get("worth"), "2315.00");
        assertMoney(period(all, "since").get("household").get("putIn"), "2200.00");
        // 1,000 / 600 more shares of SPY, still at 600.
        assertMoney(period(all, "since").get("household").get("index"), "2590.75");
    }

    @Test
    @DisplayName("books held for someone else have a row of their own and are in no figure of the household's")
    void heldBooks() {
        long others = api.postJson("/api/v1/entities", Map.of("name", "Kept for a child", "kind", "held")).id();
        brokerage("A child's brokerage", others);

        var alone = period(worked(), "since");
        assertThat(alone.get("household").isNull()).isTrue();
        assertThat(alone.get("accounts").size()).isZero();
        assertThat(alone.get("points").size()).isZero();
        assertThat(alone.get("others").get(0).get("name").asText()).isEqualTo("A child's brokerage");
        assertMoney(alone.get("others").get(0).get("comparison").get("index"), "1590.75");

        brokerage("Example brokerage", books);
        var both = performance();
        var since = period(both, "since");
        assertMoney(since.get("household").get("worth"), "1305.00");
        assertMoney(since.get("household").get("index"), "1590.75");
        assertThat(since.get("accounts").size()).isEqualTo(1);
        assertThat(since.get("others").size()).isEqualTo(1);
        // Ten shares and not twenty.
        assertMoney(both.get("holdings").get("rows").get(0).get("comparison").get("worth"), "600.00");
    }

    @Test
    @DisplayName("one that cannot be measured yet says why on its own row, and is not among the household's")
    void heldBooksWithOneDay() {
        long others = api.postJson("/api/v1/entities", Map.of("name", "Kept for a child", "kind", "held")).id();
        brokerage("Example brokerage", books);
        long child = account("A child's brokerage", others);
        held(child, FILE, "AAPL", "2", "60.00", "120.00");
        api.postJson("/api/v1/transactions", Map.of("accountId", child, "transactionDate", "2025-06-24",
            "amount", "120.00", "direction", "credit", "description", "Electronic Funds Transfer Received"));

        var all = worked();
        var since = period(all, "since");
        assertThat(since.get("leftOut").size()).isZero();
        assertThat(since.get("others").size()).isEqualTo(1);
        assertThat(since.get("others").get(0).get("comparison").isNull()).isTrue();
        assertThat(since.get("others").get(0).get("why").asText()).isEqualTo("A child's brokerage has only one day in this "
            + "that can be used, so there is nothing to measure yet.");
        assertThat(period(all, "5y").get("others").get(0).get("why").asText()).isEqualTo(
            "A child's brokerage is known only from Jun 24, 2025, so it is not in this.");
        assertThat(texts(period(all, "5y").get("leftOut"))).containsExactly(
            "Example brokerage is known only from Jun 2, 2025, so it is not in this.");
        // One that can be measured has no reason.
        assertThat(since.get("accounts").get(0).get("why").isNull()).isTrue();
    }

    /**
     * 1,000 in on Jun 2 and 950 out on Jun 9: two shares of SPY, less 950 / 400 = 2.375, is 0.375 short. By
     * itself its money in SPY ran out. Beside the first account's 2.65125 it is 0.375 x 1.01 = 0.37875 fewer.
     */
    private long overdrawn() {
        long id = account("Nearly emptied", books);
        held(id, FILE, "SPAXX", null, null, "50.00");
        cash(id, 2, "1000", "Electronic Funds Transfer Received (Cash)");
        cash(id, 9, "-950", "Electronic Funds Transfer Paid (Cash)");
        return id;
    }

    @Test
    @DisplayName("the household is one pool: one account that ran out against SPY does not say the household did")
    void onePool() {
        brokerage("Example brokerage", books);
        overdrawn();

        var since = period(worked(), "since");
        var all = since.get("household");
        assertMoney(all.get("worth"), "1355.00");
        // (2.65125 - 0.37875) x 600, and not 1,590.75 with a floor of nothing added.
        assertMoney(all.get("index"), "1363.50");
        assertMoney(all.get("putIn"), "1250.00");
        assertThat(all.get("note").isNull()).isTrue();
        // 2,000 for 22 days, 450 taken out for the last 15, 300 for the last 8, on both sides.
        assertMoney(all.get("rate"), "6.6");
        assertMoney(all.get("indexRate"), "7.1");

        var own = since.get("accounts").get(1);
        assertThat(own.get("name").asText()).isEqualTo("Nearly emptied");
        assertMoney(own.get("comparison").get("index"), "0.00");
        assertThat(own.get("comparison").get("note").asText()).contains("used up on Jun 9, 2025");
        assertThat(own.get("comparison").get("indexRate").isNull()).isTrue();
        assertThat(since.get("accounts").get(0).get("comparison").get("note").isNull()).isTrue();

        // The graph ends where the figures do.
        var points = since.get("points");
        assertMoney(points.get(points.size() - 1).get("index"), "1363.50");
    }

    @Test
    @DisplayName("an account with next to nothing in it is counted, and not listed")
    void nextToNothing() {
        brokerage("Example brokerage", books);
        long id = account("All but empty", books);
        held(id, june(9), "SPAXX", null, null, "0.40");
        held(id, FILE, "SPAXX", null, null, "0.40");
        cash(id, 9, "0.40", "Electronic Funds Transfer Received (Cash)");

        var since = period(worked(), "since");
        assertThat(since.get("accounts").size()).isEqualTo(1);
        assertThat(since.get("small").asText()).isEqualTo(
            "1 account with less than $1.00 in it is not listed. What is in it is counted above.");
        assertThat(since.get("othersSmall").isNull()).isTrue();
        assertMoney(since.get("household").get("worth"), "1305.40");
        // 0.40 / 400 x 1.01 x 600 = 0.606 more.
        assertMoney(since.get("household").get("index"), "1591.36");
    }

    @Test
    @DisplayName("periods that come to the same days are one, with both names, and others are not joined")
    void theSameDays() {
        long id = brokerage("Example brokerage", books);
        jdbc.update("UPDATE account SET opened_on = '2025-06-02' WHERE id = ?", id);

        // It was not there three or five years ago, so both begin on the day it opened.
        var all = worked();
        var since = period(all, "since");
        assertThat(texts(since.get("keys"))).contains("since", "5y");
        assertThat(since.get("same").asText()).startsWith("These come to the same days today, so they are shown once: Since known");
        assertThat(since.get("label").asText()).startsWith("Since known, ").endsWith("5 years");
        // Each of the five is in one period, whatever day of the year this runs on.
        assertThat(StreamSupport.stream(all.get("periods").spliterator(), false).flatMap(p -> texts(p.get("keys")).stream()))
            .containsExactlyInAnyOrder("since", "year", "1y", "3y", "5y");
    }

    @Test
    @DisplayName("made-up prices are said to be made up")
    void madeUp() {
        brokerage("Example brokerage", books);
        when(marketData.dividends(eq("SPY"), any(), eq(false)))
            .thenReturn(new SymbolActions("found", "fake", false, null, null, paid(null), List.of()));

        assertThat(texts(worked().get("cautions")).getFirst()).contains("made up");
    }

    @Test
    @DisplayName("nothing on record is a sentence")
    void nothing() {
        assertThat(performance().get("waiting").asText()).startsWith("No investment account has a value on record yet");
    }
}
