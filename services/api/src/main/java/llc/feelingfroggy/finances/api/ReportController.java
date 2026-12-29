package llc.feelingfroggy.finances.api;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import llc.feelingfroggy.finances.service.StatementMatchService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Reads the Flyway-managed reporting views (D-11).
 *
 * <p>Uses {@link JdbcTemplate} rather than JPA deliberately: these are set-oriented reads over
 * views, and mapping them through entities would add a round trip and an object graph nobody wants.
 * The SQL lives in {@code R__reporting_views.sql}, not in strings here.
 */
@RestController
@RequestMapping("/api/v1/reports")
public class ReportController {

    /**
     * "All books" means all of the household's: books held for someone else are asked for by id
     * or not at all. Appended to any query with an unqualified or unambiguous ledger_entity_id.
     */
    private static final String NOT_HELD =
        " AND ledger_entity_id NOT IN (SELECT id FROM ledger_entity WHERE kind = 'held')\n";

    /** Fifty years: more than any ledger here has, and small enough to build in memory. */
    private static final int MOST_MONTHS = 600;

    private final JdbcTemplate jdbc;
    private final CurrentUser currentUser;
    private final Clock clock;
    private final StatementMatchService statements;

    public ReportController(JdbcTemplate jdbc, CurrentUser currentUser, Clock clock,
                            StatementMatchService statements) {
        this.statements = statements;
        this.jdbc = jdbc;
        this.currentUser = currentUser;
        this.clock = clock;
    }

    /**
     * Net worth per entity, plus the combined figure (the row with a null entity).
     *
     * <p>Each row says how much of it rests on a holdings snapshot and how old the oldest one is.
     * A brokerage balance is the last positions import, and a deposit made since is not in the
     * figure until the next one — so the number without its date is a number that can be quietly
     * wrong by whatever moved after the snapshot.
     *
     * <p>Books held for someone else have their own row and are not in the combined figure;
     * {@code heldForOthers} on that row says how much was kept apart.
     */
    @GetMapping("/net-worth")
    public List<NetWorthRow> netWorth() {
        return jdbc.query("""
            SELECT ledger_entity_id, net_worth, snapshot_accounts, oldest_snapshot, held_for_others
            FROM v_net_worth WHERE user_id = ?
            ORDER BY ledger_entity_id NULLS LAST
            """,
            (rs, row) -> new NetWorthRow(
                rs.getObject("ledger_entity_id", Long.class), rs.getBigDecimal("net_worth"),
                rs.getInt("snapshot_accounts"), rs.getObject("oldest_snapshot", LocalDate.class),
                rs.getBigDecimal("held_for_others")),
            currentUser.id());
    }

    /**
     * Spend against target by month. Defaults to the last twelve months, and to the household's
     * own books: every reader lists these rows together, so spending in books held for someone
     * else would read as the household's. Ask for those books by id to see it.
     *
     * <p>A yearly target is not a monthly one: its row has no {@code targetAmount} or
     * {@code remaining}, and says in the {@code year} fields how the calendar year stands at the
     * end of that month, whatever range was asked for.
     */
    @GetMapping("/spend-vs-target")
    public List<SpendRow> spendVsTarget(@RequestParam(required = false) LocalDate from,
                                        @RequestParam(required = false) LocalDate to,
                                        @RequestParam(required = false) Long ledgerEntityId) {
        // The configured zone, not the container's UTC — see ClockConfig.
        LocalDate start = from == null ? LocalDate.now(clock).withDayOfMonth(1).minusMonths(11) : from;
        LocalDate end = to == null ? LocalDate.now(clock) : to;
        var args = new java.util.ArrayList<Object>(List.of(currentUser.id(), start, end));
        String entityClause = NOT_HELD;
        if (ledgerEntityId != null) {
            entityClause = " AND ledger_entity_id = ?\n";
            args.add(ledgerEntityId);
        }

        return jdbc.query("""
            SELECT month, category_id, category_name, category_kind, ledger_entity_id,
                   net_amount, target_amount, remaining, transaction_count,
                   target_cadence, year_target, year_spent, year_remaining, year_carried_in
            FROM v_spend_vs_target
            WHERE user_id = ? AND month >= date_trunc('month', ?::date) AND month <= ?::date
            """ + entityClause + """
            ORDER BY month DESC, category_name
            """,
            (rs, row) -> new SpendRow(
                rs.getObject("month", LocalDate.class),
                rs.getLong("category_id"),
                rs.getString("category_name"),
                rs.getString("category_kind"),
                rs.getLong("ledger_entity_id"),
                rs.getBigDecimal("net_amount"),
                rs.getBigDecimal("target_amount"),
                rs.getBigDecimal("remaining"),
                rs.getInt("transaction_count"),
                rs.getString("target_cadence"),
                rs.getBigDecimal("year_target"),
                rs.getBigDecimal("year_spent"),
                rs.getBigDecimal("year_remaining"),
                rs.getBigDecimal("year_carried_in")),
            args.toArray());
    }

