package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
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

/**
 * Books held for someone else (V22), against a made-up household worked out by hand: tracked, with
 * their own row, and in no figure that speaks for the household.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("Books held for someone else")
class HeldBooksTest extends PostgresIntegrationTest {

    @Autowired private JdbcTemplate jdbc;
    @LocalServerPort private int port;

    private ApiClient api;
    private long personal;
    private long business;
    private long held;
    private final LocalDate thisMonth = LocalDate.now(ZoneId.of("America/Chicago")).withDayOfMonth(1);
    private final LocalDate lastMonth = thisMonth.minusMonths(1);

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
        var created = api.postJson("/api/v1/entities", Map.of("name", "Children", "kind", "held"));
        assertThat(created.status()).as(created.body()).isEqualTo(201);
        assertThat(created.json().get("kind").asText()).isEqualTo("held");
        held = created.json().get("id").asLong();
    }

    private long account(long entity, String name, String type) {
        var r = api.postJson("/api/v1/accounts", Map.of("ledgerEntityId", entity, "name", name, "accountType", type));
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return r.json().get("id").asLong();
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
        var created = api.postJson("/api/v1/transactions", body);
        assertThat(created.status()).as(created.body()).isEqualTo(201);
    }

    /** The row for one set of books, or the combined one for null; null when there is no such row. */
    private static JsonNode forBooks(JsonNode rows, Long entity) {
        for (var r : rows) {
            var id = r.get("ledgerEntityId");
            if (entity == null ? id.isNull() : !id.isNull() && id.asLong() == entity) {
                return r;
            }
        }
        return null;
    }

    private static BigDecimal money(JsonNode node, String field) {
        return new BigDecimal(node.get(field).asText());
    }

    @Test
    @DisplayName("net worth leaves them out of the total, names how much, and follows a move between books")
    void netWorth() {
        long checking = account(personal, "Everyday Checking", "checking");
        long shop = account(business, "Shop Checking", "checking");
        long theirs = account(held, "Brokerage One", "brokerage");
        row(checking, lastMonth, "1000.00", "credit", "Opening", null);
        row(shop, lastMonth, "500.00", "credit", "Opening", null);
        row(theirs, lastMonth, "300.00", "credit", "Opening", null);

        // 1,000 + 500 = 1,500; the 300 is someone else's.
        var rows = api.get("/api/v1/reports/net-worth").json();
        assertThat(rows.size()).isEqualTo(4);
        assertThat(money(forBooks(rows, null), "netWorth")).isEqualByComparingTo("1500.00");
        assertThat(money(forBooks(rows, null), "heldForOthers")).isEqualByComparingTo("300.00");
        assertThat(money(forBooks(rows, held), "netWorth")).isEqualByComparingTo("300.00");
        assertThat(money(forBooks(rows, held), "heldForOthers")).isEqualByComparingTo("300.00");
        assertThat(money(forBooks(rows, personal), "netWorth")).isEqualByComparingTo("1000.00");
        assertThat(money(forBooks(rows, personal), "heldForOthers")).isEqualByComparingTo("0");

        // The day's snapshot stores the household's own figure.
        assertThat(api.postJson("/api/v1/reports/net-worth/snapshot", Map.of()).status()).isLessThan(300);
        assertThat(jdbc.queryForObject("SELECT net_worth FROM net_worth_snapshot WHERE ledger_entity_id IS NULL",
            BigDecimal.class)).isEqualByComparingTo("1500.00");

        // Moved into personal books it is the household's: 1,500 + 300 = 1,800, nothing apart.
        var moved = api.putJson("/api/v1/accounts/" + theirs, Map.of("ledgerEntityId", personal));
        assertThat(moved.status()).as(moved.body()).isEqualTo(200);
        var after = api.get("/api/v1/reports/net-worth").json();
        assertThat(money(forBooks(after, null), "netWorth")).isEqualByComparingTo("1800.00");
        assertThat(money(forBooks(after, null), "heldForOthers")).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("a positions snapshot in held books is not said to be part of the total")
    void snapshotsInHeldBooks() {
        long theirs = account(held, "Brokerage One", "brokerage");
        Long user = jdbc.queryForObject("SELECT id FROM app_user", Long.class);
        Long fund = jdbc.queryForObject("INSERT INTO security (user_id, symbol) VALUES (?, 'FUNDA') RETURNING id",
            Long.class, user);
        jdbc.update("INSERT INTO holding (user_id, account_id, security_id, as_of, market_value) VALUES (?, ?, ?, ?, ?)",
            user, theirs, fund, lastMonth, new BigDecimal("300.00"));

        // Only held accounts: there is still a total, and it is zero, with 300 kept apart.
        var rows = api.get("/api/v1/reports/net-worth").json();
        var total = forBooks(rows, null);
        assertThat(money(total, "netWorth")).isEqualByComparingTo("0");
        assertThat(money(total, "heldForOthers")).isEqualByComparingTo("300.00");
        assertThat(total.get("snapshotAccounts").asInt()).isZero();
        assertThat(total.get("oldestSnapshot").isNull()).isTrue();
        assertThat(forBooks(rows, held).get("snapshotAccounts").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("money in and out of them is in no all-books figure, and is there when they are asked for")
    void reports() {
        long checking = account(personal, "Everyday Checking", "checking");
        long theirs = account(held, "Savings for later", "savings");
        long pay = category("Paycheck", "income");
        long interest = category("Interest", "income");
        long fees = category("Fees", "expense");
        // The household: 3,000 in, 40 out. Held: 75 in, 5 out, and 9 nobody has categorized.
        row(checking, lastMonth.plusDays(1), "3000.00", "credit", "Pay", pay);
        row(checking, lastMonth.plusDays(2), "40.00", "debit", "Bank fee", fees);
        row(theirs, lastMonth.plusDays(3), "75.00", "credit", "Interest paid", interest);
        row(theirs, lastMonth.plusDays(4), "5.00", "debit", "Account fee", fees);
        row(theirs, lastMonth.plusDays(5), "9.00", "debit", "Mystery", null);

        String window = "?from=" + lastMonth + "&to=" + lastMonth.plusDays(27);
        var totals = api.get("/api/v1/reports/monthly-totals" + window).json();
        assertThat(money(forBooks(totals, null), "moneyIn")).isEqualByComparingTo("3000.00");
        assertThat(money(forBooks(totals, null), "moneyOut")).isEqualByComparingTo("40.00");
        assertThat(forBooks(totals, null).get("uncategorizedCount").asInt()).isZero();
        assertThat(forBooks(totals, null).get("transactionCount").asInt()).isEqualTo(2);
        assertThat(money(forBooks(totals, held), "moneyIn")).isEqualByComparingTo("75.00");
        assertThat(money(forBooks(totals, held), "moneyOut")).isEqualByComparingTo("14.00");

        String year = "/api/v1/reports/year?year=" + lastMonth.getYear();
        var all = api.get(year).json();
        assertThat(money(all, "income")).isEqualByComparingTo("3000.00");
        assertThat(money(all, "expenses")).isEqualByComparingTo("40.00");
        assertThat(all.get("uncategorizedCount").asInt()).isZero();
        assertThat(all.get("categories").toString()).doesNotContain("Interest");
        var theirYear = api.get(year + "&ledgerEntityId=" + held).json();
        assertThat(money(theirYear, "income")).isEqualByComparingTo("75.00");
        assertThat(money(theirYear, "expenses")).isEqualByComparingTo("5.00");
        assertThat(theirYear.get("uncategorizedCount").asInt()).isEqualTo(1);

        var time = api.get("/api/v1/reports/over-time?months=1").json();
        assertThat(money(time.get("months").get(0), "income")).isEqualByComparingTo("3000.00");
        assertThat(money(time.get("months").get(0), "spending")).isEqualByComparingTo("40.00");
        assertThat(time.get("uncategorizedCount").asInt()).isZero();
        assertThat(time.get("categories").toString()).doesNotContain("Interest");
        var theirTime = api.get("/api/v1/reports/over-time?months=1&ledgerEntityId=" + held).json();
        assertThat(money(theirTime.get("months").get(0), "income")).isEqualByComparingTo("75.00");
        assertThat(theirTime.get("uncategorizedCount").asInt()).isEqualTo(1);

        // Spending by category: one fee of 40.00 for the household, and theirs only by name.
        var spend = api.get("/api/v1/reports/spend-vs-target" + window).json();
        assertThat(forBooks(spend, held)).isNull();
        // The view says "spent", so 3,000 of pay reads as -3,000: 40 - 3,000 = -2,960 over two rows.
        assertThat(spend.size()).isEqualTo(2);
        assertThat(money(spend.get(0), "netAmount").add(money(spend.get(1), "netAmount")))
            .isEqualByComparingTo("-2960.00");
        var theirSpend = api.get("/api/v1/reports/spend-vs-target" + window + "&ledgerEntityId=" + held).json();
        assertThat(theirSpend.size()).isEqualTo(2);
        assertThat(forBooks(theirSpend, personal)).isNull();
    }

    @Test
    @DisplayName("their cash does not cover the household's bills, and their charges are not among them")
    void cashflow() {
        long checking = account(personal, "Everyday Checking", "checking");
        long theirs = account(held, "Savings for later", "savings");
        row(checking, thisMonth.minusMonths(4), "1000.00", "credit", "Opening", null);
        row(theirs, thisMonth.minusMonths(4), "9000.00", "credit", "Opening", null);
        // Counted back from ten days ago, so the next one is due and none is missing on any day of the month.
        LocalDate latest = LocalDate.now(ZoneId.of("America/Chicago")).minusDays(10);
        for (int back = 2; back >= 0; back--) {
            row(checking, latest.minusMonths(back), "100.00", "debit", "Power company", null);
            row(theirs, latest.minusMonths(back), "20.00", "debit", "Custody charge", null);
        }

        // 1,000 less three charges of 100 leaves 700; the household's one bill is 100 a month.
        var report = api.get("/api/v1/cashflow?days=30").json();
        assertThat(money(report, "liquidCash")).isEqualByComparingTo("700.00");
        assertThat(money(report, "monthlyRecurringOut")).isEqualByComparingTo("100.00");
        assertThat(report.get("series").toString()).contains("Everyday Checking").doesNotContain("Savings for later");
    }

    @Test
    @DisplayName("a giving plan counts neither money that came in to them nor what was given from them")
    void giving() {
        long checking = account(personal, "Everyday Checking", "checking");
        long theirs = account(held, "Savings for later", "savings");
        long pay = category("Paycheck", "income");
        long gave = category("Giving", "expense");
        // 2,000 of the household's pay, 100 given; 700 in and 50 given on the held account.
        row(checking, lastMonth.plusDays(1), "2000.00", "credit", "Pay", pay);
        row(checking, lastMonth.plusDays(2), "100.00", "debit", "Gift", gave);
        row(theirs, lastMonth.plusDays(3), "700.00", "credit", "Their pay", pay);
        row(theirs, lastMonth.plusDays(4), "50.00", "debit", "Their gift", gave);

        var report = api.putJson("/api/v1/giving", Map.of("percent", "10", "startsOn", lastMonth.toString(),
            "givingCategoryId", gave, "incomeCategoryIds", List.of(pay))).json();
        assertThat(money(report, "income")).isEqualByComparingTo("2000.00");
        assertThat(money(report, "due")).isEqualByComparingTo("200.00");
        assertThat(money(report, "given")).isEqualByComparingTo("100.00");
        assertThat(money(report, "behind")).isEqualByComparingTo("100.00");
    }

    @Test
    @DisplayName("a kind of books that does not exist is refused")
    void unknownKind() {
        assertThat(api.postJson("/api/v1/entities", Map.of("name", "Other", "kind", "borrowed")).status())
            .isBetween(400, 499);
    }

    @Test
    @DisplayName("books are renamed with their accounts still in them, and their kind is not touched")
    void renaming() {
        long savings = account(held, "Savings for one", "savings");

        // A kind sent along is not something a rename does.
        var renamed = api.putJson("/api/v1/entities/" + held, Map.of("name", "  Held for the children ", "kind", "personal"));
        assertThat(renamed.status()).as(renamed.body()).isEqualTo(200);
        assertThat(renamed.json().get("name").asText()).isEqualTo("Held for the children");
        assertThat(renamed.json().get("kind").asText()).isEqualTo("held");
        assertThat(jdbc.queryForObject("SELECT ledger_entity_id FROM account WHERE id = ?", Long.class, savings))
            .isEqualTo(held);
        // Its own name is not a collision with itself.
        assertThat(api.putJson("/api/v1/entities/" + held, Map.of("name", "Held for the children")).status())
            .isEqualTo(200);
    }

    @Test
    @DisplayName("a rename with no name, a name too long, a name in use or no such books is refused in a sentence")
    void renamingRefused() {
        assertThat(api.putJson("/api/v1/entities/" + business, Map.of("name", "The shop")).status()).isEqualTo(200);

        for (var body : java.util.List.of(Map.of("name", "   "), Map.<String, String>of())) {
            var blank = api.putJson("/api/v1/entities/" + held, body);
            assertThat(blank.status()).isEqualTo(422);
            assertThat(blank.json().get("detail").asText()).isEqualTo("A set of books needs a name.");
        }
        var tooLong = api.putJson("/api/v1/entities/" + held, Map.of("name", "x".repeat(121)));
        assertThat(tooLong.status()).isEqualTo(422);
        assertThat(tooLong.json().get("detail").asText())
            .isEqualTo("A name for a set of books is at most 120 characters.");

        var taken = api.putJson("/api/v1/entities/" + held, Map.of("name", "The shop"));
        assertThat(taken.status()).isEqualTo(409);
        assertThat(taken.json().get("detail").asText()).isEqualTo("There is already a set of books called \"The shop\".");
        var second = api.postJson("/api/v1/entities", Map.of("name", " The shop ", "kind", "business"));
        assertThat(second.status()).isEqualTo(409);
        assertThat(second.json().get("detail").asText()).isEqualTo("There is already a set of books called \"The shop\".");

        var missing = api.putJson("/api/v1/entities/999999", Map.of("name", "Anything"));
        assertThat(missing.status()).isEqualTo(404);
        assertThat(missing.json().get("detail").asText()).isEqualTo("No set of books with that id.");

        assertThat(jdbc.queryForObject("SELECT name FROM ledger_entity WHERE id = ?", String.class, held))
            .isEqualTo("Children");
    }
}
