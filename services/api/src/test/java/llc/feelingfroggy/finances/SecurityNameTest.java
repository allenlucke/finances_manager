package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.StreamSupport;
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
 * What a history calls a security, said to be a symbol and checked before it is used. Every account
 * here is made up, in June 2025, with its first positions file on Friday the 20th.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("Names in a history, matched to symbols")
class SecurityNameTest extends PostgresIntegrationTest {

    /** Nobody's: made up, with the check digit that makes it a CUSIP. */
    private static final String CUSIP = "99ZZ99108";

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

    private static LocalDate june(int day) {
        return LocalDate.of(2025, 6, day);
    }

    private long account(String name, String type) {
        return api.postJson("/api/v1/accounts", Map.of("ledgerEntityId", books, "name", name, "accountType", type)).id();
    }

    private Long security(String symbol, String name, boolean cash) {
        return jdbc.queryForObject("""
            INSERT INTO security (user_id, symbol, name, is_cash) VALUES (?, ?, ?, ?)
            ON CONFLICT (user_id, symbol) DO UPDATE SET symbol = EXCLUDED.symbol RETURNING id
            """, Long.class, user, symbol, name, cash);
    }

    private void held(long account, String symbol, String name, String quantity, String price, String value) {
        jdbc.update("""
            INSERT INTO holding (user_id, account_id, security_id, as_of, quantity, last_price, market_value)
            VALUES (?, ?, ?, ?, ?::numeric, ?::numeric, ?::numeric)
            """, user, account, security(symbol, name, quantity == null), june(20), quantity, price, value);
    }

    private void moved(long account, int day, String kind, String symbol, String name, String quantity, String cash,
                       String stated) {
        jdbc.update("""
            INSERT INTO security_movement (user_id, account_id, security_id, security_name, trade_date, kind,
                                           quantity, cash, stated_value, description, dedupe_key)
            VALUES (?, ?, ?, ?, ?, ?, ?::numeric, ?::numeric, ?::numeric, 'MADE UP ROW', gen_random_uuid()::text)
            """, user, account, symbol == null ? null : security(symbol, null, false), name, june(day), kind,
            quantity, cash, stated);
    }

    /** Closes on each June day given; {@code gaps} are days the market was open and nobody had one. */
    private void closes(String symbol, Map<Integer, String> prices, Integer... gaps) {
        var closes = new ArrayList<WireClose>();
        new TreeMap<>(prices).forEach((day, price) ->
            closes.add(new WireClose(june(day), new BigDecimal(price), BigDecimal.ONE, "fake")));
        answers(symbol, new ClosesResponse(symbol, closes, "found",
            List.of(gaps).stream().map(SecurityNameTest::june).toList(), false, null));
    }

    private void answers(String symbol, ClosesResponse answer) {
        when(marketData.closes(eq(symbol), any(), any(), anyBoolean())).thenReturn(answer);
    }

