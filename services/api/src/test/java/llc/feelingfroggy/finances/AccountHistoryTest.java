package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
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

/** One account's page: every figure here was worked out by hand from the rows above it. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("One account's history")
class AccountHistoryTest extends PostgresIntegrationTest {

    /** Written out here, not borrowed from the code under test: "Dec 29, 2026". */
    private static final DateTimeFormatter SAID = DateTimeFormatter.ofPattern("MMM d, uuuu", Locale.US);

    @Autowired private JdbcTemplate jdbc;
    @LocalServerPort private int port;

    private ApiClient api;
    private long personal;
    private Long user;
    private final LocalDate thisMonth = LocalDate.now(ZoneId.of("America/Chicago")).withDayOfMonth(1);
    private final LocalDate lastMonth = thisMonth.minusMonths(1);
    private final LocalDate threeAgo = thisMonth.minusMonths(3);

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
        user = jdbc.queryForObject("SELECT id FROM app_user", Long.class);
    }

    private long account(String name, String type) {
        return api.postJson("/api/v1/accounts", Map.of("ledgerEntityId", personal, "name", name, "accountType", type))
            .json().get("id").asLong();
    }

    private long row(long account, LocalDate date, String amount, String direction, String description, Long transferTo) {
        var body = new HashMap<String, Object>(Map.of("accountId", account, "transactionDate", date.toString(),
            "amount", amount, "direction", direction, "description", description));
        if (transferTo != null) {
            body.put("transfer", true);
            body.put("transferAccountId", transferTo);
        }
        var r = api.postJson("/api/v1/transactions", body);
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return r.json().get(0).get("id").asLong();
    }

    private void state(long account, String balance, LocalDate asOf) {
        var r = api.postJson("/api/v1/accounts/" + account + "/balance", Map.of("balance", balance, "asOf", asOf.toString()));
        assertThat(r.status()).as(r.body()).isEqualTo(200);
    }

    private Long batch(Long account, String filename, String status, OffsetDateTime completed) {
        return jdbc.queryForObject("""
            INSERT INTO import_batch (user_id, account_id, source_format, original_filename, status, completed_at)
            VALUES (?, ?, 'csv', ?, ?, ?) RETURNING id
            """, Long.class, user, account, filename, status, completed);
    }

    private tools.jackson.databind.JsonNode history(long account) {
        var r = api.get("/api/v1/accounts/" + account + "/history");
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        return r.json();
    }

    private static BigDecimal money(tools.jackson.databind.JsonNode node, String field) {
        return new BigDecimal(node.get(field).asText());
    }

    @Test
    @DisplayName("months count transfers, start at the first row, and mark the one under way")
    void months() {
        long checking = account("Everyday checking", "checking");
        long card = account("Everyday card", "credit_card");
        long other = account("Other checking", "checking");
        row(checking, threeAgo.plusDays(4), "2000.00", "credit", "Pay", null);
        row(checking, threeAgo.plusDays(5), "150.25", "debit", "Power", null);
        row(checking, threeAgo.plusDays(6), "300.00", "debit", "Card payment", card);
        // Nothing two months ago. Last month 2,000 in and 40 out; this month 12.50 out.
        row(checking, lastMonth.plusDays(1), "2000.00", "credit", "Pay", null);
        row(checking, lastMonth.plusDays(2), "40.00", "debit", "Water", null);
        row(checking, thisMonth, "12.50", "debit", "Lunch", null);
        // Somebody else's month: none of it is in this account's figures.
        row(other, lastMonth.plusDays(2), "999.00", "debit", "Elsewhere", null);

        var months = history(checking).get("months");

        assertThat(months).extracting(m -> m.get("month").asText()).containsExactly(thisMonth.toString(),
            lastMonth.toString(), thisMonth.minusMonths(2).toString(), threeAgo.toString());
        assertThat(months).extracting(m -> m.get("complete").asBoolean()).containsExactly(false, true, true, true);
        assertThat(money(months.get(0), "moneyOut")).isEqualByComparingTo("12.50");
        assertThat(money(months.get(1), "moneyIn")).isEqualByComparingTo("2000.00");
        assertThat(money(months.get(1), "moneyOut")).isEqualByComparingTo("40.00");
        assertThat(money(months.get(2), "moneyIn")).isEqualByComparingTo("0");
        // 150.25 of power and 300.00 to the card: the card payment did leave this account.
        assertThat(money(months.get(3), "moneyOut")).isEqualByComparingTo("450.25");
        assertThat(money(months.get(3), "moneyIn")).isEqualByComparingTo("2000.00");
        // The card's own side of it came in there.
        assertThat(money(history(card).get("months").get(3), "moneyIn")).isEqualByComparingTo("300.00");
    }

    @Test
    @DisplayName("the balance is explained by the parts it was made of")
    void basis() {
        long checking = account("Everyday checking", "checking");
        assertThat(history(checking).get("basis").asText()).isEqualTo("Nothing is on record for this account yet.");

        row(checking, lastMonth.plusDays(2), "75.00", "debit", "Before the balance", null);
        assertThat(history(checking).get("basis").asText()).isEqualTo("No balance is on record for this account,"
            + " so this is its 1 transaction. It is right only if the first one is from the day the account opened.");

        LocalDate stated = lastMonth.plusDays(9);
        state(checking, "1200.00", stated);
        String start = "It was $1,200.00 at the end of " + stated.format(SAID) + ", a balance that was typed in. ";
        assertThat(history(checking).get("basis").asText()).isEqualTo(start + "Nothing has moved since.");

        // After it: 100.00 in, 350.50 out, so 250.50 comes off and 949.50 is left.
        row(checking, stated.plusDays(1), "100.00", "credit", "Refund", null);
        row(checking, stated.plusDays(2), "350.50", "debit", "Tires", null);
        assertThat(history(checking).get("basis").asText())
            .isEqualTo(start + "The 2 transactions since then take off $250.50.");
        assertThat(money(api.get("/api/v1/accounts/" + checking).json(), "balance")).isEqualByComparingTo("949.50");

        // Money owed keeps its sign, and a payment brings it nearer zero: -600 and 200 is -400.
        long card = account("Everyday card", "credit_card");
        state(card, "-600.00", stated);
        row(card, stated.plusDays(3), "200.00", "credit", "Payment", null);
        assertThat(history(card).get("basis").asText()).isEqualTo("It was -$600.00 at the end of "
            + stated.format(SAID) + ", a balance that was typed in. The 1 transaction since then adds $200.00.");
        assertThat(money(api.get("/api/v1/accounts/" + card).json(), "balance")).isEqualByComparingTo("-400.00");
    }

    @Test
    @DisplayName("checkpoints and files are listed newest first, each with where it came from")
    void checkpointsAndFiles() {
        long checking = account("Everyday checking", "checking");
        long savings = account("Rainy day", "savings");
        var early = OffsetDateTime.of(2026, 8, 1, 12, 0, 0, 0, ZoneOffset.UTC);
        // One file for two accounts names neither; the rows it left say which it was for.
        Long both = batch(null, "both.csv", "applied", early);
        long a = row(checking, lastMonth, "5.00", "debit", "One", null);
        long b = row(checking, lastMonth, "6.00", "debit", "Two", null);
        long c = row(savings, lastMonth, "7.00", "debit", "Three", null);
        long gone = row(checking, lastMonth, "8.00", "debit", "Removed again", null);
        jdbc.update("UPDATE transaction SET import_batch_id = ? WHERE id IN (?, ?, ?, ?)", both, a, b, c, gone);
        assertThat(api.delete("/api/v1/transactions/" + gone).status()).isLessThan(300);
        // Imported again a week later with nothing new, and once more in a file that failed.
        batch(checking, "again.csv", "applied", early.plusDays(7));
        batch(checking, "broken.csv", "failed", early.plusDays(8));
        jdbc.update("""
            INSERT INTO statement (user_id, account_id, import_batch_id, period_start, period_end, closing_balance)
            VALUES (?, ?, ?, ?, ?, ?)
            """, user, checking, both, threeAgo, threeAgo.plusDays(27), new BigDecimal("500.00"));
        state(checking, "480.00", lastMonth.plusDays(3));

        var history = history(checking);

        var files = history.get("files");
        assertThat(files).extracting(f -> f.get("filename").asText()).containsExactly("again.csv", "both.csv");
        assertThat(files).extracting(f -> f.get("transactions").asInt()).containsExactly(0, 2);
        assertThat(OffsetDateTime.parse(files.get(0).get("at").asText()).toInstant())
            .isEqualTo(early.plusDays(7).toInstant());
        assertThat(history(savings).get("files")).extracting(f -> f.get("transactions").asInt()).containsExactly(1);

        var checkpoints = history.get("checkpoints");
        assertThat(checkpoints).extracting(p -> p.get("source").asText()).containsExactly("manual", "import");
        assertThat(money(checkpoints.get(0), "balance")).isEqualByComparingTo("480.00");
        assertThat(checkpoints.get(0).get("filename").isNull()).isTrue();
        assertThat(checkpoints.get(1).get("asOf").asText()).isEqualTo(threeAgo.plusDays(27).toString());
        assertThat(checkpoints.get(1).get("filename").asText()).isEqualTo("both.csv");
    }

    @Test
    @DisplayName("buying and selling inside an investment account is neither money in nor money out")
    void investments() {
        long brokerage = account("Example brokerage", "brokerage");
        long checking = account("Everyday checking", "checking");
        row(brokerage, lastMonth.plusDays(1), "1000.00", "credit", "Moved in", checking);
        long bought = row(brokerage, lastMonth.plusDays(2), "900.00", "debit", "YOU BOUGHT EXAMPLE FUND", null);
        long wired = row(brokerage, lastMonth.plusDays(3), "60.00", "debit", "WIRE TRANSFER TO BANK", null);
        row(brokerage, lastMonth.plusDays(4), "3.21", "credit", "DIVIDEND RECEIVED", null);
        for (long id : new long[] {bought, wired}) {
            jdbc.update("UPDATE transaction SET is_transfer = true WHERE id = ?", id);
        }
        Long fund = jdbc.queryForObject("INSERT INTO security (user_id, symbol) VALUES (?, 'FUNDA') RETURNING id",
            Long.class, user);
        LocalDate asOf = lastMonth.plusDays(5);
        jdbc.update("""
            INSERT INTO holding (user_id, account_id, security_id, as_of, market_value, import_batch_id)
            VALUES (?, ?, ?, ?, ?, ?)
            """, user, brokerage, fund, asOf, new BigDecimal("950.00"),
            batch(null, "positions.csv", "applied", OffsetDateTime.now(ZoneOffset.UTC)));

        var history = history(brokerage);

        var last = history.get("months").get(1);
        // In: 1,000.00 and a 3.21 dividend. Out: the wire. The 900.00 bought a fund and never left.
        assertThat(money(last, "moneyIn")).isEqualByComparingTo("1003.21");
        assertThat(money(last, "moneyOut")).isEqualByComparingTo("60.00");
        assertThat(history.get("insideCount").asInt()).isEqualTo(1);
        assertThat(history.get("basis").asText()).isEqualTo("What its holdings were worth on " + asOf.format(SAID)
            + ", from the newest positions file. Money moved since then is not in it until the next one.");
        assertThat(history.get("files").get(0).get("holdings").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("an account that is not there is a 404 with a sentence")
    void missing() {
        var r = api.get("/api/v1/accounts/999999/history");
        assertThat(r.status()).isEqualTo(404);
        assertThat(r.body()).contains("There is no such account.");
    }
}
