package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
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
import tools.jackson.databind.JsonNode;

/** What to fetch next: which accounts are due, the sentence that says so, and the prompt. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("What to fetch next")
class RefreshTest extends PostgresIntegrationTest {

    private static final DateTimeFormatter LONG = DateTimeFormatter.ofPattern("MMMM d, uuuu", Locale.US);

    @Autowired private JdbcTemplate jdbc;
    @LocalServerPort private int port;

    private ApiClient api;
    private long personal;
    private final LocalDate today = LocalDate.now(ZoneId.of("America/Chicago"));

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

    private long account(String name, String type, String mask) {
        return api.postJson("/api/v1/accounts", Map.of("ledgerEntityId", personal, "name", name,
            "accountType", type, "mask", mask)).json().get("id").asLong();
    }

    /** A balance stated for the account, recorded as if it had been brought in that many days ago. */
    private void checked(long account, int daysAgo) {
        jdbc.update("""
            INSERT INTO statement (user_id, account_id, period_start, period_end, closing_balance, source, created_at)
            SELECT user_id, id, ?, ?, 100, 'manual', now() - make_interval(days => ?) FROM account WHERE id = ?
            """, today.minusDays(daysAgo), today.minusDays(daysAgo), daysAgo, account);
    }

    private static JsonNode named(JsonNode plan, String name) {
        for (var a : plan.get("accounts")) {
            if (name.equals(a.get("name").asText())) {
                return a;
            }
        }
        throw new AssertionError("No " + name + " in " + plan);
    }

    private String digest() {
        return api.get("/api/v1/digest/preview").json().toString();
    }

    @Test
    @DisplayName("a week for a bank account, a month for a loan, and a house is never asked for")
    void whatIsDue() {
        var empty = api.get("/api/v1/refresh").json();
        assertThat(empty.get("due").asBoolean()).isFalse();
        assertThat(empty.get("prompt").isNull()).isTrue();
        assertThat(empty.get("summary").asText()).isEqualTo("There are no accounts to bring up to date.");

        long checking = account("Everyday Checking", "checking", "1234");
        long card = account("Travel Card", "credit_card", "5678");
        long loan = account("Home Loan", "loan", "9012");
        long broker = account("Brokerage", "brokerage", "3456");
        account("House", "property", "");
        account("Wallet", "checking", "");

        checked(checking, 3);
        checked(card, 6);
        checked(loan, 20);
        checked(broker, 2);
        var fresh = api.get("/api/v1/refresh").json();
        assertThat(fresh.get("due").asBoolean()).isFalse();
        assertThat(fresh.get("summary").asText())
            .isEqualTo("Every account was brought up to date within its week or month.");
        assertThat(fresh.toString()).doesNotContain("House");
        assertThat(named(fresh, "Everyday Checking").get("daysSince").asInt()).isEqualTo(3);
        assertThat(named(fresh, "Home Loan").get("everyDays").asInt()).isEqualTo(30);
        // Nothing was ever brought in for the wallet: it is in the list, and never nags.
        assertThat(named(fresh, "Wallet").get("due").asBoolean()).isFalse();
        assertThat(named(fresh, "Wallet").get("lastChecked").isNull()).isTrue();
        assertThat(digest()).doesNotContain("due for new files");

        // Ten days on for the card: one account due, and "needs a look" says the same sentence.
        jdbc.update("UPDATE statement SET created_at = now() - interval '10 days' WHERE account_id = ?", card);
        var one = api.get("/api/v1/refresh").json();
        assertThat(one.get("due").asBoolean()).isTrue();
        assertThat(one.get("summary").asText()).isEqualTo("1 account is due for new files: Travel Card was "
            + "last brought up to date 10 days ago. The request to paste is ready.");
        assertThat(named(one, "Travel Card").get("due").asBoolean()).isTrue();
        assertThat(named(one, "Everyday Checking").get("due").asBoolean()).isFalse();
        assertThat(digest()).contains("1 account is due for new files: Travel Card was last brought up to date 10 days ago");

        // Twenty days is inside a loan's month; thirty-one is not, and the oldest is the one named.
        jdbc.update("UPDATE statement SET created_at = now() - interval '31 days' WHERE account_id = ?", loan);
        assertThat(api.get("/api/v1/refresh").json().get("summary").asText()).isEqualTo("2 accounts are due for "
            + "new files: Home Loan was last brought up to date 31 days ago. The request to paste is ready.");
    }

    @Test
    @DisplayName("the prompt names each account by its last four, asks from a week before the last check, and says to stay signed in")
    void thePrompt() {
        long checking = account("Everyday Checking", "checking", "1234");
        long loan = account("Home Loan", "loan", "9012");
        long broker = account("Brokerage", "brokerage", "3456");
        account("New Savings", "savings", "7777");
        checked(checking, 10);
        checked(loan, 40);
        checked(broker, 8);

        String prompt = api.get("/api/v1/refresh").json().get("prompt").asText();
        assertThat(prompt).startsWith("Please collect new financial files for me. Today is " + today.format(LONG) + ".");
        assertThat(prompt).contains("STAY SIGNED IN. Do not sign out of any site");
        assertThat(prompt).contains("Do not type passwords, codes or account numbers.");
        assertThat(prompt).contains("Get everything listed for a site in one visit");
        // In name order, numbered. Ten days ago less a week of overlap is seventeen days ago.
        assertThat(prompt).contains("1. Brokerage (ending 3456): download the current positions as a CSV file, and "
            + "the account activity or history from " + today.minusDays(15).format(LONG) + " through today as a CSV file.");
        assertThat(prompt).contains("2. Everyday Checking (ending 1234): download the transactions from "
            + today.minusDays(17).format(LONG) + " through today, as a QFX file if the site offers one and "
            + "otherwise CSV. Also read the current balance and its date.");
        assertThat(prompt).contains("3. Home Loan (ending 9012): read the current principal balance and the "
            + "date it is as of. No file is needed.");
        assertThat(prompt).contains("4. New Savings (ending 7777): download the transactions as far back as the site offers");
        assertThat(prompt).endsWith("and any balance you read with its date.");
        // Nothing but the last four ever identifies an account, and nothing says to sign out as a step.
        assertThat(prompt.toLowerCase(Locale.ROOT).replace("do not sign out", "")).doesNotContain("sign out");
    }
}