    private JsonNode refresh() {
        var r = api.postJson("/api/v1/market/quotes/refresh", Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        return r.json();
    }

    private ApiClient.Response say(long account, String key, String called, String symbol) {
        return api.postJson("/api/v1/security-names/matches",
            Map.of("accountId", account, key, called, "symbol", symbol, "saidBy", "assistant"));
    }

    private JsonNode said(long account, String key, String called, String symbol) {
        var r = say(account, key, called, symbol);
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return r.json();
    }

    private JsonNode names() {
        return api.get("/api/v1/security-names").json();
    }

    private JsonNode history() {
        return api.get("/api/v1/reports/net-worth/worked-history").json();
    }

    private Walk walk() {
        return walks.walks(user).getFirst();
    }

    private static List<String> texts(JsonNode list) {
        return StreamSupport.stream(list.spliterator(), false).map(JsonNode::asText).toList();
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    // ---------- a plan that shortens a holding's name ----------

    private static final Map<Integer, String> GROWTH = Map.ofEntries(Map.entry(2, "9.90"), Map.entry(3, "10.00"),
        Map.entry(4, "10.20"), Map.entry(5, "10.40"), Map.entry(6, "10.60"), Map.entry(9, "11.00"),
        Map.entry(10, "11.10"), Map.entry(11, "11.20"), Map.entry(12, "11.30"), Map.entry(13, "11.40"),
        Map.entry(16, "11.50"), Map.entry(17, "11.60"), Map.entry(18, "11.70"), Map.entry(20, "12.00"));

    /**
     * <pre>
     *   Jun 20  the file      30 ZZGRW at 12.00                            360.00
     *   Jun  9  contribution  20 for 220.00, so 11.00 a share, straight into the fund
     *   Jun  3  contribution  10 for 100.00, so 10.00 a share, and the history starts here
     * </pre>
     */
    private long plan() {
        return plan("Example plan");
    }

    private long plan(String called) {
        long id = account(called, "retirement");
        held(id, "ZZGRW", "MADE UP GROWTH FUND", "30", "12.00", "360.00");
        moved(id, 3, "in_kind", null, "MU GROWTH FD", "10", "0", "100");
        moved(id, 9, "in_kind", null, "MU Growth  FD", "20", "0", "220");
        return id;
    }

    @Test
    @DisplayName("an unmatched name is listed with what its rows paid, and the graph says it is waiting")
    void theList() {
        long id = plan();

        var only = names().get("unmatched");
        assertThat(only).hasSize(1);
        var name = only.get(0);
        assertThat(name.get("accountId").asLong()).isEqualTo(id);
        assertThat(name.get("accountName").asText()).isEqualTo("Example plan");
        assertThat(name.get("name").asText()).isEqualTo("MU Growth  FD");
        assertThat(name.get("cusip").isNull()).isTrue();
        assertThat(name.get("rows").asInt()).isEqualTo(2);
        assertThat(name.get("firstDate").asText()).isEqualTo("2025-06-03");
        assertThat(name.get("lastDate").asText()).isEqualTo("2025-06-09");
        assertThat(name.get("sharesIn").decimalValue()).isEqualByComparingTo("30");
        assertThat(name.get("sharesOut").decimalValue()).isEqualByComparingTo("0");
        assertThat(name.get("prices")).extracting(p -> p.get("price").decimalValue().stripTrailingZeros().toPlainString())
            .containsExactly("10", "11");
        assertThat(names().get("matches")).isEmpty();

        // Two spellings of one name, and one name waiting. Its price is what stops the walk first.
        assertThat(texts(history().get("investmentNotes"))).containsExactly(
            "Example plan has a name in its trade history waiting to be matched to a symbol.");
        closes("ZZGRW", GROWTH);
        refresh();
        // The holding's own name is close, and close is not a match.
        assertThat(walk().from()).isEqualTo(june(9));
        assertThat(texts(history().get("investmentNotes"))).containsExactly("Example plan is not known before"
            + " Jun 9, 2025: the name \"MU Growth  FD\" in its trade history is waiting to be matched to a symbol.");
    }

    @Test
    @DisplayName("a match waits for the closes, is confirmed by them, and the account goes back")
    void accepted() {
        long id = plan();
        closes("ZZGRW", GROWTH);

        var match = said(id, "name", "mu growth fd", "zzgrw");
        assertThat(match.get("status").asText()).isEqualTo("waiting");
        assertThat(match.get("symbol").asText()).isEqualTo("ZZGRW");
        assertThat(match.get("saidBy").asText()).isEqualTo("assistant");
        assertThat(match.get("saidAt").asText()).isNotEmpty();
        assertThat(match.get("evidence").asText()).isEqualTo("Not checked yet. The closing prices of ZZGRW on those"
            + " days are still to be filled in, and it is not used until they are.");
        assertThat(walk().from()).as("not used before it is checked").isEqualTo(june(20));
        assertThat(history().get("fillingIn").asText()).contains("for Example plan: 0 of 1 symbol is in.");

        refresh();

        // From a week before the first row, for the check, through the day of the file.
        verify(marketData).closes("ZZGRW", LocalDate.of(2025, 5, 27), june(20), true);
        var after = names();
        assertThat(after.get("unmatched")).isEmpty();
        assertThat(after.get("matches").get(0).get("status").asText()).isEqualTo("confirmed");
        assertThat(after.get("matches").get(0).get("evidence").asText()).isEqualTo("All 2 prices in the history are"
            + " close to the closing price of ZZGRW that day. The typical difference is 0.00 percent.");
        assertThat(walk().from()).isEqualTo(june(3));
        assertThat(walk().worthOn(june(3))).isEqualByComparingTo("100.00");  // 10 x 10.00
        assertThat(walk().worthOn(june(6))).isEqualByComparingTo("106.00");  // 10 x 10.60
        assertThat(walk().worthOn(june(9))).isEqualByComparingTo("330.00");  // 30 x 11.00
        assertThat(walk().worthOn(june(18))).isEqualByComparingTo("351.00"); // 30 x 11.70
        assertThat(history().get("investmentNotes")).isEmpty();
        assertThat(count("transaction")).isZero();
    }

    @Test
    @DisplayName("a match the prices contradict is dropped when they arrive, and refused when they are in")
    void refused() {
        long id = plan();
        var wrong = new TreeMap<>(GROWTH);
        wrong.replaceAll((day, price) -> "25.00");
        closes("ZZWRG", wrong);
        closes("ZZGRW", GROWTH);
        said(id, "name", "MU GROWTH FD", "ZZWRG");

        String why = "This does not look like ZZWRG. All 2 prices in the history are nowhere near its closing price."
            + " On Jun 3, 2025 the history has $10.00 a share and ZZWRG closed at $25.00.";
        assertThat(texts(refresh().get("warnings"))).contains(
            "\"MU GROWTH FD\" in Example plan is unmatched again. " + why);
        assertThat(names().get("unmatched").get(0).get("lastDropped").asText()).isEqualTo(why);
        assertThat(names().get("matches").get(0).get("status").asText()).isEqualTo("dropped");
        assertThat(walk().from()).isEqualTo(june(9));
        assertThat(walk().because()).endsWith("is waiting to be matched to a symbol");
        assertThat(texts(refresh().get("warnings"))).noneMatch(w -> w.contains("unmatched again"));

        var again = say(id, "name", "MU GROWTH FD", "ZZWRG");
        assertThat(again.status()).isEqualTo(422);
        assertThat(again.json().get("detail").asText()).isEqualTo(why);
        assertThat(names().get("matches").get(0).get("status").asText()).isEqualTo("dropped");

        // The right one takes its place.
        said(id, "name", "MU GROWTH FD", "ZZGRW");
        refresh();
        assertThat(names().get("matches")).hasSize(1);
        assertThat(walk().from()).isEqualTo(june(3));
    }

    @Test
    @DisplayName("rows that come later and contradict a confirmed match undo it")
    void undoneLater() {
        long id = plan();
        closes("ZZGRW", GROWTH);
        said(id, "name", "MU GROWTH FD", "ZZGRW");
        refresh();
        assertThat(walk().from()).isEqualTo(june(3));

        moved(id, 5, "in_kind", null, "MU GROWTH FD", "10", "0", "900");
        assertThat(texts(refresh().get("warnings"))).anyMatch(w -> w.contains("is unmatched again")
            && w.contains("1 of 3 prices in the history are nowhere near") && w.contains("On Jun 5, 2025"));
    }

    @Test
    @DisplayName("a match can be removed, and the name is unmatched again")
    void removed() {
        long id = plan();
        closes("ZZGRW", GROWTH);
        said(id, "name", "MU GROWTH FD", "ZZGRW");
        refresh();
        var twice = say(id, "name", "MU GROWTH FD", "ZZOTHER");
        assertThat(twice.status()).as("nothing is unmatched, but it was said").isEqualTo(409);
        assertThat(twice.json().get("detail").asText())
            .isEqualTo("\"MU GROWTH FD\" is already said to be ZZGRW. Remove that match first.");
        long match = names().get("matches").get(0).get("id").asLong();

        assertThat(api.delete("/api/v1/security-names/matches/" + match).status()).isEqualTo(204);

        assertThat(names().get("matches")).isEmpty();
        assertThat(names().get("unmatched")).hasSize(1);
        assertThat(walk().from()).isEqualTo(june(9));
        assertThat(api.delete("/api/v1/security-names/matches/" + match).status()).isEqualTo(404);
    }

    @Test
    @DisplayName("what cannot be a match is refused in a sentence and leaves nothing behind")
    void notAMatch() {
        long id = plan();
        assertThat(say(id, "name", "SOMETHING ELSE", "ZZGRW").json().get("detail").asText())
            .isEqualTo("No row of this account's history that needs a match is called \"SOMETHING ELSE\"."
                + " The list of unmatched names has them as the history writes them.");
        assertThat(say(id, "name", "MU GROWTH FD", CUSIP).json().get("detail").asText())
            .isEqualTo("The symbol has to be a ticker, such as ZZTEST, or a crypto pair.");
        assertThat(api.postJson("/api/v1/security-names/matches", Map.of("accountId", id, "symbol", "ZZGRW")).status())
            .isEqualTo(422);
        assertThat(say(id + 999, "name", "MU GROWTH FD", "ZZGRW").status()).isEqualTo(404);
        assertThat(count("security_name_match")).isZero();
        assertThat(count("security")).isEqualTo(1);
    }

    // ---------- a fund that changed its ticker ----------

    /**
     * The file has only the new ticker, and nothing in the history says that there was an old one.
     *
     * <pre>
     *   Jun 20  the file      35 NEWX at 12.00                             420.00
     *   Jun 11  contribution   5 NEWX for 56.00, so 11.20 a share
     *   Jun  9  contribution  20 OLDX for 220.00, so 11.00 a share
     *   Jun  3  contribution  10 OLDX for 100.00, so 10.00 a share, and the history starts here
     * </pre>
     */
    private long renamed() {
        long id = account("Example plan", "retirement");
        held(id, "NEWX", "MADE UP GROWTH FUND", "35", "12.00", "420.00");
        moved(id, 3, "in_kind", "OLDX", null, "10", "0", "100");
        moved(id, 9, "in_kind", "OLDX", null, "20", "0", "220");
        moved(id, 11, "in_kind", "NEWX", null, "5", "0", "56");
        return id;
    }

    private void refusedAs(long account, String key, String called, String symbol, String why) {
        var r = say(account, key, called, symbol);
        assertThat(r.status()).as(r.body()).isEqualTo(422);
        assertThat(r.json().get("detail").asText()).isEqualTo(why);
    }

    @Test
    @DisplayName("an earlier ticker is said, waits for the new one's closes, and is confirmed by them")
    void anEarlierTicker() {
        long id = renamed();
        closes("NEWX", GROWTH);
        // A ticker is an answer, so it is on no list of what needs one, and nobody is told it looks like another.
        assertThat(names().get("unmatched")).isEmpty();
        assertThat(names().get("matches")).isEmpty();

        var match = said(id, "earlierTicker", "oldx", "newx");
        assertThat(match.get("kind").asText()).isEqualTo("ticker");
        assertThat(match.get("called").asText()).isEqualTo("OLDX");
        assertThat(match.get("symbol").asText()).isEqualTo("NEWX");
        assertThat(match.get("saidBy").asText()).isEqualTo("assistant");
        assertThat(match.get("status").asText()).isEqualTo("waiting");
        assertThat(match.get("evidence").asText()).isEqualTo("Not checked yet. The closing prices of NEWX on those"
            + " days are still to be filled in, and it is not used until they are.");
        assertThat(walk().from()).as("not used before it is checked").isEqualTo(june(20));
        assertThat(walk().because()).isEqualTo("closing prices for NEWX are still to be filled in");
        assertThat(walk().earlierTickers()).isEmpty();

        refresh();

        assertThat(names().get("matches").get(0).get("status").asText()).isEqualTo("confirmed");
        assertThat(names().get("matches").get(0).get("evidence").asText()).isEqualTo("All 2 prices in the history are"
            + " close to the closing price of NEWX that day. The typical difference is 0.00 percent.");
        assertThat(walk().from()).isEqualTo(june(3));
        assertThat(walk().emptyBefore()).isTrue();
        // What the file said is kept as it said it.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM security_movement m JOIN security s ON s.id = m.security_id"
            + " WHERE s.symbol = 'OLDX'", Integer.class)).isEqualTo(2);
    }

