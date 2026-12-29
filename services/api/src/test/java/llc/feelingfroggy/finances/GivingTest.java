package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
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

/**
 * A giving plan (D-25), against figures worked out by hand: three months of a made-up household,
 * with pay, a payout from the business, a reimbursement, a refund and a transfer.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("Giving")
class GivingTest extends PostgresIntegrationTest {

    @Autowired private JdbcTemplate jdbc;
    @LocalServerPort private int port;

    private ApiClient api;
    private long personal;
    private long business;
    private long checking;
    private long savings;
    private final LocalDate thisMonth = LocalDate.now(ZoneId.of("America/Chicago")).withDayOfMonth(1);
    private final LocalDate start = thisMonth.minusMonths(2);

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
        checking = account("Checking", "checking");
        savings = account("Savings", "savings");
    }

    private long account(String name, String type) {
        var r = api.postJson("/api/v1/accounts", Map.of("ledgerEntityId", personal, "name", name, "accountType", type));
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return r.json().get("id").asLong();
    }

    private long category(String name, String kind, Long parentId) {
        var body = new HashMap<String, Object>(Map.of("name", name, "kind", kind));
        if (parentId != null) {
            body.put("parentId", parentId);
        }
        var r = api.postJson("/api/v1/categories", body);
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return r.json().get("id").asLong();
    }

    private long row(LocalDate date, String amount, String direction, String description, Long categoryId) {
        var body = new HashMap<String, Object>(Map.of("accountId", checking, "transactionDate", date.toString(),
            "amount", amount, "direction", direction, "description", description));
        if (categoryId != null) {
            body.put("categoryId", categoryId);
        }
        var r = api.postJson("/api/v1/transactions", body);
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return r.json().get(0).get("id").asLong();
    }

    private static BigDecimal money(tools.jackson.databind.JsonNode node, String field) {
        return new BigDecimal(node.get(field).asText());
    }

    @Test
    @DisplayName("ten percent of chosen money in, month by month, against what was given")
    void theTableAddsUpByHand() {
        long pay = category("Paycheck", "income", null);
        long payout = category("Returned to Household", "expense", null);
        long travel = category("Travel", "expense", null);
        long giving = category("Giving", "expense", null);
        long tithing = category("Tithing", "expense", giving);
        LocalDate second = start.plusMonths(1);

        // Before the plan starts: in no month.
        row(start.minusDays(1), "5000.00", "credit", "Pay before the plan", pay);

        // First month: 4,150.37 + 1,326.21 = 5,476.58 in; a tenth is 547.658, so 547.66. Gave 500.
        row(start.plusDays(1), "4150.37", "credit", "Pay", pay);
        row(start.plusDays(14), "1326.21", "credit", "Other pay", pay);
        row(start.plusDays(15), "500.00", "debit", "Church", tithing);

        // Second month: 4,150.37 pay + 2,000 the business paid its owner = 6,150.37; a tenth is
        // 615.037, so 615.04. Gave 700 and had 50 of it refunded: 650.
        row(second.plusDays(1), "4150.37", "credit", "Pay", pay);
        long fromBusiness = row(second.plusDays(3), "2000.00", "credit", "From the shop", payout);
        assertThat(api.putJson("/api/v1/transactions/" + fromBusiness + "/books",
            Map.of("ledgerEntityId", business)).status()).isEqualTo(200);
        row(second.plusDays(5), "700.00", "debit", "Church", giving);
        row(second.plusDays(6), "50.00", "credit", "Church refund", giving);
        // Not pay: a reimbursement booked against travel, and money moved to savings.
        row(second.plusDays(7), "240.00", "credit", "Work repaid a flight", travel);
        api.postJson("/api/v1/transactions", Map.of("accountId", checking, "transactionDate", second.plusDays(8).toString(),
            "amount", "1000.00", "direction", "debit", "description", "To savings", "transfer", true,
            "transferAccountId", savings));

        // This month, still under way: 4,150.37 in; a tenth is 415.037, so 415.04. Nothing given yet.
        row(thisMonth, "4150.37", "credit", "Pay", pay);

        var saved = api.putJson("/api/v1/giving", Map.of("percent", "10", "startsOn", start.toString(),
            "givingCategoryId", giving, "incomeCategoryIds", List.of(pay, payout)));
        assertThat(saved.status()).as(saved.body()).isEqualTo(200);

        var report = api.get("/api/v1/giving").json();
        assertThat(report.get("plan").get("givingCategory").get("name").asText()).isEqualTo("Giving");
        var months = report.get("months");
        assertThat(months.size()).isEqualTo(3);
        assertThat(months.get(0).get("month").asText()).isEqualTo(start.toString());
        assertThat(money(months.get(0), "income")).isEqualByComparingTo("5476.58");
        assertThat(money(months.get(0), "due")).isEqualByComparingTo("547.66");
        assertThat(money(months.get(0), "given")).isEqualByComparingTo("500.00");
        assertThat(money(months.get(1), "income")).isEqualByComparingTo("6150.37");
        assertThat(money(months.get(1), "due")).isEqualByComparingTo("615.04");
        assertThat(money(months.get(1), "given")).isEqualByComparingTo("650.00");
        assertThat(money(months.get(2), "income")).isEqualByComparingTo("4150.37");
        assertThat(money(months.get(2), "due")).isEqualByComparingTo("415.04");
        assertThat(money(months.get(2), "given")).isEqualByComparingTo("0.00");

        // 5,476.58 + 6,150.37 + 4,150.37 = 15,777.32; 547.66 + 615.04 + 415.04 = 1,577.74;
        // 500 + 650 = 1,150; 1,577.74 - 1,150 = 427.74 short.
        assertThat(money(report, "income")).isEqualByComparingTo("15777.32");
        assertThat(money(report, "due")).isEqualByComparingTo("1577.74");
        assertThat(money(report, "given")).isEqualByComparingTo("1150.00");
        assertThat(money(report, "behind")).isEqualByComparingTo("427.74");
        assertThat(report.get("summary").asText()).isEqualTo("Since "
            + start.format(DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US))
            + ": $15,777.32 came in as Paycheck and Returned to Household, 10% of that is $1,577.74,"
            + " and $1,150.00 was tithed. $427.74 short.");

        // The needs-a-look list measures to the end of last month: 547.66 + 615.04 = 1,162.70 due,
        // 1,150 given, 12.70 short. The month under way is unfinished, not behind.
        var items = api.get("/api/v1/digest/preview").body();
        assertThat(items).contains("Tithing is $12.70 short of 10% of what came in through "
            + second.format(DateTimeFormatter.ofPattern("MMMM", Locale.US)));
        // The screen opens on the same three figures: 1,162.70 less 1,150 is 12.70.
        var closed = report.get("closed");
        assertThat(closed.get("through").asText()).isEqualTo(second.toString());
        assertThat(money(closed, "due")).isEqualByComparingTo("1162.70");
        assertThat(money(closed, "behind")).isEqualByComparingTo("12.70");

        // Giving the difference clears the sentence; giving more reads as ahead.
        row(thisMonth, "1000.00", "debit", "Church", tithing);
        assertThat(api.get("/api/v1/digest/preview").body()).doesNotContain("Tithing is");
        var after = api.get("/api/v1/giving").json();
        assertThat(money(after, "behind")).isEqualByComparingTo("-572.26");
        assertThat(after.get("summary").asText()).endsWith("$572.26 ahead.");
        // What was given this month counts against the finished ones: 1,162.70 - 2,150 = -987.30.
        assertThat(money(after.get("closed"), "behind")).isEqualByComparingTo("-987.30");
    }

    @Test
    @DisplayName("before a month has finished there is no standing to the end of last month")
    void nothingClosedInTheFirstMonth() {
        long pay = category("Paycheck", "income", null);
        long tithing = category("Tithing", "expense", null);
        row(thisMonth, "1000.00", "credit", "Pay", pay);
        var saved = api.putJson("/api/v1/giving", Map.of("percent", "10", "startsOn", thisMonth.toString(),
            "givingCategoryId", tithing, "incomeCategoryIds", List.of(pay)));
        assertThat(saved.status()).as(saved.body()).isEqualTo(200);
        assertThat(money(saved.json(), "due")).isEqualByComparingTo("100.00");
        assertThat(saved.json().get("closed").isNull()).isTrue();
    }

    @Test
    @DisplayName("with no plan it says so, and a plan that has not started names its day")
    void noPlanAndNotYetStarted() {
        var none = api.get("/api/v1/giving").json();
        assertThat(none.get("plan").isNull()).isTrue();
        assertThat(none.get("summary").asText()).isEqualTo("No tithing plan is set.");
        assertThat(api.get("/api/v1/digest/preview").body()).doesNotContain("Tithing");

        long pay = category("Paycheck", "income", null);
        long giving = category("Giving", "expense", null);
        row(thisMonth, "5000.00", "credit", "Pay", pay);
        LocalDate later = thisMonth.plusMonths(2);
        var saved = api.putJson("/api/v1/giving", Map.of("percent", "10.00", "startsOn", later.toString(),
            "givingCategoryId", giving, "incomeCategoryIds", List.of(pay)));
        assertThat(saved.status()).as(saved.body()).isEqualTo(200);
        assertThat(saved.json().get("months").size()).isZero();
        assertThat(saved.json().get("summary").asText()).isEqualTo("Tithing starts on "
            + later.format(DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US))
            + ": 10% of what comes in as Paycheck.");

        assertThat(api.delete("/api/v1/giving").status()).isEqualTo(204);
        assertThat(api.get("/api/v1/giving").json().get("plan").isNull()).isTrue();
    }

    @Test
    @DisplayName("a plan that cannot be worked out is refused with its reason")
    void refusals() {
        long pay = category("Paycheck", "income", null);
        long giving = category("Giving", "expense", null);

        var noBase = api.putJson("/api/v1/giving", Map.of("percent", "10", "startsOn", start.toString(),
            "givingCategoryId", giving, "incomeCategoryIds", List.of()));
        assertThat(noBase.status()).isEqualTo(422);
        assertThat(noBase.body()).contains("Choose at least one category");

        var tooMuch = api.putJson("/api/v1/giving", Map.of("percent", "150", "startsOn", start.toString(),
            "givingCategoryId", giving, "incomeCategoryIds", List.of(pay)));
        assertThat(tooMuch.status()).isEqualTo(422);
        assertThat(tooMuch.body()).contains("above 0 and at most 100");

        var circular = api.putJson("/api/v1/giving", Map.of("percent", "10", "startsOn", start.toString(),
            "givingCategoryId", giving, "incomeCategoryIds", List.of(giving)));
        assertThat(circular.status()).isEqualTo(422);
        assertThat(circular.body()).contains("The tithing category cannot also be money the tithe is taken from");

        var stranger = api.putJson("/api/v1/giving", Map.of("percent", "10", "startsOn", start.toString(),
            "givingCategoryId", giving, "incomeCategoryIds", List.of(999_999)));
        assertThat(stranger.status()).isEqualTo(422);
        assertThat(api.get("/api/v1/giving").json().get("plan").isNull()).isTrue();
    }

    private Map<String, Object> planWith(long giving, long pay, List<?> exceptions) {
        return Map.of("percent", "10", "startsOn", start.toString(), "givingCategoryId", giving,
            "incomeCategoryIds", List.of(pay), "exceptions", exceptions);
    }

    @Test
    @DisplayName("money left out on purpose is shown by month with its reason, and is in none of the figures")
    void exceptionsAreShownAndNeverCounted() {
        long pay = category("Paycheck", "income", null);
        long payout = category("Returned to Household", "expense", null);
        long part = category("Shop loan", "expense", payout);
        long unused = category("Gifts received", "income", null);
        long giving = category("Tithing", "expense", null);
        LocalDate second = start.plusMonths(1);
        String since = start.format(DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US));

        // Before the plan starts: in no month.
        row(start.minusDays(1), "900.00", "credit", "From the shop, before the plan", payout);
        // First month: 3,000.05 of pay, a tenth is 300.005, so 300.01. The shop paid 2,500.25 and
        // took 100.05 back: 2,400.20. One row is in the shop's books and counts the same.
        row(start.plusDays(1), "3000.05", "credit", "Pay", pay);
        long inShopBooks = row(start.plusDays(2), "2500.25", "credit", "From the shop", payout);
        assertThat(api.putJson("/api/v1/transactions/" + inShopBooks + "/books",
            Map.of("ledgerEntityId", business)).status()).isEqualTo(200);
        row(start.plusDays(3), "100.05", "debit", "Back to the shop", payout);
        // A transfer is neither pay nor an exception, and a sub-category is not its parent.
        assertThat(api.postJson("/api/v1/transactions", Map.of("accountId", checking, "transactionDate",
            start.plusDays(4).toString(), "amount", "700.00", "direction", "credit", "description", "From savings",
            "transfer", true, "transferAccountId", savings)).status()).isEqualTo(201);
        row(start.plusDays(5), "60.00", "credit", "Loan repaid", part);
        // Second month: 1,599.80 from the shop and no pay.
        row(second.plusDays(1), "1599.80", "credit", "From the shop", payout);

        var saved = api.putJson("/api/v1/giving", planWith(giving, pay, List.of(
            Map.of("categoryId", payout, "reason", "  the shop tithes its own sales "),
            Map.of("categoryId", unused, "reason", "Already tithed by the giver."))));
        assertThat(saved.status()).as(saved.body()).isEqualTo(200);

        var report = api.get("/api/v1/giving").json();
        assertThat(report.get("plan").get("exceptions").size()).isEqualTo(2);
        assertThat(money(report, "income")).isEqualByComparingTo("3000.05");
        assertThat(money(report, "due")).isEqualByComparingTo("300.01");
        assertThat(money(report, "behind")).isEqualByComparingTo("300.01");
        assertThat(money(report.get("months").get(1), "income")).isEqualByComparingTo("0");
        assertThat(report.get("summary").asText()).isEqualTo("Since " + since
            + ": $3,000.05 came in as Paycheck, 10% of that is $300.01, and $0.00 was tithed;"
            + " 2 categories are left out on purpose. $300.01 short.");

        var nothing = report.get("exceptions").get(0);
        assertThat(money(nothing, "total")).isEqualByComparingTo("0");
        assertThat(nothing.get("sentence").asText()).isEqualTo("Gifts received: nothing has come in yet,"
            + " counting from " + since + ". Why: Already tithed by the giver.");

        // 2,400.20 + 1,599.80 = 4,000.00.
        var shop = report.get("exceptions").get(1);
        assertThat(shop.get("category").get("id").asLong()).isEqualTo(payout);
        assertThat(shop.get("reason").asText()).isEqualTo("the shop tithes its own sales");
        assertThat(shop.get("months").size()).isEqualTo(3);
        assertThat(shop.get("months").get(0).get("month").asText()).isEqualTo(start.toString());
        assertThat(money(shop.get("months").get(0), "cameIn")).isEqualByComparingTo("2400.20");
        assertThat(money(shop.get("months").get(1), "cameIn")).isEqualByComparingTo("1599.80");
        assertThat(money(shop.get("months").get(2), "cameIn")).isEqualByComparingTo("0");
        assertThat(money(shop, "total")).isEqualByComparingTo("4000.00");
        assertThat(shop.get("sentence").asText()).isEqualTo("Returned to Household: $4,000.00 came in since "
            + since + " and is not tithed here. Why: the shop tithes its own sales.");

        // The needs-a-look list still reads the same report, and only pay is in it.
        assertThat(api.get("/api/v1/digest/preview").body()).contains("Tithing is $300.01 short of 10%");

        // More went back than came: said as that, never as money that came in.
        row(thisMonth, "4500.00", "debit", "Back to the shop", payout);
        assertThat(api.get("/api/v1/giving").json().get("exceptions").get(1).get("sentence").asText())
            .contains("$500.00 more went out than came in since " + since);

        // Saving replaces the plan, so a plan saved with none has none.
        var without = api.putJson("/api/v1/giving", planWith(giving, pay, List.of())).json();
        assertThat(without.get("exceptions").size()).isZero();
        assertThat(without.get("summary").asText()).doesNotContain("on purpose");
        assertThat(money(without, "due")).isEqualByComparingTo("300.01");
    }

    @Test
    @DisplayName("a plan that has not started still names what it leaves out, and why")
    void exceptionsBeforeTheStart() {
        long pay = category("Paycheck", "income", null);
        long payout = category("Returned to Household", "expense", null);
        long giving = category("Tithing", "expense", null);
        row(thisMonth, "4000.00", "credit", "From the shop", payout);
        LocalDate later = thisMonth.plusMonths(2);
        var saved = api.putJson("/api/v1/giving", Map.of("percent", "10", "startsOn", later.toString(),
            "givingCategoryId", giving, "incomeCategoryIds", List.of(pay), "exceptions",
            List.of(Map.of("categoryId", payout, "reason", "the shop tithes its own sales"))));
        assertThat(saved.status()).as(saved.body()).isEqualTo(200);
        String day = later.format(DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US));
        assertThat(saved.json().get("summary").asText()).isEqualTo("Tithing starts on " + day
            + ": 10% of what comes in as Paycheck; 1 category is left out on purpose.");
        assertThat(saved.json().get("exceptions").get(0).get("sentence").asText()).isEqualTo(
            "Returned to Household: nothing has come in yet, counting from " + day
            + ". Why: the shop tithes its own sales.");
    }

    @Test
    @DisplayName("an exception that contradicts the plan, or gives no reason, is refused and the plan stands")
    void exceptionRefusals() {
        long pay = category("Paycheck", "income", null);
        long payout = category("Returned to Household", "expense", null);
        long giving = category("Giving", "expense", null);
        long tithing = category("Tithing", "expense", giving);
        // 200 characters is allowed; 201 is not.
        assertThat(api.putJson("/api/v1/giving", planWith(giving, pay,
            List.of(Map.of("categoryId", payout, "reason", "x".repeat(200))))).status()).isEqualTo(200);

        refused(planWith(giving, pay, List.of(Map.of("categoryId", pay, "reason", "why not"))),
            "Paycheck cannot be both counted and left out on purpose. Choose one.");
        refused(planWith(giving, pay, List.of(Map.of("categoryId", payout, "reason", "   "))),
            "Say why Returned to Household is left out on purpose.");
        refused(planWith(giving, pay, List.of(Map.of("categoryId", payout))),
            "Say why Returned to Household is left out on purpose.");
        refused(planWith(giving, pay, List.of(Map.of("categoryId", payout, "reason", "x".repeat(201)))),
            "can be at most 200 characters.");
        refused(planWith(giving, pay, List.of(Map.of("categoryId", payout, "reason", "one"),
            Map.of("categoryId", payout, "reason", "two"))), "Returned to Household is listed twice");
        refused(planWith(giving, pay, List.of(Map.of("categoryId", tithing, "reason", "no"))),
            "Tithing is where the tithe is filed");
        refused(planWith(giving, pay, List.of(Map.of("categoryId", 999_999, "reason", "no"))),
            "One of the categories left out on purpose does not exist.");

        assertThat(api.get("/api/v1/giving").json().get("plan").get("exceptions").get(0).get("reason").asText())
            .hasSize(200);
    }

    private void refused(Map<String, Object> plan, String reason) {
        var r = api.putJson("/api/v1/giving", plan);
        assertThat(r.status()).as(r.body()).isEqualTo(422);
        assertThat(r.json().get("detail").asText()).contains(reason);
    }
}