    /**
     * What moved in each month, categorized or not: the denominator every other spend figure
     * lacks. A month where most rows are still in the review queue looked like a cheap month on
     * every screen, so this says how much is still uncategorized. Transfers are excluded, as
     * everywhere. The row with a null entity is the combined figure, without books held for
     * someone else.
     */
    @GetMapping("/monthly-totals")
    public List<MonthlyTotalsRow> monthlyTotals(@RequestParam(required = false) LocalDate from,
                                                @RequestParam(required = false) LocalDate to) {
        LocalDate start = from == null ? LocalDate.now(clock).withDayOfMonth(1) : from;
        LocalDate end = to == null ? LocalDate.now(clock) : to;

        return jdbc.query("""
            SELECT month, ledger_entity_id, money_out, money_in, uncategorized_out,
                   uncategorized_count, transaction_count
            FROM v_monthly_totals
            WHERE user_id = ? AND month >= date_trunc('month', ?::date) AND month <= ?::date
            ORDER BY month DESC, ledger_entity_id NULLS FIRST
            """,
            (rs, row) -> new MonthlyTotalsRow(
                rs.getObject("month", LocalDate.class),
                rs.getObject("ledger_entity_id", Long.class),
                rs.getBigDecimal("money_out"),
                rs.getBigDecimal("money_in"),
                rs.getBigDecimal("uncategorized_out"),
                rs.getInt("uncategorized_count"),
                rs.getInt("transaction_count")),
            currentUser.id(), start, end);
    }

    /**
     * Whether the ledger agrees with each statement's closing balance.
     *
     * <p>A non-zero {@code difference} means a transaction is missing, duplicated, or wrong — in
     * dollars, without a manual tally. {@code baseline} says how the computed figure was reached:
     * from the statement's own opening balance, so a difference is a real discrepancy; or by
     * summing the whole history, so a difference may only mean the account's early history was
     * never imported. The view has said this since the opening-balance work and this endpoint
     * did not pass it on, which left the dashboard's qualifier a branch that could never render.
     */
    /** Every statement beside the ledger, newest first. One that differs only by dates says so. */
    @GetMapping("/reconciliation")
    public List<ReconciliationRow> reconciliation() {
        var report = statements.report(currentUser.id());
        var notes = new java.util.HashMap<Long, String>();
        report.dated().forEach(d -> d.dated().forEach(s -> notes.put(s.id(), d.text())));
        return report.all().stream().map(s -> new ReconciliationRow(s.id(), s.accountId(), s.start(), s.end(),
            s.closing(), s.computed(), s.difference(), s.reconciled(), s.baseline(), notes.get(s.id()))).toList();
    }