    @Test
    @DisplayName("an earlier ticker the prices contradict is dropped when they arrive, and refused when they are in")
    void notAnEarlierTicker() {
        long id = renamed();
        var wrong = new TreeMap<>(GROWTH);
        wrong.replaceAll((day, price) -> day <= 9 ? "25.00" : price);
        closes("NEWX", wrong);
        said(id, "earlierTicker", "OLDX", "NEWX");

        String why = "This does not look like NEWX. All 2 prices in the history are nowhere near its closing price."
            + " On Jun 3, 2025 the history has $10.00 a share and NEWX closed at $25.00.";
        assertThat(texts(refresh().get("warnings"))).contains(
            "\"OLDX\" in Example plan is no longer taken as an earlier ticker of NEWX. " + why);
        assertThat(names().get("matches").get(0).get("status").asText()).isEqualTo("dropped");
        assertThat(names().get("matches").get(0).get("evidence").asText()).isEqualTo(why);
        assertThat(walk().because()).startsWith("its trade history brings in more shares of OLDX");

        refusedAs(id, "earlierTicker", "OLDX", "NEWX", why);
    }

    @Test
    @DisplayName("an earlier ticker is held against the price its rows state, before what their dollars come to")
    void theRowsOwnPrice() {
        long id = renamed();
        closes("NEWX", GROWTH);
        // Dollars that would be 30.00 a share, beside a price that is right.
        jdbc.update("UPDATE security_movement SET stated_value = 300, price = 10.10 WHERE trade_date = ?", june(3));
        said(id, "earlierTicker", "OLDX", "NEWX");
        refresh();
        assertThat(names().get("matches").get(0).get("status").asText()).isEqualTo("confirmed");
        // 0.10 on 10.00 and nothing on 11.00: the later of the two in the middle.
        assertThat(names().get("matches").get(0).get("evidence").asText()).endsWith("is 1.00 percent.");
    }

