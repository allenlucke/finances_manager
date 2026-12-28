package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;
import llc.feelingfroggy.finances.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The reporting views are where a wrong number would actually reach Allen, so they are tested
 * against real data rather than trusted.
 *
 * <p>Uses {@link JdbcTemplate} rather than the repositories on purpose: the point is to verify the
 * SQL in {@code R__reporting_views.sql}, and going through JPA would test the mapping instead.
 */
@DisplayName("Reporting views")
class ReportingViewsTest extends PostgresIntegrationTest {

    @Autowired
    private JdbcTemplate jdbc;

    private long userId;
    private long personalId;
    private long businessId;
    private long cardId;
    private long checkingId;
    private long groceriesId;

    @BeforeEach
    void seed() {
        // Order matters: transaction references everything else.
        cleanDatabase(jdbc);

        userId = insert("INSERT INTO app_user (email, display_name, password_hash) "
            + "VALUES ('owner@finances.invalid', 'Allen', 'x') RETURNING id");
        personalId = insert("INSERT INTO ledger_entity (user_id, name, kind) "
            + "VALUES (" + userId + ", 'Personal', 'personal') RETURNING id");
        businessId = insert("INSERT INTO ledger_entity (user_id, name, kind) "
            + "VALUES (" + userId + ", 'Feeling Froggy LLC', 'business') RETURNING id");
        cardId = insert("INSERT INTO account (user_id, ledger_entity_id, name, account_type) "
            + "VALUES (" + userId + ", " + personalId + ", 'Chase Sapphire', 'credit_card') RETURNING id");
        checkingId = insert("INSERT INTO account (user_id, ledger_entity_id, name, account_type) "
            + "VALUES (" + userId + ", " + personalId + ", 'Checking', 'checking') RETURNING id");
        groceriesId = insert("INSERT INTO category (user_id, name, kind) "
            + "VALUES (" + userId + ", 'Groceries', 'expense') RETURNING id");
    }

    private long insert(String sql) {
        return jdbc.queryForObject(sql, Long.class);
    }

    private void txn(long accountId, String date, String amount, String direction, String desc,
                     Long categoryId, String key) {
        jdbc.update("""
            INSERT INTO transaction
              (user_id, account_id, category_id, transaction_date, amount, direction, description, dedupe_key)
            VALUES (?, ?, ?, ?::date, ?::numeric, ?, ?, ?)
            """, userId, accountId, categoryId, date, amount, direction, desc, key);
    }

    @Test
    @DisplayName("a credit-card balance is negative when owed, and net worth is a plain sum")
    void balancesAndNetWorth() {
        txn(checkingId, "2026-08-01", "3000.00", "credit", "Paycheck", null, "k1");
        txn(cardId, "2026-08-05", "500.00", "debit", "Card purchase", groceriesId, "k2");

        Map<String, Object> card = jdbc.queryForMap(
            "SELECT balance FROM v_account_balance WHERE account_id = ?", cardId);
        Map<String, Object> checking = jdbc.queryForMap(
            "SELECT balance FROM v_account_balance WHERE account_id = ?", checkingId);

        // Spending on a card makes its balance negative: negative means owed.
        assertThat((BigDecimal) card.get("balance")).isEqualByComparingTo("-500.00");
        assertThat((BigDecimal) checking.get("balance")).isEqualByComparingTo("3000.00");

        BigDecimal netWorth = jdbc.queryForObject(
            "SELECT net_worth FROM v_net_worth WHERE user_id = ? AND ledger_entity_id IS NULL",
            BigDecimal.class, userId);

        // 3000 - 500, with no CASE on account_type anywhere.
        assertThat(netWorth).isEqualByComparingTo("2500.00");
    }

