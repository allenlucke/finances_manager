package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import llc.feelingfroggy.finances.ai.AiServiceClient;
import llc.feelingfroggy.finances.ai.CategorizerClient;
import llc.feelingfroggy.finances.ai.ParseResult;
import llc.feelingfroggy.finances.ai.ParsedMovement;
import llc.feelingfroggy.finances.ai.ParsedTransaction;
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
import tools.jackson.databind.JsonNode;

/**
 * Importing a history again to keep the shares an earlier import of it did not. The ledger it
 * already made has been worked on since, and none of that may move.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("Keeping what a history says moved")
class MovementImportTest extends PostgresIntegrationTest {

    @Autowired private JdbcTemplate jdbc;
    @MockitoBean private AiServiceClient aiService;
    @MockitoBean private CategorizerClient categorizer;
    @LocalServerPort private int port;

    private ApiClient api;
    private long books;
    private long brokerage;

    @BeforeEach
    void setUp() {
        cleanDatabase(jdbc);
        api = new ApiClient(port);
        api.primeCsrf();
        api.postJson("/api/v1/setup", Map.of("email", "owner@finances.invalid",
            "displayName", "Owner", "password", "a-long-enough-passphrase"));
        api.login("owner@finances.invalid", "a-long-enough-passphrase");
        books = api.get("/api/v1/entities").json().get(0).get("id").asLong();
        brokerage = api.postJson("/api/v1/accounts", Map.of("name", "Example brokerage", "accountType", "BROKERAGE",
            "ledgerEntityId", books, "mask", "0001", "externalId", "key-1")).id();
    }

    private static ParsedTransaction row(String day, String amount, String direction, boolean transfer, String what) {
        return new ParsedTransaction(LocalDate.parse(day), LocalDate.parse(day).plusDays(1), what, what,
            new BigDecimal(amount), direction, null, "unread", transfer, false, "0001", "key-1", "Example");
    }

    private static ParsedMovement move(String day, String kind, String symbol, String quantity, String cash, String what) {
        return move(day, kind, symbol, quantity, cash, what, true, "key-1");
    }

    private static ParsedMovement move(String day, String kind, String symbol, String quantity, String cash,
                                       String what, boolean readable, String key) {
        return new ParsedMovement(LocalDate.parse(day), what, symbol, symbol == null ? null : "MADE UP CORP",
            new BigDecimal(quantity), new BigDecimal(cash), kind, readable, "0001", key, null, "Example");
    }

    private static final List<ParsedTransaction> LEDGER = List.of(
        row("2025-06-02", "1000", "credit", true, "ELECTRONIC FUNDS TRANSFER RECEIVED"),
        row("2025-06-03", "500", "debit", true, "YOU BOUGHT MADE UP CORP (ZZTEST)"),
        // Two alike on one day are two, here as in the ledger.
        row("2025-06-04", "100", "debit", true, "YOU BOUGHT MADE UP CORP (ZZTEST)"),
        row("2025-06-04", "100", "debit", true, "YOU BOUGHT MADE UP CORP (ZZTEST)"),
        row("2025-06-16", "5", "credit", false, "DIVIDEND RECEIVED MADE UP CORP (ZZTEST)"));

    private static final List<ParsedMovement> MOVED = List.of(
        move("2025-06-02", "cash", null, "0", "1000", "ELECTRONIC FUNDS TRANSFER RECEIVED"),
        move("2025-06-03", "trade", "ZZTEST", "50", "-500", "YOU BOUGHT MADE UP CORP (ZZTEST)"),
        move("2025-06-04", "trade", "ZZTEST", "10", "-100", "YOU BOUGHT MADE UP CORP (ZZTEST)"),
        move("2025-06-04", "trade", "ZZTEST", "10", "-100", "YOU BOUGHT MADE UP CORP (ZZTEST)"),
        move("2025-06-11", "split", "ZZTEST", "630", "0", "DISTRIBUTION MADE UP CORP (ZZTEST)"),
        move("2025-06-16", "cash", null, "0", "5", "DIVIDEND RECEIVED MADE UP CORP (ZZTEST)"));

    private JsonNode importFile(List<ParsedTransaction> rows, List<ParsedMovement> moved) {
        when(aiService.parseCsv(any(), any(), any())).thenReturn(
            new ParseResult("fidelity_history", rows, List.of(), null, List.of(), moved));
        var r = api.postFile("/api/v1/imports", "file", "history.csv", "x".getBytes(StandardCharsets.UTF_8), Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return r.json();
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    /** Every column of every row, so nothing about the ledger can change unseen. */
    private List<String> everything(String table) {
        return jdbc.queryForList("SELECT to_jsonb(t)::text FROM " + table + " t ORDER BY t.id", String.class);
    }

    @Test
    @DisplayName("the same file again adds each movement once and leaves the ledger as it was, and a third adds nothing")
    void theSameFileAgain() {
        // As it was imported before shares were kept, and then worked on by hand.
        assertThat(importFile(LEDGER, List.of()).get("appliedCount").asInt()).isEqualTo(5);
        assertThat(count("security_movement")).isZero();
        Long dividend = jdbc.queryForObject("SELECT id FROM transaction WHERE amount = 5", Long.class);
        Long bought = jdbc.queryForObject("SELECT id FROM transaction WHERE amount = 500", Long.class);
        long income = api.postJson("/api/v1/categories", Map.of("name", "Dividends", "kind", "INCOME",
            "ledgerEntityId", books)).id();
        jdbc.update("UPDATE transaction SET category_id = ?, note = 'checked by hand' WHERE id = ?", income, dividend);
        jdbc.update("UPDATE transaction SET deleted_at = now() WHERE id = ?", bought);
        var ledger = everything("transaction");
        String balances = api.get("/api/v1/accounts").body();
        String netWorth = api.get("/api/v1/reports/net-worth").body();

        var second = importFile(LEDGER, MOVED);

        assertThat(second.get("appliedCount").asInt()).isZero();
        assertThat(second.get("duplicateCount").asInt()).isEqualTo(5);
        assertThat(second.get("warnings")).extracting(JsonNode::asText).containsExactly(
            "Kept 6 movements of shares and cash, to work out what these accounts held on past days.");
        assertThat(everything("transaction")).isEqualTo(ledger);
        assertThat(api.get("/api/v1/accounts").body()).isEqualTo(balances);
        assertThat(api.get("/api/v1/reports/net-worth").body()).isEqualTo(netWorth);
        assertThat(count("security_movement")).isEqualTo(6);
        assertThat(jdbc.queryForObject("SELECT SUM(quantity) FROM security_movement", BigDecimal.class))
            .isEqualByComparingTo("700");
        // Nothing is suggested, held or watched because a history named a symbol.
        assertThat(count("categorization") + count("holding") + count("watchlist")).isZero();
        var moved = everything("security_movement");

        var third = importFile(LEDGER, MOVED);

        assertThat(third.get("appliedCount").asInt()).isZero();
        assertThat(third.get("warnings")).isEmpty();
        assertThat(everything("security_movement")).isEqualTo(moved);
        assertThat(everything("transaction")).isEqualTo(ledger);
        assertThat(count("security")).isEqualTo(1);
    }

    @Test
    @DisplayName("a row kept before its dollar figure was gets it from the same file, once, and nothing else moves")
    void theFigureBesideTheShares() {
        var before = new ParsedMovement(LocalDate.parse("2025-06-05"), "CONTRIBUTION", null, "MU GROWTH FD",
            BigDecimal.TEN, BigDecimal.ZERO, "in_kind", true, "0001", "key-1", null, "Example");
        var now = new ParsedMovement(LocalDate.parse("2025-06-05"), "CONTRIBUTION", null, "MU GROWTH FD",
            BigDecimal.TEN, BigDecimal.ZERO, "in_kind", true, "0001", "key-1", null, "Example", new BigDecimal("100"));
        importFile(LEDGER, List.of(before));
        var ledger = everything("transaction");

        assertThat(importFile(LEDGER, List.of(now)).get("warnings")).extracting(JsonNode::asText)
            .containsExactly("Filled in what the shares were worth on 1 movement already here.");
        assertThat(jdbc.queryForObject("SELECT stated_value FROM security_movement", BigDecimal.class))
            .isEqualByComparingTo("100");
        assertThat(importFile(LEDGER, List.of(now)).get("warnings")).isEmpty();
        assertThat(everything("transaction")).isEqualTo(ledger);
    }

    @Test
    @DisplayName("a row read at last replaces the hole it left, and one still unreadable stays")
    void readAtLast() {
        String bad = "YOU BOUGHT MADE UP CORP (ZZTEST)";
        var hole = move("2025-06-04", "trade", "ZZTEST", "0", "0", bad, false, "key-1");
        importFile(List.of(), List.of(MOVED.get(1), hole));
        importFile(List.of(), List.of(MOVED.get(1), hole, MOVED.get(2)));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM security_movement WHERE NOT readable", Integer.class))
            .as("this file still has it").isEqualTo(1);

        importFile(List.of(), List.of(MOVED.get(1), MOVED.get(2), MOVED.get(3)));

        assertThat(jdbc.queryForObject("SELECT count(*) FROM security_movement WHERE NOT readable", Integer.class)).isZero();
        assertThat(count("security_movement")).isEqualTo(3);
    }

    @Test
    @DisplayName("a file that moves only shares, in an account not set up here, names the account")
    void anAccountNotSetUp() {
        var body = importFile(List.of(), List.of(
            move("2025-06-11", "split", "ZZTEST", "9", "0", "DISTRIBUTION", true, "key-2")));
        assertThat(count("security_movement")).isZero();
        assertThat(body.get("unlinkedAccounts")).hasSize(1);
        assertThat(body.get("unlinkedAccounts").get(0).get("key").asText()).isEqualTo("key-2");
    }

    // ---------- days no file covers (V30) ----------

    private List<String> importCovering(String first, String last, boolean stated, String... moveDays) {
        var moved = java.util.Arrays.stream(moveDays)
            .map(day -> move(day, "cash", null, "0", "5", "DIVIDEND RECEIVED MADE UP CORP (ZZTEST)")).toList();
        when(aiService.parseCsv(any(), any(), any())).thenReturn(new ParseResult("fidelity_history", List.of(),
            List.of("line 9: something else"), null, List.of(), moved, "0001",
            new ParseResult.Coverage(LocalDate.parse(first), LocalDate.parse(last), stated)));
        var r = api.postFile("/api/v1/imports", "file", "history.csv", "x".getBytes(StandardCharsets.UTF_8), Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return java.util.stream.StreamSupport.stream(r.json().get("warnings").spliterator(), false)
            .map(JsonNode::asText).filter(w -> w.startsWith("No history file")).toList();
    }

    @Test
    @DisplayName("a stretch between two files is named in the import result until a file covers it")
    void aGapBetweenFiles() {
        // Quiet from January to March inside one file, which is not a gap.
        assertThat(importCovering("2025-01-01", "2025-03-31", true, "2025-01-02", "2025-03-30")).isEmpty();
        // Seven days uncovered, April 1 to 7, is let pass.
        assertThat(importCovering("2025-04-08", "2025-04-30", true, "2025-04-10")).isEmpty();
        // Eight, May 1 to 8, is not.
        assertThat(importCovering("2025-05-09", "2025-05-31", true, "2025-05-10")).containsExactly(
            "No history file for Example brokerage covers May 1, 2025 to May 8, 2025. Anything that happened then is"
                + " missing. If you have a history for those days, import it.");
        // With what it takes to answer it beside it, and once answered it is not in the next result.
        var again = api.postFile("/api/v1/imports", "file", "history.csv", "x".getBytes(StandardCharsets.UTF_8), Map.of()).json();
        var gap = again.get("gaps").get(0);
        assertThat(gap.get("note").asText()).isEqualTo(again.get("warnings").get(0).asText());
        assertThat(gap.get("from").asText() + " " + gap.get("to").asText()).isEqualTo("2025-05-01 2025-05-08");
        long said = api.postJson("/api/v1/quiet-stretches", Map.of("accountId", gap.get("accountId").asLong(),
            "from", "2025-05-01", "to", "2025-05-08")).id();
        assertThat(importCovering("2025-01-10", "2025-01-20", true, "2025-01-15")).isEmpty();
        api.delete("/api/v1/quiet-stretches/" + said);
        // A file inside one already here moves nothing, and one across the gap ends it.
        assertThat(importCovering("2025-01-10", "2025-01-20", true, "2025-01-15")).hasSize(1);
        assertThat(importCovering("2025-04-15", "2025-05-15", true, "2025-05-04")).isEmpty();
    }

    @Test
    @DisplayName("files that state no range go by their rows, and the note says it may only have been quiet")
    void aGapBetweenRows() {
        importCovering("2025-01-02", "2025-03-28", false, "2025-01-02", "2025-03-28");

        assertThat(importCovering("2025-04-14", "2025-06-30", false, "2025-04-14")).containsExactly(
            "No history file for Example brokerage covers Mar 29, 2025 to Apr 13, 2025. Those files do not state a"
                + " range, so it may only have been quiet. If you have a history for those days, import it.");
    }
}