    @Test
    @DisplayName("an earlier ticker nothing can check waits, unused, and the account says so")
    void anEarlierTickerNobodyCanCheck() {
        long id = renamed();
        closes("NEWX", GROWTH);
        refresh();
        jdbc.update("UPDATE security_movement SET stated_value = NULL");
        var unpriced = said(id, "earlierTicker", "OLDX", "NEWX");
        assertThat(unpriced.get("status").asText()).isEqualTo("waiting");
        assertThat(unpriced.get("evidence").asText()).isEqualTo("No row has a price to check, so it is not used.");
        assertThat(texts(history().get("investmentNotes"))).containsExactly("Example plan is not known before"
            + " Jun 9, 2025: \"OLDX\" in its trade history was said to be an earlier ticker of NEWX, and that could"
            + " not be checked.");
        api.delete("/api/v1/security-names/matches/" + unpriced.get("id").asLong());

        jdbc.update("UPDATE security_movement SET price = 10 WHERE trade_date = ?", june(3));
        answers("ZZNONE", new ClosesResponse("ZZNONE", List.of(), "not_carried", List.of(), true, null));
        said(id, "earlierTicker", "OLDX", "ZZNONE");
        refresh();
        assertThat(names().get("matches").get(0).get("evidence").asText())
            .isEqualTo("No price source carries ZZNONE, so this cannot be checked and is not used.");
        assertThat(walk().from()).isEqualTo(june(9));
    }

