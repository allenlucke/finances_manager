package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import llc.feelingfroggy.finances.service.Notifier;
import llc.feelingfroggy.finances.support.ApiClient;
import llc.feelingfroggy.finances.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * Statements that differ from the ledger only because a purchase is dated the other side of a closing day
 * are one sentence, and one that nothing explains is still on the list by itself.
 *
 * <p>Statement n of a card runs a calendar month of 2024, January first. The ledger is empty but where a
 * test says otherwise, so a statement differs by exactly what it moved.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("Statements that differ only by dates")
class StatementMatchTest extends PostgresIntegrationTest {

    @Autowired private JdbcTemplate jdbc;
    /** Not used here. It is what the digest's tests mock, so this shares their context. */
    @MockitoBean private Notifier notifier;
    @LocalServerPort private int port;

    private ApiClient api;
    private long card;

    @BeforeEach
    void setUp() {
        cleanDatabase(jdbc);
        api = new ApiClient(port);
        api.primeCsrf();
        api.postJson("/api/v1/setup", Map.of("email", "owner@finances.invalid",
            "displayName", "Owner", "password", "a-long-enough-passphrase"));
        api.login("owner@finances.invalid", "a-long-enough-passphrase");
        card = account("Blue card", "credit_card");
    }

    private long account(String name, String type) {
        long entity = api.get("/api/v1/entities").json().get(0).get("id").asLong();
        return api.postJson("/api/v1/accounts", Map.of("ledgerEntityId", entity, "name", name,
            "accountType", type)).json().get("id").asLong();
    }

    private void statement(long account, LocalDate start, LocalDate end, String opening, String closing) {
        jdbc.update("""
            INSERT INTO statement (user_id, account_id, period_start, period_end, opening_balance, closing_balance)
            VALUES ((SELECT id FROM app_user LIMIT 1), ?, ?, ?, ?, ?)
            """, account, start, end, new BigDecimal(opening), new BigDecimal(closing));
    }

    /** One statement a month from January 2024, each off by the figure given; null leaves the month out. */
    private void months(long account, String... differences) {
        for (int i = 0; i < differences.length; i++) {
            if (differences[i] != null) {
                LocalDate start = LocalDate.of(2024, 1, 1).plusMonths(i);
                statement(account, start, start.plusMonths(1).minusDays(1), "0", differences[i]);
            }
        }
    }

    private List<String> texts(String path, String severity) {
        var texts = new ArrayList<String>();
        api.get(path).json().forEach(i -> {
            if ("reconciliation".equals(i.get("kind").asText()) && severity.equals(i.get("severity").asText())) {
                texts.add(i.get("text").asText());
            }
        });
        return texts;
    }

    private List<String> high() {
        return texts("/api/v1/digest/preview", "high");
    }

    private List<String> low() {
        return texts("/api/v1/digest/preview", "low");
    }

    private static final String TWO = "Blue card: 2 statements differ from the ledger only by purchases dated "
        + "either side of a closing day, Jan 2024 to Feb 2024. Together they come to nothing.";

    @Test
    @DisplayName("(a) +a then -a is one sentence, and the dashboard's rows say the same one")
    void aPairCancels() {
        months(card, "171.90", "-171.90");

        assertThat(high()).isEmpty();
        assertThat(low()).containsExactly(TWO);
        var rows = api.get("/api/v1/reports/reconciliation").json();
        assertThat(rows).extracting(r -> r.get("datedNote").asText()).containsExactly(TWO, TWO);
        // Each still differs and still says by how much, and neither is called reconciled.
        assertThat(rows).extracting(r -> r.get("difference").decimalValue().stripTrailingZeros().toPlainString())
            .containsExactly("-171.9", "171.9");
        assertThat(rows).extracting(r -> r.get("reconciled").asBoolean()).containsOnly(false);
    }

