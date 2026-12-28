package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import llc.feelingfroggy.finances.ai.AiServiceClient;
import llc.feelingfroggy.finances.ai.CategorizerClient;
import llc.feelingfroggy.finances.ai.ParsedTransaction;
import llc.feelingfroggy.finances.ai.ParseResult;
import llc.feelingfroggy.finances.domain.Account;
import llc.feelingfroggy.finances.domain.AccountType;
import llc.feelingfroggy.finances.domain.AppUser;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import llc.feelingfroggy.finances.domain.EntityKind;
import llc.feelingfroggy.finances.domain.LedgerEntity;
import llc.feelingfroggy.finances.repo.AccountRepository;
import llc.feelingfroggy.finances.repo.AppUserRepository;
import llc.feelingfroggy.finances.repo.LedgerEntityRepository;
import llc.feelingfroggy.finances.service.FormerMaskService;
import llc.feelingfroggy.finances.service.ImportService;
import llc.feelingfroggy.finances.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * Importing an export that covers several accounts — a brokerage history, where one file holds a
 * joint account and two children's UTMAs.
 *
 * <p>The rule throughout: a row goes to the account it names, or nowhere. Filing brokerage activity
 * against the wrong account is silent and corrupts two balances at once, so an unimported row —
 * visible and fixable — is always the better failure.
 */
@DisplayName("Multi-account import")
class MultiAccountImportTest extends PostgresIntegrationTest {

    @Autowired
    private ImportService imports;

    @Autowired
    private AppUserRepository users;

    @Autowired
    private LedgerEntityRepository entities;

    @Autowired
    private AccountRepository accounts;

    @Autowired
    private FormerMaskService formerMasks;

    @Autowired
    private JdbcTemplate jdbc;

    @MockitoBean private CategorizerClient categorizer;
    @MockitoBean
    private AiServiceClient aiService;

    private Long userId;
    private LedgerEntity personal;

    @BeforeEach
    void seed() {
        cleanDatabase(jdbc);

        userId = users.save(new AppUser("owner@finances.invalid", "Owner", "x")).getId();
        personal = entities.save(new LedgerEntity(userId, "Personal", EntityKind.PERSONAL));
    }

    private Account account(String name, String mask) {
        var created = new Account(userId, personal, name, AccountType.BROKERAGE);
        created.setMask(mask);
        return accounts.save(created);
    }

    /** A row as the brokerage parser produces it: it names its own account. */
    private ParsedTransaction row(String mask, String key, String description, String amount) {
        return new ParsedTransaction(LocalDate.of(2026, 8, 24), null, description, description,
            new BigDecimal(amount), "credit", null, "dedupe-" + key + "-" + description,
            true, mask, key, "Account " + mask);
    }

    private void parserReturns(ParsedTransaction... rows) {
        when(aiService.parseCsv(any(), any(), any()))
            .thenReturn(new ParseResult("fidelity_history", List.of(rows), List.of(), null));
    }