    @Test
    @DisplayName("two tickers that moved side by side are two holdings; a row labelled a week early is not")
    void twoHoldings() {
        long id = renamed();
        closes("NEWX", GROWTH);
        refresh();
        String both = "OLDX and NEWX look like two holdings, not one with a new ticker. ";

        // A dividend in cash under the new ticker is no holding, however early.
        moved(id, 2, "cash", "NEWX", null, "0", "1", null);
        // One that was reinvested moves shares: Jun 3 to Jun 10 is seven days, and Jun 11 is eight.
        moved(id, 3, "in_kind", "NEWX", null, "0.1", "0", "1");
        moved(id, 10, "in_kind", "OLDX", null, "1", "0", "11.10");
        long match = said(id, "earlierTicker", "OLDX", "NEWX").get("id").asLong();
        refresh();
        assertThat(names().get("matches").get(0).get("status").asText()).isEqualTo("confirmed");

        // Rows that come later can still show it.
        moved(id, 11, "in_kind", "OLDX", null, "1", "0", "11.20");
        String why = both + "The history moves shares of NEWX on Jun 3, 2025 and still moves OLDX on Jun 11, 2025,"
            + " more than 7 days later.";
        assertThat(texts(refresh().get("warnings"))).contains(
            "\"OLDX\" in Example plan is no longer taken as an earlier ticker of NEWX. " + why);
        api.delete("/api/v1/security-names/matches/" + match);
        refusedAs(id, "earlierTicker", "OLDX", "NEWX", why);

        jdbc.update("DELETE FROM security_movement WHERE trade_date = ?", june(11));
        held(id, "OLDX", "MADE UP GROWTH FUND", "3", "12.00", "36.00");
        refusedAs(id, "earlierTicker", "OLDX", "NEWX", both + "The first positions file, of Jun 20, 2025, still lists OLDX.");
        assertThat(names().get("matches")).isEmpty();
    }