    @Test
    @DisplayName("an account with no transactions reports zero rather than disappearing")
    void emptyAccountStillListed() {
        BigDecimal balance = jdbc.queryForObject(
            "SELECT balance FROM v_account_balance WHERE account_id = ?", BigDecimal.class, cardId);

        assertThat(balance).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("paying the card is not spending — the double-count rule, in SQL")
    void cardPaymentIsNotSpend() {
        // Buy groceries on the card: this is the spend, and the budget is charged here.
        txn(cardId, "2026-08-05", "500.00", "debit", "KROGER", groceriesId, "k1");
        // Then pay the card from checking. The money moves again, but nothing new was bought.
        jdbc.update("""
            INSERT INTO transaction
              (user_id, account_id, transaction_date, amount, direction, description,
               is_transfer, transfer_account_id, dedupe_key)
            VALUES (?, ?, '2026-08-20'::date, 500.00, 'debit', 'Payment Thank You', TRUE, ?, 'k2')
            """, userId, checkingId, cardId);

        BigDecimal spend = jdbc.queryForObject("""
            SELECT net_amount FROM v_monthly_category_spend
            WHERE category_id = ? AND month = '2026-08-01'::date
            """, BigDecimal.class, groceriesId);

        // 500, not 1000. Counting the payment too would double-charge the budget.
        assertThat(spend).isEqualByComparingTo("500.00");

        // ...while both accounts still move, so net worth is unchanged by the payment itself.
        BigDecimal netWorth = jdbc.queryForObject(
            "SELECT net_worth FROM v_net_worth WHERE user_id = ? AND ledger_entity_id IS NULL",
            BigDecimal.class, userId);
        assertThat(netWorth).isEqualByComparingTo("-1000.00");
    }

    @Test
    @DisplayName("a refund reduces spend rather than adding to it")
    void refundReducesSpend() {
        txn(cardId, "2026-08-05", "500.00", "debit", "KROGER", groceriesId, "k1");
        txn(cardId, "2026-08-07", "120.00", "credit", "KROGER refund", groceriesId, "k2");

        BigDecimal spend = jdbc.queryForObject("""
            SELECT net_amount FROM v_monthly_category_spend
            WHERE category_id = ? AND month = '2026-08-01'::date
            """, BigDecimal.class, groceriesId);

        assertThat(spend).isEqualByComparingTo("380.00");
    }

    @Test
    @DisplayName("a soft-deleted transaction stops counting toward balances")
    void softDeleteExcludedFromReports() {
        txn(checkingId, "2026-08-01", "100.00", "debit", "Mistake", groceriesId, "k1");
        jdbc.update("UPDATE transaction SET deleted_at = now() WHERE dedupe_key = 'k1'");

        BigDecimal balance = jdbc.queryForObject(
            "SELECT balance FROM v_account_balance WHERE account_id = ?",
            BigDecimal.class, checkingId);

        assertThat(balance).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("spend joins the target in force that month, and a later target does not leak back")
    void spendVsTarget() {
        jdbc.update("""
            INSERT INTO target (user_id, category_id, ledger_entity_id, amount, effective_from, effective_to)
            VALUES (?, ?, ?, 800.00, '2026-01-01'::date, '2026-08-01'::date)
            """, userId, groceriesId, personalId);
        jdbc.update("""
            INSERT INTO target (user_id, category_id, ledger_entity_id, amount, effective_from)
            VALUES (?, ?, ?, 650.00, '2026-08-01'::date)
            """, userId, groceriesId, personalId);

        txn(cardId, "2026-07-10", "700.00", "debit", "July groceries", groceriesId, "k1");
        txn(cardId, "2026-08-10", "700.00", "debit", "August groceries", groceriesId, "k2");

        Map<String, Object> july = jdbc.queryForMap("""
            SELECT target_amount, remaining FROM v_spend_vs_target
            WHERE category_id = ? AND month = '2026-07-01'::date
            """, groceriesId);
        Map<String, Object> august = jdbc.queryForMap("""
            SELECT target_amount, remaining FROM v_spend_vs_target
            WHERE category_id = ? AND month = '2026-08-01'::date
            """, groceriesId);

        // July is governed by the old target and is under; August by the new one and is over.
        assertThat((BigDecimal) july.get("target_amount")).isEqualByComparingTo("800.00");
        assertThat((BigDecimal) july.get("remaining")).isEqualByComparingTo("100.00");
        assertThat((BigDecimal) august.get("target_amount")).isEqualByComparingTo("650.00");
        assertThat((BigDecimal) august.get("remaining")).isEqualByComparingTo("-50.00");
    }

    @Test
    @DisplayName("a category with no target reports spend and a null target, not a missing row")
    void spendWithoutTarget() {
        txn(cardId, "2026-08-10", "42.00", "debit", "Groceries", groceriesId, "k1");

        Map<String, Object> row = jdbc.queryForMap("""
            SELECT net_amount, target_amount, remaining FROM v_spend_vs_target
            WHERE category_id = ? AND month = '2026-08-01'::date
            """, groceriesId);

        assertThat((BigDecimal) row.get("net_amount")).isEqualByComparingTo("42.00");
        assertThat(row.get("target_amount")).isNull();
        assertThat(row.get("remaining")).isNull();
    }

    @Test
    @DisplayName("a transaction can be attributed to the business even on a personal account")
    void perTransactionEntityOverride() {
        txn(cardId, "2026-08-10", "200.00", "debit", "Client lunch", groceriesId, "k1");
        jdbc.update("UPDATE transaction SET ledger_entity_id = ? WHERE dedupe_key = 'k1'", businessId);

        Long entity = jdbc.queryForObject("""
            SELECT ledger_entity_id FROM v_monthly_category_spend WHERE category_id = ?
            """, Long.class, groceriesId);

        // The account is Personal; the override wins. This is the tax-time case.
        assertThat(entity).isEqualTo(businessId);
    }

    @Test
    @DisplayName("running balance is ordered by date, and survives an out-of-order insert")
    void runningBalanceSurvivesBackdatedInsert() {
        txn(checkingId, "2026-08-10", "100.00", "credit", "Second", null, "k2");
        // Inserted after, but dated before. The abandoned legacy accountTracker table corrupted
        // every later balance in exactly this situation; a window function does not.
        txn(checkingId, "2026-08-01", "50.00", "credit", "First", null, "k1");

        var rows = jdbc.queryForList("""
            SELECT description, running_balance FROM v_running_balance
            WHERE account_id = ? ORDER BY transaction_date
            """, checkingId);

        assertThat(rows).hasSize(2);
        assertThat(rows.get(0)).containsEntry("description", "First");
        assertThat((BigDecimal) rows.get(0).get("running_balance")).isEqualByComparingTo("50.00");
        assertThat((BigDecimal) rows.get(1).get("running_balance")).isEqualByComparingTo("150.00");
    }

    @Test
    @DisplayName("reconciliation reports the gap between the ledger and the statement, in dollars")
    void reconciliationDetectsAMissingTransaction() {
        txn(checkingId, "2026-08-01", "1000.00", "credit", "Paycheck", null, "k1");
        txn(checkingId, "2026-08-15", "200.00", "debit", "Rent", null, "k2");

        // The bank says 750; the ledger computes 800. A $50 transaction is missing.
        jdbc.update("""
            INSERT INTO statement (user_id, account_id, period_start, period_end, closing_balance)
            VALUES (?, ?, '2026-08-01'::date, '2026-08-31'::date, 750.00)
            """, userId, checkingId);

        Map<String, Object> row = jdbc.queryForMap(
            "SELECT computed_balance, difference FROM v_statement_reconciliation WHERE account_id = ?",
            checkingId);

        assertThat((BigDecimal) row.get("computed_balance")).isEqualByComparingTo("800.00");
        assertThat((BigDecimal) row.get("difference")).isEqualByComparingTo("-50.00");
    }

    @Test
    @DisplayName("a reconciled statement reports a zero difference")
    void reconciliationBalances() {
        txn(checkingId, "2026-08-01", "1000.00", "credit", "Paycheck", null, "k1");
        txn(checkingId, "2026-08-15", "200.00", "debit", "Rent", null, "k2");
        jdbc.update("""
            INSERT INTO statement (user_id, account_id, period_start, period_end, closing_balance)
            VALUES (?, ?, '2026-08-01'::date, '2026-08-31'::date, 800.00)
            """, userId, checkingId);

        BigDecimal difference = jdbc.queryForObject(
            "SELECT difference FROM v_statement_reconciliation WHERE account_id = ?",
            BigDecimal.class, checkingId);

        assertThat(difference).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("net worth separates the business from the personal side")
    void netWorthPerEntity() {
        long ffAccount = insert("INSERT INTO account (user_id, ledger_entity_id, name, account_type) "
            + "VALUES (" + userId + ", " + businessId + ", 'FF Checking', 'checking') RETURNING id");
        txn(checkingId, "2026-08-01", "1000.00", "credit", "Paycheck", null, "k1");
        txn(ffAccount, "2026-08-01", "5000.00", "credit", "Client payment", null, "k2");

        BigDecimal personal = jdbc.queryForObject(
            "SELECT net_worth FROM v_net_worth WHERE ledger_entity_id = ?", BigDecimal.class, personalId);
        BigDecimal business = jdbc.queryForObject(
            "SELECT net_worth FROM v_net_worth WHERE ledger_entity_id = ?", BigDecimal.class, businessId);
        BigDecimal combined = jdbc.queryForObject(
            "SELECT net_worth FROM v_net_worth WHERE user_id = ? AND ledger_entity_id IS NULL",
            BigDecimal.class, userId);

        assertThat(personal).isEqualByComparingTo("1000.00");
        assertThat(business).isEqualByComparingTo("5000.00");
        assertThat(combined).isEqualByComparingTo("6000.00");
    }

    @Test
    @DisplayName("LocalDate boundaries: a purchase on the 1st lands in that month, not the previous")
    void monthBoundary() {
        txn(cardId, "2026-08-01", "10.00", "debit", "First of month", groceriesId, "k1");
        txn(cardId, "2026-07-31", "20.00", "debit", "Last of previous", groceriesId, "k2");

        BigDecimal august = jdbc.queryForObject("""
            SELECT net_amount FROM v_monthly_category_spend
            WHERE category_id = ? AND month = '2026-08-01'::date
            """, BigDecimal.class, groceriesId);
        BigDecimal july = jdbc.queryForObject("""
            SELECT net_amount FROM v_monthly_category_spend
            WHERE category_id = ? AND month = '2026-07-01'::date
            """, BigDecimal.class, groceriesId);

        assertThat(august).isEqualByComparingTo("10.00");
        assertThat(july).isEqualByComparingTo("20.00");
    }

    @Test
    @DisplayName("reconciliation works from an opening balance, not only from the account's birth")
    void reconciliationFromAnOpeningBalance() {
        // Two years of history nobody imported. Before: the view summed every transaction ever
        // against the closing balance, so an account not imported from the day it opened showed a
        // large, spurious difference — the feature accusing a correct import of being wrong.
        txn(checkingId, "2024-03-01", "5000.00", "credit", "OLD PAYROLL", null, "k-old-1");
        txn(checkingId, "2024-03-05", "1200.00", "debit", "OLD RENT", null, "k-old-2");
        // The period itself.
        txn(checkingId, "2026-08-14", "84.31", "debit", "KROGER", groceriesId, "k-aug-1");
        txn(checkingId, "2026-08-15", "2000.00", "credit", "PAYROLL", null, "k-aug-2");
        // The statement says: started the month at 500.00, ended at 2415.69.
        jdbc.update("""
            INSERT INTO statement (user_id, account_id, period_start, period_end,
                                   opening_balance, closing_balance)
            VALUES (?, ?, '2026-08-01', '2026-08-31', 500.00, 2415.69)
            """, userId, checkingId);

        var row = jdbc.queryForMap(
            "SELECT computed_balance, difference, baseline FROM v_statement_reconciliation WHERE account_id = ?",
            checkingId);

        assertThat((BigDecimal) row.get("computed_balance")).isEqualByComparingTo("2415.69");
        assertThat((BigDecimal) row.get("difference")).isEqualByComparingTo("0.00");
        assertThat(row.get("baseline")).isEqualTo("opening_balance");
    }

    @Test
    @DisplayName("without an opening balance the view says it summed the whole history")
    void reconciliationWithoutOpeningBalanceSaysSo() {
        txn(checkingId, "2026-08-14", "84.31", "debit", "KROGER", groceriesId, "k-1");
        jdbc.update("""
            INSERT INTO statement (user_id, account_id, period_start, period_end, closing_balance)
            VALUES (?, ?, '2026-08-01', '2026-08-31', -84.31)
            """, userId, checkingId);

        var row = jdbc.queryForMap(
            "SELECT difference, baseline FROM v_statement_reconciliation WHERE account_id = ?",
            checkingId);

        // Still correct when the history is complete — and labelled, so a difference on such a
        // row can be read as "maybe the early history is missing" rather than "the ledger is wrong".
        assertThat((BigDecimal) row.get("difference")).isEqualByComparingTo("0.00");
        assertThat(row.get("baseline")).isEqualTo("full_history");
    }

    @Test
    @DisplayName("monthly totals count every non-transfer row, categorized or not")
    void monthlyTotalsAreTheDenominator() {
        // Every other spend figure joins the category, so a month that is mostly uncategorized
        // looked cheap on every screen. This view is what it is measured against.
        txn(cardId, "2026-08-05", "500.00", "debit", "KROGER", groceriesId, "k1");
        txn(cardId, "2026-08-06", "80.00", "debit", "SOME NEW PLACE", null, "k2");
        txn(checkingId, "2026-08-01", "3000.00", "credit", "Paycheck", null, "k3");
        txn(cardId, "2026-08-07", "12.00", "credit", "KROGER REFUND", groceriesId, "k4");
        // A card payment: a transfer, and no part of any total.
        jdbc.update("""
            INSERT INTO transaction
              (user_id, account_id, transaction_date, amount, direction, description,
               is_transfer, transfer_account_id, dedupe_key)
            VALUES (?, ?, '2026-08-20'::date, 500.00, 'debit', 'Payment Thank You', TRUE, ?, 'k5')
            """, userId, checkingId, cardId);

        var combined = jdbc.queryForMap("""
            SELECT money_out, money_in, uncategorized_out, uncategorized_count, transaction_count
            FROM v_monthly_totals WHERE user_id = ? AND ledger_entity_id IS NULL AND month = '2026-08-01'
            """, userId);

        assertThat((BigDecimal) combined.get("money_out")).isEqualByComparingTo("580.00");
        assertThat((BigDecimal) combined.get("money_in")).isEqualByComparingTo("3012.00");
        assertThat((BigDecimal) combined.get("uncategorized_out")).isEqualByComparingTo("80.00");
        assertThat(combined.get("uncategorized_count")).isEqualTo(2L);
        assertThat(combined.get("transaction_count")).isEqualTo(4L);

        // And per entity beside it, with the same numbers here because everything is Personal.
        Integer perEntity = jdbc.queryForObject(
            "SELECT count(*) FROM v_monthly_totals WHERE user_id = ? AND ledger_entity_id = ?",
            Integer.class, userId, personalId);
        assertThat(perEntity).isEqualTo(1);
    }

    @Test
    @DisplayName("a quarterly target is compared as a third, not as a whole")
    void cadenceIsNormalizedToTheMonth() {
        // $300 a quarter against $150 this month used to report "$150 remaining".
        jdbc.update("""
            INSERT INTO target (user_id, category_id, ledger_entity_id, amount, cadence, effective_from)
            VALUES (?, ?, ?, 300.00, 'quarterly', '2026-01-01')
            """, userId, groceriesId, personalId);
        txn(cardId, "2026-08-14", "150.00", "debit", "KROGER", groceriesId, "k-1");

        var row = jdbc.queryForMap("""
            SELECT target_amount, target_cadence, remaining, year_target FROM v_spend_vs_target
            WHERE category_id = ? AND month = '2026-08-01'
            """, groceriesId);

        assertThat((BigDecimal) row.get("target_amount")).isEqualByComparingTo("100.00");
        assertThat(row.get("target_cadence")).isEqualTo("quarterly");
        assertThat((BigDecimal) row.get("remaining")).isEqualByComparingTo("-50.00");
        assertThat(row.get("year_target")).isNull();
    }

    /** One month of a category: "spent | monthly target, left | year's target, spent, left". */
    private String standing(long categoryId, String month) {
        return jdbc.queryForObject("""
            SELECT trim_scale(net_amount) || ' | ' || COALESCE(trim_scale(target_amount)::text, '-')
                   || ', ' || COALESCE(trim_scale(remaining)::text, '-')
                   || ' | ' || COALESCE(trim_scale(year_target)::text, '-')
                   || ', ' || COALESCE(trim_scale(year_spent)::text, '-')
                   || ', ' || COALESCE(trim_scale(year_remaining)::text, '-')
            FROM v_spend_vs_target
            WHERE user_id = ? AND category_id = ? AND ledger_entity_id = ? AND month = ?::date
            """, String.class, userId, categoryId, personalId, month);
    }

    @Test
    @DisplayName("a yearly target is held against the calendar year, worked out by hand")
    void yearlyTargetIsMeasuredOverTheYear() {
        long equipment = insert("INSERT INTO category (user_id, name, kind) VALUES (" + userId
            + ", 'Computer equipment', 'expense') RETURNING id");
        // $4,800 a year from March, cut to $1,000 a year from July, then $90 a month from February.
        for (String[] target : new String[][] {
            {"4800.00", "yearly", "2024-03-01", "2024-07-01"},
            {"1000.00", "yearly", "2024-07-01", "2025-02-01"},
            {"90.00", "monthly", "2025-02-01", null}}) {
            jdbc.update("""
                INSERT INTO target (user_id, category_id, ledger_entity_id, amount, cadence, effective_from, effective_to)
                VALUES (?, ?, ?, ?::numeric, ?, ?::date, ?::date)
                """, userId, equipment, personalId, target[0], target[1], target[2], target[3]);
        }
        // Last year's is not this year's.
        txn(cardId, "2023-12-30", "700.00", "debit", "Monitor", equipment, "y-0");
        txn(cardId, "2024-01-15", "60.00", "debit", "Cable", equipment, "y-1");
        txn(cardId, "2024-03-10", "1200.00", "debit", "Laptop", equipment, "y-2");
        txn(cardId, "2024-05-05", "150.00", "credit", "Laptop, part refunded", equipment, "y-3");
        // $200.00 at a store, $75.00 of it equipment.
        txn(cardId, "2024-06-08", "200.00", "debit", "Store", groceriesId, "y-4");
        jdbc.update("""
            INSERT INTO transaction_split (user_id, transaction_id, category_id, amount)
            SELECT user_id, id, ?, 75.00 FROM transaction WHERE dedupe_key = 'y-4'
            """, equipment);
        // The business's own, on the household's card.
        txn(cardId, "2024-06-09", "500.00", "debit", "Server", equipment, "y-5");
        jdbc.update("UPDATE transaction SET ledger_entity_id = ? WHERE dedupe_key = 'y-5'", businessId);

        // Before the target began: no target of any kind.
        assertThat(standing(equipment, "2024-01-01")).isEqualTo("60 | -, - | -, -, -");
        // The big month: 60 + 1,200. Nothing says over or under by the month.
        assertThat(standing(equipment, "2024-03-01")).isEqualTo("1200 | -, - | 4800, 1260, 3540");
        assertThat(standing(equipment, "2024-04-01")).isEqualTo("0 | -, - | 4800, 1260, 3540");
        assertThat(standing(equipment, "2024-05-01")).isEqualTo("-150 | -, - | 4800, 1110, 3690");
        assertThat(standing(equipment, "2024-06-01")).isEqualTo("75 | -, - | 4800, 1185, 3615");
        // The smaller target is the whole year's from the month it starts, and 1,185 is past it.
        assertThat(standing(equipment, "2024-07-01")).isEqualTo("0 | -, - | 1000, 1185, -185");
        assertThat(standing(equipment, "2024-12-01")).isEqualTo("0 | -, - | 1000, 1185, -185");
        // A new year starts from nothing.
        assertThat(standing(equipment, "2025-01-01")).isEqualTo("0 | -, - | 1000, 0, 1000");
        assertThat(standing(equipment, "2025-02-01")).isEqualTo("0 | 90, 90 | -, -, -");
    }

    private void yearly(long category, long books, String amount, boolean carries, String from, String to) {
        jdbc.update("""
            INSERT INTO target (user_id, category_id, ledger_entity_id, amount, cadence, carries_forward,
                                effective_from, effective_to)
            VALUES (?, ?, ?, ?::numeric, 'yearly', ?, ?::date, ?::date)
            """, userId, category, books, amount, carries, from, to);
    }

    /** One month of a fund: "since | carried in + amount - spent = left", or null when none governs it. */
    private String fund(long categoryId, long books, String month) {
        return jdbc.queryForList("""
            SELECT fund_from || ' | ' || trim_scale(carried_in) || ' + ' || trim_scale(amount) || ' - '
                   || trim_scale(spent) || ' = ' || trim_scale(remaining)
            FROM v_fund_month
            WHERE user_id = ? AND category_id = ? AND ledger_entity_id = ? AND month = ?::date
            """, String.class, userId, categoryId, books, month).stream().findFirst().orElse(null);
    }

    @Test
    @DisplayName("a fund keeps what each year did not use, worked out by hand over four years")
    void aFundBuildsUp() {
        long vehicles = insert("INSERT INTO category (user_id, name, kind) VALUES (" + userId
            + ", 'Vehicles', 'expense') RETURNING id");
        // $5,000 a year from March 2021, and $6,000 a year from July 2023. The same fund.
        yearly(vehicles, personalId, "5000.00", true, "2021-03-01", "2023-07-01");
        yearly(vehicles, personalId, "6000.00", true, "2023-07-01", null);
        // The business has its own, and its purchases are not the household's.
        yearly(vehicles, businessId, "900.00", true, "2022-01-01", null);

        // The year before the fund: never counted. January of its first year is, as for any yearly target.
        txn(checkingId, "2020-11-02", "3000.00", "debit", "An older car", vehicles, "f-0");
        txn(checkingId, "2021-01-20", "200.00", "debit", "Title and plates", vehicles, "f-1");
        // 2022: 7,500 spent and 400 back, and 100 of a store run. More than the year's 5,000.
        txn(checkingId, "2022-04-10", "7500.00", "debit", "Used car", vehicles, "f-2");
        txn(checkingId, "2022-05-02", "400.00", "credit", "Used car, part refunded", vehicles, "f-3");
        txn(cardId, "2022-06-03", "160.00", "debit", "Store", groceriesId, "f-4");
        jdbc.update("""
            INSERT INTO transaction_split (user_id, transaction_id, category_id, amount)
            SELECT user_id, id, ?, 100.00 FROM transaction WHERE dedupe_key = 'f-4'
            """, vehicles);
        txn(cardId, "2022-06-04", "250.00", "debit", "Van repair", vehicles, "f-5");
        jdbc.update("UPDATE transaction SET ledger_entity_id = ? WHERE dedupe_key = 'f-5'", businessId);
        // Moving money about is not spending it.
        txn(checkingId, "2022-08-01", "2000.00", "debit", "To savings", null, "f-6");
        jdbc.update("UPDATE transaction SET is_transfer = TRUE WHERE dedupe_key = 'f-6'");
        // 2023: 9,100.
        txn(checkingId, "2023-09-15", "9100.00", "debit", "Another used car", vehicles, "f-7");

        assertThat(fund(vehicles, personalId, "2020-12-01")).isNull();
        assertThat(fund(vehicles, personalId, "2021-02-01")).isNull();
        // 2021: 5,000 - 200 = 4,800.
        assertThat(fund(vehicles, personalId, "2021-03-01")).isEqualTo("2021-03-01 | 0 + 5000 - 200 = 4800");
        // 2022: 4,800 + 5,000 = 9,800 on January 1. 7,500 - 400 + 100 = 7,200 spent leaves 2,600.
        assertThat(fund(vehicles, personalId, "2022-01-01")).isEqualTo("2021-03-01 | 4800 + 5000 - 0 = 9800");
        assertThat(fund(vehicles, personalId, "2022-04-01")).isEqualTo("2021-03-01 | 4800 + 5000 - 7500 = 2300");
        assertThat(fund(vehicles, personalId, "2022-12-01")).isEqualTo("2021-03-01 | 4800 + 5000 - 7200 = 2600");
        // 2023: 2,600 and 5,000, then 6,000 for the whole year from July. 9,100 is 500 more than 8,600.
        assertThat(fund(vehicles, personalId, "2023-06-01")).isEqualTo("2021-03-01 | 2600 + 5000 - 0 = 7600");
        assertThat(fund(vehicles, personalId, "2023-07-01")).isEqualTo("2021-03-01 | 2600 + 6000 - 0 = 8600");
        assertThat(fund(vehicles, personalId, "2023-12-01")).isEqualTo("2021-03-01 | 2600 + 6000 - 9100 = -500");
        // 2024: the 500 comes off first.
        assertThat(fund(vehicles, personalId, "2024-01-01")).isEqualTo("2021-03-01 | -500 + 6000 - 0 = 5500");
        assertThat(fund(vehicles, personalId, "2025-01-01")).isEqualTo("2021-03-01 | 5500 + 6000 - 0 = 11500");
        // The business: 900 - 250 = 650.
        assertThat(fund(vehicles, businessId, "2023-01-01")).isEqualTo("2022-01-01 | 650 + 900 - 0 = 1550");

        // The report says the same, and what is left has what was carried in.
        assertThat(standing(vehicles, "2022-12-01")).isEqualTo("0 | -, - | 5000, 7200, 2600");
        assertThat(standing(vehicles, "2023-12-01")).isEqualTo("0 | -, - | 6000, 9100, -500");
        assertThat(jdbc.queryForObject("""
            SELECT count(*) FROM v_spend_vs_target v JOIN v_fund_month f USING (user_id, ledger_entity_id, category_id, month)
            WHERE v.year_target IS DISTINCT FROM f.amount OR v.year_spent IS DISTINCT FROM f.spent
               OR v.year_remaining IS DISTINCT FROM f.remaining OR v.year_carried_in IS DISTINCT FROM f.carried_in
            """, Integer.class)).isZero();
    }

    @Test
    @DisplayName("a gap, or a year that does not carry, ends a fund, and the next one starts from nothing")
    void aFundEnds() {
        long tablets = insert("INSERT INTO category (user_id, name, kind) VALUES (" + userId
            + ", 'Tablets', 'expense') RETURNING id");
        yearly(tablets, personalId, "1000.00", true, "2020-01-01", "2021-01-01");
        // Plain for a year. What 2020 left is gone, and so is what this one leaves.
        yearly(tablets, personalId, "1000.00", false, "2021-01-01", "2022-01-01");
        yearly(tablets, personalId, "1000.00", true, "2022-01-01", "2023-01-01");
        // One month with no target at all.
        yearly(tablets, personalId, "1000.00", true, "2023-02-01", null);
        txn(cardId, "2022-05-01", "300.00", "debit", "Tablet", tablets, "t-1");

        assertThat(fund(tablets, personalId, "2020-12-01")).isEqualTo("2020-01-01 | 0 + 1000 - 0 = 1000");
        assertThat(fund(tablets, personalId, "2021-06-01")).isNull();
        assertThat(standing(tablets, "2021-06-01")).isEqualTo("0 | -, - | 1000, 0, 1000");
        assertThat(jdbc.queryForObject("""
            SELECT year_carried_in FROM v_spend_vs_target WHERE category_id = ? AND month = '2021-06-01'
            """, BigDecimal.class, tablets)).isNull();
        assertThat(fund(tablets, personalId, "2022-12-01")).isEqualTo("2022-01-01 | 0 + 1000 - 300 = 700");
        assertThat(fund(tablets, personalId, "2023-01-01")).isNull();
        assertThat(fund(tablets, personalId, "2023-02-01")).isEqualTo("2023-02-01 | 0 + 1000 - 0 = 1000");
        assertThat(fund(tablets, personalId, "2024-02-01")).isEqualTo("2023-02-01 | 1000 + 1000 - 0 = 2000");
    }

    @Test
    @DisplayName("the database holds that only a yearly target can build up")
    void onlyAYearlyTargetCarries() {
        assertThatThrownBy(() -> jdbc.update("""
            INSERT INTO target (user_id, category_id, ledger_entity_id, amount, cadence, carries_forward, effective_from)
            VALUES (?, ?, ?, 100.00, 'monthly', TRUE, '2025-01-01')
            """, userId, groceriesId, personalId)).hasMessageContaining("ck_target_carries_forward");
    }

    @Test
    @DisplayName("a yearly amount expected on an income category has nothing left of it")
    void yearlyIncome() {
        long pay = insert("INSERT INTO category (user_id, name, kind) VALUES (" + userId
            + ", 'Pay', 'income') RETURNING id");
        jdbc.update("""
            INSERT INTO target (user_id, category_id, ledger_entity_id, amount, cadence, effective_from)
            VALUES (?, ?, ?, 60000.00, 'yearly', '2025-01-01')
            """, userId, pay, personalId);
        txn(checkingId, "2025-01-31", "5000.00", "credit", "Pay", pay, "p-1");
        txn(checkingId, "2025-02-28", "5000.00", "credit", "Pay", pay, "p-2");
        assertThat(standing(pay, "2025-02-01")).isEqualTo("-5000 | -, - | 60000, -10000, -");
    }

    @Test
    @DisplayName("a target set mid-month governs that month")
    void midMonthTargetAppliesToItsOwnMonth() {
        // effective_from <= month compared against the 1st, so a target set on the 15th did not
        // apply to August at all — the month the person was looking at when they set it.
        jdbc.update("""
            INSERT INTO target (user_id, category_id, ledger_entity_id, amount, effective_from)
            VALUES (?, ?, ?, 400.00, '2026-08-15')
            """, userId, groceriesId, personalId);
        txn(cardId, "2026-08-14", "150.00", "debit", "KROGER", groceriesId, "k-1");

        var row = jdbc.queryForMap("""
            SELECT target_amount FROM v_spend_vs_target WHERE category_id = ? AND month = '2026-08-01'
            """, groceriesId);

        assertThat((BigDecimal) row.get("target_amount")).isEqualByComparingTo("400.00");
    }

    @Test
    @DisplayName("two targets touching one month yield one row, governed by the later")
    void adjacentTargetsDoNotDuplicateRows() {
        jdbc.update("""
            INSERT INTO target (user_id, category_id, ledger_entity_id, amount, effective_from, effective_to)
            VALUES (?, ?, ?, 300.00, '2026-07-01', '2026-08-15')
            """, userId, groceriesId, personalId);
        jdbc.update("""
            INSERT INTO target (user_id, category_id, ledger_entity_id, amount, effective_from)
            VALUES (?, ?, ?, 400.00, '2026-08-15')
            """, userId, groceriesId, personalId);
        txn(cardId, "2026-08-14", "150.00", "debit", "KROGER", groceriesId, "k-1");

        var rows = jdbc.queryForList("""
            SELECT target_amount FROM v_spend_vs_target WHERE category_id = ? AND month = '2026-08-01'
            """, groceriesId);

        assertThat(rows).hasSize(1);
        assertThat((BigDecimal) rows.get(0).get("target_amount")).isEqualByComparingTo("400.00");
    }
}
