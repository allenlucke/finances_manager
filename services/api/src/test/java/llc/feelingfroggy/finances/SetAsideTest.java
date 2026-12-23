package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;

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
 * A note on a row, and "come back to this" (V19). Setting aside is not deciding: the row stays
 * uncategorized in every total, moves to the end of the queue, and is counted apart.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("Notes and setting a row aside")
class SetAsideTest extends PostgresIntegrationTest {

    @Autowired private JdbcTemplate jdbc;
    @LocalServerPort private int port;

    private ApiClient api;
    private long checking;
    private long savings;
    private long groceries;
    private final LocalDate today = LocalDate.now(ZoneId.of("America/Chicago"));

    @BeforeEach
    void setUp() {
        cleanDatabase(jdbc);
        api = new ApiClient(port);
        api.primeCsrf();
        api.postJson("/api/v1/setup", Map.of("email", "owner@finances.invalid",
            "displayName", "Owner", "password", "a-long-enough-passphrase"));
        api.login("owner@finances.invalid", "a-long-enough-passphrase");
        long personal = api.get("/api/v1/entities").json().get(0).get("id").asLong();
        checking = api.postJson("/api/v1/accounts", Map.of("ledgerEntityId", personal, "name", "Checking",
            "accountType", "checking")).json().get("id").asLong();
        savings = api.postJson("/api/v1/accounts", Map.of("ledgerEntityId", personal, "name", "Savings",
            "accountType", "savings")).json().get("id").asLong();
        groceries = api.postJson("/api/v1/categories", Map.of("name", "Groceries", "kind", "expense"))
            .json().get("id").asLong();
    }

    private long row(LocalDate date, String amount, String description, Long categoryId) {
        var body = new HashMap<String, Object>(Map.of("accountId", checking, "transactionDate", date.toString(),
            "amount", amount, "direction", "debit", "description", description));
        if (categoryId != null) {
            body.put("categoryId", categoryId);
        }
        var r = api.postJson("/api/v1/transactions", body);
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return r.json().get(0).get("id").asLong();
    }

    private String reviewSentence() {
        for (var item : api.get("/api/v1/digest/preview").json()) {
            if ("review".equals(item.get("kind").asText())) {
                return item.get("text").asText();
            }
        }
        return null;
    }

    @Test
    @DisplayName("a set-aside row goes to the end of the queue, is counted apart, and is still uncategorized")
    void setAsideIsNotDeciding() {
        long newest = row(today, "300.00", "Withdrawal", null);
        long older = row(today.minusDays(3), "45.00", "Mystery shop", null);
        row(today.minusDays(5), "20.00", "Market", groceries);
        assertThat(reviewSentence()).isEqualTo("2 transactions need a category");

        var saved = api.putJson("/api/v1/transactions/" + newest + "/note",
            Map.of("note", "  Cash. Asked the credit union for the slip.  ", "setAside", true));
        assertThat(saved.status()).as(saved.body()).isEqualTo(200);
        assertThat(saved.json().get("note").asText()).isEqualTo("Cash. Asked the credit union for the slip.");
        assertThat(saved.json().get("setAside").asBoolean()).isTrue();

        // The newer row was set aside, so the older one now leads.
        var queue = api.get("/api/v1/transactions/review").json().get("content");
        assertThat(queue.size()).isEqualTo(2);
        assertThat(queue.get(0).get("id").asLong()).isEqualTo(older);
        assertThat(queue.get(1).get("id").asLong()).isEqualTo(newest);
        assertThat(queue.get(1).get("note").asText()).startsWith("Cash.");

        assertThat(reviewSentence()).isEqualTo("2 transactions need a category, 1 of them set aside for later");
        // Still in none of the spend figures, and still said so: 300 + 45 out.
        var year = api.get("/api/v1/reports/year?year=" + today.getYear()).json();
        if (today.minusDays(3).getYear() == today.getYear()) {
            assertThat(year.get("uncategorizedCount").asInt()).isEqualTo(2);
        }

        api.putJson("/api/v1/transactions/" + older + "/note", Map.of("setAside", true));
        assertThat(reviewSentence()).isEqualTo("2 transactions need a category, all set aside for later");

        // Leaving the note out leaves it alone; bringing the row back does not erase it.
        var back = api.putJson("/api/v1/transactions/" + newest + "/note", Map.of("setAside", false)).json();
        assertThat(back.get("setAside").asBoolean()).isFalse();
        assertThat(back.get("note").asText()).startsWith("Cash.");
        // The ledger's search reads notes too.
        var found = api.get("/api/v1/transactions?from=" + today.minusDays(10) + "&to=" + today + "&q=credit%20union")
            .json().get("content");
        assertThat(found.size()).isEqualTo(1);
        assertThat(found.get(0).get("id").asLong()).isEqualTo(newest);
    }

    @Test
    @DisplayName("deciding a row ends its being set aside and keeps its note")
    void decidingEndsIt() {
        long cash = row(today, "300.00", "Withdrawal", null);
        long moved = row(today, "500.00", "To savings", null);
        api.putJson("/api/v1/transactions/" + cash + "/note", Map.of("note", "Fence money", "setAside", true));
        api.putJson("/api/v1/transactions/" + moved + "/note", Map.of("setAside", true));

        var categorized = api.putJson("/api/v1/transactions/" + cash + "/category", Map.of("categoryId", groceries)).json();
        assertThat(categorized.get("setAside").asBoolean()).isFalse();
        assertThat(categorized.get("note").asText()).isEqualTo("Fence money");

        var transfer = api.putJson("/api/v1/transactions/" + moved + "/transfer", Map.of("transfer", true)).json();
        assertThat(transfer.get("setAside").asBoolean()).isFalse();
        assertThat(reviewSentence()).isNull();

        // A blank note clears it.
        var cleared = api.putJson("/api/v1/transactions/" + cash + "/note", Map.of("note", " ")).json();
        assertThat(cleared.get("note").isNull()).isTrue();
    }

    @Test
    @DisplayName("a decided row cannot be set aside, and an overlong note is refused, each with its reason")
    void refusals() {
        long bought = row(today, "20.00", "Market", groceries);
        var decided = api.putJson("/api/v1/transactions/" + bought + "/note", Map.of("setAside", true));
        assertThat(decided.status()).isEqualTo(422);
        assertThat(decided.body()).contains("Only a transaction still waiting for a category can be set aside.");

        var both = api.postJson("/api/v1/transactions", Map.of("accountId", checking, "transactionDate", today.toString(),
            "amount", "100.00", "direction", "debit", "description", "To savings", "transfer", true,
            "transferAccountId", savings));
        long leg = both.json().get(0).get("id").asLong();
        assertThat(api.putJson("/api/v1/transactions/" + leg + "/note", Map.of("setAside", true)).status()).isEqualTo(422);
        // A note is fine on anything.
        assertThat(api.putJson("/api/v1/transactions/" + leg + "/note", Map.of("note", "Emergency fund")).status()).isEqualTo(200);

        long waiting = row(today, "9.00", "Mystery", null);
        var tooLong = api.putJson("/api/v1/transactions/" + waiting + "/note", Map.of("note", "x".repeat(501)));
        assertThat(tooLong.status()).isEqualTo(422);
        assertThat(tooLong.body()).contains("at most 500 characters");
        assertThat(api.putJson("/api/v1/transactions/999999/note", Map.of("note", "x")).status()).isEqualTo(404);
    }
}
