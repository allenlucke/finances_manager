package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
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

/** Spending by category, and the first budget made from it, against months worked out by hand. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("Spending by category and the budget it proposes")
class SpendingByCategoryTest extends PostgresIntegrationTest {

    @Autowired private JdbcTemplate jdbc;
    @LocalServerPort private int port;

    private ApiClient api;
    private long personal;
    private long business;
    private final LocalDate thisMonth = LocalDate.now(ZoneId.of("America/Chicago")).withDayOfMonth(1);
    private final LocalDate last = thisMonth.minusMonths(1);
    private final LocalDate before = thisMonth.minusMonths(2);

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

    private JsonNode spending(LocalDate month, String more) {
        var response = api.get("/api/v1/reports/spending-by-category?from=" + month + "&to="
            + month.plusMonths(1).minusDays(1) + more);
        assertThat(response.status()).as(response.body()).isEqualTo(200);
        return response.json();
    }

    /** "Groceries 207.40", in the order given. */
    private static List<String> lines(JsonNode report) {
        var lines = new ArrayList<String>();
        for (var c : report.get("categories")) {
            lines.add((c.get("name").isNull() ? "none" : c.get("name").asText()) + " "
                + money(c, "amount").setScale(2).toPlainString());
        }
        return lines;
    }

    private static BigDecimal money(JsonNode node, String field) {
        return new BigDecimal(node.get(field).asText());
    }

    private static JsonNode named(JsonNode list, String name) {
        for (var c : list) {
            if (name.equals(c.get("name").asText())) {
                return c;
            }
        }
        throw new AssertionError("No " + name + " in " + list);
    }

    @Test
    @DisplayName("a month with a split, refunds, a transfer and a row nobody has sorted, worked by hand")
    void aMonthByHand() {
        long checking = account(personal, "Checking", "checking");
        long card = account(personal, "Card", "credit_card");
        long pay = category("Pay", "income");
        long groceries = category("Groceries", "expense");
        long clothing = category("Clothing", "expense");
        long travel = category("Travel", "expense");

        row(checking, last, "3000.00", "credit", "Pay", pay);
        // 212.40, of which 45.00 was clothes: groceries 167.40.
        long store = row(checking, last.plusDays(1), "212.40", "debit", "Big store", groceries);
        assertThat(api.putJson("/api/v1/transactions/" + store + "/split", Map.of("parts",
            List.of(Map.of("categoryId", clothing, "amount", "45.00")))).status()).isEqualTo(200);
        row(card, last.plusDays(2), "100.00", "debit", "Corner market", groceries);
        // 30.00 back: groceries 167.40 + 100.00 - 30.00 = 237.40.
        row(checking, last.plusDays(3), "30.00", "credit", "Big store return", groceries);
        // A trip called off the month after it was paid for: travel -80.00.
        row(card, last.plusDays(4), "80.00", "credit", "Airline refund", travel);
        row(checking, last.plusDays(5), "60.00", "debit", "Mystery", null);
        row(checking, last.plusDays(6), "15.00", "credit", "Who knows", null);
        // Paying the card is not spending: the purchases already were.
        assertThat(api.postJson("/api/v1/transactions", Map.of("accountId", checking, "transactionDate",
            last.plusDays(7).toString(), "amount", "100.00", "direction", "debit", "description", "Card payment",
            "transfer", true, "transferAccountId", card)).status()).isEqualTo(201);
        // The days on either side are in neither.
        row(checking, last.minusDays(1), "7.00", "debit", "Day before", groceries);
        row(checking, thisMonth, "9.00", "debit", "Day after", groceries);

        // 237.40 + 60.00 + 45.00 = 342.40 to chart; less the 80.00 back, 262.40 in all.
        var all = spending(last, "");
        assertThat(lines(all)).containsExactly("Groceries 237.40", "none 60.00", "Clothing 45.00", "Travel -80.00");
        assertThat(money(all, "charted")).isEqualByComparingTo("342.40");
        assertThat(money(all, "total")).isEqualByComparingTo("262.40");
        assertThat(named(all.get("categories"), "Groceries").get("count").asInt()).isEqualTo(3);
        assertThat(all.get("categories").get(1).get("categoryId").isNull()).isTrue();

        // The same filters as the ledger: one account, and a search.
        assertThat(lines(spending(last, "&accountId=" + card))).containsExactly("Groceries 100.00", "Travel -80.00");
        assertThat(lines(spending(last, "&q=BIG%20store"))).containsExactly("Groceries 137.40", "Clothing 45.00");
        assertThat(lines(spending(last, "&q=%25"))).as("a typed % is a character, not a wildcard").isEmpty();
        assertThat(api.putJson("/api/v1/transactions/" + store + "/note", Map.of("note", "School things")).status())
            .isEqualTo(200);
        assertThat(lines(spending(last, "&q=school"))).containsExactly("Groceries 167.40", "Clothing 45.00");

        // One category, and of the split only the part filed under it. What has none is asked for by name.
        assertThat(lines(spending(last, "&categoryId=" + clothing))).containsExactly("Clothing 45.00");
        assertThat(lines(spending(last, "&categoryId=" + groceries + "&accountId=" + card)))
            .containsExactly("Groceries 100.00");
        assertThat(lines(spending(last, "&uncategorized=true"))).containsExactly("none 60.00");
        // The ledger takes the same two, and lists the split row whole under either of its categories.
        assertThat(listed(last, "&categoryId=" + clothing)).containsExactly("Big store");
        assertThat(listed(last, "&categoryId=" + groceries))
            .containsExactly("Big store return", "Corner market", "Big store");
        // The card payment has no category either, and is not waiting for one.
        assertThat(listed(last, "&uncategorized=true")).containsExactly("Who knows", "Mystery");
    }

    private List<String> listed(LocalDate month, String more) {
        var response = api.get("/api/v1/transactions?from=" + month + "&to=" + month.plusMonths(1).minusDays(1) + more);
        assertThat(response.status()).as(response.body()).isEqualTo(200);
        var found = new ArrayList<String>();
        response.json().get("content").forEach(t -> found.add(t.get("description").asText()));
        return found;
    }

    @Test
    @DisplayName("a category's place does not move with the dates or the account, so neither does its colour")
    void positionsHold() {
        long checking = account(personal, "Checking", "checking");
        long rent = category("Rent", "expense");
        long fuel = category("Fuel", "expense");
        row(checking, before, "1500.00", "debit", "Rent", rent);
        row(checking, before, "40.00", "debit", "Fuel", fuel);
        row(checking, last, "90.00", "debit", "Fuel again", fuel);
        row(checking, last, "10.00", "debit", "Part rent", rent);

        var month = spending(last, "").get("categories");
        assertThat(month.get(0).get("name").asText()).isEqualTo("Fuel");
        for (var report : List.of(spending(last, ""), spending(before, ""), spending(last, "&accountId=" + checking))) {
            assertThat(named(report.get("categories"), "Rent").get("position").asInt()).isEqualTo(1);
            assertThat(named(report.get("categories"), "Fuel").get("position").asInt()).isEqualTo(2);
        }
    }

    @Test
    @DisplayName("books held for someone else are said apart, and are there when their account is asked for")
    void heldBooks() {
        long checking = account(personal, "Checking", "checking");
        long held = api.postJson("/api/v1/entities", Map.of("name", "Children", "kind", "held")).json().get("id").asLong();
        long theirs = account(held, "Their savings", "savings");
        long gifts = category("Gifts", "expense");
        row(checking, last, "20.00", "debit", "Card shop", gifts);
        row(theirs, last, "35.00", "debit", "Toy shop", gifts);

        var all = spending(last, "");
        assertThat(lines(all)).containsExactly("Gifts 20.00");
        assertThat(money(all, "heldForOthers")).isEqualByComparingTo("35.00");
        var one = spending(last, "&accountId=" + theirs);
        assertThat(lines(one)).containsExactly("Gifts 35.00");
        assertThat(money(one, "heldForOthers")).isZero();
    }

    @Test
    @DisplayName("a budget is proposed from full months on record, and nothing is saved by asking")
    void proposal() {
        long checking = account(personal, "Checking", "checking");
        long shop = account(business, "Shop checking", "checking");
        long groceries = category("Groceries", "expense");
        long clothing = category("Clothing", "expense");
        long travel = category("Travel", "expense");
        category("Pets", "expense");
        long pay = category("Pay", "income");

        // Two months on record. Groceries 400.00, then 212.40 less the 45.00 of clothes: 567.40 / 2
        // = 283.70. Clothing 45.00 / 2 = 22.50. Travel came back: -80.00 / 2, nothing to propose.
        row(checking, before.plusDays(3), "400.00", "debit", "Market", groceries);
        row(checking, before.plusDays(4), "2000.00", "credit", "Pay", pay);
        long store = row(checking, last.plusDays(1), "212.40", "debit", "Big store", groceries);
        api.putJson("/api/v1/transactions/" + store + "/split", Map.of("parts",
            List.of(Map.of("categoryId", clothing, "amount", "45.00"))));
        row(checking, last.plusDays(2), "80.00", "credit", "Airline refund", travel);
        row(checking, last.plusDays(3), "60.00", "debit", "Mystery", null);
        row(checking, last.plusDays(4), "15.00", "credit", "Who knows", null);
        // The month under way, and another set of books: in no average.
        row(checking, thisMonth, "999.00", "debit", "Market", groceries);
        row(shop, last.plusDays(1), "500.00", "debit", "Market", groceries);

        var response = api.get("/api/v1/targets/proposal?months=3");
        assertThat(response.status()).as(response.body()).isEqualTo(200);
        var p = response.json();
        assertThat(p.get("ledgerEntityId").asLong()).isEqualTo(personal);
        assertThat(p.get("countedMonths").asInt()).isEqualTo(2);
        assertThat(p.get("window").size()).isEqualTo(3);
        assertThat(p.get("window").get(0).get("onRecord").asBoolean()).isFalse();
        assertThat(p.get("window").get(2).get("month").asText()).isEqualTo(last.toString());
        assertThat(p.get("summary").asText()).startsWith("Each amount is the average of 2 full months, ")
            .contains("which is all there is on record.").endsWith("The month under way is left out.");
        assertThat(money(p, "uncategorizedOut")).isEqualByComparingTo("60.00");
        assertThat(p.get("uncategorizedCount").asInt()).isEqualTo(1);

        var rows = p.get("categories");
        var names = new ArrayList<String>();
        rows.forEach(r -> names.add(r.get("name").asText()));
        // Largest first, then those with nothing to propose, by name. No income.
        assertThat(names).containsExactly("Groceries", "Clothing", "Pets", "Travel");
        assertThat(money(named(rows, "Groceries"), "proposed")).isEqualByComparingTo("283.70");
        assertThat(named(rows, "Groceries").get("amounts").get(1).decimalValue()).isEqualByComparingTo("400.00");
        assertThat(named(rows, "Groceries").get("amounts").get(2).decimalValue()).isEqualByComparingTo("167.40");
        assertThat(money(named(rows, "Clothing"), "proposed")).isEqualByComparingTo("22.50");
        assertThat(money(named(rows, "Travel"), "average")).isEqualByComparingTo("-40.00");
        assertThat(named(rows, "Travel").get("proposed").isNull()).isTrue();
        assertThat(named(rows, "Pets").get("average").isNull()).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM target", Integer.class)).isZero();

        // The shop's books: one month, 500.00.
        var theirs = api.get("/api/v1/targets/proposal?months=6&ledgerEntityId=" + business).json();
        assertThat(money(named(theirs.get("categories"), "Groceries"), "proposed")).isEqualByComparingTo("500.00");
        assertThat(theirs.get("summary").asText()).contains("the one full month on record.");

        var refused = api.get("/api/v1/targets/proposal?months=5");
        assertThat(refused.status()).isEqualTo(422);
        assertThat(refused.body()).contains("Choose the last 3, 6 or 12 full months.");
    }

    @Test
    @DisplayName("with no full month on record there is nothing to average, and it says so")
    void nothingOnRecord() {
        long groceries = category("Groceries", "expense");
        row(account(personal, "Checking", "checking"), thisMonth, "10.00", "debit", "Market", groceries);
        var p = api.get("/api/v1/targets/proposal").json();
        assertThat(p.get("countedMonths").asInt()).isZero();
        assertThat(p.get("summary").asText()).startsWith("There is no full month on record yet");
        assertThat(named(p.get("categories"), "Groceries").get("proposed").isNull()).isTrue();
    }

    @Test
    @DisplayName("the accepted amounts are saved together or not at all")
    void savedTogether() {
        long groceries = category("Groceries", "expense");
        long fuel = category("Fuel", "expense");
        var both = List.of(
            Map.of("categoryId", groceries, "ledgerEntityId", personal, "amount", "283.70"),
            Map.of("categoryId", fuel, "ledgerEntityId", personal, "amount", "90.00"));
        assertThat(api.postJson("/api/v1/targets", both.get(1)).status()).isEqualTo(201);

        // Fuel already has one from today, so neither is saved.
        var refused = api.postJson("/api/v1/targets/all", Map.of("targets", both));
        assertThat(refused.status()).isEqualTo(409);
        assertThat(refused.body()).contains("A target for Fuel already starts on or after");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM target", Integer.class)).isEqualTo(1);

        assertThat(api.postJson("/api/v1/targets/all", Map.of("targets", both.subList(0, 1))).status()).isEqualTo(201);
        var saved = api.get("/api/v1/targets/proposal").json().get("categories");
        assertThat(money(named(saved, "Groceries"), "currentTarget")).isEqualByComparingTo("283.70");
        assertThat(named(saved, "Groceries").get("currentCadence").asText()).isEqualTo("monthly");
        assertThat(api.postJson("/api/v1/targets/all", Map.of("targets", List.of())).status()).isEqualTo(400);
    }
}
