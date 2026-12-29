package llc.feelingfroggy.finances.api;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Where the money went: spending by category for the same dates, account and search the ledger takes.
 * What counts as spending is decided in {@code v_spending_line} (D-11), and only added up here.
 */
@RestController
@RequestMapping("/api/v1/reports/spending-by-category")
public class SpendingController {

    private final JdbcTemplate jdbc;
    private final CurrentUser currentUser;
    private final Clock clock;

    public SpendingController(JdbcTemplate jdbc, CurrentUser currentUser, Clock clock) {
        this.jdbc = jdbc;
        this.currentUser = currentUser;
        this.clock = clock;
    }

    /**
     * With no account named this speaks for the household, so books held for someone else are left
     * out and what they spent is said apart. One account asked for by id is that account, whole, and
     * one set of books is those books, whichever kind they are.
     * One category, or what has none, narrows it as it narrows the ledger; of a split row only the
     * part filed there counts.
     */
    @GetMapping
    public SpendingByCategory spending(@RequestParam(required = false) LocalDate from,
                                       @RequestParam(required = false) LocalDate to,
                                       @RequestParam(required = false) Long accountId,
                                       @RequestParam(required = false) Long ledgerEntityId,
                                       @RequestParam(required = false) Long categoryId,
                                       @RequestParam(defaultValue = "false") boolean uncategorized,
                                       @RequestParam(defaultValue = "") String q) {
        LocalDate start = from == null ? LocalDate.now(clock).withDayOfMonth(1) : from;
        LocalDate end = to == null ? LocalDate.now(clock) : to;
        String text = "%" + TransactionController.likeText(q) + "%";
        var args = new ArrayList<Object>(List.of(currentUser.id(), start, end, text, text, uncategorized));
        String where = """
            WHERE s.user_id = ? AND s.transaction_date BETWEEN ? AND ?
              AND (lower(s.description) LIKE ? ESCAPE '!' OR lower(s.note) LIKE ? ESCAPE '!')
              AND (NOT ? OR s.category_id IS NULL)
            """;
        if (categoryId != null) {
            where += "  AND s.category_id = ?\n";
            args.add(categoryId);
        }
        if (ledgerEntityId != null) {
            where += "  AND s.ledger_entity_id = ?\n";
            args.add(ledgerEntityId);
        }
        String scope = ledgerEntityId != null ? "" : " AND e.kind <> 'held'\n";
        if (accountId != null) {
            scope = " AND s.account_id = ?\n";
            args.add(accountId);
        }

        List<CategorySpending> categories = jdbc.query("""
            SELECT s.category_id, s.category_name, SUM(s.spent) AS spent, COUNT(*) AS n, p.position
            FROM v_spending_line s
            JOIN ledger_entity e ON e.id = s.ledger_entity_id
            LEFT JOIN v_category_position p ON p.user_id = s.user_id AND p.category_id = s.category_id
            """ + where + scope + """
            GROUP BY s.category_id, s.category_name, p.position
            ORDER BY SUM(s.spent) DESC, s.category_name
            """,
            (rs, i) -> new CategorySpending(rs.getObject("category_id", Long.class),
                rs.getString("category_name"), rs.getBigDecimal("spent"), rs.getInt("n"),
                rs.getObject("position", Integer.class)),
            args.toArray());

        BigDecimal heldForOthers = accountId != null || ledgerEntityId != null ? BigDecimal.ZERO : jdbc.queryForObject("""
            SELECT COALESCE(SUM(s.spent), 0)
            FROM v_spending_line s
            JOIN ledger_entity e ON e.id = s.ledger_entity_id AND e.kind = 'held'
            """ + where, BigDecimal.class, args.toArray());

        BigDecimal total = categories.stream().map(CategorySpending::amount)
            .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal charted = categories.stream().map(CategorySpending::amount)
            .filter(amount -> amount.signum() > 0).reduce(BigDecimal.ZERO, BigDecimal::add);
        return new SpendingByCategory(start, end, accountId, total, charted, heldForOthers, categories);
    }

    /**
     * @param categoryId null for money out that has no category yet
     * @param amount     spent, refunds taken off; zero or below when they came to as much or more
     * @param position   the category's place among all of them by everything ever spent; it picks a
     *                   colour that stays the same from one view to the next. Null with no category
     */
    public record CategorySpending(Long categoryId, String name, BigDecimal amount, int count,
                                   Integer position) {
    }

    /**
     * @param total         all of the amounts, the ones below zero included
     * @param charted       only the amounts above zero: the whole that a share is a share of
     * @param heldForOthers what was spent in books held for someone else, which is in neither figure
     */
    public record SpendingByCategory(LocalDate from, LocalDate to, Long accountId, BigDecimal total,
                                     BigDecimal charted, BigDecimal heldForOthers,
                                     List<CategorySpending> categories) {
    }
}