    private byte[] anyFile() {
        return "parser is mocked".getBytes(StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("an account linked under the old unkeyed hash is found and re-keyed on its next import")
    void legacyLinksAreReKeyed() {
        // Review 2026-09-11 P7. The parser's key was a bare truncated SHA-256 of the account
        // number; now it is an HMAC under a per-install secret, and for one release the parser
        // sends the old value beside the new one so existing links survive. A link that did not
        // survive would come back as "create this account", and a second copy of the account.
        var joint = account("Long Term Investment", "1111");
        joint.setExternalId("legacy-1111");
        accounts.save(joint);
        var row = new ParsedTransaction(LocalDate.of(2026, 8, 24), null, "Deposit", "DEPOSIT",
            new BigDecimal("100"), "credit", null, "dedupe-1", true, false,
            "1111", "keyed-1111", "legacy-1111", "Account 1111", null);
        parserReturns(row);

        var outcome = imports.importStatement(userId, null, anyFile(), "history.csv");

        assertThat(outcome.unlinked()).isEmpty();
        assertThat(outcome.batch().getAppliedCount()).isEqualTo(1);
        assertThat(accounts.findById(joint.getId()).orElseThrow().getExternalId())
            .isEqualTo("keyed-1111");

        // From now on the new key matches directly, and the old value is never consulted: a
        // second account carrying it would be unlinked, not silently merged.
        var again = imports.importStatement(userId, null, anyFile(), "history.csv");
        assertThat(again.batch().getDuplicateCount()).isEqualTo(1);
        assertThat(again.unlinked()).isEmpty();
    }

    @Test
    @DisplayName("a file holding several statements records a checkpoint for each account")
    void perAccountStatementsBecomeCheckpoints() {
        // A multi-account OFX. The old behaviour recorded the first statement's closing balance
        // against the nominated account, and then nothing at all; now each statement's balance
        // travels with the key its rows carry and lands on the account those rows resolved to.
        var joint = account("Joint", "1111");
        joint.setExternalId("key-1111");
        var minor = account("Minor", "2222");
        minor.setExternalId("key-2222");
        accounts.saveAll(List.of(joint, minor));
        var period = new ParseResult.StatementSummary(LocalDate.of(2026, 8, 1),
            LocalDate.of(2026, 8, 31), null, null, null, null);
        when(aiService.parseOfx(any(), any(), any())).thenReturn(new ParseResult("ofx",
            List.of(row("1111", "key-1111", "Deposit", "100"), row("2222", "key-2222", "Deposit", "40")),
            List.of(), null,
            List.of(
                new ParseResult.StatementSummary(period.periodStart(), period.periodEnd(), null,
                    new BigDecimal("100.00"), "key-1111", "1111"),
                new ParseResult.StatementSummary(period.periodStart(), period.periodEnd(), null,
                    new BigDecimal("40.00"), "key-2222", "2222"),
                // An account this system lacks: no rows landed, so no checkpoint either.
                new ParseResult.StatementSummary(period.periodStart(), period.periodEnd(), null,
                    new BigDecimal("999.00"), "key-3333", "3333"))));

        imports.importStatement(userId, null, anyFile(), "family.ofx");

        var rows = jdbc.queryForList(
            "SELECT account_id, closing_balance, difference FROM v_statement_reconciliation ORDER BY account_id");
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).get("account_id")).isEqualTo(joint.getId());
        assertThat((BigDecimal) rows.get(0).get("difference")).isEqualByComparingTo("0");
        assertThat(rows.get(1).get("account_id")).isEqualTo(minor.getId());
        assertThat((BigDecimal) rows.get(1).get("difference")).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("rows land in the account they name, not the one passed in")
    void rowsGoToTheAccountTheyName() {
        var joint = account("Long Term Investment", "1111");
        var minorOne = account("Minor One UTMA", "2222");
        parserReturns(
            row("1111", "keyJoint", "Transfer Received", "1000"),
            row("2222", "keyMinorOne", "Transfer Received", "50"));

        // Deliberately passing no account: the file identifies its own.
        var batch = imports.importStatement(userId, null, anyFile(), "Accounts_History.csv").batch();

        assertThat(batch.getAppliedCount()).isEqualTo(2);
        assertThat(countFor(joint)).isEqualTo(1);
        assertThat(countFor(minorOne)).isEqualTo(1);
    }

    @Test
    @DisplayName("in a file for several accounts, the one each row names overrides the one passed in")
    void theFileWinsOverTheCaller() {
        var joint = account("Long Term Investment", "1111");
        var minorOne = account("Minor One UTMA", "2222");
        var minorTwo = account("Minor Two UTMA", "3333");
        parserReturns(row("2222", "keyMinorOne", "Transfer Received", "50"),
            row("3333", "keyMinorTwo", "Transfer Received", "50"));

        // The caller nominates the joint account; no row belongs to it. A file for one other account
        // is refused instead: ImportHttpTest.
        imports.importStatement(userId, joint, anyFile(), "Accounts_History.csv");

        assertThat(countFor(joint)).isZero();
        assertThat(countFor(minorOne)).isEqualTo(1);
        assertThat(countFor(minorTwo)).isEqualTo(1);
    }

    @Test
    @DisplayName("an unmatched account is skipped and reported, never filed somewhere plausible")
    void unmatchedRowsAreSkippedAndReported() {
        var joint = account("Long Term Investment", "1111");
        parserReturns(
            row("1111", "keyJoint", "Transfer Received", "1000"),
            row("9999", "keyUnknown", "Transfer Received", "500"));

        var batch = imports.importStatement(userId, null, anyFile(), "Accounts_History.csv").batch();

        assertThat(batch.getAppliedCount()).isEqualTo(1);
        assertThat(countFor(joint)).isEqualTo(1);
        // The user is told which account is missing, so it can be created and the file re-imported.
        assertThat(batch.getError()).contains("9999");
        Integer total = jdbc.queryForObject("SELECT count(*) FROM transaction", Integer.class);
        assertThat(total).isEqualTo(1);
    }

    @Test
    @DisplayName("matching by mask once records the key, so later imports match exactly")
    void theAccountLinkIsLearnedOnce() {
        var joint = account("Long Term Investment", "1111");
        assertThat(joint.getExternalId()).isNull();

        parserReturns(row("1111", "keyJoint", "Transfer Received", "1000"));
        imports.importStatement(userId, null, anyFile(), "Accounts_History.csv");

        var linked = accounts.findByIdAndUserId(joint.getId(), userId).orElseThrow();
        assertThat(linked.getExternalId()).isEqualTo("keyJoint");
    }

    @Test
    @DisplayName("an ambiguous mask is refused rather than resolved by picking one")
    void ambiguousMasksAreNotGuessed() {
        // Two accounts genuinely can end in the same four digits.
        account("Minor One UTMA", "2222");
        account("Minor Two UTMA", "2222");
        parserReturns(row("2222", "keyChild", "Transfer Received", "50"));

        var batch = imports.importStatement(userId, null, anyFile(), "Accounts_History.csv").batch();

        assertThat(batch.getAppliedCount()).isZero();
        assertThat(batch.getError()).contains("2222");
    }

    @Test
    @DisplayName("identical activity in two accounts stays two transactions")
    void sameAmountInTwoAccountsDoesNotCollide() {
        account("Minor One UTMA", "2222");
        account("Minor Two UTMA", "3333");
        parserReturns(
            row("2222", "keyMinorOne", "Transfer Received", "50"),
            row("3333", "keyMinorTwo", "Transfer Received", "50"));

        var batch = imports.importStatement(userId, null, anyFile(), "Accounts_History.csv").batch();

        // Two children receiving the same amount on the same day is ordinary.
        assertThat(batch.getAppliedCount()).isEqualTo(2);
        assertThat(batch.getDuplicateCount()).isZero();
    }

    @Test
    @DisplayName("re-importing a multi-account file adds nothing")
    void reimportIsStillIdempotent() {
        account("Long Term Investment", "1111");
        account("Minor One UTMA", "2222");
        parserReturns(
            row("1111", "keyJoint", "Transfer Received", "1000"),
            row("2222", "keyMinorOne", "Transfer Received", "50"));

        imports.importStatement(userId, null, anyFile(), "Accounts_History.csv");
        var second = imports.importStatement(userId, null, anyFile(), "Accounts_History.csv").batch();

        assertThat(second.getAppliedCount()).isZero();
        assertThat(second.getDuplicateCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("brokerage rows are imported as transfers, never as spending")
    void brokerageRowsAreNotSpending() {
        account("Long Term Investment", "1111");
        parserReturns(row("1111", "keyJoint", "YOU BOUGHT FXAIX", "1000"));

        imports.importStatement(userId, null, anyFile(), "Accounts_History.csv");

        Integer spending = jdbc.queryForObject(
            "SELECT count(*) FROM transaction WHERE NOT is_transfer", Integer.class);
        assertThat(spending).isZero();
    }

    @Test
    @DisplayName("a single-account file with no account chosen fails rather than guessing")
    void singleAccountFileNeedsAnAccount() {
        account("Checking", "9876");
        // A plain bank CSV: no row names an account.
        when(aiService.parseCsv(any(), any(), any())).thenReturn(new ParseResult("cacu",
            List.of(new ParsedTransaction(LocalDate.of(2026, 8, 24), null, "KROGER", "KROGER",
                new BigDecimal("84.31"), "debit", null, "dk1", false, null, null, null)),
            List.of(), null));

        try {
            imports.importStatement(userId, null, anyFile(), "cacu.csv");
        } catch (RuntimeException expected) {
            // Expected: nothing in the file says where these belong.
        }

        Integer stored = jdbc.queryForObject("SELECT count(*) FROM transaction", Integer.class);
        assertThat(stored).isZero();
    }

    // ---------- a number the account used to have ----------

    /** A file for one account that states its last four, with a closing balance. */
    private void statementFor(String mask, ParsedTransaction... rows) {
        when(aiService.parseCsv(any(), any(), any())).thenReturn(new ParseResult("made up", List.of(rows),
            List.of("Checked: it adds up."), new ParseResult.StatementSummary(LocalDate.of(2026, 8, 1),
                LocalDate.of(2026, 8, 31), null, new BigDecimal("-50.00"), null, null),
            List.of(), List.of(), mask, null));
    }

    private static final String EARLIER = "This file names the earlier number 5678, which you said this account used to have.";

    @Test
    @DisplayName("a file that names an earlier number of the chosen account is imported, and says which number it named")
    void anEarlierNumberIsTheSameAccount() {
        var card = account("Travel card", "1234");
        // Linked already, by the number it has now.
        card.setExternalId("key-now");
        accounts.save(card);
        var plain = new ParsedTransaction(LocalDate.of(2026, 8, 24), null, "KROGER", "KROGER",
            new BigDecimal("50.00"), "debit", null, "dk1", false, null, null, null);
        statementFor("5678", plain);
        assertThatThrownBy(() -> imports.importStatement(userId, card, anyFile(), "old.csv"))
            .isInstanceOf(DomainRuleViolation.class).hasMessageContaining("5678").hasMessageContaining("1234");

        formerMasks.add(userId, card.getId(), card.getName(), "1234", "5678", null, "person");
        var batch = imports.importStatement(userId, card, anyFile(), "old.csv").batch();
        // After the line that says whether it adds up.
        assertThat(batch.getWarnings()).containsExactly("Checked: it adds up.", EARLIER);
        assertThat(countFor(card)).isEqualTo(1);

        // A file whose rows name the account by its old number, as an OFX does.
        statementFor("5678", row("5678", "key-old", "Payment", "20"));
        var named = imports.importStatement(userId, card, anyFile(), "older.csv");
        assertThat(named.unlinked()).isEmpty();
        assertThat(named.batch().getWarnings()).contains(EARLIER);
        assertThat(countFor(card)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM statement WHERE account_id = ?", Integer.class, card.getId()))
            .isEqualTo(1);
        // The link and the last four are still those of the number it has now.
        var after = accounts.findById(card.getId()).orElseThrow();
        assertThat(after.getExternalId()).isEqualTo("key-now");
        assertThat(after.getMask()).isEqualTo("1234");

        // The number it has now is nothing to remark on.
        statementFor("1234", plain);
        assertThat(imports.importStatement(userId, card, anyFile(), "new.csv").batch().getWarnings()).doesNotContain(EARLIER);
    }

    @Test
    @DisplayName("any other number is refused as before, and with no account chosen an earlier number decides nothing")
    void anEarlierNumberIsOnlyThatNumber() {
        var card = account("Travel card", "1234");
        formerMasks.add(userId, card.getId(), card.getName(), "1234", "5678", null, "person");
        statementFor("4444", row("4444", "key-other", "Payment", "20"));
        assertThatThrownBy(() -> imports.importStatement(userId, card, anyFile(), "other.csv"))
            .hasMessage("This file says it is for an account ending in 4444, and Travel card ends in 1234. Nothing was"
                + " imported. Choose the account it belongs to, correct the last four on the Accounts screen, or, if this"
                + " account used to end in 4444, add that as an earlier number on the Accounts screen.");

        parserReturns(row("5678", "key-old", "Payment", "20"));
        var unchosen = imports.importStatement(userId, null, anyFile(), "history.csv");
        assertThat(unchosen.unlinked()).extracting(ImportService.UnlinkedAccount::mask).containsExactly("5678");
        assertThat(countFor(card)).isZero();
    }

    @Test
    @DisplayName("an earlier number cannot be one that another account has or had, and the refusal names it")
    void anEarlierNumberIsNobodyElses() {
        var card = account("Travel card", "1234");
        var other = account("Store card", "4321");
        formerMasks.add(userId, other.getId(), other.getName(), "4321", "8765", null, "person");

        assertThatThrownBy(() -> formerMasks.add(userId, card.getId(), card.getName(), "1234", "4321", null, "person"))
            .isInstanceOf(DomainRuleViolation.class).hasMessageStartingWith("Store card ends in 4321");
        assertThatThrownBy(() -> formerMasks.add(userId, card.getId(), card.getName(), "1234", "8765", null, "person"))
            .isInstanceOf(DomainRuleViolation.class).hasMessageContaining("already an earlier number of Store card");
        assertThat(formerMasks.of(userId, card.getId())).isEmpty();
    }

    private Integer countFor(Account account) {
        return jdbc.queryForObject("SELECT count(*) FROM transaction WHERE account_id = ?",
            Integer.class, account.getId());
    }
}
