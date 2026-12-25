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

/** Money over time, against two full months and a part of one worked out by hand. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("Money over time")
class OverTimeTest extends PostgresIntegrationTest {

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

    private void row(long account, LocalDate date, String amount, String direction, String description, Long categoryId) {
        var body = new HashMap<String, Object>(Map.of("accountId", account, "transactionDate", date.toString(),
            "amount", amount, "direction", direction, "description", description));
        if (categoryId != null) {
            body.put("categoryId", categoryId);
        }
        assertThat(api.postJson("/api/v1/transactions", body).status()).isEqualTo(201);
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
    @DisplayName("each month's income, spending and what was kept, with averages over full months only")
    void monthByMonth() {
        long checking = account(personal, "Checking", "checking");
        long savings = account(personal, "Savings", "savings");
        long shop = account(business, "Shop checking", "checking");
        long salary = category("Salary", "income");
        long groceries = category("Groceries", "expense");
        long rent = category("Rent", "expense");
        long software = category("Software", "expense");

        // Before the window: in nothing.
        row(checking, first.minusDays(1), "999.00", "debit", "Older", groceries);

        // First month: 4,000 in; 600 + 1,500 = 2,100 out; 1,900 kept.
        row(checking, first.plusDays(1), "4000.00", "credit", "Pay", salary);
        row(checking, first.plusDays(2), "600.00", "debit", "Market", groceries);
        row(checking, first.plusDays(3), "1500.00", "debit", "Rent", rent);

        // Second month: 4,000 in. Groceries 700 less a 50 refund = 650; rent 1,500; and the shop
        // spent 300. Household 2,150 out and 1,850 kept; with the shop 2,450 out and 1,550 kept.
        // 1,000 moved to savings is not spending. 45 is waiting for a category.
        row(checking, second.plusDays(1), "4000.00", "credit", "Pay", salary);
        row(checking, second.plusDays(2), "700.00", "debit", "Market", groceries);
        row(checking, second.plusDays(4), "50.00", "credit", "Market refund", groceries);
        row(checking, second.plusDays(3), "1500.00", "debit", "Rent", rent);
        row(shop, second.plusDays(5), "300.00", "debit", "Licence", software);
        row(checking, second.plusDays(6), "45.00", "debit", "Mystery", null);
        api.postJson("/api/v1/transactions", Map.of("accountId", checking, "transactionDate", second.plusDays(7).toString(),
            "amount", "1000.00", "direction", "debit", "description", "To savings", "transfer", true,
            "transferAccountId", savings));

        // The month under way: 80 out so far.
        row(checking, thisMonth, "80.00", "debit", "Market", groceries);

        var response = api.get("/api/v1/reports/over-time?months=2");
        assertThat(response.status()).as(response.body()).isEqualTo(200);
        var all = response.json();
        var months = all.get("months");
        assertThat(months.size()).isEqualTo(3);
        assertThat(months.get(0).get("month").asText()).isEqualTo(first.toString());
        assertThat(money(months.get(0), "income")).isEqualByComparingTo("4000");
        assertThat(money(months.get(0), "spending")).isEqualByComparingTo("2100");
        assertThat(money(months.get(0), "kept")).isEqualByComparingTo("1900");
        assertThat(months.get(0).get("complete").asBoolean()).isTrue();
        assertThat(money(months.get(1), "spending")).isEqualByComparingTo("2450");
        assertThat(money(months.get(1), "kept")).isEqualByComparingTo("1550");
        assertThat(money(months.get(1), "uncategorizedOut")).isEqualByComparingTo("45");
        assertThat(months.get(1).get("uncategorizedCount").asInt()).isEqualTo(1);
        assertThat(money(months.get(2), "spending")).isEqualByComparingTo("80");
        assertThat(months.get(2).get("complete").asBoolean()).isFalse();

        // The first row is before the window, so every month in it is on record.
        assertThat(months).allSatisfy(m -> assertThat(m.get("onRecord").asBoolean()).isTrue());

        // Averages over the two full months: 4,000 in; (2,100 + 2,450) / 2 = 2,275 out; 1,725 kept.
        assertThat(money(all, "averageIncome")).isEqualByComparingTo("4000");
        assertThat(money(all, "averageSpending")).isEqualByComparingTo("2275");
        assertThat(money(all, "averageKept")).isEqualByComparingTo("1725");
        assertThat(all.get("summary").asText()).isEqualTo("Over the last 2 full months, an average of "
            + "$4,000.00 came in and $2,275.00 went out each month, leaving $1,725.00.");
        assertThat(money(all, "uncategorizedOut")).isEqualByComparingTo("45");
        assertThat(all.get("uncategorizedCount").asInt()).isEqualTo(1);

        var market = series(all, "Groceries").get("amounts");
        assertThat(new BigDecimal(market.get(0).asText())).isEqualByComparingTo("600");
        assertThat(new BigDecimal(market.get(1).asText())).isEqualByComparingTo("650");
        assertThat(new BigDecimal(market.get(2).asText())).isEqualByComparingTo("80");
        var pay = series(all, "Salary").get("amounts");
        assertThat(new BigDecimal(pay.get(1).asText())).isEqualByComparingTo("4000");
        assertThat(new BigDecimal(pay.get(2).asText())).isEqualByComparingTo("0");

        // The household alone: (2,100 + 2,150) / 2 = 2,125 out; 1,875 kept; no shop categories.
        var home = api.get("/api/v1/reports/over-time?months=2&ledgerEntityId=" + personal).json();
        assertThat(money(home.get("months").get(1), "spending")).isEqualByComparingTo("2150");
        assertThat(money(home, "averageSpending")).isEqualByComparingTo("2125");
        assertThat(money(home, "averageKept")).isEqualByComparingTo("1875");
        assertThat(home.get("categories").toString()).doesNotContain("Software");
    }

    @Test
    @DisplayName("spending more than came in is said that way, and an empty ledger is all zeros")
    void overspendingAndEmpty() {
        var empty = api.get("/api/v1/reports/over-time").json();
        assertThat(empty.get("months").size()).isEqualTo(13);
        assertThat(empty.get("months")).noneSatisfy(m -> assertThat(m.get("onRecord").asBoolean()).isTrue());
        assertThat(empty.get("categories").size()).isZero();
        assertThat(money(empty, "averageKept")).isEqualByComparingTo("0");
        assertThat(empty.get("summary").asText())
            .isEqualTo("There is no full month on record yet, so there is no average to give.");

        long checking = account(personal, "Checking", "checking");
        row(checking, second.plusDays(1), "1000.00", "credit", "Pay", category("Salary", "income"));
        row(checking, second.plusDays(2), "1300.00", "debit", "Rent", category("Rent", "expense"));
        var over = api.get("/api/v1/reports/over-time?months=1").json();
        assertThat(over.get("summary").asText()).isEqualTo("Over the last full month, an average of "
            + "$1,000.00 came in and $1,300.00 went out each month, which is $300.00 more than came in.");

        // Asked for a year with one month on record: the eleven months before the first row are
        // months nobody knows about, not months of nothing. 1,000 / 1, never 1,000 / 12 = 83.33.
        var year = api.get("/api/v1/reports/over-time?months=12").json();
        for (var m : year.get("months")) {
            assertThat(m.get("onRecord").asBoolean()).as(m.toString())
                .isEqualTo(!LocalDate.parse(m.get("month").asText()).isBefore(second));
        }
        // Nor does a business with nothing in its books have a year of zeros.
        assertThat(api.get("/api/v1/reports/over-time?months=2&ledgerEntityId=" + business).json().get("months"))
            .noneSatisfy(m -> assertThat(m.get("onRecord").asBoolean()).isTrue());
        assertThat(money(year, "averageIncome")).isEqualByComparingTo("1000.00");
        assertThat(money(year, "averageSpending")).isEqualByComparingTo("1300.00");
        assertThat(year.get("summary").asText()).isEqualTo("Over the one full month on record, an average of "
            + "$1,000.00 came in and $1,300.00 went out each month, which is $300.00 more than came in.");
    }

    @Test
    @DisplayName("every month on record is as far back as the books go, further than five years")
    void everyMonthOnRecord() {
        assertThat(api.get("/api/v1/reports/over-time?all=true").json().get("months")).hasSize(1);

        long checking = account(personal, "Checking", "checking");
        LocalDate oldest = thisMonth.minusMonths(70);
        row(checking, oldest.plusDays(9), "700.00", "credit", "Pay", category("Salary", "income"));
        // The month under way is on record and in no average.
        row(checking, thisMonth, "80.00", "debit", "Market", category("Groceries", "expense"));

        var all = api.get("/api/v1/reports/over-time?all=true").json();
        assertThat(all.get("months")).hasSize(71);
        assertThat(all.get("months").get(0).get("month").asText()).isEqualTo(oldest.toString());
        assertThat(all.get("months")).allSatisfy(m -> assertThat(m.get("onRecord").asBoolean()).isTrue());
        assertThat(all.get("months").get(70).get("complete").asBoolean()).isFalse();
        // 700 over seventy full months is 10 a month.
        assertThat(money(all, "averageIncome")).isEqualByComparingTo("10.00");
        assertThat(money(all, "averageSpending")).isEqualByComparingTo("0.00");
        assertThat(all.get("summary").asText()).startsWith("Over the last 70 full months, ");

        // A business with nothing in its books has no months on record, whatever the household has.
        assertThat(api.get("/api/v1/reports/over-time?all=true&ledgerEntityId=" + business).json().get("months"))
            .hasSize(1).allSatisfy(m -> assertThat(m.get("onRecord").asBoolean()).isFalse());

        // One mistyped date cannot ask for a thousand years.
        jdbc.update("UPDATE transaction SET transaction_date = DATE '1026-01-05' WHERE description = 'Pay'");
        assertThat(api.get("/api/v1/reports/over-time?all=true").json().get("months")).hasSize(601);
        assertThat(api.get("/api/v1/reports/over-time?months=999999").json().get("months")).hasSize(601);
    }
}
