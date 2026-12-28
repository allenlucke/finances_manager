package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.StreamSupport;
import llc.feelingfroggy.finances.ai.AiServiceClient;
import llc.feelingfroggy.finances.ai.MarketDataClient;
import llc.feelingfroggy.finances.ai.MarketDataClient.ClosesResponse;
import llc.feelingfroggy.finances.ai.MarketDataClient.MarketStatus;
import llc.feelingfroggy.finances.ai.MarketDataClient.WireClose;
import llc.feelingfroggy.finances.service.HoldingsWalkService;
import llc.feelingfroggy.finances.service.HoldingsWalkService.Walk;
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
 * What an investment account was worth before its first positions file, worked out by hand.
 *
 * <p>One made-up account, in June 2025. The file is from Friday the 20th; the 19th was a holiday.
 *
 * <pre>
 *   Jun 20  the file         30 ZZTEST at 12.00, 20 ZZSPL at 10.00, 600.00 cash    1,160.00
 *   Jun 16  dividend          +5.00                                       cash before  595.00
 *   Jun 13  sold 20 ZZTEST    +230.00                                     cash before  365.00
 *   Jun 11  18 ZZSPL from a ten for one split, first priced that way on Jun 10
 *   Jun  4  bought 2 ZZSPL    -190.00                                     cash before  555.00
 *   Jun  3  bought 50 ZZTEST  -500.00                                     cash before 1,055.00
 *   Jun  2  deposit           +1,000.00, and the history starts here
 * </pre>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("Investments before the first positions file")
class HoldingsHistoryTest extends PostgresIntegrationTest {

    private static final LocalDate FILE = june(20);