    @Test
    @DisplayName("an earlier ticker goes one step, once, and is not itself")
    void oneStep() {
        long id = renamed();
        moved(id, 2, "in_kind", "ZZOLDER", null, "1", "0", "9.90");
        moved(id, 2, "in_kind", null, "MU GROWTH FD", "1", "0", "9.90");

        refusedAs(id, "earlierTicker", "NEWX", "newx", "The two tickers are the same, NEWX.");
        refusedAs(id, "earlierTicker", "ZZNOPE", "NEWX",
            "No row of this account's history before its first positions file moves shares of ZZNOPE.");
        assertThat(api.postJson("/api/v1/security-names/matches", Map.of("accountId", id, "symbol", "NEWX", "name",
            "MU GROWTH FD", "earlierTicker", "OLDX")).json().get("detail").asText())
            .isEqualTo("Say one of the name, the CUSIP and the earlier ticker, exactly as the history has it.");

        long match = said(id, "earlierTicker", "OLDX", "NEWX").get("id").asLong();
        var twice = say(id, "earlierTicker", "OLDX", "ZZOTHER");
        assertThat(twice.status()).isEqualTo(409);
        assertThat(twice.json().get("detail").asText())
            .isEqualTo("\"OLDX\" is already said to be an earlier ticker of NEWX. Remove that match first.");
        String onward = "OLDX is itself said to be an earlier ticker of NEWX in this account, and a match goes one step"
            + " only. Say NEWX here, or remove that match first.";
        refusedAs(id, "earlierTicker", "ZZOLDER", "OLDX", onward);
        refusedAs(id, "earlierTicker", "NEWX", "OLDX", onward);
        refusedAs(id, "name", "MU GROWTH FD", "OLDX", onward);
        refusedAs(id, "earlierTicker", "NEWX", "ZZOTHER", "\"OLDX\" is said to be an earlier ticker of NEWX in this"
            + " account, and a match goes one step only. Remove that match first.");
        // Two old tickers of one symbol are one step each.
        api.delete("/api/v1/security-names/matches/" + said(id, "earlierTicker", "ZZOLDER", "NEWX").get("id").asLong());
        api.delete("/api/v1/security-names/matches/" + match);

        said(id, "name", "MU GROWTH FD", "OLDX");
        refusedAs(id, "earlierTicker", "OLDX", "NEWX", "\"MU GROWTH FD\" is said to be OLDX in this account, and a match"
            + " goes one step only. Remove that match first.");
        assertThat(names().get("matches")).hasSize(1);
        assertThat(count("security")).as("NEWX, OLDX and ZZOLDER, and nothing made for a refusal").isEqualTo(3);
    }

    // ---------- a fund sold before the first file ----------

    /**
     * <pre>
     *   Jun 20  the file   105.00 cash
     *   Jun 12  sold 10    +55.00                      cash before 50.00
     *   Jun  3  bought 10  -50.00                      cash before 100.00
     *   Jun  2  deposit    +100.00
     * </pre>
     */
    private long goneFund() {
        long id = account("Example plan", "retirement");
        held(id, "SPAXX", null, null, null, "105.00");
        moved(id, 2, "cash", null, null, "0", "100", null);
        moved(id, 3, "trade", null, "MU BOND FD", "10", "-50", null);
        moved(id, 12, "trade", null, "MU BOND FD", "-10", "55", null);
        return id;
    }

    @Test
    @DisplayName("a fund the app has never held is made, priced and walked")
    void neverHeld() {
        long id = goneFund();
        closes("ZZBND", Map.of(2, "5.00", 3, "5.00", 4, "5.10", 5, "5.20", 6, "5.20", 9, "5.30", 10, "5.30",
            11, "5.40", 12, "5.50"));
        assertThat(count("security")).isEqualTo(1);
        said(id, "name", "MU BOND FD", "ZZBND");
        assertThat(jdbc.queryForObject("SELECT name FROM security WHERE symbol = 'ZZBND'", String.class))
            .isEqualTo("MU BOND FD");

        refresh();

        verify(marketData).closes("ZZBND", LocalDate.of(2025, 5, 27), june(12), true);
        assertThat(walk().from()).isEqualTo(june(2));
        assertThat(walk().worthOn(june(2))).isEqualByComparingTo("100.00");
        assertThat(walk().worthOn(june(5))).isEqualByComparingTo("102.00");  // 50 + 10 x 5.20
        assertThat(walk().worthOn(june(11))).isEqualByComparingTo("104.00"); // 50 + 10 x 5.40
        assertThat(walk().worthOn(june(12))).isEqualByComparingTo("105.00");
        // Not held now, so nobody is asked for its price today and it is on no list.
        assertThat(api.get("/api/v1/market/quotes").body()).doesNotContain("ZZBND");
    }

    @Test
    @DisplayName("a symbol nobody carries stays unchecked and unused, and the account says so")
    void notCarried() {
        long id = goneFund();
        answers("ZZBND", new ClosesResponse("ZZBND", List.of(), "not_carried", List.of(), true, null));
        said(id, "name", "MU BOND FD", "ZZBND");
        refresh();

        assertThat(names().get("matches").get(0).get("status").asText()).isEqualTo("waiting");
        assertThat(names().get("matches").get(0).get("evidence").asText())
            .isEqualTo("No price source carries ZZBND, so this cannot be checked and is not used.");
        assertThat(texts(history().get("investmentNotes"))).containsExactly("Example plan is not known before"
            + " Jun 12, 2025: \"MU BOND FD\" in its trade history was said to be ZZBND, and that could not be checked.");
        assertThat(history().get("fillingIn").isNull()).isTrue();
    }