    @Test
    @DisplayName("(b) +a, +b and -(a+b) cancel together; twelve in a row do, and thirteen do not")
    void aLongerRunCancels() {
        months(card, "42.10", "20.05", "-62.15");
        assertThat(high()).isEmpty();
        assertThat(low()).containsExactly(TWO.replace("2 statements", "3 statements").replace("Feb", "Mar"));

        long twelve = account("Twelve card", "credit_card");
        months(twelve, "1", "1", "1", "1", "1", "1", "1", "1", "1", "1", "1", "-11");
        long thirteen = account("Thirteen card", "credit_card");
        months(thirteen, "1", "1", "1", "1", "1", "1", "1", "1", "1", "1", "1", "1", "-12");
        assertThat(low()).hasSize(2);
        assertThat(high()).hasSize(13).allMatch(t -> t.startsWith("Thirteen card: the statement ending "));
    }

    @Test
    @DisplayName("(c) +a alone stays as it was, and so do two that miss by a cent")
    void aloneStays() {
        months(card, "16.00", null, "0", "50.00", "-49.99");
        assertThat(low()).isEmpty();
        assertThat(high()).containsExactly(
            "Blue card: the statement ending May 31, 2024 disagrees with the ledger by -$49.99",
            "Blue card: the statement ending Apr 30, 2024 disagrees with the ledger by $50.00",
            "Blue card: the statement ending Jan 31, 2024 disagrees with the ledger by $16.00");
        assertThat(api.get("/api/v1/reports/reconciliation").json())
            .allMatch(r -> r.get("datedNote").isNull());
    }

    @Test
    @DisplayName("(d) +a, -a, +c leaves only c, and the sentence says how much is left and where")
    void oneIsLeft() {
        months(card, "171.90", "-171.90", "16.00");
        assertThat(high()).containsExactly(
            "Blue card: the statement ending Mar 31, 2024 disagrees with the ledger by $16.00");
        assertThat(low()).containsExactly(TWO
            + " Apart from those, $16.00 is not accounted for, in the statement ending Mar 31, 2024.");
    }

    @Test
    @DisplayName("no statement cancels twice: of +a, -a, +a, -a, +a the last is left")
    void neverTwice() {
        months(card, "5", "-5", "5", "-5", "5");
        assertThat(low()).singleElement().asString().contains("4 statements differ", "Jan 2024 to Apr 2024");
        assertThat(high()).containsExactly(
            "Blue card: the statement ending May 31, 2024 disagrees with the ledger by $5.00");
    }

    @Test
    @DisplayName("several left are each named, and two that are not neighbours are never called nothing")
    void severalLeft() {
        months(card, "9", "-9", "16.00", null, "8.00", null, "-24.00");
        assertThat(low()).containsExactly(TWO + " Apart from those, 3 statements differ and no neighbour explains it: "
            + "ending Mar 31, 2024 ($16.00), May 31, 2024 ($8.00), Jul 31, 2024 (-$24.00).");
        jdbc.update("UPDATE statement SET closing_balance = -20 WHERE closing_balance = -24");
        assertThat(low()).containsExactly(TWO + " Apart from those, $4.00 is not accounted for, in 3 statements: "
            + "ending Mar 31, 2024 ($16.00), May 31, 2024 ($8.00), Jul 31, 2024 (-$20.00).");
    }

    @Test
    @DisplayName("(e) a missing statement breaks a run, and a few quiet days with the balance carried across do not")
    void aGapBreaks() {
        months(card, "171.90", null, "-171.90");
        assertThat(low()).isEmpty();
        assertThat(high()).hasSize(2);

        long quiet = account("Quiet card", "credit_card");
        statement(quiet, LocalDate.of(2024, 1, 1), LocalDate.of(2024, 1, 31), "0", "20");
        statement(quiet, LocalDate.of(2024, 2, 5), LocalDate.of(2024, 2, 29), "20", "0");
        long apart = account("Apart card", "credit_card");
        statement(apart, LocalDate.of(2024, 1, 1), LocalDate.of(2024, 1, 31), "0", "20");
        statement(apart, LocalDate.of(2024, 2, 5), LocalDate.of(2024, 2, 29), "21", "1");
        assertThat(low()).singleElement().asString().startsWith("Quiet card: 2 statements");
        assertThat(high()).filteredOn(t -> t.startsWith("Apart card")).hasSize(2);
    }

