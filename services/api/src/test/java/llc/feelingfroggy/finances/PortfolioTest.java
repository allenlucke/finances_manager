package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.StreamSupport;
import llc.feelingfroggy.finances.ai.MarketDataClient;
import llc.feelingfroggy.finances.ai.MarketDataClient.SymbolAbout;
import llc.feelingfroggy.finances.service.SymbolProfileService;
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
 * The household's investments as a whole, against a made-up household worked out by hand. The same mock
 * as {@code MarketTest}, so it is the same Spring context.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("The household's investments as a whole")
class PortfolioTest extends PostgresIntegrationTest {

    /** Written out here, not borrowed from the code under test. */
    private static final DateTimeFormatter SAID = DateTimeFormatter.ofPattern("MMM d, uuuu", Locale.US);

    @Autowired private JdbcTemplate jdbc;
    @Autowired private SymbolProfileService profiles;
    @MockitoBean private MarketDataClient marketData;
    @LocalServerPort private int port;

    private final LocalDate today = LocalDate.now(ZoneId.of("America/Chicago"));
    private ApiClient api;
    private long user;
    private long personal;
    private long business;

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
            if ("personal".equals(e.get("kind").asString())) {
                personal = e.get("id").asLong();
            } else {
                business = e.get("id").asLong();
            }
        }
    }

    // ---------- made-up facts ----------

    private long account(String name, String type, long books) {
        return api.postJson("/api/v1/accounts", Map.of("ledgerEntityId", books, "name", name, "accountType", type)).id();
    }

    private long security(String symbol) {
        boolean cash = "SPAXX".equals(symbol);
        return jdbc.queryForObject("""
            INSERT INTO security (user_id, symbol, is_cash, security_type) VALUES (?, ?, ?, ?)
            ON CONFLICT (user_id, symbol) DO UPDATE SET symbol = EXCLUDED.symbol RETURNING id
            """, Long.class, user, symbol, cash, cash ? "money_market" : "unknown");
    }

    private void held(long account, int daysAgo, String symbol, String value, String cost) {
        jdbc.update("""
            INSERT INTO holding (user_id, account_id, security_id, as_of, quantity, market_value, cost_basis)
            VALUES (?, ?, ?, ?, 10, ?::numeric, ?::numeric)
            """, user, account, security(symbol), today.minusDays(daysAgo), value, cost);
    }

    private void moved(long account, int daysAgo, String kind, String symbol, String quantity) {
        jdbc.update("""
            INSERT INTO security_movement (user_id, account_id, security_id, trade_date, kind, quantity, cash,
                                           description, dedupe_key)
            VALUES (?, ?, ?, ?, ?, ?::numeric, 0, 'made up', gen_random_uuid()::text)
            """, user, account, security(symbol), today.minusDays(daysAgo), kind, quantity);
    }

    /** What a price source calls it. */
    private void named(String symbol, String name, String source) {
        jdbc.update("""
            INSERT INTO symbol_profile (user_id, security_id, part, answer, answered_at, ask_again_at)
            VALUES (?, ?, 'about', jsonb_build_object('outcome', 'found', 'source', ?::text, 'name', ?::text), now(), now())
            """, user, security(symbol), source, name);
    }

    private JsonNode portfolio() {
        var r = api.get("/api/v1/portfolio");
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        return r.json();
    }

    private ApiClient.Response say(String symbol, String kind) {
        return api.putJson("/api/v1/portfolio/securities/" + security(symbol) + "/kind", Map.of("kind", kind));
    }

    private static JsonNode holding(JsonNode portfolio, String symbol) {
        return StreamSupport.stream(portfolio.get("holdings").spliterator(), false)
            .filter(h -> symbol.equals(h.get("symbol").asString())).findFirst().orElseThrow();
    }

    private static void money(JsonNode node, String field, String expected) {
        assertThat(new BigDecimal(node.get(field).asString())).as(field).isEqualByComparingTo(expected);
    }

    private static void part(JsonNode node, String value, String share) {
        money(node, "value", value);
        assertThat(node.get("share").asString()).isEqualTo(share);
    }

    /** What needs a look about one company being a large part. A file being due is another matter. */
    private List<String> texts() {
        return StreamSupport.stream(api.get("/api/v1/digest/preview").json().spliterator(), false)
            .filter(i -> "concentration".equals(i.get("kind").asString()))
            .map(i -> i.get("severity").asString() + ": " + i.get("text").asString()).toList();
    }

    private String day(int daysAgo) {
        return today.minusDays(daysAgo).format(SAID);
    }

    // ---------- the whole ----------

    @Test
    @DisplayName("every figure of a household with three accounts, and someone else's kept apart")
    void theWhole() {
        long first = account("First brokerage", "brokerage", personal);
        long shop = account("Shop brokerage", "brokerage", business);
        long plan = account("Retirement plan", "retirement", personal);
        long theirs = account("For another", "brokerage",
            api.postJson("/api/v1/entities", Map.of("name", "Kept for another", "kind", "held")).id());
        account("Old plan", "retirement", personal);
        account("Everyday checking", "checking", personal);
        // An older file is not the newest, and a closed account is not counted.
        held(first, 40, "NVDA", "99999.00", null);
        long closed = account("Closed brokerage", "brokerage", personal);
        held(closed, 8, "NVDA", "7777.00", null);
        jdbc.update("UPDATE account SET is_active = false WHERE id = ?", closed);

        // First: 70,250.00. Shop: 17,900.00. Plan: 69,450.00. In all 157,600.00.
        held(first, 8, "NVDA", "20250.00", "12000.00");
        held(first, 8, "VTI", "40000.00", "41500.00");
        held(first, 8, "AAPL", "5000.00", "5099.99");
        held(first, 8, "SPAXX", "5000.00", null);
        held(shop, 8, "MSFT", "9900.00", "10000.00");
        held(shop, 8, "BND", "8000.00", null);
        held(plan, 20, "NVDA", "10000.00", null);
        held(plan, 20, "VTI", "59450.00", "70000.00");
        held(theirs, 3, "NVDA", "50000.00", null);
        named("NVDA", "NVIDIA Corporation Common Stock", "alpaca");
        named("MSFT", "Microsoft Corporation Common Stock", "alpaca");
        named("AAPL", "Apple Inc. Common Stock", "alpaca");
        named("VTI", "Vanguard Total Stock Market ETF", "alpaca");

        var p = portfolio();

        money(p, "total", "157600.00");
        assertThat(p.get("nothing").isNull()).isTrue();
        money(p, "heldForOthers", "50000.00");
        assertThat(p.get("by").asString()).isEqualTo("by the positions files of " + day(20) + " to " + day(8));
        assertThat(p.get("oldestFile").asString()).isEqualTo(today.minusDays(20).toString());
        assertThat(p.get("newestFile").asString()).isEqualTo(today.minusDays(8).toString());
        // 99,450 of 157,600; 30,250; 9,900; 8,000; and 5,000 twice.
        assertThat(StreamSupport.stream(p.get("holdings").spliterator(), false)
            .map(h -> h.get("symbol").asString() + " " + h.get("share").asString() + " " + h.get("kind").asString()
                + " " + h.get("kindFrom").asString("nobody") + " " + h.get("accounts").asInt()))
            .containsExactly("VTI 63.1 etf source 2", "NVDA 19.2 equity source 2", "MSFT 6.3 equity source 1",
                "BND 5.1 unknown nobody 1", "AAPL 3.2 equity source 1", "SPAXX 3.2 cash file 1");
        money(holding(p, "NVDA"), "value", "30250.00");
        money(holding(p, "NVDA"), "taxable", "20250.00");
        money(holding(p, "NVDA"), "retirement", "10000.00");
        assertThat(p.get("largestCompany").get("symbol").asString()).isEqualTo("NVDA");
        part(p.get("companies"), "45150.00", "28.6");
        part(p.get("cash"), "5000.00", "3.2");
        part(p.get("taxable"), "88150.00", "55.9");
        part(p.get("retirement"), "69450.00", "44.1");
        assertThat(p.get("notKnown").asString())
            .isEqualTo("1 holding worth $8,000.00 is not known to be a company or a fund.");
        assertThat(p.get("withoutFile").asString())
            .isEqualTo("1 investment account has no positions file, so it is in none of this: Old plan.");
        assertThat(texts()).containsExactly("low: NVDA is 19.2% of the household's investments: $30,250.00 of "
            + "$157,600.00, by the positions files of " + day(20) + " to " + day(8) + ".");
        // A quote is not a value.
        jdbc.update("INSERT INTO quote (user_id, security_id, as_of, price, source) VALUES (?, ?, now(), 9999, 'fake')",
            user, security("NVDA"));
        money(portfolio(), "total", "157600.00");
    }

    @Test
    @DisplayName("no positions file is no total, in words, and never zero dollars")
    void nothingYet() {
        var p = portfolio();
        assertThat(p.get("total").isNull()).isTrue();
        assertThat(p.get("nothing").asString())
            .isEqualTo("No positions file has been brought in for the household's investment accounts yet.");
        assertThat(p.get("holdings")).isEmpty();
        assertThat(p.get("cash").isNull()).isTrue();
        assertThat(p.get("withoutFile").isNull()).isTrue();
        assertThat(texts()).isEmpty();

        // Someone else's file alone is still no total of the household's.
        long theirs = account("For another", "brokerage",
            api.postJson("/api/v1/entities", Map.of("name", "Kept for another", "kind", "held")).id());
        held(theirs, 3, "NVDA", "50000.00", null);
        say("NVDA", "equity");
        assertThat(portfolio().get("total").isNull()).isTrue();
        money(portfolio(), "heldForOthers", "50000.00");
        assertThat(texts()).isEmpty();
    }

    // ---------- what a holding is ----------

    @Test
    @DisplayName("nothing is guessed, a source's own name is a reason, and a person's word outranks it")
    void whatItIs() {
        long first = account("First brokerage", "brokerage", personal);
        long plan = account("Retirement plan", "retirement", personal);
        held(first, 8, "NVDA", "2000.00", null);
        held(plan, 8, "NVDA", "1000.00", null);
        held(first, 8, "BND", "4000.00", null);
        held(first, 8, "VTI", "3000.00", null);
        held(first, 8, "SPAXX", "0.00", null);
        // Three letters inside another word are not a word, and a made-up name is no reason.
        named("BND", "NETFLIX INC", "alpaca");
        named("VTI", "VTI Common Stock", "fake");

        var before = portfolio();
        assertThat(before.get("notKnown").asString())
            .isEqualTo("3 holdings worth $10,000.00 are not known to be a company or a fund.");
        assertThat(before.get("largestCompany").isNull()).isTrue();
        part(before.get("companies"), "0", "0.0");
        assertThat(texts()).as("30% of it, and nobody has said it is a company").isEmpty();

        // 3,000 of 10,000, in two accounts.
        var said = say("NVDA", "equity");
        assertThat(said.status()).as(said.body()).isEqualTo(200);
        var nvda = holding(said.json(), "NVDA");
        assertThat(nvda.get("kindFrom").asString()).isEqualTo("person");
        assertThat(nvda.get("saidBy").asString()).isEqualTo("person");
        assertThat(nvda.get("saidAt").asString()).isNotBlank();
        assertThat(texts()).containsExactly("medium: NVDA is 30.0% of the household's investments: $3,000.00 of "
            + "$10,000.00, by the positions files of " + day(8) + ".");

        // The source says it is a company. The person says otherwise, and then takes that back.
        named("NVDA", "NVIDIA Corporation Common Stock", "alpaca");
        assertThat(holding(say("NVDA", "etf").json(), "NVDA").get("kind").asString()).isEqualTo("etf");
        assertThat(texts()).isEmpty();
        var back = holding(say("NVDA", "unknown").json(), "NVDA");
        assertThat(back.get("kind").asString()).isEqualTo("equity");
        assertThat(back.get("kindFrom").asString()).isEqualTo("source");
        assertThat(back.get("saidBy").isNull()).isTrue();
        assertThat(texts()).hasSize(1);

        // A name that says both says neither.
        jdbc.update("UPDATE symbol_profile SET answer = jsonb_set(answer, '{name}', '\"Example ETF Common Stock\"')");
        assertThat(holding(portfolio(), "NVDA").get("kind").asString()).isEqualTo("unknown");
    }

    @Test
    @DisplayName("what cannot be said is refused in a sentence")
    void refused() {
        long first = account("First brokerage", "brokerage", personal);
        held(first, 8, "SPAXX", "500.00", null);
        held(first, 8, "NVDA", "500.00", null);

        var cash = say("SPAXX", "equity");
        assertThat(cash.status()).isEqualTo(422);
        assertThat(cash.json().get("detail").asString())
            .isEqualTo("SPAXX is cash, by its positions file. That is not something to say.");
        var kind = say("NVDA", "money_market");
        assertThat(kind.status()).isEqualTo(422);
        assertThat(kind.json().get("detail").asString())
            .isEqualTo("Say it is a company, an ETF, a mutual fund, a bond or crypto, or that it is not known.");
        var missing = api.putJson("/api/v1/portfolio/securities/999999999/kind", Map.of("kind", "equity"));
        assertThat(missing.status()).isEqualTo(404);
        assertThat(missing.json().get("detail").asString()).isEqualTo("There is no such security.");
    }

    @Test
    @DisplayName("a refresh asks what a few holdings are, once each, and stops when the source cannot be asked")
    void namesAreFilledIn() {
        long first = account("First brokerage", "brokerage", personal);
        for (String symbol : List.of("AAPL", "BND", "MSFT", "NVDA", "SPAXX")) {
            held(first, 8, symbol, "1000.00", null);
        }
        when(marketData.about(any(), anyBoolean())).thenAnswer(call -> about("found", call.getArgument(0) + " Common Stock"));

        assertThat(profiles.fillNames(user)).isEqualTo(3);
        assertThat(profiles.fillNames(user)).isEqualTo(1);
        assertThat(profiles.fillNames(user)).isZero();

        verify(marketData, times(4)).about(any(), anyBoolean());
        verify(marketData, never()).about(eq("SPAXX"), anyBoolean());
        part(portfolio().get("companies"), "4000.00", "80.0");

        clearInvocations(marketData);
        held(first, 8, "SPY", "1.00", null);
        held(first, 8, "VTI", "1.00", null);
        when(marketData.about(any(), anyBoolean())).thenReturn(about("could_not_ask", null));
        assertThat(profiles.fillNames(user)).isEqualTo(1);
        verify(marketData, times(1)).about(any(), anyBoolean());
        assertThat(holding(portfolio(), "SPY").get("kind").asString()).isEqualTo("unknown");
    }

    @Test
    @DisplayName("what is watched or alerted on with no name anywhere is asked about too, and what has one is not")
    void namesOfWhatIsWatched() {
        for (String symbol : List.of("AAPL", "MSFT")) {
            jdbc.update("INSERT INTO watchlist (user_id, security_id) VALUES (?, ?)", user, security(symbol));
        }
        for (String symbol : List.of("NVDA", "VTI")) {
            jdbc.update("INSERT INTO price_alert (user_id, security_id, rule, threshold, active) VALUES (?, ?, 'above', 1, ?)",
                user, security(symbol), "NVDA".equals(symbol));
        }
        security("SPY");
        jdbc.update("UPDATE security SET name = 'MICROSOFT CORP' WHERE symbol = 'MSFT'");
        when(marketData.about(any(), anyBoolean())).thenReturn(about("found", "Example Bond Fund"));

        assertThat(profiles.fillNames(user)).isEqualTo(2);
        assertThat(profiles.fillNames(user)).isZero();

        verify(marketData).about(eq("AAPL"), anyBoolean());
        verify(marketData).about(eq("NVDA"), anyBoolean());
    }

    private static SymbolAbout about(String outcome, String name) {
        return new SymbolAbout(outcome, "alpaca", false, null, name, null, null, null, null, null, null, null, null);
    }

    // ---------- below what was paid ----------

    @Test
    @DisplayName("taxable holdings worth less than they cost, and whether any were added in the last 30 days")
    void belowCost() {
        long first = account("First brokerage", "brokerage", personal);
        long shop = account("Shop brokerage", "brokerage", business);
        long plan = account("Retirement plan", "retirement", personal);
        long theirs = account("For another", "brokerage",
            api.postJson("/api/v1/entities", Map.of("name", "Kept for another", "kind", "held")).id());
        held(first, 8, "VTI", "40000.00", "41500.00");
        held(first, 8, "AAPL", "5000.00", "5099.99");
        held(first, 8, "NVDA", "900.00", "1300.00");
        held(first, 8, "SPAXX", "5000.00", null);
        held(shop, 8, "MSFT", "9900.00", "10000.00");
        held(shop, 8, "BND", "8000.00", null);
        // Below its cost, in an account where a loss is not a tax matter.
        held(plan, 8, "SPY", "100.00", "900.00");
        held(theirs, 8, "SPY", "100.00", "900.00");
        // VTI came in through the plan 12 days ago, and the older purchase is not the latest.
        moved(first, 25, "trade", "VTI", "1");
        moved(plan, 12, "trade", "VTI", "2");
        moved(first, 2, "trade", "VTI", "-1");
        // NVDA moved in on the first of the 30 days. MSFT: a day too early, a split, and someone else's.
        moved(first, 30, "in_kind", "NVDA", "3");
        moved(shop, 31, "trade", "MSFT", "4");
        moved(shop, 5, "split", "MSFT", "4");
        moved(theirs, 3, "trade", "MSFT", "4");

        var p = portfolio();

        var below = p.get("belowCost");
        assertThat(StreamSupport.stream(below.spliterator(), false)
            .map(b -> b.get("symbol").asString() + " in " + b.get("accountName").asString()))
            .containsExactly("VTI in First brokerage", "NVDA in First brokerage", "MSFT in Shop brokerage");
        money(below.get(0), "value", "40000.00");
        money(below.get(0), "cost", "41500.00");
        money(below.get(0), "difference", "-1500.00");
        assertThat(below.get(0).get("addedOn").asString()).isEqualTo(today.minusDays(12).toString());
        assertThat(below.get(0).get("added").asString()).isEqualTo("Shares of VTI were added on " + day(12)
            + " in Retirement plan, which is in the last 30 days.");
        money(below.get(1), "difference", "-400.00");
        assertThat(below.get(1).get("addedOn").asString()).isEqualTo(today.minusDays(30).toString());
        money(below.get(2), "difference", "-100.00");
        assertThat(below.get(2).get("addedOn").isNull()).isTrue();
        assertThat(below.get(2).get("added").isNull()).isTrue();
        assertThat(p.get("costUnknown").asString())
            .isEqualTo("1 taxable holding has no cost in its file, so it is not compared: BND in Shop brokerage.");
    }
}
