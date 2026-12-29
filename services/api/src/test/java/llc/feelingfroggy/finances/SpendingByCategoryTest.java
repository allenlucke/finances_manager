package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import llc.feelingfroggy.finances.domain.Dates;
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

    @Test
    @DisplayName("one set of books is asked for by id, and is what the budget's month says of the same books")
    void oneSetOfBooks() {
        long held = api.postJson("/api/v1/entities", Map.of("name", "Children", "kind", "held")).json().get("id").asLong();
        long checking = account(personal, "Checking", "checking");
        long shop = account(business, "Shop Checking", "checking");
        long theirs = account(held, "Savings for later", "savings");
        long groceries = category("Groceries", "expense");
        long supplies = category("Supplies", "expense");
        // 120.00, of which 45.00 was the business's: a part can be in other books.
        long store = row(checking, last, "120.00", "debit", "Big store", groceries);
        assertThat(api.putJson("/api/v1/transactions/" + store + "/split", Map.of("parts", List.of(Map.of(
            "categoryId", supplies, "amount", "45.00", "ledgerEntityId", business)))).status()).isEqualTo(200);
        row(checking, last, "20.00", "debit", "Mystery", null);
        row(shop, last, "10.00", "debit", "Paper", supplies);
        row(theirs, last, "7.00", "debit", "Their snack", groceries);

        assertThat(lines(spending(last, ""))).containsExactly("Groceries 75.00", "Supplies 55.00", "none 20.00");
        var ours = spending(last, "&ledgerEntityId=" + personal);
        assertThat(lines(ours)).containsExactly("Groceries 75.00", "none 20.00");
        assertThat(money(ours, "charted")).isEqualByComparingTo("95.00");
        // Nothing is left out of an answer about one set of books, so nothing is said to be.
        assertThat(money(ours, "heldForOthers")).isEqualByComparingTo("0");
        assertThat(lines(spending(last, "&ledgerEntityId=" + business))).containsExactly("Supplies 55.00");
        assertThat(lines(spending(last, "&ledgerEntityId=" + held))).containsExactly("Groceries 7.00");
        assertThat(lines(spending(last, "&ledgerEntityId=" + personal + "&accountId=" + shop))).isEmpty();
        assertThat(lines(spending(last, "&ledgerEntityId=999999"))).isEmpty();

        var month = api.get("/api/v1/reports/spend-vs-target?ledgerEntityId=" + personal + "&from=" + last + "&to="
            + last).json();
        assertThat(month).hasSize(1);
        assertThat(money(month.get(0), "netAmount")).isEqualByComparingTo("75.00");
    }

    @Test
    @DisplayName("a target replaced in the third month leaves the first two judged by the old one")
    void replacedInTheThirdMonth() {
        long checking = account(personal, "Checking", "checking");
        long groceries = category("Groceries", "expense");
        long gifts = category("Gifts", "expense");
        LocalDate first = thisMonth.minusMonths(3);
        LocalDate second = thisMonth.minusMonths(2);
        row(checking, first.minusMonths(1), "480.00", "debit", "Store", groceries);
        row(checking, first, "450.00", "debit", "Store", groceries);
        row(checking, second, "530.00", "debit", "Store", groceries);
        row(checking, last, "530.00", "debit", "Store", groceries);
        for (var target : List.of(List.of(first, "500.00"), List.of(last, "550.00"))) {
            assertThat(api.postJson("/api/v1/targets", Map.of("categoryId", groceries, "ledgerEntityId", personal,
                "amount", target.get(1), "cadence", "monthly", "effectiveFrom", target.get(0).toString())).status())
                .isEqualTo(201);
        }
        assertThat(api.postJson("/api/v1/targets", Map.of("categoryId", gifts, "ledgerEntityId", personal,
            "amount", "600.00", "cadence", "yearly", "effectiveFrom", last.toString())).status()).isEqualTo(201);

        var said = new ArrayList<String>();
        for (var r : api.get("/api/v1/reports/spend-vs-target?from=" + first.minusMonths(1)).json()) {
            if (r.get("categoryId").asLong() == groceries) {
                said.add(r.get("month").asText() + " " + money(r, "netAmount").setScale(2) + " of "
                    + (r.get("targetAmount").isNull() ? "none" : money(r, "targetAmount").setScale(2)
                        + ", left " + money(r, "remaining").setScale(2)));
            } else {
                // Never a twelfth of it: a yearly one is only ever held against the year.
                assertThat(r.get("targetAmount").isNull()).isTrue();
                assertThat(money(r, "yearTarget")).isEqualByComparingTo("600.00");
            }
        }
        // 530 is 30 over the 500 of its month and 20 under the 550 of the next.
        assertThat(said).containsExactly(thisMonth + " 0.00 of 550.00, left 550.00", last + " 530.00 of 550.00, left 20.00",
            second + " 530.00 of 500.00, left -30.00", first + " 450.00 of 500.00, left 50.00",
            first.minusMonths(1) + " 480.00 of none");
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

        // By the month, with three months to go on, and the year beside it: 567.40 over 2, times 12.
        rows.forEach(r -> {
            assertThat(r.get("proposedCadence").asText()).isEqualTo("monthly");
            assertThat(r.get("cadenceReason").isNull()).isTrue();
        });
        assertThat(money(named(rows, "Groceries"), "proposedYearly")).isEqualByComparingTo("3404.40");
        assertThat(named(rows, "Travel").get("proposedYearly").isNull()).isTrue();

        // The shop's books: one month, 500.00.
        var theirs = api.get("/api/v1/targets/proposal?months=6&ledgerEntityId=" + business).json();
        assertThat(money(named(theirs.get("categories"), "Groceries"), "proposed")).isEqualByComparingTo("500.00");
        assertThat(theirs.get("summary").asText()).contains("the one full month on record.");

        var refused = api.get("/api/v1/targets/proposal?months=5");
        assertThat(refused.status()).isEqualTo(422);
        assertThat(refused.body()).contains("Choose the last 3, 6 or 12 full months.");
    }

    @Test
    @DisplayName("what is bought now and then is proposed by the year, with why")
    void proposedByTheYear() {
        long checking = account(personal, "Checking", "checking");
        long groceries = category("Groceries", "expense");
        long equipment = category("Computer equipment", "expense");
        long software = category("Software", "expense");
        long travel = category("Travel", "expense");
        for (int back = 1; back <= 12; back++) {
            row(checking, thisMonth.minusMonths(back), "400.00", "debit", "Market", groceries);
        }
        // 1,000.00 in 3 of 12 months. A month bought and returned in is not one it was spent on.
        row(checking, thisMonth.minusMonths(11), "700.00", "debit", "Laptop", equipment);
        row(checking, thisMonth.minusMonths(8), "200.00", "debit", "Monitor", equipment);
        row(checking, thisMonth.minusMonths(2), "100.00", "debit", "Keyboard", equipment);
        row(checking, thisMonth.minusMonths(5), "80.00", "debit", "Mouse", equipment);
        row(checking, thisMonth.minusMonths(5).plusDays(1), "80.00", "credit", "Mouse returned", equipment);
        // Exactly half of the months is not fewer than half.
        for (int back = 1; back <= 11; back += 2) {
            row(checking, thisMonth.minusMonths(back), "30.00", "debit", "Licence", software);
        }
        row(checking, thisMonth.minusMonths(4), "50.00", "credit", "Airline refund", travel);

        var rows = api.get("/api/v1/targets/proposal?months=12").json().get("categories");
        var lumpy = named(rows, "Computer equipment");
        assertThat(lumpy.get("proposedCadence").asText()).isEqualTo("yearly");
        assertThat(lumpy.get("cadenceReason").asText()).isEqualTo("spent in 3 of 12 months");
        // 1,000 over 12 is 83.33, and the year is the 1,000 it came from, not 83.33 times 12.
        assertThat(money(lumpy, "proposed")).isEqualByComparingTo("83.33");
        assertThat(money(lumpy, "proposedYearly")).isEqualByComparingTo("1000.00");
        for (String steady : List.of("Groceries", "Software", "Travel")) {
            assertThat(named(rows, steady).get("proposedCadence").asText()).as(steady).isEqualTo("monthly");
            assertThat(named(rows, steady).get("cadenceReason").isNull()).as(steady).isTrue();
        }

        // Six months: the keyboard alone, 100.00, 1 of 6. Three months are too few to say.
        var half = named(api.get("/api/v1/targets/proposal?months=6").json().get("categories"), "Computer equipment");
        assertThat(half.get("cadenceReason").asText()).isEqualTo("spent in 1 of 6 months");
        assertThat(money(half, "proposedYearly")).isEqualByComparingTo("200.00");
        var quarter = named(api.get("/api/v1/targets/proposal?months=3").json().get("categories"), "Computer equipment");
        assertThat(quarter.get("proposedCadence").asText()).isEqualTo("monthly");
        assertThat(quarter.get("cadenceReason").isNull()).isTrue();

        // Saved with the cadence chosen, and the proposal then says so.
        assertThat(api.postJson("/api/v1/targets/all", Map.of("targets", List.of(
            Map.of("categoryId", equipment, "ledgerEntityId", personal, "amount", "1000.00", "cadence", "yearly"),
            Map.of("categoryId", groceries, "ledgerEntityId", personal, "amount", "400.00", "cadence", "monthly"))))
            .status()).isEqualTo(201);
        assertThat(jdbc.queryForList("SELECT cadence FROM target ORDER BY amount", String.class))
            .containsExactly("monthly", "yearly");
        var saved = named(api.get("/api/v1/targets/proposal").json().get("categories"), "Computer equipment");
        assertThat(saved.get("currentCadence").asText()).isEqualTo("yearly");
    }

    @Test
    @DisplayName("twelve months asked for and five on record is too few to propose by the year")
    void tooFewMonthsForAYear() {
        long checking = account(personal, "Checking", "checking");
        row(checking, thisMonth.minusMonths(5), "700.00", "debit", "Laptop", category("Computer equipment", "expense"));
        var p = api.get("/api/v1/targets/proposal?months=12").json();
        assertThat(p.get("countedMonths").asInt()).isEqualTo(5);
        assertThat(named(p.get("categories"), "Computer equipment").get("proposedCadence").asText()).isEqualTo("monthly");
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

    /** Every target of a category, oldest first, as "amount cadence from to". */
    private List<String> targetsOf(long category) {
        return jdbc.queryForList("""
            SELECT trim_scale(amount) || ' ' || cadence || ' ' || effective_from || ' ' || COALESCE(effective_to::text, 'on')
            FROM target WHERE category_id = ? ORDER BY ledger_entity_id, effective_from
            """, String.class, category);
    }

    private ApiClient.Response fromThisMonth(long category, long books, String amount) {
        return api.putJson("/api/v1/targets/this-month",
            Map.of("categoryId", category, "ledgerEntityId", books, "amount", amount));
    }

    private void target(long category, String amount, String cadence, LocalDate from) {
        var set = api.postJson("/api/v1/targets", Map.of("categoryId", category, "ledgerEntityId", personal,
            "amount", amount, "cadence", cadence, "effectiveFrom", from.toString()));
        assertThat(set.status()).as(set.body()).isEqualTo(201);
    }

    /** What the report compares a month with, or null when it has no row or no monthly target. */
    private BigDecimal reported(long category, LocalDate month) {
        var r = reportRow(category, month, "");
        return r == null || r.get("targetAmount").isNull() ? null : r.get("targetAmount").decimalValue();
    }

    private JsonNode reportRow(long category, LocalDate month, String more) {
        for (var r : api.get("/api/v1/reports/spend-vs-target?ledgerEntityId=" + personal + more).json()) {
            if (r.get("categoryId").asLong() == category && r.get("month").asText().equals(month.toString())) {
                return r;
            }
        }
        return null;
    }

    @Test
    @DisplayName("a yearly target typed on the row stays yearly, and a new one can be either")
    void typedByTheYear() {
        long equipment = category("Computer equipment", "expense");
        target(equipment, "1200.00", "yearly", last);
        var set = api.putJson("/api/v1/targets/this-month", Map.of("categoryId", equipment,
            "ledgerEntityId", personal, "amount", "4800.00", "cadence", "yearly"));
        assertThat(set.status()).as(set.body()).isEqualTo(200);
        assertThat(set.json().get("cadence").asText()).isEqualTo("yearly");
        assertThat(targetsOf(equipment)).containsExactly(
            "1200 yearly " + last + " " + thisMonth, "4800 yearly " + thisMonth + " on");

        // One purchase of 1,115.00 on the 1st. January 1 to now, although only this month was asked for.
        LocalDate january = thisMonth.withDayOfYear(1);
        long checking = account(personal, "Checking", "checking");
        row(checking, january, "15.00", "debit", "Cable", equipment);
        row(checking, thisMonth, "1100.00", "debit", "Laptop", equipment);
        var r = reportRow(equipment, thisMonth, "&from=" + thisMonth);
        assertThat(r.get("targetAmount").isNull()).isTrue();
        assertThat(r.get("remaining").isNull()).isTrue();
        assertThat(r.get("targetCadence").asText()).isEqualTo("yearly");
        assertThat(money(r, "yearTarget")).isEqualByComparingTo("4800.00");
        assertThat(money(r, "yearSpent")).isEqualByComparingTo("1115.00");
        assertThat(money(r, "yearRemaining")).isEqualByComparingTo("3685.00");

        // Not saying is monthly, as it always was.
        assertThat(fromThisMonth(equipment, personal, "90.00").json().get("cadence").asText()).isEqualTo("monthly");
        r = reportRow(equipment, thisMonth, "");
        assertThat(money(r, "targetAmount")).isEqualByComparingTo("90.00");
        assertThat(r.get("yearTarget").isNull()).isTrue();
    }

    private ApiClient.Response set(long category, String amount, String cadence, LocalDate from, Boolean carries) {
        var body = new HashMap<String, Object>(Map.of("categoryId", category, "ledgerEntityId", personal,
            "amount", amount, "cadence", cadence, "effectiveFrom", from.toString()));
        if (carries != null) {
            body.put("carriesForward", carries);
        }
        return api.postJson("/api/v1/targets", body);
    }

    private ApiClient.Response typed(long category, String amount, String cadence, Boolean carries) {
        var body = new HashMap<String, Object>(Map.of("categoryId", category, "ledgerEntityId", personal,
            "amount", amount, "cadence", cadence));
        if (carries != null) {
            body.put("carriesForward", carries);
        }
        return api.putJson("/api/v1/targets/this-month", body);
    }

    private static boolean carries(ApiClient.Response set) {
        assertThat(set.status()).as(set.body()).isIn(200, 201);
        return set.json().get("carriesForward").asBoolean();
    }

    private JsonNode funds(String query) {
        var response = api.get("/api/v1/targets/funds" + query);
        assertThat(response.status()).as(response.body()).isEqualTo(200);
        return response.json();
    }

    @Test
    @DisplayName("only a yearly target for spending can build up, and anything else is refused in words")
    void onlyYearlySpendingBuildsUp() {
        long vehicles = category("Vehicles", "expense");
        String refusal = "Only a yearly target can build up from year to year. Set Vehicles by the year, or leave out "
            + "building up.";
        for (String cadence : List.of("weekly", "monthly", "quarterly")) {
            for (var refused : List.of(set(vehicles, "50.00", cadence, thisMonth, true),
                    typed(vehicles, "50.00", cadence, true))) {
                assertThat(refused.status()).isEqualTo(422);
                assertThat(refused.json().get("detail").asText()).isEqualTo(refusal);
            }
        }
        long pay = category("Pay", "income");
        var refused = set(pay, "60000.00", "yearly", thisMonth, true);
        assertThat(refused.status()).isEqualTo(422);
        assertThat(refused.json().get("detail").asText())
            .isEqualTo("Pay is income, and only a target for spending can build up from year to year.");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM target", Integer.class)).isZero();
        // Nobody asked, so it does not.
        assertThat(carries(set(vehicles, "5000.00", "yearly", thisMonth, null))).isFalse();
    }

    @Test
    @DisplayName("a new amount keeps a fund going unless somebody says otherwise, whichever way it is set")
    void aNewAmountKeepsTheFund() {
        long vehicles = category("Vehicles", "expense");
        LocalDate next = thisMonth.plusMonths(1);
        assertThat(carries(set(vehicles, "5000.00", "yearly", last, true))).isTrue();
        // On the row, twice in one month: the second replaces the first.
        assertThat(carries(typed(vehicles, "5500.00", "yearly", null))).isTrue();
        assertThat(carries(typed(vehicles, "5600.00", "yearly", null))).isTrue();
        assertThat(carries(typed(vehicles, "5600.00", "yearly", false))).isFalse();
        // Taken back in the same month, it is the same fund: nothing came between.
        assertThat(carries(typed(vehicles, "5600.00", "yearly", true))).isTrue();
        assertThat(funds("").get("funds").get(0).get("since").asText()).isEqualTo(last.toString());

        // From a later day, and then again on that same day before it begins.
        assertThat(carries(set(vehicles, "6000.00", "yearly", next, null))).isTrue();
        assertThat(carries(set(vehicles, "6100.00", "yearly", next, null))).isTrue();
        assertThat(carries(set(vehicles, "6100.00", "yearly", next, false))).isFalse();
        // Left unsaid it now stays off, and by the month it cannot be on.
        assertThat(carries(set(vehicles, "6200.00", "yearly", next, null))).isFalse();
        assertThat(carries(set(vehicles, "6200.00", "yearly", next, true))).isTrue();
        assertThat(carries(set(vehicles, "500.00", "monthly", next, null))).isFalse();
        // The list says which do.
        var said = new HashMap<String, Boolean>();
        api.get("/api/v1/targets").json().forEach(t -> said.put(t.get("effectiveFrom").asText(), t.get("carriesForward").asBoolean()));
        assertThat(said).isEqualTo(Map.of(last.toString(), true, thisMonth.toString(), true, next.toString(), false));
        assertThat(named(api.get("/api/v1/targets/proposal").json().get("categories"), "Vehicles")
            .get("currentBuildsUp").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("each fund says how it stands, one to come says when it starts, and other people's are left out")
    void fundsInWords() {
        assertThat(funds("").get("funds")).isEmpty();
        assertThat(funds("").get("sentence").asText()).isEqualTo("No target builds up from year to year.");

        LocalDate january = thisMonth.withDayOfYear(1);
        int year = january.getYear();
        long vehicles = category("Vehicles", "expense");
        long computers = category("Computers", "expense");
        long roof = category("Roof", "expense");
        long checking = account(personal, "Checking", "checking");
        set(vehicles, "5000.00", "yearly", january.minusYears(1), true);
        set(computers, "1000.00", "yearly", january.minusYears(1), true);
        set(roof, "800.00", "yearly", january.plusYears(1), true);
        // Before the fund, in its first year, and this year: only the last two count.
        row(checking, january.minusYears(1).minusDays(20), "4000.00", "debit", "An older car", vehicles);
        row(checking, january.minusYears(1).plusDays(40), "1500.00", "debit", "Transmission", vehicles);
        row(checking, january, "6000.00", "debit", "Used car", vehicles);
        row(checking, january.minusYears(1).plusDays(50), "1200.00", "debit", "Laptop", computers);
        row(checking, january, "900.00", "debit", "Tablet", computers);
        long held = api.postJson("/api/v1/entities", Map.of("name", "Children", "kind", "held")).json().get("id").asLong();
        assertThat(api.postJson("/api/v1/targets", Map.of("categoryId", vehicles, "ledgerEntityId", held, "amount",
            "70.00", "cadence", "yearly", "carriesForward", true, "effectiveFrom", january.toString())).status()).isEqualTo(201);

        // Computers: 1,000 - 1,200 = -200, then -200 + 1,000 - 900 = -100.
        // Vehicles: 5,000 - 1,500 = 3,500, then 3,500 + 5,000 - 6,000 = 2,500.
        var f = funds("");
        assertThat(f.get("sentence").asText()).isEqualTo("This is a plan and not an account. The money itself is "
            + "wherever the household keeps its cash.");
        var list = f.get("funds");
        assertThat(list).hasSize(3);
        String since = Dates.date(january.minusYears(1));
        assertThat(list.get(0).get("sentence").asText()).isEqualTo("Computers: $1,000.00 a year since " + since
            + ". It came into " + year + " overdrawn by $200.00, and this year's amount went to that first. $1,000.00 was "
            + "added for " + year + " and $900.00 was spent, so it is overdrawn by $100.00. Next year's amount goes to "
            + "that first.");
        var car = list.get(1);
        assertThat(money(car, "carriedIn")).isEqualByComparingTo("3500.00");
        assertThat(money(car, "added")).isEqualByComparingTo("5000.00");
        assertThat(money(car, "spent")).isEqualByComparingTo("6000.00");
        assertThat(money(car, "left")).isEqualByComparingTo("2500.00");
        assertThat(car.get("sentence").asText()).isEqualTo("Vehicles: $5,000.00 a year since " + since
            + ". $3,500.00 was carried in from earlier years. $5,000.00 was added for " + year
            + " and $6,000.00 was spent, so $2,500.00 is left.");
        var toCome = list.get(2);
        assertThat(toCome.get("begun").asBoolean()).isFalse();
        assertThat(toCome.get("sentence").asText()).isEqualTo("Roof: $800.00 a year from "
            + Dates.date(january.plusYears(1)) + ". Its first year is " + (year + 1) + ": the whole amount, less everything "
            + "spent since January 1, " + (year + 1) + ". Nothing earlier counts.");

        // The row on the Budget screen has the same figures.
        var r = reportRow(vehicles, thisMonth, "");
        assertThat(money(r, "yearCarriedIn")).isEqualByComparingTo("3500.00");
        assertThat(money(r, "yearRemaining")).isEqualByComparingTo("2500.00");

        // Next January, as things stand: 2,500 + 5,000 = 7,500, and the roof has begun.
        list = funds("?on=" + january.plusYears(1)).get("funds");
        assertThat(money(named(list, "Vehicles"), "left")).isEqualByComparingTo("7500.00");
        assertThat(named(list, "Roof").get("sentence").asText()).isEqualTo("Roof: $800.00 a year since "
            + Dates.date(january.plusYears(1)) + ". " + (year + 1) + " is its first year, so nothing was carried in. "
            + "$800.00 was added for " + (year + 1) + " and $0.00 was spent, so $800.00 is left. That is as things stand "
            + "today, if nothing more is spent before then.");
        var refused = api.get("/api/v1/targets/funds?on=" + january.plusYears(2));
        assertThat(refused.status()).isEqualTo(422);
        assertThat(refused.json().get("detail").asText()).isEqualTo("Choose a day up to "
            + Dates.date(january.plusYears(2).minusDays(1)) + ". What a fund has after that depends on what is spent "
            + "before then.");
        // Books held for someone else are there when asked for by name, and only then.
        list = funds("?ledgerEntityId=" + held).get("funds");
        assertThat(list).hasSize(1);
        assertThat(list.get(0).get("books").asText()).isEqualTo("Children");
    }

    @Test
    @DisplayName("a target typed on the row always takes, and only this month's own is replaced")
    void typedOnTheRow() {
        long groceries = category("Groceries", "expense");
        assertThat(fromThisMonth(groceries, personal, "400.00").status()).isEqualTo(200);
        assertThat(targetsOf(groceries)).containsExactly("400 monthly " + thisMonth + " on");
        // Again the same month: replaced, not refused. Another set of books is its own.
        assertThat(fromThisMonth(groceries, personal, "450").status()).isEqualTo(200);
        assertThat(fromThisMonth(groceries, business, "90.5").status()).isEqualTo(200);
        assertThat(targetsOf(groceries)).containsExactlyInAnyOrder(
            "450 monthly " + thisMonth + " on", "90.5 monthly " + thisMonth + " on");

        // 1,200 a year from two months ago, then 300 a month from the 10th of this one: the first
        // ran to the 10th. Typing 250 takes the whole month, so the first now ends on the 1st.
        long travel = category("Travel", "expense");
        target(travel, "1200.00", "yearly", before);
        target(travel, "300.00", "monthly", thisMonth.plusDays(9));
        assertThat(fromThisMonth(travel, personal, "250.00").status()).isEqualTo(200);
        assertThat(targetsOf(travel)).containsExactly(
            "1200 yearly " + before + " " + thisMonth, "250 monthly " + thisMonth + " on");
        // A finished month keeps its yearly target, which is no monthly figure.
        assertThat(reported(travel, last)).isNull();
        assertThat(money(reportRow(travel, last, ""), "yearTarget")).isEqualByComparingTo("1200.00");
        assertThat(reported(travel, thisMonth)).isEqualByComparingTo("250.00");
    }

    @Test
    @DisplayName("one already set for a later month still starts then")
    void laterTargetStands() {
        long fuel = category("Fuel", "expense");
        LocalDate next = thisMonth.plusMonths(1);
        target(fuel, "80.00", "monthly", last);
        target(fuel, "120.00", "monthly", next);
        var set = fromThisMonth(fuel, personal, "95.00");
        assertThat(set.json().get("effectiveTo").asText()).isEqualTo(next.toString());
        assertThat(targetsOf(fuel)).containsExactly("80 monthly " + last + " " + thisMonth,
            "95 monthly " + thisMonth + " " + next, "120 monthly " + next + " on");
    }

    private long idOf(long category, LocalDate from) {
        return jdbc.queryForObject("SELECT id FROM target WHERE category_id = ? AND effective_from = ?",
            Long.class, category, from);
    }

    @Test
    @DisplayName("one that has not begun is replaced on its own day, and its note stays unless a new one is given")
    void replacingOneNotBegun() {
        long insurance = category("Insurance", "expense");
        LocalDate next = thisMonth.plusMonths(1);
        LocalDate later = next.plusMonths(3);
        target(insurance, "80.00", "monthly", last);
        assertThat(api.postJson("/api/v1/targets", Map.of("categoryId", insurance, "ledgerEntityId", personal,
            "amount", "100.00", "effectiveFrom", next.toString(), "note", "Renews in spring")).status()).isEqualTo(201);
        target(insurance, "150.00", "monthly", later);
        long id = idOf(insurance, next);

        // 100 a month becomes 1,400 a year. The ones on each side of it do not move.
        var set = api.postJson("/api/v1/targets", Map.of("categoryId", insurance, "ledgerEntityId", personal,
            "amount", "1400.00", "cadence", "yearly", "effectiveFrom", next.toString()));
        assertThat(set.status()).as(set.body()).isEqualTo(201);
        assertThat(set.json().get("id").asLong()).isEqualTo(id);
        assertThat(set.json().get("note").asText()).isEqualTo("Renews in spring");
        assertThat(targetsOf(insurance)).containsExactly("80 monthly " + last + " " + next,
            "1400 yearly " + next + " " + later, "150 monthly " + later + " on");
        // The plan from that day: 1,400 and not 1,200.
        var plan = api.get("/api/v1/targets/plan?on=" + next).json();
        assertThat(money(plan.get("spending"), "perYear")).isEqualByComparingTo("1400.00");

        // Not saying is monthly, as for any other. A new note takes the old one's place.
        set = api.postJson("/api/v1/targets", Map.of("categoryId", insurance, "ledgerEntityId", personal,
            "amount", "110.00", "effectiveFrom", next.toString(), "note", "New policy"));
        assertThat(set.json().get("cadence").asText()).isEqualTo("monthly");
        assertThat(set.json().get("note").asText()).isEqualTo("New policy");

        // Another set of books on the same day is its own, and is added.
        assertThat(api.postJson("/api/v1/targets", Map.of("categoryId", insurance, "ledgerEntityId", business,
            "amount", "5.00", "effectiveFrom", next.toString())).status()).isEqualTo(201);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM target", Integer.class)).isEqualTo(4);
    }

    @Test
    @DisplayName("one that has begun is still refused, today's included, and one in the way is named by its day")
    void begunIsStillRefused() {
        long groceries = category("Groceries", "expense");
        LocalDate today = LocalDate.now(ZoneId.of("America/Chicago"));
        LocalDate next = thisMonth.plusMonths(1);
        target(groceries, "400.00", "monthly", today);
        var again = Map.of("categoryId", groceries, "ledgerEntityId", personal, "amount", "500.00",
            "effectiveFrom", today.toString());
        var refused = api.postJson("/api/v1/targets", again);
        assertThat(refused.status()).isEqualTo(409);
        assertThat(refused.json().get("detail").asText()).isEqualTo("A target for Groceries already starts on or after "
            + Dates.date(today) + ". Pick a later start date to replace it.");

        refused = api.delete("/api/v1/targets/" + idOf(groceries, today));
        assertThat(refused.status()).isEqualTo(409);
        assertThat(refused.json().get("detail").asText()).isEqualTo("The target for Groceries began on "
            + Dates.date(today) + ". Only a target that has not begun can be removed.");
        assertThat(targetsOf(groceries)).containsExactly("400 monthly " + today + " on");

        target(groceries, "450.00", "monthly", next);
        refused = api.postJson("/api/v1/targets", again);
        assertThat(refused.status()).isEqualTo(409);
        assertThat(refused.json().get("detail").asText()).isEqualTo("A target for Groceries already starts on "
            + Dates.date(next) + ". Start this one on that day to replace it, or remove that one first.");
        assertThat(targetsOf(groceries)).containsExactly(
            "400 monthly " + today + " " + next, "450 monthly " + next + " on");
    }

    @Test
    @DisplayName("removing one that has not begun gives the one before it back the time it was cut short by")
    void removingOneNotBegun() {
        long fuel = category("Fuel", "expense");
        LocalDate next = thisMonth.plusMonths(1);
        LocalDate later = next.plusMonths(2);
        target(fuel, "80.00", "monthly", last);
        target(fuel, "120.00", "monthly", next);
        target(fuel, "150.00", "monthly", later);

        // The middle one: the first now runs to where the middle one would have ended.
        long middle = idOf(fuel, next);
        assertThat(api.delete("/api/v1/targets/" + middle).status()).isEqualTo(204);
        assertThat(targetsOf(fuel)).containsExactly("80 monthly " + last + " " + later, "150 monthly " + later + " on");
        // The last one: the first is whole again, with no end.
        assertThat(api.delete("/api/v1/targets/" + idOf(fuel, later)).status()).isEqualTo(204);
        assertThat(targetsOf(fuel)).containsExactly("80 monthly " + last + " on");
        assertThat(reported(fuel, thisMonth)).isEqualByComparingTo("80.00");

        var gone = api.delete("/api/v1/targets/" + middle);
        assertThat(gone.status()).isEqualTo(404);
        assertThat(gone.json().get("detail").asText())
            .isEqualTo("There is no such target. It may have been removed already.");
    }

    @Test
    @DisplayName("a target somebody ended stays ended when the later one is removed, and an only one leaves nothing")
    void removingDoesNotUndoAnEnd() {
        long travel = category("Travel", "expense");
        LocalDate next = thisMonth.plusMonths(1);
        target(travel, "200.00", "monthly", last);
        target(travel, "300.00", "monthly", next);
        assertThat(api.delete("/api/v1/targets/this-month?categoryId=" + travel + "&ledgerEntityId=" + personal)
            .status()).isEqualTo(204);
        assertThat(api.delete("/api/v1/targets/" + idOf(travel, next)).status()).isEqualTo(204);
        assertThat(targetsOf(travel)).containsExactly("200 monthly " + last + " " + thisMonth);

        long gifts = category("Gifts", "expense");
        target(gifts, "600.00", "yearly", next);
        assertThat(api.delete("/api/v1/targets/" + idOf(gifts, next)).status()).isEqualTo(204);
        assertThat(targetsOf(gifts)).isEmpty();
    }

    @Test
    @DisplayName("a whole budget saved again for a day to come replaces it, all or none")
    void aBudgetNotBegunIsSavedAgain() {
        long groceries = category("Groceries", "expense");
        long fuel = category("Fuel", "expense");
        LocalDate next = thisMonth.plusMonths(1);
        LocalDate later = next.plusMonths(1);
        target(groceries, "400.00", "monthly", next);
        target(fuel, "90.00", "monthly", next);
        var proposed = api.get("/api/v1/targets/proposal").json().get("categories");
        assertThat(named(proposed, "Fuel").get("currentFrom").asText()).isEqualTo(next.toString());

        var g = Map.of("categoryId", groceries, "ledgerEntityId", personal, "amount", "450.00",
            "effectiveFrom", next.toString());
        var f = Map.of("categoryId", fuel, "ledgerEntityId", personal, "amount", "1000.00", "cadence", "yearly",
            "effectiveFrom", next.toString());
        assertThat(api.postJson("/api/v1/targets/all", Map.of("targets", List.of(g, f))).status()).isEqualTo(201);
        assertThat(targetsOf(groceries)).containsExactly("450 monthly " + next + " on");
        assertThat(targetsOf(fuel)).containsExactly("1000 yearly " + next + " on");

        // Fuel now starts a month later than what is asked for, so groceries is not touched either.
        assertThat(api.delete("/api/v1/targets/" + idOf(fuel, next)).status()).isEqualTo(204);
        target(fuel, "95.00", "monthly", later);
        var changed = new HashMap<String, Object>(g);
        changed.put("amount", "999.00");
        assertThat(api.postJson("/api/v1/targets/all", Map.of("targets", List.of(changed, f))).status()).isEqualTo(409);
        assertThat(targetsOf(groceries)).containsExactly("450 monthly " + next + " on");

        var twice = api.postJson("/api/v1/targets/all", Map.of("targets", List.of(g, changed)));
        assertThat(twice.status()).isEqualTo(409);
        assertThat(twice.json().get("detail").asText())
            .isEqualTo("One category is in this budget twice, starting on " + Dates.date(next) + ".");
        assertThat(targetsOf(groceries)).containsExactly("450 monthly " + next + " on");
    }

    @Test
    @DisplayName("ending a target leaves the finished months theirs, and ending none is no error")
    void endingATarget() {
        long groceries = category("Groceries", "expense");
        target(groceries, "400.00", "monthly", last);
        assertThat(fromThisMonth(groceries, personal, "450.00").status()).isEqualTo(200);
        assertThat(fromThisMonth(groceries, business, "90.00").status()).isEqualTo(200);

        String end = "/api/v1/targets/this-month?categoryId=" + groceries + "&ledgerEntityId=" + personal;
        assertThat(api.delete(end).status()).isEqualTo(204);
        assertThat(targetsOf(groceries)).containsExactlyInAnyOrder("400 monthly " + last + " " + thisMonth,
            "90 monthly " + thisMonth + " on");
        assertThat(reported(groceries, last)).isEqualByComparingTo("400.00");
        assertThat(reported(groceries, thisMonth)).isNull();
        assertThat(api.delete(end).status()).isEqualTo(204);
    }

    @Test
    @DisplayName("an amount that is not dollars and cents is refused in words, and nothing changes")
    void refusedAmounts() {
        long groceries = category("Groceries", "expense");
        fromThisMonth(groceries, personal, "400.00");
        for (String wrong : List.of("-5", "12.345", "1000000000000")) {
            var refused = fromThisMonth(groceries, personal, wrong);
            assertThat(refused.status()).as(wrong).isEqualTo(422);
            assertThat(refused.json().get("detail").asText())
                .isEqualTo("A target is an amount in dollars and cents, like 250 or 250.00.");
        }
        assertThat(targetsOf(groceries)).containsExactly("400 monthly " + thisMonth + " on");
        assertThat(fromThisMonth(999_999, personal, "5").status()).isEqualTo(400);
    }
}