    /**
     * A year in review, per set of books or across all of the household's (books held for someone
     * else only when asked for by id): what came in and went out by
     * category, transfers excluded, with what is still uncategorized said out loud — a year total
     * that quietly omits its review queue is the "cheap month" bug at annual scale.
     */
    @GetMapping("/year")
    public YearReview year(@RequestParam(required = false) Integer year,
                           @RequestParam(required = false) Long ledgerEntityId) {
        int y = year == null ? LocalDate.now(clock).getYear() : year;
        LocalDate from = LocalDate.of(y, 1, 1);
        LocalDate to = LocalDate.of(y, 12, 31);
        var args = new java.util.ArrayList<Object>(List.of(currentUser.id(), from, to));
        String entityClause = NOT_HELD;
        if (ledgerEntityId != null) {
            entityClause = " AND r.ledger_entity_id = ?\n";
            args.add(ledgerEntityId);
        }
        // Out and in kept apart: netted, a year's uncategorized pay hid its uncategorized spending
        // and this reported $0 out with $17,489 waiting.
        var uncategorized = new BigDecimal[] {BigDecimal.ZERO, BigDecimal.ZERO};
        List<CategoryYear> rows = jdbc.query("""
            SELECT c.id AS category_id, c.name, c.kind, SUM(r.signed_amount) AS total, COUNT(*) AS n,
                   COALESCE(SUM(r.amount) FILTER (WHERE r.direction = 'debit'), 0) AS money_out,
                   COALESCE(SUM(r.amount) FILTER (WHERE r.direction = 'credit'), 0) AS money_in
            FROM v_transaction_line r LEFT JOIN category c ON c.id = r.category_id
            WHERE r.user_id = ? AND r.transaction_date BETWEEN ? AND ? AND r.is_transfer = false
            """ + entityClause + """
            GROUP BY c.id, c.name, c.kind
            ORDER BY c.kind NULLS LAST, SUM(r.signed_amount)
            """,
            (rs, i) -> {
                if (rs.getObject("category_id") == null) {
                    uncategorized[0] = rs.getBigDecimal("money_out");
                    uncategorized[1] = rs.getBigDecimal("money_in");
                }
                return new CategoryYear(rs.getObject("category_id", Long.class), rs.getString("name"),
                    rs.getString("kind"), rs.getBigDecimal("total"), rs.getInt("n"));
            },
            args.toArray());
        BigDecimal income = BigDecimal.ZERO;
        BigDecimal expenses = BigDecimal.ZERO;
        BigDecimal uncategorizedOut = uncategorized[0];
        BigDecimal uncategorizedIn = uncategorized[1];
        int uncategorizedCount = 0;
        var categories = new java.util.ArrayList<CategoryYear>();
        for (CategoryYear row : rows) {
            if (row.categoryId() == null) {
                uncategorizedCount += row.count();
                continue;
            }
            if ("income".equals(row.kind())) {
                income = income.add(row.amount());
                categories.add(row);
            } else {
                expenses = expenses.add(row.amount().negate());
                // Spend is shown as a positive figure; a refund-heavy category can go negative.
                categories.add(new CategoryYear(row.categoryId(), row.name(), row.kind(), row.amount().negate(), row.count()));
            }
        }
        String entityName = ledgerEntityId == null ? null : jdbc.query(
            "SELECT name FROM ledger_entity WHERE id = ? AND user_id = ?",
            (rs, i) -> rs.getString("name"), ledgerEntityId, currentUser.id()).stream().findFirst().orElse(null);
        return new YearReview(y, ledgerEntityId, entityName, income, expenses, income.subtract(expenses),
            uncategorizedOut, uncategorizedIn, uncategorizedCount, categories);
    }

    /**
     * What the household has put into a business out of its own accounts: rows on a personal
     * account counted in a business's books, by year, net of refunds. A record, not a debt — nobody
     * is expected to pay it back (Allen, 2026-12-22, D-24).
     */
    @GetMapping("/paid-for-business")
    public List<PaidForBusiness> paidForBusiness() {
        var byBusiness = new java.util.LinkedHashMap<Long, PaidForBusiness>();
        jdbc.query("""
            SELECT e.id, e.name, EXTRACT(YEAR FROM r.transaction_date)::INT AS year,
                   COUNT(*) AS n, SUM(-r.signed_amount) AS total
            FROM v_transaction_line r
            JOIN account a ON a.id = r.account_id
            JOIN ledger_entity home ON home.id = a.ledger_entity_id AND home.kind = 'personal'
            JOIN ledger_entity e ON e.id = r.ledger_entity_id AND e.kind = 'business'
            WHERE r.user_id = ? AND r.is_transfer = false
            GROUP BY e.id, e.name, year ORDER BY e.name, year
            """,
            rs -> {
                var year = new PaidYear(rs.getInt("year"), rs.getInt("n"), rs.getBigDecimal("total"));
                byBusiness.merge(rs.getLong("id"),
                    new PaidForBusiness(rs.getLong("id"), rs.getString("name"), year.count(), year.total(), List.of(year)),
                    (have, more) -> new PaidForBusiness(have.ledgerEntityId(), have.name(),
                        have.count() + more.count(), have.total().add(more.total()),
                        java.util.stream.Stream.concat(have.years().stream(), more.years().stream()).toList()));
            },
            currentUser.id());
        return List.copyOf(byBusiness.values());
    }

