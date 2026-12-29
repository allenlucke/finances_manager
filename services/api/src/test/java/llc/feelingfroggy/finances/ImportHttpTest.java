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

/**
 * The import workflow as the browser drives it: a multipart upload, over HTTP, through the
 * controller.
 *
 * <p>Review finding F3. Every other import test called {@code ImportService} directly, so the
 * request parsing, the status codes and the response shape the screen depends on — unlinked
 * accounts above all — had never been exercised by anything automated. The parser is stubbed;
 * what is under test is everything on this side of it.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("Statement import over HTTP")
class ImportHttpTest extends PostgresIntegrationTest {

    private static final byte[] A_FILE = "Date,Description,Amount\n".getBytes(StandardCharsets.UTF_8);

    @Autowired private JdbcTemplate jdbc;
    @MockitoBean private AiServiceClient aiService;
    // No rules tier here: an unmocked categorizer would add its own note to every import's warnings.
    @MockitoBean private CategorizerClient categorizer;
    @LocalServerPort private int port;

    private ApiClient api;
    private long entityId;
    private long cardId;

    @BeforeEach
    void setUp() {
        cleanDatabase(jdbc);

        api = new ApiClient(port);
        api.primeCsrf();
        api.postJson("/api/v1/setup", Map.of("email", "owner@finances.invalid",
            "displayName", "Owner", "password", "a-long-enough-passphrase"));
        api.login("owner@finances.invalid", "a-long-enough-passphrase");
        entityId = api.get("/api/v1/entities").json().get(0).get("id").asLong();
        cardId = api.postJson("/api/v1/accounts", Map.of("name", "Card",
            "accountType", "CREDIT_CARD", "ledgerEntityId", entityId)).id();
    }

    private static ParsedTransaction row(String date, String amount, String description) {
        return new ParsedTransaction(LocalDate.parse(date), null, description, description,
            new BigDecimal(amount), "debit", null, "parser-key-" + description, false, false,
            null, null, null);
    }

    /** A row from an export that names its own account, as a brokerage history does. */
    private static ParsedTransaction rowFor(String key, String mask, String name, String date,
                                            String amount, String description) {
        return new ParsedTransaction(LocalDate.parse(date), null, description, description,
            new BigDecimal(amount), "debit", null, "parser-key-" + description, false, false,
            mask, key, name);
    }

    private void parserReturns(ParsedTransaction... rows) {
        when(aiService.parseCsv(any(), any(), any()))
            .thenReturn(new ParseResult("generic", List.of(rows), List.of(), null));
    }

    private ApiClient.Response upload(Map<String, String> params) {
        return api.postFile("/api/v1/imports", "file", "statement.csv", A_FILE, params);
    }

    @Test
    @DisplayName("an upload lands its rows, and the same upload again is all duplicates")
    void uploadThenReupload() {
        parserReturns(row("2026-08-14", "84.31", "KROGER"), row("2026-08-15", "4.50", "COFFEE"));

        var first = upload(Map.of("accountId", String.valueOf(cardId)));

        assertThat(first.status()).isEqualTo(201);
        var body = first.json();
        assertThat(body.get("status").asText()).isEqualTo("applied");
        assertThat(body.get("filename").asText()).isEqualTo("statement.csv");
        assertThat(body.get("rowCount").asInt()).isEqualTo(2);
        assertThat(body.get("appliedCount").asInt()).isEqualTo(2);
        assertThat(body.get("duplicateCount").asInt()).isZero();
        assertThat(body.get("unlinkedAccounts")).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM transaction", Integer.class))
            .isEqualTo(2);

        var second = upload(Map.of("accountId", String.valueOf(cardId)));

        assertThat(second.status()).isEqualTo(201);
        assertThat(second.json().get("appliedCount").asInt()).isZero();
        assertThat(second.json().get("duplicateCount").asInt()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM transaction", Integer.class))
            .isEqualTo(2);

        // Both attempts are on record, in the order the screen lists them.
        var history = api.get("/api/v1/imports").json();
        assertThat(history).hasSize(2);
    }

    @Test
    @DisplayName("a PDF is read by its own parser, and its warnings stay with the import")
    void aPdfIsReadAndItsWarningsAreKept() {
        String verdict = "Checked: $500.00 owed at the start plus 1 row comes to $584.31 owed at the end, "
            + "so every row was read.";
        when(aiService.parsePdf(any(), any(), any())).thenReturn(new ParseResult("pdf",
            List.of(row("2026-08-14", "84.31", "MAPLE STREET GROCERY")), List.of(verdict),
            new ParseResult.StatementSummary(LocalDate.parse("2026-08-01"), LocalDate.parse("2026-08-31"),
                new BigDecimal("-500.00"), new BigDecimal("-584.31"))));
        byte[] pdf = "%PDF-1.4\n".getBytes(StandardCharsets.UTF_8);

        // Named with no extension: the first bytes decide.
        var response = api.postFile("/api/v1/imports", "file", "statement", pdf,
            Map.of("accountId", String.valueOf(cardId)));

        assertThat(response.status()).isEqualTo(201);
        assertThat(response.json().get("appliedCount").asInt()).isEqualTo(1);
        assertThat(response.json().get("warnings")).hasSize(1);
        assertThat(response.json().get("warnings").get(0).asText()).isEqualTo(verdict);
        assertThat(jdbc.queryForObject("SELECT warnings FROM import_batch", String.class)).isEqualTo(verdict);
        assertThat(jdbc.queryForObject("SELECT source_format FROM import_batch", String.class)).isEqualTo("pdf");
        assertThat(jdbc.queryForObject("SELECT difference FROM v_statement_reconciliation", BigDecimal.class))
            .isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("a PDF over a month already here says which rows may be doubled")
    void aPdfOverAMonthAlreadyHereSaysSo() {
        parserReturns(row("2026-08-14", "84.31", "MAPLE ST GROC 0001"));
        upload(Map.of("accountId", String.valueOf(cardId)));
        when(aiService.parsePdf(any(), any(), any())).thenReturn(new ParseResult("pdf",
            List.of(row("2026-08-14", "84.31", "MAPLE STREET GROCERY"), row("2026-08-15", "4.50", "COFFEE"),
                row("2026-08-15", "4.50", "COFFEE")),
            List.of("Checked."), null));

        var response = api.postFile("/api/v1/imports", "file", "august.pdf",
            "%PDF-1.4\n".getBytes(StandardCharsets.UTF_8), Map.of("accountId", String.valueOf(cardId)));

        // Added all the same: two purchases can share a day and an amount.
        assertThat(response.json().get("appliedCount").asInt()).isEqualTo(3);
        assertThat(response.json().get("warnings").get(1).asText())
            .startsWith("1 row was added with the same date and amount as one already here");
    }

    @Test
    @DisplayName("a month's PDF after a longer file moves the checkpoint's start with its opening balance")
    void theCheckpointsStartMovesWithItsOpeningBalance() {
        var end = LocalDate.parse("2026-08-31");
        when(aiService.parseCsv(any(), any(), any())).thenReturn(new ParseResult("cacu",
            List.of(row("2026-07-10", "100.00", "JULY"), row("2026-08-14", "84.31", "AUGUST")), List.of(),
            new ParseResult.StatementSummary(LocalDate.parse("2026-07-01"), end, new BigDecimal("-400.00"),
                new BigDecimal("-584.31"))));
        upload(Map.of("accountId", String.valueOf(cardId)));
        when(aiService.parsePdf(any(), any(), any())).thenReturn(new ParseResult("pdf",
            List.of(row("2026-08-14", "84.31", "AUGUST")), List.of("Checked."),
            new ParseResult.StatementSummary(LocalDate.parse("2026-08-01"), end, new BigDecimal("-500.00"),
                new BigDecimal("-584.31"))));

        var response = api.postFile("/api/v1/imports", "file", "august.pdf",
            "%PDF-1.4\n".getBytes(StandardCharsets.UTF_8), Map.of("accountId", String.valueOf(cardId)));

        assertThat(response.json().get("warnings").toString()).contains("now starts on");
        assertThat(jdbc.queryForObject("SELECT difference FROM v_statement_reconciliation", BigDecimal.class))
            .isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("a file that names an account this system lacks reports it, so the screen can create it")
    void unlinkedAccountsAreReportedThenResolvedByCreatingThem() {
        parserReturns(
            rowFor("key-1", "8901", "Cashback Free Checking", "2026-08-14", "84.31", "KROGER"),
            rowFor("key-1", "8901", "Cashback Free Checking", "2026-08-15", "4.50", "COFFEE"));

        // No accountId: the file says where its rows belong.
        var first = upload(Map.of());

        assertThat(first.status()).isEqualTo(201);
        var unlinked = first.json().get("unlinkedAccounts");
        assertThat(unlinked).hasSize(1);
        assertThat(unlinked.get(0).get("key").asText()).isEqualTo("key-1");
        assertThat(unlinked.get(0).get("mask").asText()).isEqualTo("8901");
        assertThat(unlinked.get(0).get("name").asText()).isEqualTo("Cashback Free Checking");
        assertThat(unlinked.get(0).get("transactionCount").asInt()).isEqualTo(2);
        // Nothing was filed against a guessed account.
        assertThat(first.json().get("appliedCount").asInt()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM transaction", Integer.class)).isZero();

        // What the screen's create-and-retry does: create the account with the file's own link,
        // then send the same file again.
        var created = api.postJson("/api/v1/accounts", Map.of("name", "Cashback Free Checking",
            "accountType", "CHECKING", "ledgerEntityId", entityId, "mask", "8901",
            "externalId", "key-1"));
        assertThat(created.status()).isEqualTo(201);

        var retry = upload(Map.of());

        assertThat(retry.status()).isEqualTo(201);
        assertThat(retry.json().get("unlinkedAccounts")).isEmpty();
        assertThat(retry.json().get("appliedCount").asInt()).isEqualTo(2);
        assertThat(jdbc.queryForObject(
            "SELECT count(*) FROM transaction WHERE account_id = ?", Integer.class, created.id()))
            .isEqualTo(2);
    }

    @Test
    @DisplayName("a file that names no account, uploaded with none chosen, is refused with a reason")
    void anonymousFileWithNoAccountIsRefused() {
        parserReturns(row("2026-08-14", "84.31", "KROGER"));

        var response = upload(Map.of());

        assertThat(response.status()).isEqualTo(422);
        assertThat(response.body()).contains("does not name an account");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM transaction", Integer.class)).isZero();
        // The batch is on record as failed, with the reason — in its own transaction, so the
        // refusal did not erase the evidence of itself.
        var batch = api.get("/api/v1/imports").json().get(0);
        assertThat(batch.get("status").asText()).isEqualTo("failed");
        assertThat(batch.get("error").asText()).contains("does not name an account");
    }

    @Test
    @DisplayName("a parser rejection is a 422 with the parser's sentence, and a failed batch")
    void parserRejectionIsAnOutcomeNotAFault() {
        when(aiService.parseCsv(any(), any(), any()))
            .thenThrow(new AiServiceClient.AiServiceException("The columns of this CSV are not ones that can be read here."));

        var response = upload(Map.of("accountId", String.valueOf(cardId)));

        assertThat(response.status()).isEqualTo(422);
        assertThat(response.body()).contains("The columns of this CSV are not ones that can be read here.");
        var batch = api.get("/api/v1/imports").json().get(0);
        assertThat(batch.get("status").asText()).isEqualTo("failed");
    }

    @Test
    @DisplayName("what the parser could not read reaches the response and the history")
    void parserWarningsReachThePerson() {
        // Review 2026-09-11 J1: these were counted into a log line and dropped, so a file that
        // lost rows to a bad date looked exactly like one that did not.
        when(aiService.parseCsv(any(), any(), any())).thenReturn(new ParseResult("generic",
            List.of(row("2026-08-14", "84.31", "KROGER")),
            List.of("line 3: 'nope' cannot be read as a date. Dates here are month/day/year, like 03/25/2026. This row was left out."), null));

        var response = upload(Map.of("accountId", String.valueOf(cardId)));

        assertThat(response.status()).isEqualTo(201);
        assertThat(response.json().get("warnings")).hasSize(1);
        assertThat(response.json().get("warnings").get(0).asText()).contains("line 3");
        var history = api.get("/api/v1/imports").json().get(0);
        assertThat(history.get("warnings").get(0).asText()).contains("line 3");
    }

    @Test
    @DisplayName("a reconciliation row says it summed the whole history when it had no opening balance")
    void reconciliationSaysWhenItSummedTheWholeHistory() {
        when(aiService.parseCsv(any(), any(), any())).thenReturn(new ParseResult("cacu",
            List.of(row("2026-08-14", "84.31", "KROGER")), List.of(),
            new ParseResult.StatementSummary(LocalDate.parse("2026-08-01"),
                LocalDate.parse("2026-08-31"), new BigDecimal("-84.31"))));
        upload(Map.of("accountId", String.valueOf(cardId)));

        var rows = api.get("/api/v1/reports/reconciliation").json();

        assertThat(rows).hasSize(1);
        // The view has said this since the opening-balance work; the endpoint did not pass it
        // on, so the dashboard's "summed from the beginning" qualifier could never render.
        assertThat(rows.get(0).get("baseline").asText()).isEqualTo("full_history");
        assertThat(new BigDecimal(rows.get(0).get("difference").asText())).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("a reconciliation row says it started from the statement's own opening balance")
    void reconciliationSaysWhenItUsedTheOpeningBalance() {
        when(aiService.parseCsv(any(), any(), any())).thenReturn(new ParseResult("cacu",
            List.of(row("2026-08-14", "84.31", "KROGER")), List.of(),
            new ParseResult.StatementSummary(LocalDate.parse("2026-08-01"),
                LocalDate.parse("2026-08-31"), new BigDecimal("100.00"), new BigDecimal("15.69"))));
        upload(Map.of("accountId", String.valueOf(cardId)));

        var rows = api.get("/api/v1/reports/reconciliation").json();

        assertThat(rows.get(0).get("baseline").asText()).isEqualTo("opening_balance");
        assertThat(new BigDecimal(rows.get(0).get("difference").asText())).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("an unknown account id is a 400, not a guess")
    void unknownAccountIsRefused() {
        parserReturns(row("2026-08-14", "84.31", "KROGER"));

        var response = upload(Map.of("accountId", "999999"));

        assertThat(response.status()).isEqualTo(400);
    }

    @Test
    @DisplayName("an empty upload is refused before the parser is called")
    void emptyFileIsRefused() {
        var response = api.postFile("/api/v1/imports", "file", "empty.csv", new byte[0],
            Map.of("accountId", String.valueOf(cardId)));

        assertThat(response.status()).isEqualTo(400);
        assertThat(api.get("/api/v1/imports").json()).isEmpty();
    }

    // ---------- a file for another account ----------

    /** A file whose rows are {@code rows} and which says it is for an account ending in {@code mask}. */
    private static ParseResult stating(String mask, ParsedTransaction... rows) {
        return new ParseResult("made up", List.of(rows), List.of(), null, List.of(), List.of(), mask, null);
    }

    private ApiClient.Response uploadTo(long account, String filename) {
        byte[] content = filename.endsWith(".pdf") ? "%PDF-1.4\n".getBytes(StandardCharsets.UTF_8) : A_FILE;
        return api.postFile("/api/v1/imports", "file", filename, content, Map.of("accountId", String.valueOf(account)));
    }

    private int rowsKept() {
        return jdbc.queryForObject("SELECT count(*) FROM transaction", Integer.class);
    }

    @Test
    @DisplayName("a file that says it is for another account is refused, naming both last fours, in every format")
    void aFileForAnotherAccount() {
        long checking = api.postJson("/api/v1/accounts", Map.of("name", "Everyday checking",
            "accountType", "CHECKING", "ledgerEntityId", entityId, "mask", "1234")).id();
        var theirs = stating("5678", row("2026-08-14", "84.31", "KROGER"));
        when(aiService.parsePdf(any(), any(), any())).thenReturn(theirs);
        when(aiService.parseOfx(any(), any(), any())).thenReturn(theirs);
        when(aiService.parseCsv(any(), any(), any())).thenReturn(
            stating("5678", rowFor("key-5678", "5678", "Savings", "2026-08-14", "84.31", "KROGER")));

        for (String name : List.of("august.pdf", "august.ofx", "august.qfx", "august.csv")) {
            var refused = uploadTo(checking, name);
            assertThat(refused.status()).as(name).isEqualTo(422);
            assertThat(refused.json().get("detail").asText()).isEqualTo("This file says it is for an account ending in"
                + " 5678, and Everyday checking ends in 1234. Nothing was imported. Choose the account it belongs to,"
                + " correct the last four on the Accounts screen, or, if this account used to end in 5678, add that as"
                + " an earlier number on the Accounts screen.");
        }

        assertThat(rowsKept()).isZero();
        // On record as well as on screen.
        var history = api.get("/api/v1/imports").json();
        assertThat(history).hasSize(4);
        assertThat(history.get(0).get("status").asText()).isEqualTo("failed");
        assertThat(history.get(0).get("error").asText()).contains("5678").contains("1234");
    }

    @Test
    @DisplayName("a file is imported when the last fours agree, or either side does not say")
    void nothingToRefuse() {
        long checking = api.postJson("/api/v1/accounts", Map.of("name", "Everyday checking",
            "accountType", "CHECKING", "ledgerEntityId", entityId, "mask", "1234")).id();

        when(aiService.parsePdf(any(), any(), any())).thenReturn(stating("1234", row("2026-08-14", "1.00", "ONE")));
        assertThat(uploadTo(checking, "same.pdf").status()).isEqualTo(201);
        when(aiService.parsePdf(any(), any(), any())).thenReturn(stating(null, row("2026-08-14", "2.00", "TWO")));
        assertThat(uploadTo(checking, "silent.pdf").status()).isEqualTo(201);
        // The card has no last four on record, so nothing is known to differ.
        when(aiService.parsePdf(any(), any(), any())).thenReturn(stating("5678", row("2026-08-14", "3.00", "THREE")));
        assertThat(uploadTo(cardId, "unknown.pdf").status()).isEqualTo(201);

        assertThat(rowsKept()).isEqualTo(3);
    }

    @Test
    @DisplayName("an account already linked to the file's own number is that account, whatever its last four say")
    void aLinkOutranksTheLastFour() {
        long savings = api.postJson("/api/v1/accounts", Map.of("name", "Savings", "accountType", "SAVINGS",
            "ledgerEntityId", entityId, "mask", "9999", "externalId", "key-5678")).id();
        when(aiService.parseCsv(any(), any(), any())).thenReturn(
            stating("5678", rowFor("key-5678", "5678", "Savings", "2026-08-14", "84.31", "KROGER")));

        assertThat(uploadTo(savings, "august.csv").status()).isEqualTo(201);
        assertThat(rowsKept()).isEqualTo(1);
    }

    private String refusedChange(long account, Map<String, Object> change) {
        var r = api.putJson("/api/v1/accounts/" + account, change);
        assertThat(r.status()).as(r.body()).isEqualTo(422);
        return r.json().get("detail").asText();
    }

    @Test
    @DisplayName("a replaced card keeps its old number: said, listed with who and when, used by the import, and taken off again")
    void anEarlierNumber() {
        long card = api.postJson("/api/v1/accounts", Map.of("name", "Travel card",
            "accountType", "CREDIT_CARD", "ledgerEntityId", entityId, "mask", "1234")).id();
        when(aiService.parsePdf(any(), any(), any())).thenReturn(stating("5678", row("2026-08-14", "84.31", "KROGER")));
        assertThat(uploadTo(card, "old.pdf").status()).isEqualTo(422);

        var said = api.putJson("/api/v1/accounts/" + card, Map.of("addFormerMask",
            Map.of("mask", "5678", "note", "replaced as lost"), "saidBy", "assistant"));
        assertThat(said.status()).as(said.body()).isEqualTo(200);
        var former = said.json().get("formerMasks");
        assertThat(former).hasSize(1);
        assertThat(former.get(0).get("mask").asText()).isEqualTo("5678");
        assertThat(former.get(0).get("note").asText()).isEqualTo("replaced as lost");
        assertThat(former.get(0).get("saidBy").asText()).isEqualTo("assistant");
        assertThat(former.get(0).get("saidAt").asText()).isNotBlank();
        assertThat(said.json().get("mask").asText()).isEqualTo("1234");

        var imported = uploadTo(card, "old.pdf");
        assertThat(imported.status()).as(imported.body()).isEqualTo(201);
        assertThat(imported.json().get("warnings")).extracting(w -> w.asText()).contains(
            "This file names the earlier number 5678, which you said this account used to have.");

        // Another change leaves it alone, and the list has it.
        api.putJson("/api/v1/accounts/" + card, Map.of("name", "Trip card"));
        for (var account : api.get("/api/v1/accounts").json()) {
            assertThat(account.get("formerMasks")).hasSize(account.get("id").asLong() == card ? 1 : 0);
        }

        var off = api.putJson("/api/v1/accounts/" + card, Map.of("removeFormerMasks", List.of("5678")));
        assertThat(off.json().get("formerMasks")).isEmpty();
        assertThat(uploadTo(card, "old.pdf").status()).isEqualTo(422);
        // Ended, and still on record.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM account_former_mask WHERE undone_at IS NOT NULL",
            Integer.class)).isEqualTo(1);
        assertThat(refusedChange(card, Map.of("removeFormerMasks", List.of("5678"))))
            .isEqualTo("5678 is not an earlier number of Trip card.");
    }

    @Test
    @DisplayName("one number belongs to one account, from whichever end it is said")
    void oneNumberOneAccount() {
        long card = api.postJson("/api/v1/accounts", Map.of("name", "Travel card",
            "accountType", "CREDIT_CARD", "ledgerEntityId", entityId, "mask", "1234")).id();
        long other = api.postJson("/api/v1/accounts", Map.of("name", "Store card",
            "accountType", "CREDIT_CARD", "ledgerEntityId", entityId, "mask", "4321")).id();

        assertThat(refusedChange(card, Map.of("addFormerMask", Map.of("mask", "4321"))))
            .isEqualTo("Store card ends in 4321, so that cannot be an earlier number of Travel card as well.");
        assertThat(refusedChange(card, Map.of("addFormerMask", Map.of("mask", "1234"))))
            .isEqualTo("Travel card ends in 1234 now, so that is not an earlier number of it.");
        for (String wrong : List.of("56789", "56a8", "x")) {
            assertThat(refusedChange(card, Map.of("addFormerMask", Map.of("mask", wrong))))
                .isEqualTo("An earlier number is the last four digits it ended in, and nothing else.");
        }

        // Replaced today: the new number and the old one in one change.
        assertThat(api.putJson("/api/v1/accounts/" + card, Map.of("mask", "9876", "addFormerMask",
            Map.of("mask", "1234"))).status()).isEqualTo(200);
        assertThat(refusedChange(card, Map.of("addFormerMask", Map.of("mask", "1234"))))
            .isEqualTo("1234 is already an earlier number of Travel card.");
        assertThat(refusedChange(other, Map.of("addFormerMask", Map.of("mask", "1234"))))
            .isEqualTo("1234 is already an earlier number of Travel card, so it cannot be one of Store card as well.");

        // And no account can be given it as its number now, new or not. A refusal changes nothing.
        String taken = "1234 is an earlier number of Travel card, so %s cannot end in it. If they are the same account,"
            + " choose Travel card when you import the file. If not, take it off Travel card first.";
        assertThat(refusedChange(other, Map.of("mask", "1234", "name", "Shop card"))).isEqualTo(taken.formatted("Shop card"));
        var created = api.postJson("/api/v1/accounts", Map.of("name", "New card", "accountType", "CREDIT_CARD",
            "ledgerEntityId", entityId, "mask", "1234"));
        assertThat(created.status()).isEqualTo(422);
        assertThat(created.json().get("detail").asText()).isEqualTo(taken.formatted("New card"));
        assertThat(refusedChange(card, Map.of("mask", "1234")))
            .isEqualTo("1234 is on record as an earlier number of Travel card. Take it off there first.");
        assertThat(api.get("/api/v1/accounts/" + other).json().get("name").asText()).isEqualTo("Store card");

        // Taken off in the same change, it can be the number again.
        var back = api.putJson("/api/v1/accounts/" + card, Map.of("mask", "1234", "removeFormerMasks", List.of("1234")));
        assertThat(back.status()).as(back.body()).isEqualTo(200);
        assertThat(back.json().get("mask").asText()).isEqualTo("1234");
        assertThat(back.json().get("formerMasks")).isEmpty();
    }
}
