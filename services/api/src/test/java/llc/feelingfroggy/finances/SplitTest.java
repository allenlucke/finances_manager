package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Map;
import llc.feelingfroggy.finances.support.ApiClient;
import llc.feelingfroggy.finances.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

/**
 * One purchase across categories (V20), against one month of a made-up household worked out by
 * hand: every sum by category reads the parts, and nothing else moves.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("Splitting a purchase")
class SplitTest extends PostgresIntegrationTest {

    @Autowired private JdbcTemplate jdbc;
    @LocalServerPort private int port;

    private ApiClient api;
    private long personal;
    private long business;
    private final LocalDate thisMonth = LocalDate.now(ZoneId.of("America/Chicago")).withDayOfMonth(1);
    private final LocalDate first = thisMonth.minusMonths(2);
    private final LocalDate second = thisMonth.minusMonths(1);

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
    }

    private long account(long entity, String name, String type) {
        return api.postJson("/api/v1/accounts", Map.of("ledgerEntityId", entity, "name", name, "accountType", type))
            .json().get("id").asLong();
    }

    private long category(String name, String kind) {
        return api.postJson("/api/v1/categories", Map.of("name", name, "kind", kind)).json().get("id").asLong();
    }

    private long row(long account, LocalDate date, String amount, String direction, String description, Long categoryId) {
        var body = new HashMap<String, Object>(Map.of("accountId", account, "transactionDate", date.toString(),
            "amount", amount, "direction", direction, "description", description));
        if (categoryId != null) {
            body.put("categoryId", categoryId);
        }
        var created = api.postJson("/api/v1/transactions", body);
        assertThat(created.status()).as(created.body()).isEqualTo(201);
        return created.json().get(0).get("id").asLong();
    }

    private ApiClient.Response split(long id, Object... categoryAndAmount) {
        var parts = new java.util.ArrayList<Map<String, Object>>();
        for (int i = 0; i < categoryAndAmount.length; i += 2) {
            parts.add(Map.of("categoryId", categoryAndAmount[i], "amount", categoryAndAmount[i + 1]));
        }
        return api.putJson("/api/v1/transactions/" + id + "/split", Map.of("parts", parts));
    }

    private BigDecimal lastMonth(String category) {
        var report = api.get("/api/v1/reports/over-time?months=1").json();
        return new BigDecimal(series(report, category).get("amounts").get(0).asText());
    }

    private static BigDecimal money(JsonNode node, String field) {
        return new BigDecimal(node.get(field).asText());
    }

    private static JsonNode series(JsonNode report, String name) {
        for (var c : report.get("categories")) {
            if (name.equals(c.get("name").asText())) {
                return c;
            }
        }
        throw new AssertionError("No series for " + name + " in " + report.get("categories"));
    }

    @Test
    @DisplayName("each category gets its part, the row's category keeps the rest, and no balance moves")
    void partsReachEveryTotal() {
        long checking = account(personal, "Checking", "checking");
        long pay = category("Pay", "income");
        long groceries = category("Groceries", "expense");
        long clothing = category("Clothing", "expense");
        long household = category("Household", "expense");
        long giving = category("Giving", "expense");

        row(checking, second.plusDays(1), "3000.00", "credit", "Pay", pay);
        // 212.40 at the store: 45.00 of it clothes, 30.00 for the house, so 137.40 of groceries.
        long store = row(checking, second.plusDays(2), "212.40", "debit", "Big store", groceries);
        row(checking, second.plusDays(3), "100.00", "debit", "Market", groceries);
        // 50.00 back from the store, 20.00 of it for a shirt: groceries 30.00 back, clothing 20.00.
        long refund = row(checking, second.plusDays(4), "50.00", "credit", "Big store return", groceries);
        // One cheque of 500.00 for the house, 120.00 of which was a gift: household 380.00.
        long cheque = row(checking, second.plusDays(5), "500.00", "debit", "Cheque 101", household);

        var done = split(store, clothing, "45.00", household, "30.00");
        assertThat(done.status()).as(done.body()).isEqualTo(200);
        assertThat(done.json().get("categoryId").asLong()).isEqualTo(groceries);
        assertThat(done.json().get("splits").size()).isEqualTo(2);
        assertThat(money(done.json(), "remainder")).isEqualByComparingTo("137.40");
        assertThat(split(refund, clothing, "20.00").status()).isEqualTo(200);
        assertThat(split(cheque, giving, "120.00").status()).isEqualTo(200);

        // Groceries 137.40 + 100.00 - 30.00 = 207.40. Clothing 45.00 - 20.00 = 25.00.
        // Household 30.00 + 380.00 = 410.00. Giving 120.00. Out: 762.40. Kept: 2,237.60.
        var report = api.get("/api/v1/reports/over-time?months=1").json();
        var month = report.get("months").get(0);
        assertThat(new BigDecimal(series(report, "Groceries").get("amounts").get(0).asText())).isEqualByComparingTo("207.40");
        assertThat(new BigDecimal(series(report, "Clothing").get("amounts").get(0).asText())).isEqualByComparingTo("25.00");
        assertThat(new BigDecimal(series(report, "Household").get("amounts").get(0).asText())).isEqualByComparingTo("410.00");
        assertThat(new BigDecimal(series(report, "Giving").get("amounts").get(0).asText())).isEqualByComparingTo("120.00");
        assertThat(money(month, "income")).isEqualByComparingTo("3000");
        assertThat(money(month, "spending")).isEqualByComparingTo("762.40");
        assertThat(money(month, "kept")).isEqualByComparingTo("2237.60");
        assertThat(month.get("uncategorizedCount").asInt()).isZero();

        // The year says the same thing category by category.
        var year = api.get("/api/v1/reports/year?year=" + second.getYear()).json();
        var byName = new HashMap<String, BigDecimal>();
        for (var c : year.get("categories")) {
            byName.put(c.get("name").asText(), new BigDecimal(c.get("amount").asText()));
        }
        assertThat(byName.get("Groceries")).isEqualByComparingTo("207.40");
        assertThat(byName.get("Clothing")).isEqualByComparingTo("25.00");
        assertThat(byName.get("Household")).isEqualByComparingTo("410.00");
        assertThat(byName.get("Giving")).isEqualByComparingTo("120.00");
        assertThat(money(year, "expenses")).isEqualByComparingTo("762.40");

        // A giving plan sees the part of the cheque that was a gift: 10% of 3,000.00 is 300.00,
        // 120.00 was given.
        assertThat(api.putJson("/api/v1/giving", Map.of("percent", "10", "startsOn", second.toString(),
            "givingCategoryId", giving, "incomeCategoryIds", java.util.List.of(pay))).status()).isEqualTo(200);
        var plan = api.get("/api/v1/giving").json();
        assertThat(money(plan, "due")).isEqualByComparingTo("300.00");
        assertThat(money(plan, "given")).isEqualByComparingTo("120.00");

        // The bank moved four rows of money, whatever they were for: 3,000 - 212.40 - 100 + 50 - 500.
        for (var a : api.get("/api/v1/accounts").json()) {
            assertThat(money(a, "balance")).isEqualByComparingTo("2237.60");
        }

        // Asking for the clothing shows the rows that have a part in it.
        var clothes = api.get("/api/v1/transactions?categoryId=" + clothing + "&from=" + second + "&to=" + second.plusDays(27)).json();
        assertThat(clothes.get("content").size()).isEqualTo(2);
    }

    @Test
    @DisplayName("a split that cannot mean anything is refused in a sentence")
    void refusals() {
        long checking = account(personal, "Checking", "checking");
        long savings = account(personal, "Savings", "savings");
        long groceries = category("Groceries", "expense");
        long clothing = category("Clothing", "expense");
        long store = row(checking, second.plusDays(2), "212.40", "debit", "Big store", groceries);
        long waiting = row(checking, second.plusDays(3), "60.00", "debit", "Mystery", null);

        var all = split(store, clothing, "212.40");
        assertThat(all.status()).isEqualTo(422);
        assertThat(all.body()).contains("The parts add up to 212.40, and the transaction is 212.40")
            .contains("To move all of it, change the category instead.");
        assertThat(split(store, groceries, "10.00").body()).contains("already this transaction's category");
        assertThat(split(store, clothing, "10.00", clothing, "5.00").body()).contains("listed twice");
        assertThat(split(store, clothing, "0").body()).contains("an amount above zero");
        assertThat(split(store, clothing, "1.005").body()).contains("dollars and cents");
        assertThat(split(waiting, clothing, "10.00").body()).contains("Give this transaction a category first");

        var moved = api.postJson("/api/v1/transactions", Map.of("accountId", checking, "transactionDate",
            second.plusDays(7).toString(), "amount", "400.00", "direction", "debit", "description", "To savings",
            "transfer", true, "transferAccountId", savings)).json().get(0).get("id").asLong();
        assertThat(split(moved, clothing, "10.00").body()).contains("A transfer is not spending");

        // Nothing above changed anything.
        assertThat(lastMonth("Groceries")).isEqualByComparingTo("212.40");
    }

    @Test
    @DisplayName("changing the row's mind keeps the parts honest")
    void laterDecisions() {
        long checking = account(personal, "Checking", "checking");
        long groceries = category("Groceries", "expense");
        long clothing = category("Clothing", "expense");
        long household = category("Household", "expense");
        long store = row(checking, second.plusDays(2), "212.40", "debit", "Big store", groceries);
        assertThat(split(store, clothing, "45.00", household, "30.00").status()).isEqualTo(200);

        // Replacing the split replaces all of it.
        assertThat(split(store, clothing, "50.00").status()).isEqualTo(200);
        assertThat(lastMonth("Clothing")).isEqualByComparingTo("50.00");
        assertThat(lastMonth("Groceries")).isEqualByComparingTo("162.40");
        assertThat(api.get("/api/v1/reports/over-time?months=1").json().get("categories").toString())
            .doesNotContain("Household");

        // Calling the whole row clothing folds the clothing part back in: one category, 212.40.
        assertThat(split(store, clothing, "45.00", household, "30.00").status()).isEqualTo(200);
        var folded = api.putJson("/api/v1/transactions/" + store + "/category", Map.of("categoryId", clothing)).json();
        assertThat(folded.get("splits").size()).isEqualTo(1);
        assertThat(lastMonth("Clothing")).isEqualByComparingTo("182.40");
        assertThat(lastMonth("Household")).isEqualByComparingTo("30.00");

        // An empty split undoes it.
        assertThat(split(store).json().get("splits").size()).isZero();
        assertThat(lastMonth("Clothing")).isEqualByComparingTo("212.40");

        // Taking the category away, or calling the row a transfer, leaves no parts behind to count.
        assertThat(split(store, household, "30.00").status()).isEqualTo(200);
        var cleared = api.putJson("/api/v1/transactions/" + store + "/category", new HashMap<String, Object>() {{
            put("categoryId", null);
        }}).json();
        assertThat(cleared.get("splits").size()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM transaction_split", Integer.class)).isZero();
        var report = api.get("/api/v1/reports/over-time?months=1").json();
        assertThat(report.get("categories").size()).isZero();
        assertThat(money(report.get("months").get(0), "uncategorizedOut")).isEqualByComparingTo("212.40");

        api.putJson("/api/v1/transactions/" + store + "/category", Map.of("categoryId", groceries));
        assertThat(split(store, household, "30.00").status()).isEqualTo(200);
        assertThat(api.putJson("/api/v1/transactions/" + store + "/transfer", Map.of("transfer", true)).status()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM transaction_split", Integer.class)).isZero();
    }

    @Test
    @DisplayName("a part can sit in the business's books: cash drawn at home, some of it spent for the shop")
    void aPartInOtherBooks() {
        long checking = account(personal, "Checking", "checking");
        long cash = category("Cash", "expense");
        long stock = category("Stock", "expense");
        // 2,500.00 of cash drawn: 2,000.00 bought stock for the shop, 500.00 stayed in a wallet.
        long drawn = row(checking, second.plusDays(2), "2500.00", "debit", "Withdrawal", cash);
        var done = api.putJson("/api/v1/transactions/" + drawn + "/split", Map.of("parts", java.util.List.of(
            Map.of("categoryId", stock, "amount", "2000.00", "ledgerEntityId", business))));
        assertThat(done.status()).as(done.body()).isEqualTo(200);
        assertThat(done.json().get("splits").get(0).get("ledgerEntityId").asLong()).isEqualTo(business);
        assertThat(done.json().get("ledgerEntityId").asLong()).isEqualTo(personal);

        // The household spent 500.00; the shop spent 2,000.00; together 2,500.00.
        var home = api.get("/api/v1/reports/over-time?months=1&ledgerEntityId=" + personal).json();
        assertThat(money(home.get("months").get(0), "spending")).isEqualByComparingTo("500.00");
        assertThat(home.get("categories").toString()).doesNotContain("Stock");
        var shop = api.get("/api/v1/reports/over-time?months=1&ledgerEntityId=" + business).json();
        assertThat(money(shop.get("months").get(0), "spending")).isEqualByComparingTo("2000.00");
        assertThat(money(api.get("/api/v1/reports/over-time?months=1").json().get("months").get(0), "spending"))
            .isEqualByComparingTo("2500.00");

        // It is household money put into the business: 2,000.00, one line.
        var paid = api.get("/api/v1/reports/paid-for-business").json();
        assertThat(paid.size()).isEqualTo(1);
        assertThat(money(paid.get(0), "total")).isEqualByComparingTo("2000.00");
        assertThat(paid.get(0).get("count").asInt()).isEqualTo(1);

        // The account still lost 2,500.00.
        assertThat(money(api.get("/api/v1/accounts").json().get(0), "balance")).isEqualByComparingTo("-2500.00");

        // The same category in the other books is a different thing from the row's own, and allowed;
        // naming the row's own books is the same as naming none.
        assertThat(api.putJson("/api/v1/transactions/" + drawn + "/split", Map.of("parts", java.util.List.of(
            Map.of("categoryId", cash, "amount", "100.00", "ledgerEntityId", business)))).status()).isEqualTo(200);
        assertThat(api.putJson("/api/v1/transactions/" + drawn + "/split", Map.of("parts", java.util.List.of(
            Map.of("categoryId", cash, "amount", "100.00", "ledgerEntityId", personal)))).body())
            .contains("already this transaction's category");
    }
}