    /**
     * Money over time: each month's income, spending and what was kept, with every category's
     * month-by-month figures beside them, for one set of books or all of the household's (books
     * held for someone else only when asked for by id).
     *
     * <p>The window is the last {@code months} full months and the month under way, which is
     * marked incomplete and left out of the averages — three weeks of December is not a cheap
     * December. Income is what came in under income categories; spending is what went out under
     * expense categories, refunds taken off. Transfers are neither, so money moved to savings or
     * a brokerage is part of what was kept. What is still uncategorized is in none of it and is
     * reported apart, by month and in total.
     *
     * <p>With {@code all}, the window begins at the first month on record for those books and
     * {@code months} is not read. Either way it is at most {@link #MOST_MONTHS}, so one row dated
     * in the year 202 cannot ask for twenty thousand months.
     */
    @GetMapping("/over-time")
    public OverTime overTime(@RequestParam(defaultValue = "12") int months,
                             @RequestParam(defaultValue = "false") boolean all,
                             @RequestParam(required = false) Long ledgerEntityId) {
        LocalDate thisMonth = LocalDate.now(clock).withDayOfMonth(1);
        LocalDate recordsFrom = firstMonthOnRecord(thisMonth, ledgerEntityId);
        // Compared as a long before it is narrowed: a row dated in year 1 is 24,000 months back.
        long asked = !all ? Math.max(months, 1)
            : recordsFrom == null ? 0 : java.time.temporal.ChronoUnit.MONTHS.between(recordsFrom, thisMonth);
        int span = (int) Math.min(asked, MOST_MONTHS);
        LocalDate first = thisMonth.minusMonths(span);
        var index = new java.util.HashMap<LocalDate, Integer>();
        for (int i = 0; i <= span; i++) {
            index.put(first.plusMonths(i), i);
        }
        var income = new BigDecimal[span + 1];
        var spending = new BigDecimal[span + 1];
        var uncategorizedOut = new BigDecimal[span + 1];
        var uncategorizedIn = new BigDecimal[span + 1];
        var uncategorizedCount = new int[span + 1];
        for (var array : List.of(income, spending, uncategorizedOut, uncategorizedIn)) {
            java.util.Arrays.fill(array, BigDecimal.ZERO);
        }
        var args = new java.util.ArrayList<Object>(List.of(currentUser.id(), first, thisMonth));
        String entityClause = NOT_HELD;
        if (ledgerEntityId != null) {
            entityClause = " AND ledger_entity_id = ?\n";
            args.add(ledgerEntityId);
        }

        var series = new java.util.LinkedHashMap<Long, CategorySeries>();
        jdbc.query("""
            SELECT month, category_id, category_name, category_kind, SUM(net_amount) AS net
            FROM v_monthly_category_spend
            WHERE user_id = ? AND month >= ? AND month <= ?
            """ + entityClause + """
            GROUP BY month, category_id, category_name, category_kind
            ORDER BY category_kind, category_name, month
            """,
            rs -> {
                int i = index.get(rs.getObject("month", LocalDate.class));
                boolean isIncome = "income".equals(rs.getString("category_kind"));
                // The view says "spent"; income is that figure turned round.
                BigDecimal amount = isIncome ? rs.getBigDecimal("net").negate() : rs.getBigDecimal("net");
                if (isIncome) {
                    income[i] = income[i].add(amount);
                } else {
                    spending[i] = spending[i].add(amount);
                }
                String name = rs.getString("category_name");
                String kind = rs.getString("category_kind");
                series.computeIfAbsent(rs.getLong("category_id"), id -> new CategorySeries(id, name, kind,
                    new java.util.ArrayList<>(java.util.Collections.nCopies(span + 1, BigDecimal.ZERO))))
                    .amounts().set(i, amount);
            },
            args.toArray());

        var waitingArgs = new java.util.ArrayList<Object>(List.of(currentUser.id(), first, thisMonth.plusMonths(1)));
        if (ledgerEntityId != null) {
            waitingArgs.add(ledgerEntityId);
        }
        jdbc.query("""
            SELECT date_trunc('month', transaction_date)::date AS month, COUNT(*) AS n,
                   COALESCE(SUM(amount) FILTER (WHERE direction = 'debit'), 0) AS money_out,
                   COALESCE(SUM(amount) FILTER (WHERE direction = 'credit'), 0) AS money_in
            FROM v_transaction_resolved
            WHERE user_id = ? AND is_transfer = false AND category_id IS NULL
              AND transaction_date >= ? AND transaction_date < ?
            """ + entityClause + """
            GROUP BY 1
            """,
            rs -> {
                int i = index.get(rs.getObject("month", LocalDate.class));
                uncategorizedOut[i] = rs.getBigDecimal("money_out");
                uncategorizedIn[i] = rs.getBigDecimal("money_in");
                uncategorizedCount[i] = rs.getInt("n");
            },
            waitingArgs.toArray());

        int counted = 0;

        var rows = new java.util.ArrayList<MonthOverTime>();
        BigDecimal incomeSum = BigDecimal.ZERO;
        BigDecimal spendingSum = BigDecimal.ZERO;
        BigDecimal waitingOut = BigDecimal.ZERO;
        BigDecimal waitingIn = BigDecimal.ZERO;
        int waiting = 0;
        for (int i = 0; i <= span; i++) {
            boolean complete = i < span;
            boolean onRecord = recordsFrom != null && !first.plusMonths(i).isBefore(recordsFrom);
            rows.add(new MonthOverTime(first.plusMonths(i), income[i], spending[i], income[i].subtract(spending[i]),
                uncategorizedOut[i], uncategorizedIn[i], uncategorizedCount[i], complete, onRecord));
            if (complete && onRecord) {
                counted++;
                incomeSum = incomeSum.add(income[i]);
                spendingSum = spendingSum.add(spending[i]);
            }
            waitingOut = waitingOut.add(uncategorizedOut[i]);
            waitingIn = waitingIn.add(uncategorizedIn[i]);
            waiting += uncategorizedCount[i];
        }
        BigDecimal n = BigDecimal.valueOf(Math.max(counted, 1));
        BigDecimal averageIncome = incomeSum.divide(n, 2, java.math.RoundingMode.HALF_UP);
        BigDecimal averageSpending = spendingSum.divide(n, 2, java.math.RoundingMode.HALF_UP);
        BigDecimal averageKept = averageIncome.subtract(averageSpending);
        String over = counted == span
            ? "Over the last " + (span == 1 ? "full month" : span + " full months")
            : "Over the " + (counted == 1 ? "one full month" : counted + " full months") + " on record";
        String summary = counted == 0 ? "There is no full month on record yet, so there is no average to give."
            : over + ", an average of "
            + dollars(averageIncome) + " came in and " + dollars(averageSpending) + " went out each month, "
            + (averageKept.signum() >= 0 ? "leaving " + dollars(averageKept) + "."
                : "which is " + dollars(averageKept.negate()) + " more than came in.");
        return new OverTime(ledgerEntityId, rows, List.copyOf(series.values()), averageIncome, averageSpending,
            averageKept, waitingOut, waitingIn, waiting, summary);
    }

