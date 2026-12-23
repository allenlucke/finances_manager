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

/**
 * Correcting a row typed by hand: every total follows the correction, and nothing the bank said
 * can be changed this way.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("Correcting a hand-entered transaction")
class CorrectTransactionTest extends PostgresIntegrationTest {

    @Autowired private JdbcTemplate jdbc;
    @LocalServerPort private int port;

    private ApiClient api;
    private long personal;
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

    private ApiClient.Response correct(long id, Map<String, Object> change) {
        return api.putJson("/api/v1/transactions/" + id, change);
    }

    private BigDecimal balance() {
        return new BigDecimal(api.get("/api/v1/accounts").json().get(0).get("balance").asText());
    }

    /** What the month before last and last month say was spent. */
    private BigDecimal spent(int month) {
        return new BigDecimal(api.get("/api/v1/reports/over-time?months=2").json()
            .get("months").get(month).get("spending").asText());
    }

    private String description(long id) {
        return jdbc.queryForObject("SELECT description FROM transaction WHERE id = ?", String.class, id);
    }

    @Test
    @DisplayName("the balance and the months follow each field, and a field left out stays")
    void eachField() {
        long checking = account(personal, "Everyday Checking", "checking");
        long groceries = category("Groceries", "expense");
        row(checking, second.plusDays(1), "1000.00", "credit", "Pay", null);
        long market = row(checking, second.plusDays(2), "48.31", "debit", "Market", groceries);
        assertThat(balance()).isEqualByComparingTo("951.69");

        // 48.31 was meant to be 84.31: 1,000.00 - 84.31 = 915.69.
        var amount = correct(market, Map.of("amount", "84.31"));
        assertThat(amount.status()).as(amount.body()).isEqualTo(200);
        assertThat(amount.json().get("description").asText()).isEqualTo("Market");
        assertThat(amount.json().get("transactionDate").asText()).isEqualTo(second.plusDays(2).toString());
        assertThat(amount.json().get("categoryId").asLong()).isEqualTo(groceries);
        assertThat(balance()).isEqualByComparingTo("915.69");
        assertThat(spent(1)).isEqualByComparingTo("84.31");
        assertThat(spent(0)).isEqualByComparingTo("0");

        // It was the month before: the balance stays, the spending moves.
        assertThat(correct(market, Map.of("transactionDate", first.plusDays(2).toString())).status()).isEqualTo(200);
        assertThat(balance()).isEqualByComparingTo("915.69");
        assertThat(spent(0)).isEqualByComparingTo("84.31");
        assertThat(spent(1)).isEqualByComparingTo("0");

        assertThat(correct(market, Map.of("description", "  Corner market ")).json().get("description").asText())
            .isEqualTo("Corner market");
        assertThat(balance()).isEqualByComparingTo("915.69");

        // The identity went with the values: what the row used to say can be entered again, and
        // what it says now cannot.
        row(checking, second.plusDays(2), "48.31", "debit", "Market", groceries);
        assertThat(api.postJson("/api/v1/transactions", Map.of("accountId", checking, "transactionDate",
            first.plusDays(2).toString(), "amount", "84.31", "direction", "debit",
            "description", "CORNER MARKET")).status()).isEqualTo(409);

        // A change of capitals only is the same identity, and not a collision with itself.
        assertThat(correct(market, Map.of("description", "Corner Market")).status()).isEqualTo(200);
    }

    @Test
    @DisplayName("what the bank said, and one side of a transfer, are refused in a sentence")
    void refusals() {
        long checking = account(personal, "Everyday Checking", "checking");
        long savings = account(personal, "Savings", "savings");
        long imported = row(checking, second.plusDays(2), "60.00", "debit", "Fuel", null);
        jdbc.update("UPDATE transaction SET source = 'file_import' WHERE id = ?", imported);
        var bank = correct(imported, Map.of("amount", "61.00"));
        assertThat(bank.status()).isEqualTo(422);
        assertThat(bank.json().get("detail").asText()).isEqualTo("This transaction came from the bank, and it "
            + "stays as the bank said it. Use a note or a category to say more about it.");

        for (var leg : api.postJson("/api/v1/transactions", Map.of("accountId", checking, "transactionDate",
                second.plusDays(7).toString(), "amount", "400.00", "direction", "debit", "description", "To savings",
                "transfer", true, "transferAccountId", savings)).json()) {
            var refused = correct(leg.get("id").asLong(), Map.of("amount", "40.00"));
            assertThat(refused.status()).isEqualTo(422);
            assertThat(refused.json().get("detail").asText()).isEqualTo("This is one side of a two-sided "
                + "transfer. Remove the transfer and enter it again instead.");
        }

        long typed = row(checking, second.plusDays(3), "20.00", "debit", "Lunch", null);
        var zero = correct(typed, Map.of("amount", "0"));
        assertThat(zero.status()).isEqualTo(422);
        assertThat(zero.json().get("detail").asText()).isEqualTo("A transaction needs an amount above zero.");
        assertThat(correct(typed, Map.of("amount", "-5.00")).status()).isEqualTo(422);
        var blank = correct(typed, Map.of("description", "   "));
        assertThat(blank.status()).isEqualTo(422);
        assertThat(blank.json().get("detail").asText()).isEqualTo("A transaction needs a description.");

        assertThat(correct(999_999, Map.of("amount", "5.00")).status()).isEqualTo(404);
        api.delete("/api/v1/transactions/" + typed);
        assertThat(correct(typed, Map.of("amount", "5.00")).status()).isEqualTo(404);

        // Nothing above changed anything.
        assertThat(jdbc.queryForObject("SELECT sum(amount) FROM transaction", BigDecimal.class))
            .isEqualByComparingTo("880.00");
    }

    @Test
    @DisplayName("a split row stays above the sum of its parts")
    void splitFloor() {
        long checking = account(personal, "Everyday Checking", "checking");
        long groceries = category("Groceries", "expense");
        long clothing = category("Clothing", "expense");
        long store = row(checking, second.plusDays(2), "212.40", "debit", "Big store", groceries);
        assertThat(api.putJson("/api/v1/transactions/" + store + "/split", Map.of("parts", java.util.List.of(
            Map.of("categoryId", clothing, "amount", "45.00")))).status()).isEqualTo(200);

        var refused = correct(store, Map.of("amount", "45.00"));
        assertThat(refused.status()).isEqualTo(422);
        assertThat(refused.json().get("detail").asText()).isEqualTo("The parts of this transaction's split add up "
            + "to 45.00, so its amount must be more than that. Change the split first.");

        // One cent more is something left: clothing 45.00, groceries 0.01.
        var done = correct(store, Map.of("amount", "45.01"));
        assertThat(done.status()).as(done.body()).isEqualTo(200);
        assertThat(new BigDecimal(done.json().get("remainder").asText())).isEqualByComparingTo("0.01");
        assertThat(spent(1)).isEqualByComparingTo("45.01");
    }

    @Test
    @DisplayName("a correction that makes two rows identical is a 409 with a sentence, and changes nothing")
    void collision() {
        long checking = account(personal, "Everyday Checking", "checking");
        row(checking, second.plusDays(2), "5.75", "debit", "Coffee", null);
        long other = row(checking, second.plusDays(3), "5.75", "debit", "Coffee", null);

        var refused = correct(other, Map.of("transactionDate", second.plusDays(2).toString()));
        assertThat(refused.status()).isEqualTo(409);
        assertThat(refused.json().get("detail").asText()).isEqualTo("An identical transaction is already recorded "
            + "for that day. If this is a second one, add something to the description that tells them apart.");
        assertThat(jdbc.queryForObject("SELECT transaction_date FROM transaction WHERE id = ?", LocalDate.class, other))
            .isEqualTo(second.plusDays(3));

        // Telling them apart in the same correction is enough.
        assertThat(correct(other, Map.of("transactionDate", second.plusDays(2).toString(),
            "description", "Coffee, second cup")).status()).isEqualTo(200);

        // A deleted row keeps its identity, so the sentence says where the twin is.
        api.delete("/api/v1/transactions/" + other);
        long third = row(checking, second.plusDays(2), "5.75", "debit", "Coffee again", null);
        var hidden = correct(third, Map.of("description", "Coffee, second cup"));
        assertThat(hidden.status()).isEqualTo(409);
        assertThat(hidden.json().get("detail").asText()).isEqualTo("An identical transaction for that day is among "
            + "the deleted ones. Restore that one, or add something to the description that tells them apart.");
        assertThat(description(third)).isEqualTo("Coffee again");
    }
}