    @Test
    @DisplayName("(f) hidden, it stays hidden for more of the same and comes back when more is left over")
    void hiding() {
        months(card, "171.90", "-171.90");
        String key = "reconciliation-dated:" + card;
        assertThat(api.putJson("/api/v1/digest/hidden", Map.of("key", key, "hidden", true)).status()).isLessThan(300);
        assertThat(low()).isEmpty();
        assertThat(texts("/api/v1/digest/hidden", "low")).containsExactly(TWO);

        // Another pair that differs only by dates is the same finding.
        LocalDate march = LocalDate.of(2024, 3, 1);
        statement(card, march, LocalDate.of(2024, 3, 31), "0", "30");
        statement(card, LocalDate.of(2024, 4, 1), LocalDate.of(2024, 4, 30), "0", "-30");
        assertThat(low()).isEmpty();

        // One that nothing explains brings it back, beside its own line.
        statement(card, LocalDate.of(2024, 5, 1), LocalDate.of(2024, 5, 31), "0", "16");
        assertThat(low()).singleElement().asString().contains("4 statements", "Apart from those, $16.00");
        assertThat(high()).hasSize(1);

        // Hidden with $16.00 left, it comes back when the same statement is off by more.
        api.putJson("/api/v1/digest/hidden", Map.of("key", key, "hidden", true));
        assertThat(low()).isEmpty();
        jdbc.update("UPDATE statement SET closing_balance = 15 WHERE closing_balance = 16");
        assertThat(low()).isEmpty();
        jdbc.update("UPDATE statement SET closing_balance = 17 WHERE closing_balance = 15");
        assertThat(low()).hasSize(1);
    }

    @Test
    @DisplayName("a purchase the statement counts in the next period, with a real ledger, on a card and in a checking account")
    void aRealPurchase() {
        // The ledger has $171.90 on Jan 31. The statement ending that day does not, and the next one does.
        buy(card, "2024-01-20", "40.00");
        buy(card, "2024-01-31", "171.90");
        buy(card, "2024-02-10", "10.00");
        statement(card, LocalDate.of(2024, 1, 1), LocalDate.of(2024, 1, 31), "0", "-40.00");
        statement(card, LocalDate.of(2024, 2, 1), LocalDate.of(2024, 2, 29), "-40.00", "-221.90");
        assertThat(high()).isEmpty();
        assertThat(low()).containsExactly(TWO);

        long checking = account("Everyday checking", "checking");
        months(checking, "12", "-12");
        assertThat(low()).contains(TWO.replace("Blue card", "Everyday checking").replace("purchases", "money"));
    }

    @Test
    @DisplayName("a purchase dated before an account's first statement, brought in by that statement's file, is counted with it")
    void beforeTheFirstDay() {
        // The statement begins Jan 1 and lists $16.00 bought Dec 30. $16.00 and $40.00 come to the $56.00 owed.
        long file = jdbc.queryForObject("INSERT INTO import_batch (user_id, source_format, status) "
            + "VALUES ((SELECT id FROM app_user LIMIT 1), 'pdf', 'applied') RETURNING id", Long.class);
        buy(card, "2023-12-30", "16.00");
        buy(card, "2024-01-10", "40.00");
        statement(card, LocalDate.of(2024, 1, 1), LocalDate.of(2024, 1, 31), "0", "-56.00");
        assertThat(high()).as("the row came from no file, so nothing says it is on this statement").hasSize(1);

        jdbc.update("UPDATE transaction SET import_batch_id = ? WHERE transaction_date = '2023-12-30'", file);
        assertThat(high()).as("the statement came from no file").hasSize(1);

        jdbc.update("UPDATE statement SET import_batch_id = ?", file);
        assertThat(high()).isEmpty();
        assertThat(low()).isEmpty();

        // With a statement before it, the row is in that one's days, and the two differ by dates.
        statement(card, LocalDate.of(2023, 12, 1), LocalDate.of(2023, 12, 31), "0", "0");
        assertThat(high()).isEmpty();
        assertThat(low()).containsExactly(TWO.replace("Jan 2024 to Feb 2024", "Dec 2023 to Jan 2024"));
    }

    private void buy(long account, String day, String amount) {
        var made = api.postJson("/api/v1/transactions", Map.of("accountId", account, "transactionDate", day,
            "amount", amount, "direction", "debit", "description", "Garden center " + day));
        assertThat(made.status()).as(made.body()).isEqualTo(201);
    }
}