    @Test
    @DisplayName("a money fund is a dollar a share, so it is checked at once and is cash from then on")
    void aMoneyFund() {
        long id = account("Example plan", "retirement");
        held(id, "ZZZXX", "MADE UP MONEY FUND", null, null, "150.00");
        moved(id, 3, "in_kind", null, "MU STABLE FD", "100", "0", "100");
        moved(id, 9, "in_kind", null, "MU STABLE FD", "50", "0", "50");

        assertThat(said(id, "name", "MU STABLE FD", "ZZZXX").get("evidence").asText())
            .isEqualTo("All 2 prices in the history are a dollar a share, as ZZZXX always is.");
        assertThat(walk().from()).isEqualTo(june(3));
        assertThat(walk().worthOn(june(3))).isEqualByComparingTo("100.00");
        assertThat(walk().worthOn(june(9))).isEqualByComparingTo("150.00");

        long other = plan("Another plan");
        assertThat(say(other, "name", "MU GROWTH FD", "ZZZXX").json().get("detail").asText()).isEqualTo(
            "This is not ZZZXX, which is always a dollar a share. On Jun 3, 2025 the history has $10.00.");
    }

    // ---------- a share that left under its CUSIP ----------

    /**
     * <pre>
     *   Jun 20  the file    1,012.00 cash
     *   Jun 12  cash merger 10 out at 61.20   +612.00   cash before 400.00   last traded on Jun 11
     *   Jun  3  bought 10 ZZMRG at 60.00      -600.00   cash before 1,000.00
     *   Jun  2  deposit                       +1,000.00
     * </pre>
     */
    private long merged(String symbol, String name) {
        long id = account("Example brokerage", "brokerage");
        held(id, "SPAXX", null, null, null, "1012.00");
        moved(id, 2, "cash", null, null, "0", "1000", null);
        moved(id, 3, "trade", "ZZMRG", "MADE UP INC", "10", "-600", null);
        moved(id, 12, "trade", symbol, name, "-10", "612", null);
        closes("ZZMRG", Map.of(2, "59.50", 3, "60.10", 4, "60.20", 5, "60.40", 6, "60.50", 9, "60.70", 10, "60.90",
            11, "61.10"), 12);
        return id;
    }

    private void theMergerIsWalked(long id) {
        var name = names().get("unmatched").get(0);
        assertThat(name.get("cusip").asText()).isEqualTo(CUSIP);
        assertThat(name.get("name").asText()).startsWith("MADE UP INC COM CASH MERGER");
        assertThat(texts(history().get("investmentNotes")).getFirst()).contains("CASH MERGER AT $61.2")
            .contains("waiting to be matched");

        said(id, "cusip", CUSIP, "ZZMRG");
        // The first run brings what settles the match and the next one what the match then needs,
        // though the day after the last trade has no price and is not worth asking about again yet.
        refresh();
        assertThat(walk().from()).isEqualTo(june(5));
        refresh();

        assertThat(names().get("matches").get(0).get("kind").asText()).isEqualTo("cusip");
        // Paid out the day after it last traded, next to that last price: 0.10 on 61.10.
        assertThat(names().get("matches").get(0).get("evidence").asText()).isEqualTo("The one price in the history is"
            + " close to the closing price of ZZMRG that day. The typical difference is 0.16 percent.");
        assertThat(walk().from()).isEqualTo(june(2));
        assertThat(walk().worthOn(june(3))).isEqualByComparingTo("1001.00");  // 400 + 10 x 60.10
        assertThat(walk().worthOn(june(11))).isEqualByComparingTo("1011.00"); // 400 + 10 x 61.10
        assertThat(walk().worthOn(june(12))).isEqualByComparingTo("1012.00");
    }

    @Test
    @DisplayName("a merger listed under a CUSIP in the symbol's place is matched to the share it was")
    void cusipForASymbol() {
        theMergerIsWalked(merged(CUSIP, "MADE UP INC COM CASH MERGER AT $61.2"));
    }

    @Test
    @DisplayName("and so is one with the CUSIP in brackets after its name")
    void cusipInTheName() {
        theMergerIsWalked(merged(null, "MADE UP INC COM CASH MERGER AT $61.2 (" + CUSIP + ")"));
    }