    /**
     * A month before the first row on record is not a month of nothing; it is a month nobody knows
     * about. Averaged in as zeros, five real months of $6,000 read as "$2,500 a month".
     */
    private LocalDate firstMonthOnRecord(LocalDate thisMonth, Long ledgerEntityId) {
        LocalDate first = jdbc.queryForObject(
            "SELECT MIN(transaction_date) FROM v_transaction_resolved WHERE user_id = ? AND transaction_date < ?"
                + (ledgerEntityId == null ? NOT_HELD : " AND ledger_entity_id = ?"),
            LocalDate.class,
            ledgerEntityId == null
                ? new Object[] {currentUser.id(), thisMonth.plusMonths(1)}
                : new Object[] {currentUser.id(), thisMonth.plusMonths(1), ledgerEntityId});
        return first == null ? null : first.withDayOfMonth(1);
    }

    private static String dollars(BigDecimal amount) {
        return "$" + String.format(java.util.Locale.US, "%,.2f", amount);
    }

    /**
     * @param complete false for the month under way, which the averages leave out
     * @param onRecord false for a month before the first row of these books: its zeros mean "nobody
     *                 knows", and a screen must not show them as money
     */
    public record MonthOverTime(LocalDate month, BigDecimal income, BigDecimal spending, BigDecimal kept,
                                BigDecimal uncategorizedOut, BigDecimal uncategorizedIn,
                                int uncategorizedCount, boolean complete, boolean onRecord) {
    }

    /** @param amounts one figure per month of the window, in order: received for income, spent for an expense */
    public record CategorySeries(Long categoryId, String name, String kind, List<BigDecimal> amounts) {
    }

    public record OverTime(Long ledgerEntityId, List<MonthOverTime> months, List<CategorySeries> categories,
                           BigDecimal averageIncome, BigDecimal averageSpending, BigDecimal averageKept,
                           BigDecimal uncategorizedOut, BigDecimal uncategorizedIn, int uncategorizedCount,
                           String summary) {
    }

    public record PaidYear(int year, int count, BigDecimal total) {
    }

    public record PaidForBusiness(Long ledgerEntityId, String name, int count, BigDecimal total,
                                  List<PaidYear> years) {
    }