    @Autowired private JdbcTemplate jdbc;
    @Autowired private HoldingsWalkService walks;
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
        when(marketData.status()).thenReturn(new MarketStatus("fake", true, null));
        when(marketData.quotes(any(), any())).thenReturn(
            new MarketDataClient.QuotesResponse("fake", List.of(), List.of(), null, List.of()));
    }

    // ---------- the made-up account ----------

    private static LocalDate june(int day) {
        return LocalDate.of(2025, 6, day);
    }

    private long account(String name, String type, long in) {
        return api.postJson("/api/v1/accounts", Map.of("ledgerEntityId", in, "name", name, "accountType", type)).id();
    }

    private Long security(String symbol, boolean cash) {
        return jdbc.queryForObject("""
            INSERT INTO security (user_id, symbol, name, is_cash) VALUES (?, ?, ?, ?)
            ON CONFLICT (user_id, symbol) DO UPDATE SET symbol = EXCLUDED.symbol RETURNING id
            """, Long.class, user, symbol, symbol + " NAME", cash);
    }

    private void held(long account, String symbol, String quantity, String price, String value) {
        jdbc.update("""
            INSERT INTO holding (user_id, account_id, security_id, as_of, quantity, last_price, market_value)
            VALUES (?, ?, ?, ?, ?::numeric, ?::numeric, ?::numeric)
            """, user, account, security(symbol, quantity == null), FILE, quantity, price, value);
    }

    private void moved(long account, int day, String kind, String symbol, String quantity, String cash) {
        moved(account, day, kind, symbol, null, quantity, cash, true);
    }

    private void moved(long account, int day, String kind, String symbol, String name, String quantity,
                       String cash, boolean readable) {
        jdbc.update("""
            INSERT INTO security_movement (user_id, account_id, security_id, security_name, trade_date, kind,
                                           quantity, cash, readable, description, dedupe_key)
            VALUES (?, ?, ?, ?, ?, ?, ?::numeric, ?::numeric, ?, 'made up', gen_random_uuid()::text)
            """, user, account, symbol == null ? null : security(symbol, false), name, june(day), kind, quantity,
            cash, readable);
    }

    private long brokerage() {
        long id = account("Example brokerage", "brokerage", books);
        held(id, "ZZTEST", "30", "12.00", "360.00");
        held(id, "ZZSPL", "20", "10.00", "200.00");
        held(id, "SPAXX", null, null, "600.00");
        moved(id, 2, "cash", null, "0", "1000");
        moved(id, 3, "trade", "ZZTEST", "50", "-500");
        moved(id, 4, "trade", "ZZSPL", "2", "-190");
        moved(id, 13, "trade", "ZZTEST", "-20", "230");
        moved(id, 16, "cash", null, "0", "5");
        return id;
    }

    private void split(long account) {
        moved(account, 11, "split", "ZZSPL", "18", "0");
    }

    private static final Map<Integer, String> ZZTEST = Map.ofEntries(Map.entry(2, "9.90"), Map.entry(3, "10.00"),
        Map.entry(4, "10.10"), Map.entry(5, "10.20"), Map.entry(6, "10.30"), Map.entry(9, "10.40"),
        Map.entry(10, "10.50"), Map.entry(11, "10.60"), Map.entry(12, "10.70"), Map.entry(13, "11.50"),
        Map.entry(16, "11.60"), Map.entry(17, "11.70"), Map.entry(18, "11.80"), Map.entry(20, "12.00"));
    private static final Map<Integer, String> ZZSPL = Map.ofEntries(Map.entry(4, "95.00"), Map.entry(5, "96.00"),
        Map.entry(6, "97.00"), Map.entry(9, "98.00"), Map.entry(10, "9.90"), Map.entry(11, "9.95"),
        Map.entry(12, "10.00"), Map.entry(13, "10.05"), Map.entry(16, "10.10"), Map.entry(17, "10.20"),
        Map.entry(18, "10.30"), Map.entry(20, "10.00"));

    private static ClosesResponse found(String symbol, Map<Integer, String> prices, Integer splitOn, Integer... gaps) {
        var closes = new ArrayList<WireClose>();
        prices.keySet().stream().sorted().filter(d -> !List.of(gaps).contains(d)).forEach(d ->
            closes.add(new WireClose(june(d), new BigDecimal(prices.get(d)),
                d.equals(splitOn) ? BigDecimal.TEN : BigDecimal.ONE, "fake")));
        return new ClosesResponse(symbol, closes, "found", List.of(gaps).stream().map(HoldingsHistoryTest::june).toList(),
            false, null);
    }

    private static ClosesResponse nothing(String symbol, String outcome, boolean secondAsked, String detail) {
        return new ClosesResponse(symbol, List.of(), outcome, List.of(), secondAsked, detail);
    }

    private void answers(String symbol, ClosesResponse answer) {
        when(marketData.closes(eq(symbol), any(), any(), anyBoolean())).thenReturn(answer);
    }

    private void bothPriced() {
        answers("ZZTEST", found("ZZTEST", ZZTEST, null));
        answers("ZZSPL", found("ZZSPL", ZZSPL, 10));
    }

    private JsonNode refresh() {
        var r = api.postJson("/api/v1/market/quotes/refresh", Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        return r.json();
    }

    private JsonNode history() {
        var r = api.get("/api/v1/reports/net-worth/worked-history");
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        return r.json();
    }

    private Walk walk() {
        return walks.walks(user).getFirst();
    }

    private static List<String> texts(JsonNode list) {
        return StreamSupport.stream(list.spliterator(), false).map(JsonNode::asText).toList();
    }

    private static BigDecimal on(JsonNode line, LocalDate day) {
        for (var p : line.get("points")) {
            if (p.get("asOf").asText().equals(day.toString())) {
                return new BigDecimal(p.get("amount").asText());
            }
        }
        return null;
    }

    private BigDecimal headline() {
        for (var r : api.get("/api/v1/reports/net-worth").json()) {
            if (r.get("ledgerEntityId").isNull()) {
                return new BigDecimal(r.get("netWorth").asText());
            }
        }
        throw new AssertionError("no combined row");
    }

    // ---------- the figures ----------

    @Test
    @DisplayName("each day is the shares held then at that day's close, and the cash held then")
    void workedByHand() {
        split(brokerage());
        bothPriced();
        refresh();

        var walk = walk();

        assertThat(walk.from()).isEqualTo(june(2));
        assertThat(walk.worthOn(june(2))).isEqualByComparingTo("1055.00");   // cash alone
        assertThat(walk.worthOn(june(3))).isEqualByComparingTo("1055.00");   // 555 + 50 x 10.00
        assertThat(walk.worthOn(june(4))).isEqualByComparingTo("1060.00");   // 365 + 50 x 10.10 + 2 x 95.00
        assertThat(walk.worthOn(june(6))).isEqualByComparingTo("1074.00");   // 365 + 515 + 194
        // Saturday and Sunday are Friday's.
        assertThat(walk.worthOn(june(7))).isEqualByComparingTo("1074.00");
        assertThat(walk.worthOn(june(8))).isEqualByComparingTo("1074.00");
        assertThat(walk.worthOn(june(9))).isEqualByComparingTo("1081.00");   // 365 + 520 + 2 x 98.00
        // The split row is dated the 11th and the price split on the 10th. They change together:
        // 365 + 525 + 20 x 9.90, where two shares at 9.90 would have lost 178.20 for a day.
        assertThat(walk.worthOn(june(10))).isEqualByComparingTo("1088.00");
        assertThat(walk.worthOn(june(11))).isEqualByComparingTo("1094.00");  // 365 + 530 + 199
        assertThat(walk.worthOn(june(13))).isEqualByComparingTo("1141.00");  // 595 + 30 x 11.50 + 201
        assertThat(walk.worthOn(june(15))).isEqualByComparingTo("1141.00");
        assertThat(walk.worthOn(june(18))).isEqualByComparingTo("1160.00");  // 600 + 354 + 206
        // A holiday on a Thursday is Wednesday's.
        assertThat(walk.worthOn(june(19))).isEqualByComparingTo("1160.00");
    }

    @Test
    @DisplayName("the lines go back to the first day of the history, and today is still the headline")
    void theLines() {
        split(brokerage());
        long checking = account("Everyday checking", "checking", books);
        api.postJson("/api/v1/accounts/" + checking + "/balance", Map.of("balance", "100.00", "asOf", "2025-05-01"));
        bothPriced();
        refresh();

        var history = history();
        var investments = history.get("investments");
        var all = history.get("netWorth");
        LocalDate today = LocalDate.now(java.time.ZoneId.of("America/Chicago"));

        assertThat(investments.get("startsOn").asText()).isEqualTo("2025-06-02");
        assertThat(on(investments, june(2))).isEqualByComparingTo("1055.00");
        // The file's own values from its day on, not the 11.60 and 10.10 anybody might quote.
        assertThat(on(investments, june(30))).isEqualByComparingTo("1160.00");
        assertThat(on(investments, today)).isEqualByComparingTo("1160.00");
        assertThat(investments.get("startReason").asText()).isEqualTo("Starts on Jun 2, 2025, the first day every"
            + " account in this line is known. That is as far back as Example brokerage is known: its trade history on"
            + " record starts that day. Before an account's first positions file it is the shares it held each day, at"
            + " that day's closing price.");
        assertThat(all.get("startsOn").asText()).isEqualTo("2025-06-02");
        assertThat(on(all, june(2))).isEqualByComparingTo("1155.00");
        assertThat(on(all, today)).isEqualByComparingTo("1260.00").isEqualByComparingTo(headline());
        assertThat(history.get("banks").get("startsOn").asText()).isEqualTo("2025-05-01");
        assertThat(history.get("fillingIn").isNull()).isTrue();
        assertThat(history.get("investmentNotes")).isEmpty();
        assertThat(history.get("notes")).isEmpty();
        // Prices are not money: the account is worth what the file said, and nothing was posted.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM transaction", Integer.class)).isZero();
    }

    // ---------- asking for prices ----------

    @Test
    @DisplayName("the graph never asks for a price; a refresh does, and one that could not be asked is tried again")
    void fillingIn() {
        split(brokerage());
        answers("ZZTEST", found("ZZTEST", ZZTEST, null));
        answers("ZZSPL", nothing("ZZSPL", "could_not_ask", true, "Tiingo's request limit is used up for now"));

        var before = history();
        verify(marketData, never()).closes(anyString(), any(), any(), anyBoolean());
        assertThat(before.get("fillingIn").asText()).isEqualTo("Closing prices are still being filled in for Example"
            + " brokerage: 0 of 2 symbols are in. Each price refresh adds a few, while market data is on.");
        assertThat(before.get("investments").get("startsOn").isNull()).isTrue();
        assertThat(before.get("netWorth").get("startsOn").asText()).isEqualTo("2025-06-20");
        // Not a fault, so not a note as well.
        assertThat(before.get("investmentNotes")).isEmpty();

        assertThat(texts(refresh().get("warnings"))).contains("Past closing prices for ZZSPL will be asked for again: "
            + "Tiingo's request limit is used up for now.");
        // From a week before the first day it was held, through the day of the file.
        verify(marketData).closes("ZZSPL", LocalDate.of(2025, 5, 28), FILE, true);
        // The second source had just refused, so the next symbol does not spend a request on it.
        verify(marketData).closes("ZZTEST", LocalDate.of(2025, 5, 27), FILE, false);
        var partly = history();
        assertThat(partly.get("fillingIn").asText()).contains("1 of 2 symbols are in.");
        assertThat(partly.get("netWorth").get("startsOn").asText()).isEqualTo("2025-06-20");

        // Not again within the hour, and what is in is not asked for at all.
        clearInvocations(marketData);
        refresh();
        verify(marketData, never()).closes(anyString(), any(), any(), anyBoolean());

        answers("ZZSPL", found("ZZSPL", ZZSPL, 10));
        jdbc.update("UPDATE close_backfill SET ask_again_at = now() - INTERVAL '1 minute'");
        assertThat(texts(refresh().get("warnings"))).noneMatch(w -> w.contains("Past closing prices"));
        verify(marketData, never()).closes(eq("ZZTEST"), any(), any(), anyBoolean());
        var after = history();
        assertThat(after.get("fillingIn").isNull()).isTrue();
        assertThat(after.get("investments").get("startsOn").asText()).isEqualTo("2025-06-02");
    }

    @Test
    @DisplayName("an answer with holes keeps what it had and a refused one never covers anything")
    void aPartOfAnAnswer() {
        split(brokerage());
        answers("ZZTEST", found("ZZTEST", ZZTEST, null));
        var part = found("ZZSPL", ZZSPL, 10, 11);
        answers("ZZSPL", new ClosesResponse("ZZSPL", part.closes(), "could_not_ask", part.missing(), true, "Tiingo was slow"));
        refresh();
        // Eleven closes are kept, and none is used until somebody can say which are missing.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM daily_close c JOIN security s ON s.id = c.security_id"
            + " WHERE s.symbol = 'ZZSPL'", Integer.class)).isEqualTo(11);
        assertThat(walk().from()).isEqualTo(FILE);
        assertThat(walk().stop()).isEqualTo(HoldingsWalkService.Stop.PRICES_TO_COME);
    }

    @Test
    @DisplayName("the service being down or off stops the run, and neither is an answer about a symbol")
    void theServiceItself() {
        split(brokerage());
        when(marketData.closes(anyString(), any(), any(), anyBoolean()))
            .thenThrow(new MarketDataClient.MarketDataOff("off"));
        refresh();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM close_backfill", Integer.class)).isZero();

        org.mockito.Mockito.reset(marketData);
        when(marketData.quotes(any(), any())).thenReturn(
            new MarketDataClient.QuotesResponse("fake", List.of(), List.of(), null, List.of()));
        when(marketData.closes(anyString(), any(), any(), anyBoolean()))
            .thenThrow(new AiServiceClient.AiServiceException("The market-data service could not be reached."));
        assertThat(texts(refresh().get("warnings"))).contains(
            "Past closing prices could not be asked for: The market-data service could not be reached.");
        verify(marketData, times(1)).closes(anyString(), any(), any(), anyBoolean());
        assertThat(jdbc.queryForList("SELECT outcome FROM close_backfill", String.class)).containsExactly("failed");
    }

    @Test
    @DisplayName("five symbols a run, and the second source's hour is shared with the quotes")
    void theLimits() {
        long id = account("Example brokerage", "brokerage", books);
        moved(id, 2, "cash", null, "0", "10");
        for (int i = 1; i <= 7; i++) {
            held(id, "ZZ" + i, "1", "1", "1");
        }
        when(marketData.closes(anyString(), any(), any(), anyBoolean()))
            .thenAnswer(i -> nothing(i.getArgument(0), "nothing_in_range", true, null));
        refresh();
        verify(marketData, times(5)).closes(anyString(), any(), any(), eq(true));
        refresh();
        verify(marketData, times(7)).closes(anyString(), any(), any(), eq(true));

        // Thirty of the forty spent this hour, by either table: the ten left are for today's quotes.
        for (int i = 0; i < 23; i++) {
            jdbc.update("""
                INSERT INTO price_lookup (user_id, security_id, outcome, second_asked_at, ask_again_at)
                VALUES (?, ?, 'close', now(), now() + INTERVAL '6 hours')
                """, user, security("QQ" + i, false));
        }
        jdbc.update("UPDATE close_backfill SET ask_again_at = now() - INTERVAL '1 minute'"
            + " WHERE security_id = (SELECT id FROM security WHERE symbol = 'ZZ1')");
        clearInvocations(marketData);
        refresh();
        verify(marketData).closes(eq("ZZ1"), any(), any(), eq(false));
    }

    // ---------- unknown is never zero ----------

    @Test
    @DisplayName("a holding nobody prices leaves the account unknown before its file, and says so")
    void nobodyPricesIt() {
        long id = brokerage();
        split(id);
        held(id, "ZZTRUST", "10", "20", "200.00");
        bothPriced();
        answers("ZZTRUST", nothing("ZZTRUST", "not_carried", true, null));
        refresh();

        var history = history();
        assertThat(history.get("investments").get("startsOn").isNull()).isTrue();
        assertThat(history.get("netWorth").get("startsOn").asText()).isEqualTo("2025-06-20");
        assertThat(texts(history.get("investmentNotes"))).containsExactly("Example brokerage is not in this line."
            + " It is not known before Jun 20, 2025: no price source carries ZZTRUST.");
        assertThat(history.get("fillingIn").isNull()).as("there is nothing left to wait for").isTrue();
        assertThat(jdbc.queryForObject("SELECT ask_again_at > now() + INTERVAL '20 hours' FROM close_backfill b"
            + " JOIN security s ON s.id = b.security_id WHERE s.symbol = 'ZZTRUST'", Boolean.class)).isTrue();

        // Nothing in those dates is another answer, and says another thing.
        jdbc.update("UPDATE close_backfill SET outcome = 'empty' WHERE outcome = 'none'");
        assertThat(walk().because()).isEqualTo("no price source has closing prices for ZZTRUST that far back");
    }

    @Test
    @DisplayName("two days running that the market was open and nobody had a price are not carried across")
    void aGap() {
        split(brokerage());
        answers("ZZTEST", found("ZZTEST", ZZTEST, null, 11, 12));
        answers("ZZSPL", found("ZZSPL", ZZSPL, 10));
        refresh();

        assertThat(walk().skipped()).isEmpty();
        assertThat(walk().from()).isEqualTo(june(13));
        assertThat(walk().because()).isEqualTo("there is no closing price for ZZTEST on Jun 12, 2025");
        assertThat(walk().worthOn(june(13))).isEqualByComparingTo("1141.00");
        assertThat(texts(history().get("investmentNotes"))).containsExactly(
            "Example brokerage is not known before Jun 13, 2025: there is no closing price for ZZTEST on Jun 12, 2025.");
    }

    /** Which days the source had no price for, once its closes are in. */
    private void skips(String symbol, int... days) {
        jdbc.update("UPDATE close_backfill SET missing = ?::date[] WHERE security_id = ?",
            java.util.Arrays.stream(days).mapToObj(d -> june(d).toString())
                .collect(java.util.stream.Collectors.joining(",", "{", "}")), security(symbol, false));
        for (int day : days) {
            jdbc.update("DELETE FROM daily_close WHERE security_id = ? AND close_date = ?", security(symbol, false), june(day));
        }
    }

    private String stops() {
        return walk().from() + " " + walk().because();
    }

    @Test
    @DisplayName("one day a source skipped, with the market days on both sides, is held at the close before and said")
    void oneDaySkipped() {
        split(brokerage());
        bothPriced();
        refresh();
        // A Friday, so the weekend is held at Thursday's as well, and a Thursday.
        skips("ZZTEST", 6, 12);

        assertThat(walk().from()).isEqualTo(june(2));
        assertThat(walk().worthOn(june(5))).isEqualByComparingTo("1067.00");   // 365 + 50 x 10.20 + 2 x 96.00
        assertThat(walk().worthOn(june(6))).isEqualByComparingTo("1069.00");   // 365 + 50 x 10.20 + 2 x 97.00
        assertThat(walk().worthOn(june(8))).isEqualByComparingTo("1069.00");
        assertThat(walk().worthOn(june(9))).isEqualByComparingTo("1081.00");
        assertThat(walk().worthOn(june(12))).isEqualByComparingTo("1095.00");  // 365 + 50 x 10.60 + 20 x 10.00
        assertThat(walk().worthOn(june(13))).isEqualByComparingTo("1141.00");
        var history = history();
        assertThat(texts(history.get("investmentNotes"))).containsExactly("In Example brokerage, a price source skipped days"
            + " the market was open. ZZTEST is held at the close before on 2 days (Jun 6, 2025 and Jun 12, 2025).");
        assertThat(history.get("investments").get("startsOn").asText()).isEqualTo("2025-06-02");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM daily_close WHERE security_id = ?", Integer.class,
            security("ZZTEST", false))).as("nothing is written where only a source's prices go").isEqualTo(12);

        // The day before the file is a holiday, and the day before that is held once the file's own day is in.
        skips("ZZTEST", 18);
        assertThat(walk().from()).isEqualTo(june(2));
        assertThat(walk().worthOn(june(19))).isEqualByComparingTo("1157.00");  // 600 + 30 x 11.70 + 206
    }

    @Test
    @DisplayName("a skipped day stops the walk with nothing priced after it, with another source after it, or beside a split")
    void oneDaySkippedThatIsNotHeld() {
        long id = brokerage();
        split(id);
        bothPriced();
        refresh();
        skips("ZZTEST", 18, 20);
        assertThat(stops()).isEqualTo("2025-06-20 there is no closing price for ZZTEST on Jun 18, 2025");

        bothPriced();
        jdbc.update("DELETE FROM close_backfill");
        refresh();
        skips("ZZTEST", 12);
        jdbc.update("UPDATE daily_close SET source = 'other' WHERE close_date >= ?", june(13));
        assertThat(stops()).isEqualTo("2025-06-13 there is no closing price for ZZTEST on Jun 12, 2025");
        jdbc.update("UPDATE daily_close SET source = 'other'");
        assertThat(walk().from()).isEqualTo(june(2));

        // Ten for one on the 10th. The day after it is not held.
        skips("ZZTEST");
        jdbc.update("DELETE FROM close_backfill");
        refresh();
        skips("ZZSPL", 11);
        assertThat(stops()).isEqualTo("2025-06-12 there is no closing price for ZZSPL on Jun 11, 2025");
        // The factor was on the skipped day and the history's row is from the day before: 20 shares at 98.00
        // would be ten times what it was.
        jdbc.update("DELETE FROM close_backfill");
        refresh();
        skips("ZZSPL", 10);
        jdbc.update("UPDATE security_movement SET trade_date = ? WHERE kind = 'split'", june(9));
        assertThat(stops()).isEqualTo("2025-06-11 there is no closing price for ZZSPL on Jun 10, 2025");
        assertThat(walk().skipped()).isEmpty();
    }

    @Test
    @DisplayName("nothing stands in for a day while prices are still being filled in, or for what no source has")
    void nothingStandsInYet() {
        split(brokerage());
        bothPriced();
        refresh();
        skips("ZZTEST", 12);
        jdbc.update("UPDATE close_backfill SET covered_from = ? WHERE security_id = ?", june(5), security("ZZTEST", false));
        assertThat(walk().stop()).isEqualTo(HoldingsWalkService.Stop.PRICES_TO_COME);
        assertThat(stops()).isEqualTo("2025-06-13 closing prices for ZZTEST are still to be filled in");
        assertThat(walk().skipped()).isEmpty();

        // Asked again and not answered: what was covered stays covered.
        jdbc.update("UPDATE close_backfill SET covered_from = ?, outcome = 'failed'", june(1).minusDays(10));
        assertThat(walk().from()).isEqualTo(june(2));
        jdbc.update("UPDATE close_backfill SET covered_from = NULL, covered_to = NULL WHERE security_id = ?",
            security("ZZTEST", false));
        assertThat(walk().stop()).isEqualTo(HoldingsWalkService.Stop.PRICES_TO_COME);
        assertThat(walk().goesBack()).isFalse();
        jdbc.update("UPDATE close_backfill SET outcome = 'none' WHERE security_id = ?", security("ZZTEST", false));
        assertThat(stops()).isEqualTo("2025-06-20 no price source carries ZZTEST");
    }

    // ---------- a history that does not add up ----------

    private String because() {
        bothPriced();
        refresh();
        return walk().from() + " " + walk().because();
    }

    @Test
    @DisplayName("a split the history does not have stops the walk there")
    void aMissingSplit() {
        brokerage();
        assertThat(because()).isEqualTo("2025-06-10 ZZSPL split on Jun 10, 2025 and its trade history has no row that matches");
        assertThat(walk().worthOn(june(10))).isEqualByComparingTo("1088.00");
    }

    @Test
    @DisplayName("a split the prices do not show stops the walk there")
    void aSplitNobodyElseSaw() {
        long id = brokerage();
        split(id);
        answers("ZZTEST", found("ZZTEST", ZZTEST, null));
        answers("ZZSPL", found("ZZSPL", ZZSPL, null));
        refresh();
        assertThat(walk().from()).isEqualTo(june(11));
        assertThat(walk().because()).isEqualTo(
            "its trade history has a split of ZZSPL on Jun 11, 2025 that the prices do not show");
    }

    @Test
    @DisplayName("more shares brought in than are there afterwards stops the walk there")
    void moreThanItHeld() {
        long id = brokerage();
        split(id);
        moved(id, 12, "in_kind", "ZZTEST", "60", "0");
        assertThat(because()).isEqualTo("2025-06-12 its trade history brings in more shares of ZZTEST on Jun 12, 2025"
            + " than it can account for after that");
    }

    @Test
    @DisplayName("a row nobody could read stops the walk there, and the days after it stand")
    void aHole() {
        long id = brokerage();
        split(id);
        moved(id, 5, "trade", null, null, "0", "0", false);
        assertThat(because()).isEqualTo("2025-06-05 a row in its trade history on Jun 5, 2025 could not be read");
        assertThat(walk().worthOn(june(6))).isEqualByComparingTo("1074.00");
    }

    @Test
    @DisplayName("a fund known only by its name is matched to the holding of that name, or to nothing")
    void byName() {
        long id = brokerage();
        split(id);
        moved(id, 12, "in_kind", null, "zztest name", "10", "0", true);
        moved(id, 17, "in_kind", null, "ZZTEST NAME", "-10", "0", true);
        bothPriced();
        refresh();
        assertThat(walk().from()).isEqualTo(june(2));
        assertThat(walk().worthOn(june(11))).isEqualByComparingTo("1094.00"); // as it was without them
        assertThat(walk().worthOn(june(13))).isEqualByComparingTo("1256.00"); // ten more at 11.50

        moved(id, 9, "in_kind", null, "SOME OTHER FUND", "10", "0", true);
        assertThat(walk().from()).isEqualTo(june(9));
        assertThat(walk().because()).isEqualTo(
            "the name \"SOME OTHER FUND\" in its trade history is waiting to be matched to a symbol");
    }

    @Test
    @DisplayName("cash below zero for days is a trade before its deposit; for weeks it is missing rows")
    void cashBelowZero() {
        long id = brokerage();
        split(id);
        // 700.00 in on the 18th that pays for something on the 13th: -105.00 for five days.
        moved(id, 18, "cash", null, "0", "700");
        moved(id, 13, "cash", null, "0", "-700");
        bothPriced();
        refresh();
        assertThat(walk().from()).isEqualTo(june(2));
        assertThat(walk().worthOn(june(17))).isEqualByComparingTo("455.00"); // -100 + 351 + 204

        moved(id, 18, "cash", null, "0", "900");
        assertThat(walk().from()).isEqualTo(june(18));
        assertThat(walk().because()).isEqualTo("its trade history leaves its cash below zero for more than a week"
            + " before Jun 18, 2025, so rows are missing");
    }

    @Test
    @DisplayName("a close nowhere near the file's own price is another security, and is not used")
    void anotherSecurityAltogether() {
        split(brokerage());
        jdbc.update("UPDATE holding SET last_price = 40 WHERE quantity = 30");
        assertThat(because()).isEqualTo(
            "2025-06-20 the closing price of ZZTEST is nowhere near the price in its first positions file");
    }

    @Test
    @DisplayName("books held for someone else are walked for nobody and named nowhere")
    void heldBooks() {
        long children = api.postJson("/api/v1/entities", Map.of("name", "Children", "kind", "held")).json()
            .get("id").asLong();
        long id = account("Theirs", "brokerage", children);
        held(id, "ZZTEST", "30", "12.00", "360.00");
        moved(id, 3, "trade", "ZZTEST", "50", "-500");

        refresh();
        verify(marketData, never()).closes(anyString(), any(), any(), anyBoolean());
        assertThat(history().get("investments").isNull()).isTrue();
        assertThat(history().toString()).doesNotContain("Theirs");
    }

    // ---------- a plan whose history lists every share (V42) ----------

    private void shares(long account, int day, String kind, String symbol, String quantity, String cash, String price) {
        moved(account, day, kind, symbol, quantity, cash);
        jdbc.update("UPDATE security_movement SET price = ?::numeric WHERE id = (SELECT max(id) FROM security_movement)",
            price);
    }

    /**
     * A plan with two funds: ZZTEST, which a source prices, and PLAN01, which none does.
     *
     * <pre>
     *   Jun  3  contribution   20 ZZTEST at 10.00, 10 PLAN01 at 20.00          200.00 + 200.00 = 400.00
     *   Jun  9  contribution   10 PLAN01 at 22.00
     *   Jun 11  dividend       5.30 paid, and 0.500 ZZTEST bought with it at 10.60
     *   Jun 13  fee            2.30, paid by selling 0.200 ZZTEST at 11.50
     *   Jun 20  the file       20.300 ZZTEST at 12.00, 20 PLAN01 at 23.00      243.60 + 460.00 = 703.60
     * </pre>
     */
    private long plan() {
        long id = account("Example plan", "retirement", books);
        held(id, "ZZTEST", "20.300", "12.00", "243.60");
        held(id, "PLAN01", "20", "23.00", "460.00");
        shares(id, 3, "in_kind", "ZZTEST", "20", "0", "10.00");
        shares(id, 3, "in_kind", "PLAN01", "10", "0", "20.00");
        shares(id, 9, "in_kind", "PLAN01", "10", "0", "22.00");
        moved(id, 11, "cash", null, "0", "5.30");
        shares(id, 11, "trade", "ZZTEST", "0.500", "-5.30", "10.60");
        shares(id, 13, "trade", "ZZTEST", "-0.200", "2.30", "11.50");
        moved(id, 13, "cash", null, "0", "-2.30");
        return id;
    }

    private void planPriced() {
        answers("ZZTEST", found("ZZTEST", ZZTEST, null));
        answers("PLAN01", nothing("PLAN01", "not_carried", true, null));
        refresh();
    }

    @Test
    @DisplayName("a plan with a share-level history is walked to nothing, with the fund nobody carries at its own prices")
    void aPlanWalkedToNothing() {
        plan();
        planPriced();

        var walk = walk();

        assertThat(walk.from() + " " + walk.because()).isEqualTo("2025-06-03 its trade history on record starts that day");
        assertThat(walk.emptyBefore()).isTrue();
        assertThat(walk.worthOn(june(3))).isEqualByComparingTo("400.00");    // 20 x 10.00 + 10 x 20.00
        // Days the market was open and the history has no price: the last of its own, and the source's new one.
        assertThat(walk.worthOn(june(6))).isEqualByComparingTo("406.00");    // 20 x 10.30 + 10 x 20.00
        assertThat(walk.worthOn(june(9))).isEqualByComparingTo("648.00");    // 20 x 10.40 + 20 x 22.00
        assertThat(walk.worthOn(june(10))).isEqualByComparingTo("650.00");   // 20 x 10.50 + 440
        assertThat(walk.worthOn(june(11))).isEqualByComparingTo("657.30");   // 20.5 x 10.60 + 440, and no cash
        assertThat(walk.worthOn(june(13))).isEqualByComparingTo("673.45");   // 20.3 x 11.50 + 440
        assertThat(walk.worthOn(june(18))).isEqualByComparingTo("679.54");   // 20.3 x 11.80 + 440

        var history = history();
        assertThat(history.get("investments").get("startsOn").asText()).isEqualTo("2025-06-03");
        assertThat(on(history.get("investments"), june(30))).isEqualByComparingTo("703.60");
        assertThat(texts(history.get("investmentNotes"))).containsExactly("In Example plan, PLAN01 is priced only on days"
            + " its own history traded: 2 days. Between them it is drawn at the last of those prices.");
        assertThat(history.get("fillingIn").isNull()).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM daily_close c JOIN security s ON s.id = c.security_id"
            + " WHERE s.symbol = 'PLAN01'", Integer.class)).isZero();
    }

    /**
     * A fund that changed its ticker between the 9th and the 11th. Its history has no row that says so.
     *
     * <pre>
     *   Jun  3  contribution   10 OLDX at 10.00
     *   Jun  9  contribution   10 OLDX at 10.40
     *   Jun 11  contribution    5 NEWX at 10.60
     *   Jun 20  the file       25 NEWX at 12.00                                            300.00
     * </pre>
     */
    private long renamed() {
        long id = account("Example plan", "retirement", books);
        held(id, "NEWX", "25", "12.00", "300.00");
        shares(id, 3, "in_kind", "OLDX", "10", "0", "10.00");
        shares(id, 9, "in_kind", "OLDX", "10", "0", "10.40");
        shares(id, 11, "in_kind", "NEWX", "5", "0", "10.60");
        return id;
    }

    private long saidToBeEarlier(long account, String old, String now) {
        var r = api.postJson("/api/v1/security-names/matches",
            Map.of("accountId", account, "earlierTicker", old, "symbol", now));
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return r.json().get("id").asLong();
    }

    @Test
    @DisplayName("an earlier ticker and the present one are walked as one holding, across the day it changed")
    void anEarlierTicker() {
        long id = renamed();
        answers("NEWX", found("NEWX", ZZTEST, null));
        refresh();
        String stopped = "2025-06-09 its trade history brings in more shares of OLDX on Jun 9, 2025 than it can account"
            + " for after that";
        assertThat(stops()).isEqualTo(stopped);

        long match = saidToBeEarlier(id, "OLDX", "NEWX");
        refresh();
        jdbc.update("UPDATE security_name_match SET created_at = '2026-12-28T18:00:00Z'");

        assertThat(stops()).isEqualTo("2025-06-03 its trade history on record starts that day");
        assertThat(walk().emptyBefore()).isTrue();
        assertThat(walk().worthOn(june(3))).isEqualByComparingTo("100.00");    // 10 x 10.00
        assertThat(walk().worthOn(june(6))).isEqualByComparingTo("103.00");    // 10 x 10.30
        assertThat(walk().worthOn(june(9))).isEqualByComparingTo("208.00");    // 20 x 10.40, all bought as OLDX
        assertThat(walk().worthOn(june(10))).isEqualByComparingTo("210.00");   // 20 x 10.50
        assertThat(walk().worthOn(june(11))).isEqualByComparingTo("265.00");   // 25 x 10.60, the first under NEWX
        assertThat(walk().worthOn(june(18))).isEqualByComparingTo("295.00");   // 25 x 11.80
        // One security is priced, and the old ticker is asked for by nobody.
        assertThat(walk().needs()).extracting(HoldingsWalkService.Need::symbol).containsExactly("NEWX");
        assertThat(texts(history().get("investmentNotes"))).containsExactly(
            "In Example plan, OLDX is taken as an earlier ticker of NEWX, as somebody said on Dec 28, 2026.");

        assertThat(api.delete("/api/v1/security-names/matches/" + match).status()).isEqualTo(204);
        assertThat(stops()).isEqualTo(stopped);
        assertThat(texts(history().get("investmentNotes"))).noneMatch(n -> n.contains("earlier ticker"));
    }

    @Test
    @DisplayName("an earlier ticker still being checked moves no figure, on a day a source skipped either")
    void anEarlierTickerNotCheckedYet() {
        long id = renamed();
        // Before the days that are priced for the shares alone, so the check has to ask for more.
        jdbc.update("UPDATE security_movement SET trade_date = '2025-05-30' WHERE trade_date = ?", june(3));
        answers("NEWX", found("NEWX", ZZTEST, null, 17));
        refresh();
        assertThat(walk().from()).isEqualTo(june(9));
        assertThat(walk().worthOn(june(17))).isEqualByComparingTo("290.00");   // 25 x 11.60, the 16th's

        saidToBeEarlier(id, "OLDX", "NEWX");

        assertThat(stops()).isEqualTo("2025-06-09 closing prices for NEWX are still to be filled in");
        assertThat(walk().worthOn(june(9))).isEqualByComparingTo("208.00");
        assertThat(walk().worthOn(june(17))).isEqualByComparingTo("290.00");
        assertThat(texts(history().get("investmentNotes"))).noneMatch(n -> n.contains("earlier ticker"));
        assertThat(history().get("fillingIn").asText()).contains("for Example plan: 0 of 1 symbol is in.");
    }

    @Test
    @DisplayName("an old ticker the account had sold is not in the way, whatever is said of it and not yet checked")
    void aWaitingEarlierTickerThatStopsNothing() {
        long id = brokerage();
        split(id);
        moved(id, 5, "trade", "OLDX", "1", "-10");
        moved(id, 6, "trade", "OLDX", "-1", "10");
        bothPriced();
        answers("OLDX", found("OLDX", ZZTEST, null));
        refresh();
        assertThat(walk().from()).isEqualTo(june(2));
        assertThat(walk().worthOn(june(5))).isEqualByComparingTo("1067.20");   // 355 + 510 + 192 + 1 x 10.20

        saidToBeEarlier(id, "OLDX", "ZZNEVER");

        assertThat(walk().from()).isEqualTo(june(2));
        assertThat(walk().worthOn(june(5))).isEqualByComparingTo("1067.20");
    }

    @Test
    @DisplayName("a history's own price is for what no source carries, never for one that could not be asked or had nothing")
    void itsOwnPricesAreForWhatNobodyCarries() {
        plan();
        // The history traded ZZTEST on the 11th, and the source has no price for that day.
        answers("ZZTEST", found("ZZTEST", ZZTEST, null, 11));
        answers("PLAN01", nothing("PLAN01", "could_not_ask", true, "busy"));
        refresh();
        assertThat(walk().stop()).isEqualTo(HoldingsWalkService.Stop.PRICES_TO_COME);
        assertThat(walk().because()).isEqualTo("closing prices for PLAN01 are still to be filled in");

        jdbc.update("UPDATE close_backfill SET outcome = 'none' WHERE outcome = 'failed'");
        assertThat(walk().from()).isEqualTo(june(3));

        // Known to a source, with nothing in those dates: not the same as nobody carrying it.
        jdbc.update("UPDATE close_backfill SET outcome = 'empty' WHERE outcome = 'none'");
        assertThat(walk().goesBack()).isFalse();
        assertThat(walk().because()).isEqualTo("no price source has closing prices for PLAN01 that far back");
    }

    @Test
    @DisplayName("on a day its source skipped, a security is priced by the account's own history when it traded then")
    void aSkippedDayItTradedOn() {
        plan();
        planPriced();
        // Not the source's 10.60, so it can be told whose price was used.
        jdbc.update("UPDATE security_movement SET price = 10.64 WHERE price = 10.60");
        assertThat(walk().worthOn(june(11))).as("the source has that day").isEqualByComparingTo("657.30");

        skips("ZZTEST", 10, 11);

        assertThat(walk().from()).isEqualTo(june(3));
        assertThat(walk().worthOn(june(10))).isEqualByComparingTo("648.00");   // 20 x 10.40, the 9th's, + 440
        assertThat(walk().worthOn(june(11))).isEqualByComparingTo("658.12");   // 20.5 x 10.64 + 440
        assertThat(walk().worthOn(june(12))).isEqualByComparingTo("659.35");   // 20.5 x 10.70 + 440
        assertThat(texts(history().get("investmentNotes"))).containsExactly("In Example plan, PLAN01 is priced only on days"
            + " its own history traded: 2 days. Between them it is drawn at the last of those prices.",
            "In Example plan, a price source skipped days the market was open. ZZTEST is priced by the account's own"
                + " history on 1 day (Jun 11, 2025) and held at the close before on 1 day (Jun 10, 2025).");

        // Its own price is good for its own day: the next one has no close from the source just before it.
        skips("ZZTEST", 11, 12);
        jdbc.update("""
            INSERT INTO daily_close (user_id, security_id, close_date, close, source) VALUES (?, ?, ?, 10.50, 'fake')
            """, user, security("ZZTEST", false), june(10));
        assertThat(stops()).isEqualTo("2025-06-13 there is no closing price for ZZTEST on Jun 12, 2025");
        assertThat(walk().skipped()).isEmpty();
    }

    @Test
    @DisplayName("before its first own price, or with one nowhere near the file's, a fund nobody carries stops the walk")
    void whereItsOwnPricesEnd() {
        plan();
        planPriced();
        jdbc.update("UPDATE security_movement SET price = NULL WHERE trade_date = ? AND price = 20", june(3));
        assertThat(walk().from() + " " + walk().because()).isEqualTo("2025-06-09 no price source carries PLAN01, and its own"
            + " history has no price for it before that day");

        jdbc.update("UPDATE security_movement SET price = 60 WHERE trade_date = ?", june(9));
        assertThat(walk().from() + " " + walk().because()).isEqualTo("2025-06-20 the last price its own history has for"
            + " PLAN01 is nowhere near the price in its first positions file");
    }

    @Test
    @DisplayName("a thousandth of a share for each rounded row is rounding, and a whole share left over is said")
    void roundingOverManyRows() {
        long id = account("Example plan", "retirement", books);
        // Sixteen rows of 1.250 rounded up from 1.2495 are 20.000, and the file has 19.992.
        held(id, "ZZTEST", "19.992", "12.00", "239.90");
        for (int i = 0; i < 16; i++) {
            shares(id, 3 + i / 4, "in_kind", "ZZTEST", "1.250", "0", "10.00");
        }
        planPriced();
        assertThat(walk().emptyBefore()).isTrue();
        assertThat(walk().from()).isEqualTo(june(3));

        jdbc.update("UPDATE holding SET quantity = 18.9");
        assertThat(walk().because()).isEqualTo("its trade history brings in more shares of ZZTEST on Jun 3, 2025 than it can"
            + " account for after that");
        jdbc.update("UPDATE holding SET quantity = 21.1");
        assertThat(walk().emptyBefore()).isFalse();
    }

    @Test
    @DisplayName("a stated balance more than a dollar from what it held is said with both figures, and moves nothing")
    void aStatedBalance() {
        long id = plan();
        planPriced();
        var before = history();
        BigDecimal headline = headline();
        String account = api.get("/api/v1/accounts/" + id).body();

        // 648.00 that day. A dollar off is let pass.
        state(id, "647.00", june(9));
        assertThat(history().get("investmentNotes")).isEqualTo(before.get("investmentNotes"));

        state(id, "600.00", june(9));
        var one = history();
        assertThat(texts(one.get("investmentNotes"))).contains("Example plan differs from its one stated balance: on Jun 9,"
            + " 2025 it was stated as $600.00 and what it held comes to $648.00. The line is what it held, and a stated"
            + " balance does not move it.");
        // One that agrees, one on the day of the file, which has the last word there, and one more that does not.
        state(id, "400.00", june(3));
        state(id, "1.00", june(20));
        state(id, "700.00", june(13));
        var history = history();
        assertThat(texts(history.get("investmentNotes"))).contains("Example plan differs from 2 of its 3 stated balances: on"
            + " Jun 9, 2025 it was stated as $600.00 and what it held comes to $648.00; on Jun 13, 2025 it was stated as"
            + " $700.00 and what it held comes to $673.45. The line is what it held, and a stated balance does not move it.");

        for (String line : List.of("investments", "netWorth", "known")) {
            assertThat(history.get(line).get("points")).as(line).isEqualTo(before.get(line).get("points"));
        }
        assertThat(headline()).isEqualByComparingTo(headline).isEqualByComparingTo("703.60");
        assertThat(api.get("/api/v1/accounts/" + id).body()).isEqualTo(account);
    }

    private void state(long account, String balance, LocalDate day) {
        var r = api.postJson("/api/v1/accounts/" + account + "/balance", Map.of("balance", balance, "asOf", day.toString()));
        assertThat(r.status()).as(r.body()).isEqualTo(200);
    }

    @Test
    @DisplayName("an account whose ledger lists money alone stops saying so once a history lists its shares")
    void noLongerMoneyOnly() {
        long id = account("Example plan", "retirement", books);
        held(id, "ZZTEST", "20", "12.00", "240.00");
        jdbc.update("""
            INSERT INTO transaction (user_id, account_id, transaction_date, amount, direction, description, dedupe_key,
                                     source, is_transfer)
            VALUES (?, ?, ?, 200, 'credit', 'Pay period', 'k', 'file_import', TRUE)
            """, user, id, june(1));
        planPriced();
        assertThat(texts(history().get("investmentNotes")).getFirst()).contains("lists contributions and no shares");

        // Even when all of it is from after the first positions file, and so takes it back no further.
        shares(id, 25, "in_kind", "ZZTEST", "1", "0", "12.00");
        assertThat(texts(history().get("investmentNotes"))).containsExactly("Example plan is not in this line. It has no"
            + " trade history on record, so it is known only from its first positions file.");

        shares(id, 3, "in_kind", "ZZTEST", "20", "0", "10.00");
        refresh();
        assertThat(history().get("investmentNotes")).isEmpty();
        assertThat(history().get("investments").get("startsOn").asText()).isEqualTo("2025-06-03");
    }

    // ---------- days no file covers ----------

    private void covered(long account, LocalDate first, LocalDate last) {
        long batch = jdbc.queryForObject("INSERT INTO import_batch (user_id, source_format, status) "
            + "VALUES (?, 'csv', 'applied') RETURNING id", Long.class, user);
        jdbc.update("""
            INSERT INTO history_coverage (user_id, account_id, import_batch_id, first_day, last_day, stated)
            VALUES (?, ?, ?, ?, ?, FALSE)
            """, user, account, batch, first, last);
    }

    @Test
    @DisplayName("days no history file covers are named, and the walk goes on across them")
    void aGapBetweenHistoryFiles() {
        long id = brokerage();
        split(id);
        bothPriced();
        refresh();
        covered(id, june(1), june(4));
        covered(id, june(13), june(20));
        // After the first positions file the files say what is held, so this one changes nothing.
        covered(id, LocalDate.of(2025, 9, 1), LocalDate.of(2025, 9, 30));

        var history = history();

        assertThat(texts(history.get("investmentNotes"))).containsExactly("No history file for Example brokerage covers"
            + " Jun 5, 2025 to Jun 12, 2025, and before its first positions file it is worked out as if nothing happened"
            + " then. Those files do not state a range, so it may only have been quiet. If you have a history for those"
            + " days, import it.");
        assertThat(history.get("investments").get("startsOn").asText()).isEqualTo("2025-06-02");
        assertThat(walk().worthOn(june(3))).isEqualByComparingTo("1055.00");
    }

    @Test
    @DisplayName("a gap somebody says was quiet is named no more, and is named again when they take it back")
    void aGapSaidToBeQuiet() {
        long id = brokerage();
        covered(id, june(1), june(4));
        covered(id, june(13), june(20));
        var gap = history().get("gaps").get(0);
        assertThat(gap.get("accountId").asLong()).isEqualTo(id);
        assertThat(gap.get("from").asText() + " " + gap.get("to").asText()).isEqualTo("2025-06-05 2025-06-12");
        assertThat(texts(history().get("investmentNotes"))).contains(gap.get("note").asText());

        var say = new java.util.HashMap<String, Object>(Map.of("accountId", id, "from", "2025-06-05", "to", "2025-06-12",
            "note", " the broker's search shows nothing "));
        // Outside the gap, back to front, somebody else's: refused in words.
        assertThat(refusedQuiet(Map.of("accountId", id, "from", "2025-06-04", "to", "2025-06-12"))).isEqualTo(
            "Jun 4, 2025 to Jun 12, 2025 is not inside a gap between the history files for Example brokerage. What they do"
                + " not cover is Jun 5, 2025 to Jun 12, 2025.");
        assertThat(refusedQuiet(Map.of("accountId", id, "from", "2025-06-12", "to", "2025-06-05"))).contains("before the first");
        assertThat(refusedQuiet(Map.of("accountId", 999999, "from", "2025-06-05", "to", "2025-06-12"))).contains("no such account");

        var said = api.postJson("/api/v1/quiet-stretches", say);
        assertThat(said.status()).as(said.body()).isEqualTo(201);
        assertThat(said.json().get("note").asText()).isEqualTo("the broker's search shows nothing");
        assertThat(said.json().get("saidBy").asText()).isEqualTo("person");
        assertThat(history().get("gaps")).isEmpty();
        assertThat(texts(history().get("investmentNotes"))).noneMatch(n -> n.contains("No history file"));
        assertThat(refusedQuiet(say)).endsWith("They leave no gap.");
        assertThat(api.get("/api/v1/quiet-stretches?accountId=" + id).json()).hasSize(1);
        assertThat(api.get("/api/v1/quiet-stretches?accountId=999999").json()).isEmpty();

        String path = "/api/v1/quiet-stretches/" + said.json().get("id").asLong();
        assertThat(api.delete(path).status()).isEqualTo(204);
        assertThat(history().get("gaps").get(0)).isEqualTo(gap);
        assertThat(api.get("/api/v1/quiet-stretches").json()).isEmpty();
        assertThat(api.delete(path).status()).isEqualTo(404);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM quiet_stretch WHERE undone_at IS NOT NULL", Integer.class)).isOne();

        // Something on record on one of those days is not quiet, whoever says so.
        moved(id, 9, "cash", null, "0", "5");
        assertThat(refusedQuiet(say)).isEqualTo("Example brokerage has something on record on Jun 9, 2025, so those days were not quiet.");
    }

    private String refusedQuiet(Map<String, Object> say) {
        var r = api.postJson("/api/v1/quiet-stretches", say);
        assertThat(r.status()).as(r.body()).isEqualTo(422);
        return r.json().get("detail").asText();
    }

    @Test
    @DisplayName("part of a gap can be said to be quiet, and what is left is named while it is longer than a week")
    void partOfAGapSaidToBeQuiet() {
        long id = brokerage();
        covered(id, LocalDate.of(2025, 1, 1), LocalDate.of(2025, 1, 31));
        covered(id, june(1), june(20));
        // Feb 1 to May 31. March quiet leaves February, and April and May.
        assertThat(api.postJson("/api/v1/quiet-stretches", Map.of("accountId", id, "from", "2025-03-01", "to", "2025-03-31",
            "saidBy", "assistant")).status()).isEqualTo(201);
        assertThat(ranges()).containsExactly("2025-02-01 2025-02-28", "2025-04-01 2025-05-31");
        // All but the last seven days of May.
        api.postJson("/api/v1/quiet-stretches", Map.of("accountId", id, "from", "2025-04-01", "to", "2025-05-24"));
        assertThat(ranges()).containsExactly("2025-02-01 2025-02-28");
    }

    private List<String> ranges() {
        return StreamSupport.stream(history().get("gaps").spliterator(), false)
            .map(g -> g.get("from").asText() + " " + g.get("to").asText()).toList();
    }

    // ---------- the day it opened ----------

    private void opened(long account, LocalDate day) {
        var r = api.putJson("/api/v1/accounts/" + account, Map.of("openedOn", day.toString()));
        assertThat(r.status()).as(r.body()).isEqualTo(200);
    }

    @Test
    @DisplayName("a history that comes down to nothing was nothing back to the day the account opened; one that does not stays unknown")
    void openedBeforeItsHistory() {
        long id = brokerage();
        split(id);
        long checking = account("Everyday checking", "checking", books);
        api.postJson("/api/v1/accounts/" + checking + "/balance", Map.of("balance", "100.00", "asOf", "2025-05-01"));
        bothPriced();
        refresh();
        opened(id, LocalDate.of(2025, 5, 20));

        // 1,055.00 on June 2, of which 1,000.00 came in that day: 55.00 was there before it.
        var history = history();
        assertThat(walk().emptyBefore()).isFalse();
        assertThat(history.get("netWorth").get("startsOn").asText()).isEqualTo("2025-06-02");
        assertThat(texts(history.get("notes"))).containsExactly("Example brokerage was said to have opened on May 20, 2025,"
            + " and its trade history, walked back to its start, does not come down to nothing. So what it came to is not"
            + " known before Jun 2, 2025.");
        assertThat(history.get("known").get("leavesOut").asText())
            .contains("Example brokerage (from May 20, 2025, when it opened, until Jun 2, 2025)");

        // A deposit of 1,055.00 is all of it.
        jdbc.update("UPDATE security_movement SET cash = 1055 WHERE trade_date = ?", june(2));
        history = history();
        assertThat(walk().emptyBefore()).isTrue();
        assertThat(history.get("notes")).isEmpty();
        assertThat(history.get("netWorth").get("startsOn").asText()).isEqualTo("2025-05-01");
        assertThat(on(history.get("netWorth"), LocalDate.of(2025, 5, 31))).isEqualByComparingTo("100.00");
        var known = history.get("known");
        assertThat(known.get("leavesOut").isNull()).isTrue();
        assertThat(on(known, june(1))).isEqualByComparingTo("100.00");
        assertThat(on(known, june(2))).isEqualByComparingTo("1155.00");
        assertThat(known.get("joined").get(1).get("firstMoney").get("asOf").asText()).isEqualTo("2025-06-02");
        // The line of investments starts with its first record, not with days of nothing.
        assertThat(history.get("investments").get("startsOn").asText()).isEqualTo("2025-06-02");
        assertThat(history.get("investments").get("startReason").asText()).startsWith("Starts on Jun 2, 2025, where the"
            + " records begin. Every account in this line is known from the day it opened.");
        var alone = api.get("/api/v1/accounts/" + id + "/worked-history").json();
        assertThat(alone.get("startsOn").asText()).isEqualTo("2025-05-20");
        assertThat(on(alone, LocalDate.of(2025, 5, 20))).isEqualByComparingTo("0.00");
        assertThat(on(alone, june(30))).isEqualByComparingTo("1160.00");

        // A row nobody could read stops the walk before it gets there, and the days before it stay unknown.
        moved(id, 12, "trade", null, null, "0", "0", false);
        history = history();
        assertThat(history.get("netWorth").get("startsOn").asText()).isEqualTo("2025-06-12");
        assertThat(texts(history.get("notes"))).isEmpty();
        assertThat(history.get("known").get("leavesOut").asText()).contains("(from May 20, 2025, when it opened, until Jun 12, 2025)");
    }

    @Test
    @DisplayName("with no history, a first positions file with money in it leaves the days since the account opened unknown")
    void openedWithOnlyAFile() {
        long id = account("Example brokerage", "brokerage", books);
        held(id, "SPAXX", null, null, "600.00");
        opened(id, june(1));
        var history = history();
        assertThat(history.get("netWorth").get("startsOn").asText()).isEqualTo("2025-06-20");
        assertThat(texts(history.get("notes")).getFirst()).contains("its first record is a positions file with money already in it");
        // The day of the file itself needs nothing before it.
        opened(id, june(20));
        assertThat(history().get("notes")).isEmpty();
        assertThat(texts(history().get("investmentNotes"))).hasSize(1);
    }
}
