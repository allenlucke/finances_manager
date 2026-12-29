package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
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

/** Whether the targets add up, against a made-up household worked out by hand. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("The plan: a year of targets against a year of income")
class BudgetPlanTest extends PostgresIntegrationTest {

    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("MMMM uuuu", Locale.US);

    @Autowired private JdbcTemplate jdbc;
    @LocalServerPort private int port;

    private ApiClient api;
    private long personal;
    private long business;
    private final LocalDate thisMonth = LocalDate.now(ZoneId.of("America/Chicago")).withDayOfMonth(1);
    private final LocalDate last = thisMonth.minusMonths(1);
    private final LocalDate next = thisMonth.plusMonths(1);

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

    private void target(long category, long books, String amount, String cadence, LocalDate from) {
        var set = api.postJson("/api/v1/targets", Map.of("categoryId", category, "ledgerEntityId", books,
            "amount", amount, "cadence", cadence, "effectiveFrom", from.toString()));
        assertThat(set.status()).as(set.body()).isEqualTo(201);
    }

    private JsonNode plan(String query) {
        var response = api.get("/api/v1/targets/plan" + query);
        assertThat(response.status()).as(response.body()).isEqualTo(200);
        return response.json();
    }

    private static BigDecimal money(JsonNode node, String field) {
        return new BigDecimal(node.get(field).asText());
    }

    /** "Vet 200.00", in the order given. */
    private static List<String> notPlanned(JsonNode plan) {
        var lines = new ArrayList<String>();
        for (var c : plan.get("notPlanned").get("categories")) {
            lines.add(c.get("name").asText() + " " + money(c, "spent").setScale(2).toPlainString());
        }
        return lines;
    }

    /** "Groceries 4806.00 monthly", in the order given. */
    private static List<String> planned(JsonNode plan) {
        var lines = new ArrayList<String>();
        for (var c : plan.get("spending").get("categories")) {
            lines.add(c.get("name").asText() + " " + money(c, "perYear").setScale(2).toPlainString() + " "
                + c.get("cadence").asText());
        }
        return lines;
    }

    private static BigDecimal addedUp(JsonNode plan) {
        var sum = BigDecimal.ZERO;
        for (var c : plan.get("spending").get("categories")) {
            sum = sum.add(money(c, "perYear"));
        }
        return sum;
    }

    @Test
    @DisplayName("every cadence, a split, a refund, a transfer, other books and held books, worked by hand")
    void aYearByHand() {
        long held = api.postJson("/api/v1/entities", Map.of("name", "Children", "kind", "held")).json().get("id").asLong();
        long checking = account(personal, "Checking", "checking");
        long card = account(personal, "Card", "credit_card");
        long shop = account(business, "Shop Checking", "checking");
        long theirs = account(held, "Savings for later", "savings");
        long pay = category("Pay", "income");
        long interest = category("Interest", "income");
        long groceries = category("Groceries", "expense");
        long fuel = category("Fuel", "expense");
        long lessons = category("Lessons", "expense");
        long water = category("Water", "expense");
        long equipment = category("Computer equipment", "expense");
        long gifts = category("Gifts", "expense");
        long clothing = category("Clothing", "expense");
        long vet = category("Vet", "expense");
        long travel = category("Travel", "expense");

        // In: 20,000 + 25,000 + 15,000 = 60,000 over the 12 full months. The month before them and the
        // month under way are not in it.
        row(checking, thisMonth.minusMonths(13), "7777.00", "credit", "Pay", pay);
        row(checking, thisMonth.minusMonths(12), "20000.00", "credit", "Pay", pay);
        row(checking, thisMonth.minusMonths(6), "25000.00", "credit", "Pay", pay);
        row(checking, last, "15000.00", "credit", "Pay", pay);
        row(checking, thisMonth, "9999.00", "credit", "Pay", pay);
        // 212.40 at one store, 45.00 of it clothes, which have no target.
        long store = row(checking, last.plusDays(1), "212.40", "debit", "Big store", groceries);
        assertThat(api.putJson("/api/v1/transactions/" + store + "/split", Map.of("parts",
            List.of(Map.of("categoryId", clothing, "amount", "45.00")))).status()).isEqualTo(200);
        // The vet: 300.00 less 100.00 back is 200.00. Travel only gave money back.
        row(card, last.plusDays(2), "300.00", "debit", "Animal clinic", vet);
        row(card, last.plusDays(3), "100.00", "credit", "Animal clinic refund", vet);
        row(card, last.plusDays(4), "80.00", "credit", "Airline refund", travel);
        row(checking, last.plusDays(5), "60.00", "debit", "Mystery", null);
        // This month's vet bill is in no full month.
        row(checking, thisMonth, "55.00", "debit", "Animal clinic", vet);
        // Paying the card is neither spending nor income.
        assertThat(api.postJson("/api/v1/transactions", Map.of("accountId", checking, "transactionDate",
            last.plusDays(7).toString(), "amount", "500.00", "direction", "debit", "description", "Card payment",
            "transfer", true, "transferAccountId", card)).status()).isEqualTo(201);
        // Neither the business nor the children are the household.
        row(shop, last, "100.00", "credit", "Client", pay);
        row(shop, last.plusDays(1), "70.00", "debit", "Shop cat", vet);
        row(theirs, last, "400.00", "credit", "Their pay", pay);
        row(theirs, last.plusDays(1), "900.00", "debit", "Their clothes", clothing);
        target(groceries, business, "999.00", "monthly", thisMonth);
        target(groceries, held, "888.00", "monthly", thisMonth);

        // 400.50 + 100 = 500.50 a month, 6,006 a year. 25 a week is 1,300. 90 a quarter is 360.
        // 1,200 + 600 = 1,800 by the year. 6,006 + 1,300 + 360 + 1,800 = 9,466.
        target(groceries, personal, "300.00", "monthly", last);
        target(groceries, personal, "400.50", "monthly", thisMonth);
        target(fuel, personal, "100.00", "monthly", thisMonth);
        target(lessons, personal, "25.00", "weekly", thisMonth);
        target(water, personal, "90.00", "quarterly", thisMonth);
        target(equipment, personal, "1200.00", "yearly", thisMonth);
        target(gifts, personal, "600.00", "yearly", thisMonth);

        var p = plan("");
        assertThat(p.get("ledgerEntityId").asLong()).isEqualTo(personal);
        assertThat(p.get("when").asText()).isEqualTo("This is the plan by the targets in effect today.");
        assertThat(p.get("targetCount").asInt()).isEqualTo(6);
        assertThat(p.get("monthsOnRecord").asInt()).isEqualTo(12);
        assertThat(p.get("later").isNull()).isTrue();
        assertThat(money(p.get("spending"), "perYear")).isEqualByComparingTo("9466.00");
        assertThat(p.get("spending").get("sentence").asText()).isEqualTo("$500.50 a month in 2 monthly targets, "
            + "$25.00 a week in 1 weekly one (52 weeks to a year), $90.00 a quarter in 1 quarterly one "
            + "(4 quarters to a year), and $1,800.00 a year in 2 yearly ones: $9,466.00 a year.");
        var monthly = p.get("spending").get("parts").get(0);
        assertThat(monthly.get("cadence").asText()).isEqualTo("monthly");
        assertThat(money(monthly, "amount")).isEqualByComparingTo("500.50");
        assertThat(money(monthly, "perYear")).isEqualByComparingTo("6006.00");
        // 400.50 x 12, 25 x 52, 100 x 12, 1,200 and 600 as they are, 90 x 4; one that ended is not among them.
        assertThat(planned(p)).containsExactly("Groceries 4806.00 monthly", "Lessons 1300.00 weekly",
            "Computer equipment 1200.00 yearly", "Fuel 1200.00 monthly", "Gifts 600.00 yearly", "Water 360.00 quarterly");
        assertThat(addedUp(p)).isEqualByComparingTo("9466.00");
        // A colour goes by what was ever spent in any books, never by the plan: clothes 945, the vet 325, then
        // groceries 167.40. Nothing was ever spent on lessons.
        assertThat(p.get("spending").get("categories").get(0).get("position").asInt()).isEqualTo(3);
        assertThat(p.get("spending").get("categories").get(1).get("position").isNull()).isTrue();

        assertThat(p.get("income").get("basis").asText()).isEqualTo("received");
        assertThat(money(p.get("income"), "perYear")).isEqualByComparingTo("60000.00");
        assertThat(p.get("income").get("sentence").asText()).isEqualTo("This is what came in over the last 12 full "
            + "months, " + thisMonth.minusMonths(12).format(MONTH) + " to " + last.format(MONTH)
            + ". No income has a target.");
        // 60,000 - 9,466 = 50,534.
        assertThat(money(p, "difference")).isEqualByComparingTo("50534.00");
        assertThat(p.get("verdict").asText()).isEqualTo("The plan leaves $50,534.00 a year unplanned.");

        // 200 + 45 = 245.
        assertThat(notPlanned(p)).containsExactly("Vet 200.00", "Clothing 45.00");
        assertThat(money(p.get("notPlanned"), "total")).isEqualByComparingTo("245.00");
        assertThat(p.get("notPlanned").get("sentence").asText()).isEqualTo("2 categories have no target and had "
            + "spending in the last 12 full months. It came to $245.00, and none of it is in the plan. 1 transaction "
            + "worth $60.00 in those months has no category yet, so it is not counted here either.");

        // An income target replaces what came in, and what has none is named, not added.
        row(checking, last, "30.00", "credit", "Interest paid", interest);
        target(pay, personal, "4000.00", "monthly", thisMonth);
        p = plan("?ledgerEntityId=" + personal);
        assertThat(p.get("income").get("basis").asText()).isEqualTo("targets");
        assertThat(money(p.get("income"), "perYear")).isEqualByComparingTo("48000.00");
        assertThat(money(p.get("income"), "received")).isEqualByComparingTo("60030.00");
        assertThat(money(p.get("income"), "notCounted")).isEqualByComparingTo("30.00");
        assertThat(p.get("income").get("sentence").asText()).isEqualTo("From your income targets. $4,000.00 a month in "
            + "1 monthly target: $48,000.00 a year. Not counted: $30.00 that came in over the last 12 full months "
            + "under income categories with no target (Interest).");
        // 48,000 - 9,466 = 38,534. The income target is not planned spending.
        assertThat(money(p.get("spending"), "perYear")).isEqualByComparingTo("9466.00");
        assertThat(money(p, "difference")).isEqualByComparingTo("38534.00");

        // 50,000 of equipment and not 1,200: 9,466 + 48,800 = 58,266, which is 10,266 too much.
        assertThat(api.putJson("/api/v1/targets/this-month", Map.of("categoryId", equipment, "ledgerEntityId",
            personal, "amount", "50000.00", "cadence", "yearly")).status()).isEqualTo(200);
        p = plan("");
        assertThat(money(p, "difference")).isEqualByComparingTo("-10266.00");
        assertThat(p.get("verdict").asText()).isEqualTo("The plan is $10,266.00 a year more than comes in.");

        // The business's own, by name: 999 x 12 = 11,988, and 70.00 at the vet.
        var theirPlan = plan("?ledgerEntityId=" + business);
        assertThat(money(theirPlan.get("spending"), "perYear")).isEqualByComparingTo("11988.00");
        assertThat(notPlanned(theirPlan)).containsExactly("Vet 70.00");
    }

    @Test
    @DisplayName("with nothing in effect today it is the plan from the first day a target starts, and says so")
    void startingLater() {
        long groceries = category("Groceries", "expense");
        long fuel = category("Fuel", "expense");
        long vet = category("Vet", "expense");
        LocalDate after = next.plusMonths(1);
        target(groceries, personal, "400.00", "monthly", next);
        target(fuel, personal, "100.00", "monthly", next);
        target(vet, personal, "600.00", "yearly", after);

        // 500 x 12 = 6,000. The vet's 600 starts a month after that.
        var p = plan("");
        assertThat(p.get("on").asText()).isEqualTo(next.toString());
        assertThat(p.get("when").asText())
            .isEqualTo("No target is in effect today. This is the plan from " + Dates.date(next) + ".");
        assertThat(money(p.get("spending"), "perYear")).isEqualByComparingTo("6000.00");
        assertThat(p.get("later").get("count").asInt()).isEqualTo(1);
        assertThat(p.get("later").get("sentence").asText())
            .isEqualTo("1 target starts later, on " + Dates.date(after) + ". It is not in this plan.");
        assertThat(p.get("difference").isNull()).isTrue();
        assertThat(p.get("verdict").asText())
            .isEqualTo("There is no income to hold the plan against, so it cannot say what is left.");

        // By the later day it is 6,600.
        p = plan("?on=" + after);
        assertThat(p.get("when").asText()).isEqualTo("This is the plan from " + Dates.date(after) + ".");
        assertThat(p.get("later").isNull()).isTrue();
        assertThat(money(p.get("spending"), "perYear")).isEqualByComparingTo("6600.00");

        // One target today, and today's plan is that one alone: 90 x 12 = 1,080, with three still to start.
        assertThat(api.putJson("/api/v1/targets/this-month", Map.of("categoryId", groceries, "ledgerEntityId",
            personal, "amount", "90.00")).status()).isEqualTo(200);
        p = plan("");
        assertThat(p.get("targetCount").asInt()).isEqualTo(1);
        assertThat(p.get("spending").get("sentence").asText())
            .isEqualTo("$90.00 a month in 1 monthly target: $1,080.00 a year.");
        assertThat(p.get("later").get("sentence").asText()).isEqualTo("3 targets start later, the first on "
            + Dates.date(next) + ". They are not in this plan.");
    }

    @Test
    @DisplayName("five months on record are not a year, and it says what it did about that")
    void shortRecord() {
        long checking = account(personal, "Checking", "checking");
        long pay = category("Pay", "income");
        long vet = category("Vet", "expense");
        row(checking, thisMonth.minusMonths(5).plusDays(3), "10000.00", "credit", "Pay", pay);
        row(checking, last, "50.00", "debit", "Animal clinic", vet);
        target(category("Groceries", "expense"), personal, "24000.00", "yearly", thisMonth);

        // 10,000 over 5 months is 24,000 over 12, which is what is planned.
        var p = plan("");
        assertThat(p.get("monthsOnRecord").asInt()).isEqualTo(5);
        assertThat(money(p.get("income"), "received")).isEqualByComparingTo("10000.00");
        assertThat(money(p.get("income"), "perYear")).isEqualByComparingTo("24000.00");
        assertThat(p.get("income").get("sentence").asText()).isEqualTo("Only 5 of the last 12 full months are on "
            + "record. $10,000.00 came in over them, and this is the same rate for 12 months. No income has a target.");
        assertThat(p.get("spending").get("sentence").asText()).isEqualTo("$24,000.00 a year in 1 yearly target.");
        assertThat(p.get("verdict").asText()).isEqualTo("The plan uses exactly what comes in.");
        assertThat(p.get("notPlanned").get("sentence").asText()).isEqualTo("1 category has no target and had spending "
            + "in the 5 full months on record. It came to $50.00, and none of it is in the plan.");
    }

    @Test
    @DisplayName("what a fund adds each year is planned, what it carried in is not, and one sentence says how much")
    void fundsInThePlan() {
        long vehicles = category("Vehicles", "expense");
        long computers = category("Computers", "expense");
        target(category("Gifts", "expense"), personal, "600.00", "yearly", thisMonth);
        assertThat(plan("").get("spending").get("setAside").isNull()).isTrue();

        // Three years of nothing spent: 15,000 carried in, and still 5,000 a year planned.
        fund(vehicles, "5000.00", thisMonth.withDayOfYear(1).minusYears(3));
        var p = plan("");
        assertThat(money(p.get("spending"), "perYear")).isEqualByComparingTo("5600.00");
        assertThat(planned(p)).containsExactly("Vehicles 5000.00 yearly", "Gifts 600.00 yearly");
        assertThat(p.get("spending").get("setAside").get("sentence").asText()).isEqualTo("Of that, $5,000.00 a year is "
            + "set aside in 1 fund that builds up from year to year (Vehicles).");

        // 5,000 + 1,200.50 = 6,200.50, and 600 that does not build up.
        fund(computers, "1200.50", thisMonth);
        p = plan("");
        assertThat(money(p.get("spending"), "perYear")).isEqualByComparingTo("6800.50");
        assertThat(addedUp(p)).isEqualByComparingTo("6800.50");
        assertThat(p.get("spending").get("categories").get(0).get("carriesForward").asBoolean()).isTrue();
        assertThat(p.get("spending").get("categories").get(2).get("carriesForward").asBoolean()).isFalse();
        var aside = p.get("spending").get("setAside");
        assertThat(aside.get("count").asInt()).isEqualTo(2);
        assertThat(money(aside, "perYear")).isEqualByComparingTo("6200.50");
        assertThat(aside.get("sentence").asText()).isEqualTo("Of that, $6,200.50 a year is set aside in 2 funds that "
            + "build up from year to year (Computers, Vehicles).");
    }

    private void fund(long category, String amount, LocalDate from) {
        var set = api.postJson("/api/v1/targets", Map.of("categoryId", category, "ledgerEntityId", personal,
            "amount", amount, "cadence", "yearly", "carriesForward", true, "effectiveFrom", from.toString()));
        assertThat(set.status()).as(set.body()).isEqualTo(201);
    }

    @Test
    @DisplayName("no targets is said, and is not a plan that leaves everything over")
    void noTargets() {
        long checking = account(personal, "Checking", "checking");
        row(checking, last, "3000.00", "credit", "Pay", category("Pay", "income"));

        var p = plan("");
        assertThat(p.get("targetCount").asInt()).isZero();
        assertThat(p.get("spending").get("categories")).isEmpty();
        assertThat(p.get("when").asText()).isEqualTo("No target is in effect today.");
        assertThat(p.get("difference").isNull()).isTrue();
        assertThat(p.get("verdict").asText()).isEqualTo("With no target in effect there is no plan to add up.");

        var refused = api.get("/api/v1/targets/plan?ledgerEntityId=999999");
        assertThat(refused.status()).isEqualTo(422);
        assertThat(refused.json().get("detail").asText()).isEqualTo("There is no such set of books.");
    }
}