    @Test
    @DisplayName("an exchange has no price, so its shares have to be the shares that were held")
    void exchanged() {
        long id = account("Example brokerage", "brokerage");
        held(id, "ZZNEW", "MADE UP HOLDING", "10", "9.00", "90.00");
        moved(id, 2, "cash", null, null, "0", "80", null);
        moved(id, 3, "trade", "ZZOLD", "MADE UP CORP", "10", "-80", null);
        moved(id, 11, "in_kind", CUSIP, "MADE UP CORP COM EXCHANGED FOR MADE UP HOLDING", "-10", "0", null);
        moved(id, 11, "in_kind", "ZZNEW", "MADE UP HOLDING", "10", "0", null);

        var wrong = said(id, "cusip", CUSIP, "ZZNOPE");
        assertThat(wrong.get("status").asText()).isEqualTo("waiting");
        assertThat(wrong.get("evidence").asText()).isEqualTo("No row has a price to check, and its shares are not"
            + " exactly the ZZNOPE shares this account's history holds that day. It is not used until they are.");
        assertThat(walk().needs()).noneMatch(n -> n.symbol().equals("ZZNOPE"));
        api.delete("/api/v1/security-names/matches/" + wrong.get("id").asLong());

        var right = said(id, "cusip", CUSIP, "ZZOLD");
        assertThat(right.get("status").asText()).isEqualTo("confirmed");
        assertThat(right.get("evidence").asText()).isEqualTo("No row has a price to check. Its shares are the 10 of"
            + " ZZOLD the account held on Jun 11, 2025, and with them the history of ZZOLD adds up.");

        closes("ZZOLD", Map.of(2, "8.00", 3, "8.00", 4, "8.10", 5, "8.20", 6, "8.30", 9, "8.40", 10, "8.50"));
        closes("ZZNEW", Map.of(4, "8.00", 11, "8.60", 12, "8.70", 13, "8.80", 16, "8.80", 17, "8.80", 18, "8.90",
            20, "9.00"));
        refresh();
        assertThat(walk().from()).isEqualTo(june(2));
        assertThat(walk().worthOn(june(10))).isEqualByComparingTo("85.00");
        assertThat(walk().worthOn(june(11))).isEqualByComparingTo("86.00");
    }

    // ---------- crypto, and files with no shares in them ----------

    @Test
    @DisplayName("crypto is asked for, has a price on a Saturday, and the note says what hour it is from")
    void crypto() {
        long id = account("Example crypto", "brokerage");
        held(id, "ZZC/USD", "MADE UP COIN", "2", "3.00", "6.00");
        moved(id, 3, "trade", "ZZC/USD", "MADE UP COIN", "2", "-4", null);
        moved(id, 3, "cash", null, null, "0", "4", null);
        var closes = new ArrayList<WireClose>();
        for (int day = 1; day <= 20; day++) {
            closes.add(new WireClose(june(day), new BigDecimal("2.00").add(new BigDecimal("0.05")
                .multiply(BigDecimal.valueOf(day))), BigDecimal.ONE, "fake",
                OffsetDateTime.of(2025, 6, day + 1, 5, 0, 0, 0, ZoneOffset.UTC)));
        }
        answers("ZZC/USD", new ClosesResponse("ZZC/USD", closes, "found", List.of(), false, null));
        refresh();

        verify(marketData).closes("ZZC/USD", LocalDate.of(2025, 5, 27), june(20), true);
        assertThat(walk().from()).isEqualTo(june(3));
        assertThat(walk().worthOn(june(6))).isEqualByComparingTo("4.60");  // Friday, 2 x 2.30
        assertThat(walk().worthOn(june(7))).isEqualByComparingTo("4.70");  // Saturday, 2 x 2.35
        assertThat(texts(history().get("investmentNotes"))).containsExactly(
            "A day's price of ZZC/USD is its last one before 1:00 AM New York time the next day.");
    }

    @Test
    @DisplayName("a file of contributions with no shares is said to be that, and not a missing history")
    void contributionsOnly() {
        long id = account("Example plan", "retirement");
        held(id, "ZZGRW", "MADE UP GROWTH FUND", "30", "12.00", "360.00");
        assertThat(texts(history().get("investmentNotes"))).containsExactly("Example plan is not in this line."
            + " It has no trade history on record, so it is known only from its first positions file.");

        jdbc.update("""
            INSERT INTO transaction (user_id, account_id, transaction_date, amount, direction, description, source,
                                     dedupe_key)
            VALUES (?, ?, ?, 100, 'credit', 'CONTRIBUTION', 'file_import', 'one')
            """, user, id, june(3));
        var history = history();
        assertThat(texts(history.get("investmentNotes"))).containsExactly("Example plan is not in this line."
            + " Its history file lists contributions and no shares, so it is known only from its first positions file.");
        assertThat(history.get("netWorth").get("startReason").asText())
            .endsWith("its history file lists contributions and no shares.").doesNotContain("no trade history");

        // A brokerage's rows say what each one was. Its shares are there to be had from the file.
        jdbc.update("UPDATE transaction SET source_type = 'YOU BOUGHT'");
        assertThat(texts(history().get("investmentNotes")).getFirst()).contains("no trade history on record");
    }
}
