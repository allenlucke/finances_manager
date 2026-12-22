package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import llc.feelingfroggy.finances.ai.AiServiceClient;
import llc.feelingfroggy.finances.ai.CategorizerClient;
import llc.feelingfroggy.finances.ai.CategorizerClient.WireSuggestion;
import llc.feelingfroggy.finances.ai.ParseResult;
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
import tools.jackson.databind.ObjectMapper;

/**
 * Totals a family can check by hand (D-23). Every suite was green while a checking balance was off
 * by its starting $8,000 and card payments counted as spending, because each test looked at one
 * rule at a time. These look at the answer.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("A family's books")
class FamilyBooksTest extends PostgresIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired private JdbcTemplate jdbc;
    @MockitoBean private AiServiceClient aiService;
    @MockitoBean private CategorizerClient categorizer;
    @LocalServerPort private int port;

    private ApiClient api;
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
        for (var e : api.get("/api/v1/entities").json()) {
            if ("personal".equals(e.get("kind").asText())) {
                personal = e.get("id").asLong();
            } else {
                business = e.get("id").asLong();
            }
        }
        // The rules tier's verdicts, as the Python service grades them.
        when(categorizer.categorize(any(), anyString())).thenAnswer(call -> {
            List<CategorizerClient.Row> rows = call.getArgument(0);
            return rows == null ? List.of() : rows.stream().map(r -> {
                if (r.description().contains("CHASE CREDIT CRD")) {
                    return new WireSuggestion(r.dedupeKey(), null, 0.90, "rule", "transfer wording", true);
                }
                if (r.description().contains("ONLINE PAYMENT CHASE")) {
                    return new WireSuggestion(r.dedupeKey(), null, 0.80, "rule", "transfer wording", true);
                }
                return new WireSuggestion(r.dedupeKey(), null, 0.0, "none", null, false);
            }).toList();
        });
    }

    private long account(String name, String type) {
        var r = api.postJson("/api/v1/accounts", Map.of("ledgerEntityId", personal, "name", name, "accountType", type));
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return r.json().get("id").asLong();
    }

    private static Map<String, Object> row(String date, String amount, String direction, String description) {
        var m = new HashMap<String, Object>();
        m.put("transaction_date", date);
        m.put("description", description);
        m.put("amount", amount);
        m.put("direction", direction);
        m.put("dedupe_key", "unused");
        m.put("is_probable_transfer", false);
        m.put("is_probable_refund", false);
        return m;
    }

    private static Map<String, Object> on(String key, String mask, Map<String, Object> row) {
        row.put("account_key", key);
        row.put("account_mask", mask);
        row.put("account_name", "Free Checking");
        return row;
    }

    private void fileHas(List<Map<String, Object>> rows, Map<String, Object> statement) {
        var file = new HashMap<String, Object>();
        file.put("source_format", "test");
        file.put("transactions", rows);
        file.put("warnings", List.of());
        file.put("statement", statement);
        when(aiService.parseCsv(any(), any(), any())).thenReturn(
            JSON.readValue(JSON.writeValueAsString(file), ParseResult.class));
    }

    private static Map<String, Object> closing(String start, String end, String opening, String closing) {
        var m = new HashMap<String, Object>();
        m.put("period_start", start);
        m.put("period_end", end);
        m.put("opening_balance", opening);
        m.put("closing_balance", closing);
        return m;
    }

    private tools.jackson.databind.JsonNode upload(long accountId) {
        var r = api.postFile("/api/v1/imports", "file", "f.csv", "mocked".getBytes(),
            Map.of("accountId", String.valueOf(accountId)));
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return r.json();
    }

    private BigDecimal balance(long id) {
        return new BigDecimal(api.get("/api/v1/accounts/" + id).json().get("balance").asText());
    }

    @Test
    @DisplayName("a balance starts from what the bank said, not from zero, and later rows are added to it")
    void balanceIsAnchored() {
        long checking = account("Checking", "checking");
        fileHas(List.of(row("2026-07-02", "1800.00", "debit", "MORTGAGE"),
            row("2026-07-15", "3000.00", "credit", "PAYROLL")), closing("2026-07-01", "2026-07-31", "8000.00", "9200.00"));
        upload(checking);

        assertThat(balance(checking)).isEqualByComparingTo("9200.00");

        api.postJson("/api/v1/transactions", Map.of("accountId", checking, "transactionDate", "2026-08-03",
            "amount", "50.00", "direction", "debit", "description", "Lunch"));
        assertThat(balance(checking)).isEqualByComparingTo("9150.00");
        var net = api.get("/api/v1/reports/net-worth").json();
        assertThat(new BigDecimal(net.get(net.size() - 1).get("netWorth").asText())).isEqualByComparingTo("9150.00");

        // Backfilling an older month moves nothing: the newest checkpoint already includes it.
        fileHas(List.of(row("2026-06-20", "75.00", "debit", "OLD")), closing("2026-06-01", "2026-06-30", "8075.00", "8000.00"));
        upload(checking);
        assertThat(balance(checking)).isEqualByComparingTo("9150.00");
    }

    @Test
    @DisplayName("a balance can be stated by hand: a card, a 401(k), a house; the bank's own figure replaces it")
    void statedBalances() {
        long card = account("Card", "credit_card");
        long house = account("House", "property");
        long plan = account("Her 401(k)", "retirement");
        api.postJson("/api/v1/accounts/" + card + "/balance", Map.of("balance", "-612.40", "asOf", "2026-07-31"));
        api.postJson("/api/v1/accounts/" + house + "/balance", Map.of("balance", "300000", "asOf", "2026-07-01"));
        api.postJson("/api/v1/accounts/" + plan + "/balance", Map.of("balance", "45000", "asOf", "2026-07-01"));
        api.postJson("/api/v1/transactions", Map.of("accountId", card, "transactionDate", "2026-08-02",
            "amount", "20.00", "direction", "debit", "description", "Books"));

        assertThat(balance(card)).isEqualByComparingTo("-632.40");
        var net = api.get("/api/v1/reports/net-worth").json();
        assertThat(new BigDecimal(net.get(net.size() - 1).get("netWorth").asText())).isEqualByComparingTo("344367.60");
        // A stated balance asserts a figure; it is never reported as the ledger being wrong.
        assertThat(api.get("/api/v1/digest/preview").json().toString()).doesNotContain("disagrees");
        var future = LocalDate.now(ZoneId.of("America/Chicago")).plusDays(2).toString();
        assertThat(api.postJson("/api/v1/accounts/" + house + "/balance",
            Map.of("balance", "1", "asOf", future)).status()).isEqualTo(422);

        fileHas(List.of(row("2026-07-30", "5.00", "debit", "X")), closing("2026-07-01", "2026-07-31", null, "-600.00"));
        upload(card);
        assertThat(balance(card)).isEqualByComparingTo("-620.00");
        assertThat(api.postJson("/api/v1/accounts/" + card + "/balance",
            Map.of("balance", "-1", "asOf", "2026-07-31")).body()).contains("imported statement already gives");
    }

    @Test
    @DisplayName("paying the card from checking is not spending; doubtful wording waits; a pair is linked")
    void cardPaymentsAreNotSpending() {
        long checking = account("Checking", "checking");
        long card = account("Card", "credit_card");
        fileHas(List.of(row("2026-07-10", "610.99", "debit", "ACH PAYMENT CHASE CREDIT CRD"),
            row("2026-07-12", "80.00", "debit", "ONLINE PAYMENT CHASE CARD"),
            row("2026-07-20", "44.00", "debit", "CHECK 1023")), null);
        var first = upload(checking);
        assertThat(first.get("transfersMarked").asInt()).isEqualTo(1);
        assertThat(first.get("suggested").asInt()).isEqualTo(1);

        var payment = row("2026-07-11", "610.99", "credit", "AUTOMATIC PAYMENT - THANK");
        payment.put("is_probable_transfer", true);
        var second = row("2026-07-21", "44.00", "credit", "Payment Thank You");
        second.put("is_probable_transfer", true);
        fileHas(List.of(row("2026-07-05", "200.00", "debit", "GROCER"), payment, second), null);
        upload(card);

        var totals = api.get("/api/v1/reports/monthly-totals?from=2026-07-01&to=2026-07-31").json().get(0);
        // 200 of groceries, plus the two still waiting for an answer. Not the 610.99.
        assertThat(new BigDecimal(totals.get("moneyOut").asText())).isEqualByComparingTo("324.00");
        assertThat(jdbc.queryForObject("SELECT transfer_account_id FROM transaction WHERE description LIKE 'ACH%'",
            Long.class)).isEqualTo(card);

        // The check that matched a card payment by amount is offered as a transfer, not made one.
        var review = api.get("/api/v1/transactions/review").json().get("content");
        var check = find(review, "CHECK 1023");
        assertThat(check.get("suggestion").get("transfer").asBoolean()).isTrue();
        assertThat(check.get("suggestion").get("rationale").asText()).contains("Card");

        // A person's "no" is final, however many times suggestions are asked for.
        long online = find(review, "ONLINE PAYMENT").get("id").asLong();
        api.putJson("/api/v1/transactions/" + online + "/transfer", Map.of("transfer", true));
        api.putJson("/api/v1/transactions/" + online + "/transfer", Map.of("transfer", false));
        api.postJson("/api/v1/transactions/suggest", Map.of());
        var again = find(api.get("/api/v1/transactions/review").json().get("content"), "ONLINE PAYMENT");
        assertThat(again.get("transfer").asBoolean()).isFalse();
        assertThat(again.get("suggestion").isNull()).isTrue();
    }

    private static tools.jackson.databind.JsonNode find(tools.jackson.databind.JsonNode rows, String prefix) {
        for (var r : rows) {
            if (r.get("description").asText().startsWith(prefix)) {
                return r;
            }
        }
        throw new AssertionError(prefix + " not in " + rows);
    }

    @Test
    @DisplayName("two identical charges on one day are two charges, and a re-import still adds nothing")
    void identicalCharges() {
        long card = account("Card", "credit_card");
        fileHas(new ArrayList<>(List.of(row("2026-07-14", "5.75", "debit", "CORNER COFFEE"),
            row("2026-07-14", "5.75", "debit", "CORNER COFFEE"))), null);

        assertThat(upload(card).get("appliedCount").asInt()).isEqualTo(2);
        var again = upload(card);
        assertThat(again.get("appliedCount").asInt()).isZero();
        assertThat(again.get("duplicateCount").asInt()).isEqualTo(2);
    }

    @Test
    @DisplayName("the account a person chose is the link; a file for another account leaves no checkpoint behind")
    void choosingAnAccountLinksIt() {
        long checking = account("Checking", "checking");
        fileHas(List.of(on("key-1", "8901", row("2026-07-02", "10.00", "debit", "A"))),
            closing("2026-07-01", "2026-07-31", "100.00", "90.00"));
        var linked = upload(checking);
        assertThat(linked.get("appliedCount").asInt()).isEqualTo(1);
        assertThat(linked.get("warnings").toString()).contains("Linked this file's account to Checking");
        assertThat(balance(checking)).isEqualByComparingTo("90.00");

        fileHas(List.of(on("key-2", "7777", row("2026-08-02", "10.00", "debit", "B"))),
            closing("2026-08-01", "2026-08-31", "5000.00", "4990.00"));
        var other = upload(checking);
        assertThat(other.get("appliedCount").asInt()).isZero();
        assertThat(other.get("error").asText()).contains("7777");
        assertThat(balance(checking)).isEqualByComparingTo("90.00");
        assertThat(api.get("/api/v1/reports/reconciliation").json()).hasSize(1);
    }

    @Test
    @DisplayName("the year keeps uncategorized money in and out apart, and a target with no spending is there at $0")
    void yearAndTargets() {
        long checking = account("Checking", "checking");
        LocalDate today = LocalDate.now(ZoneId.of("America/Chicago"));
        for (var r : List.of(Map.of("d", "debit", "a", "700.00"), Map.of("d", "credit", "a", "3000.00"))) {
            api.postJson("/api/v1/transactions", Map.of("accountId", checking, "transactionDate", today.toString(),
                "amount", r.get("a"), "direction", r.get("d"), "description", "Mystery " + r.get("d")));
        }
        var year = api.get("/api/v1/reports/year?year=" + today.getYear()).json();
        assertThat(new BigDecimal(year.get("uncategorizedOut").asText())).isEqualByComparingTo("700.00");
        assertThat(new BigDecimal(year.get("uncategorizedIn").asText())).isEqualByComparingTo("3000.00");

        long dining = api.postJson("/api/v1/categories", Map.of("name", "Dining", "kind", "expense")).json().get("id").asLong();
        api.postJson("/api/v1/targets", Map.of("categoryId", dining, "ledgerEntityId", personal, "amount", "300",
            "effectiveFrom", today.withDayOfMonth(1).toString()));
        var spend = api.get("/api/v1/reports/spend-vs-target?from=" + today.withDayOfMonth(1) + "&to=" + today).json();
        assertThat(spend).hasSize(1);
        assertThat(new BigDecimal(spend.get(0).get("netAmount").asText())).isEqualByComparingTo("0");
        assertThat(new BigDecimal(spend.get(0).get("remaining").asText())).isEqualByComparingTo("300");
    }

    @Test
    @DisplayName("a personal purchase can be booked to the business, and what the household put in is totalled by year")
    void paidForTheBusiness() {
        long card = account("Card", "credit_card");
        long early = api.postJson("/api/v1/transactions", Map.of("accountId", card, "transactionDate", "2024-03-01",
            "amount", "120.00", "direction", "debit", "description", "Domain names")).json().get(0).get("id").asLong();
        long later = api.postJson("/api/v1/transactions", Map.of("accountId", card, "transactionDate", "2026-03-01",
            "amount", "44.00", "direction", "debit", "description", "Hosting")).json().get(0).get("id").asLong();
        for (long id : List.of(early, later)) {
            var moved = api.putJson("/api/v1/transactions/" + id + "/books", Map.of("ledgerEntityId", business));
            assertThat(moved.status()).as(moved.body()).isEqualTo(200);
            assertThat(moved.json().get("ledgerEntityId").asLong()).isEqualTo(business);
        }

        var paid = api.get("/api/v1/reports/paid-for-business").json().get(0);
        assertThat(new BigDecimal(paid.get("total").asText())).isEqualByComparingTo("164.00");
        assertThat(paid.get("years")).extracting(y -> y.get("year").asInt()).containsExactly(2024, 2026);
        assertThat(new BigDecimal(paid.get("years").get(0).get("total").asText())).isEqualByComparingTo("120.00");
        // The card still owes all of it.
        assertThat(balance(card)).isEqualByComparingTo("-164.00");

        api.putJson("/api/v1/transactions/" + later + "/books", Map.of("ledgerEntityId", personal));
        assertThat(new BigDecimal(api.get("/api/v1/reports/paid-for-business").json().get(0).get("total").asText()))
            .isEqualByComparingTo("120.00");
    }

    @Test
    @DisplayName("accounts and categories can be corrected, and the ledger can be searched")
    void corrections() {
        long checking = account("Chekcing", "checking");
        long card = account("Card", "credit_card");
        var fixed = api.putJson("/api/v1/accounts/" + checking,
            Map.of("name", "Checking", "owner", "Joint", "mask", "8901", "active", false)).json();
        assertThat(fixed.get("name").asText()).isEqualTo("Checking");
        assertThat(fixed.get("owner").asText()).isEqualTo("Joint");
        assertThat(fixed.get("active").asBoolean()).isFalse();
        long dining = api.postJson("/api/v1/categories", Map.of("name", "Dinning", "kind", "expense")).json().get("id").asLong();
        assertThat(api.putJson("/api/v1/categories/" + dining, Map.of("name", "Dining")).json().get("name").asText())
            .isEqualTo("Dining");

        for (var r : List.of(List.of(checking, "100% JUICE"), List.of(card, "CORNER COFFEE"))) {
            api.postJson("/api/v1/transactions", Map.of("accountId", r.get(0), "transactionDate", "2026-07-01",
                "amount", "5.00", "direction", "debit", "description", r.get(1)));
        }
        String range = "/api/v1/transactions?from=2026-07-01&to=2026-07-31";
        assertThat(api.get(range + "&accountId=" + card).json().get("content")).hasSize(1);
        assertThat(api.get(range + "&q=coffee").json().get("content")).hasSize(1);
        assertThat(api.get(range + "&q=100%25").json().get("content")).hasSize(1);
        assertThat(api.get(range + "&q=%25").json().get("content")).hasSize(1);
    }
}