    /** The same year as a file: one row per category, then the summary lines. */
    @GetMapping("/year.csv")
    public org.springframework.http.ResponseEntity<String> yearCsv(
            @RequestParam(required = false) Integer year, @RequestParam(required = false) Long ledgerEntityId) {
        YearReview review = year(year, ledgerEntityId);
        var out = new StringBuilder("kind,category,rows,amount\n");
        for (CategoryYear c : review.categories()) {
            out.append(c.kind()).append(',').append(csv(c.name())).append(',').append(c.count()).append(',')
                .append(c.amount().setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()).append('\n');
        }
        out.append("summary,income,,").append(review.income().setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()).append('\n');
        out.append("summary,expenses,,").append(review.expenses().setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()).append('\n');
        out.append("summary,net,,").append(review.net().setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()).append('\n');
        out.append("summary,uncategorized out,").append(review.uncategorizedCount()).append(',')
            .append(review.uncategorizedOut().setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()).append('\n');
        String scope = review.entityName() == null ? "all" : review.entityName().replaceAll("[^A-Za-z0-9]+", "-");
        return org.springframework.http.ResponseEntity.ok()
            .header("Content-Disposition", "attachment; filename=\"year-" + review.year() + "-" + scope + ".csv\"")
            .contentType(org.springframework.http.MediaType.parseMediaType("text/csv; charset=utf-8"))
            .body(out.toString());
    }

    private static String csv(String value) {
        String v = value == null ? "" : value;
        return v.contains(",") || v.contains("\"") || v.contains("\n") ? "\"" + v.replace("\"", "\"\"") + "\"" : v;
    }

    /** @param amount income as received; for an expense category, spend as a positive figure */
    public record CategoryYear(Long categoryId, String name, String kind, BigDecimal amount, int count) {
    }

    public record YearReview(int year, Long ledgerEntityId, String entityName, BigDecimal income,
                             BigDecimal expenses, BigDecimal net, BigDecimal uncategorizedOut,
                             BigDecimal uncategorizedIn, int uncategorizedCount, List<CategoryYear> categories) {
    }

    /**
     * @param snapshotAccounts accounts in this figure valued from a holdings snapshot, not the ledger
     * @param oldestSnapshot the date of the oldest such snapshot; null when there are none
     * @param heldForOthers on the combined row, what is in books held for someone else and so not
     *     in {@code netWorth}; on a set of books that is held, all of it; otherwise zero
     */
    public record NetWorthRow(Long ledgerEntityId, BigDecimal netWorth, int snapshotAccounts,
                              LocalDate oldestSnapshot, BigDecimal heldForOthers) {
    }

    /**
     * @param targetAmount  what the month is held against; null with no target, or a yearly one
     * @param yearTarget    a yearly target's amount; null for any other
     * @param yearSpent     since January 1, to the end of {@code month}; null without a yearly target
     * @param yearRemaining below zero when the year is over; null for income. A fund's counts what it
     *                      carried in
     * @param yearCarriedIn what earlier years of a target that builds up left, below zero when they were
     *                      overdrawn; null for any other target
     */
    public record SpendRow(LocalDate month, Long categoryId, String categoryName, String categoryKind,
                           Long ledgerEntityId, BigDecimal netAmount, BigDecimal targetAmount,
                           BigDecimal remaining, int transactionCount, String targetCadence,
                           BigDecimal yearTarget, BigDecimal yearSpent, BigDecimal yearRemaining,
                           BigDecimal yearCarriedIn) {
    }

    /**
     * @param ledgerEntityId null on the combined row
     * @param moneyIn credits that are not transfers — income and refunds both, which is why it is
     *     not called income
     * @param uncategorizedOut debits still waiting for a category, the part of moneyOut that no
     *     spend-by-category figure includes
     */
    public record MonthlyTotalsRow(LocalDate month, Long ledgerEntityId, BigDecimal moneyOut,
                                   BigDecimal moneyIn, BigDecimal uncategorizedOut,
                                   int uncategorizedCount, int transactionCount) {
    }

    /** @param baseline {@code opening_balance}, {@code previous_checkpoint}, {@code full_history} or {@code stated} — see the method above */
    /**
     * @param datedNote null, or its account's sentence when the statements beside this one cancel its
     *                  difference: money dated either side of a closing day, and nothing missing
     */
    public record ReconciliationRow(Long statementId, Long accountId, LocalDate periodStart,
                                    LocalDate periodEnd, BigDecimal closingBalance,
                                    BigDecimal computedBalance, BigDecimal difference,
                                    boolean reconciled, String baseline, String datedNote) {
    }
}
