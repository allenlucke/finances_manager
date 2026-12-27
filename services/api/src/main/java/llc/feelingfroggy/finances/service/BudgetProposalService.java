package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import llc.feelingfroggy.finances.domain.Cadence;
import llc.feelingfroggy.finances.domain.Category;
import llc.feelingfroggy.finances.domain.CategoryKind;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import llc.feelingfroggy.finances.domain.EntityKind;
import llc.feelingfroggy.finances.domain.LedgerEntity;
import llc.feelingfroggy.finances.domain.Target;
import llc.feelingfroggy.finances.repo.CategoryRepository;
import llc.feelingfroggy.finances.repo.LedgerEntityRepository;
import llc.feelingfroggy.finances.repo.TargetRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * A first budget, worked out from what was actually spent: one monthly amount per expense category,
 * the average of the last few full months, with those months beside it. It reads and proposes. What a
 * person accepts becomes ordinary {@code target} rows; there is no second kind of budget.
 *
 * <p>A category bought now and then is proposed by the year: the same money, held against the year
 * rather than the month (see {@code v_spend_vs_target}).
 *
 * <p>The month under way is never in an average, and neither is a month before the first row of these
 * books: nobody knows what was spent in it, and taken as zero it would halve every figure.
 */
@Service
public class BudgetProposalService {

    private static final Set<Integer> SPANS = Set.of(3, 6, 12);
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("MMMM uuuu", Locale.US);

    /** Fewer months than this cannot show that something is bought only now and then. */
    private static final int ENOUGH_TO_CALL_YEARLY = 6;

    /** @param onRecord false for a month before the first row of these books: unknown, not zero */
    public record ProposalMonth(LocalDate month, boolean onRecord) {
    }

    /**
     * @param amounts       one figure per month of the window, in order, refunds taken off
     * @param average       over the months on record; null when nothing was spent in any of them
     * @param proposed      the average, or null when there is none or refunds came to as much
     * @param proposedYearly the same money for twelve months, from the average before it was rounded
     * @param proposedCadence "yearly" when it was spent on in fewer than half of the counted months
     *                      and there are enough of them to say so; otherwise "monthly"
     * @param cadenceReason why it is proposed by the year, in words; null when it is not
     * @param currentTarget the target already in effect, as it was entered; null when there is none
     */
    public record ProposedTarget(Long categoryId, String name, String parentName, List<BigDecimal> amounts,
                                 BigDecimal average, BigDecimal proposed, BigDecimal proposedYearly,
                                 String proposedCadence, String cadenceReason, BigDecimal currentTarget,
                                 String currentCadence) {
    }

    /** @param countedMonths how many months the averages are over: those on record */
    public record Proposal(int months, Long ledgerEntityId, List<ProposalMonth> window, int countedMonths,
                           List<ProposedTarget> categories, BigDecimal uncategorizedOut,
                           int uncategorizedCount, String summary) {
    }

    private final JdbcTemplate jdbc;
    private final CategoryRepository categories;
    private final LedgerEntityRepository entities;
    private final TargetRepository targets;
    private final Clock clock;

    public BudgetProposalService(JdbcTemplate jdbc, CategoryRepository categories,
                                 LedgerEntityRepository entities, TargetRepository targets, Clock clock) {
        this.jdbc = jdbc;
        this.categories = categories;
        this.entities = entities;
        this.targets = targets;
        this.clock = clock;
    }

    /** @param ledgerEntityId null for the household's own books: a target belongs to one set */
    @Transactional(readOnly = true)
    public Proposal propose(Long userId, int months, Long ledgerEntityId) {
        if (!SPANS.contains(months)) {
            throw new DomainRuleViolation("Choose the last 3, 6 or 12 full months.");
        }
        Long books = books(userId, ledgerEntityId);
        LocalDate thisMonth = LocalDate.now(clock).withDayOfMonth(1);
        LocalDate first = thisMonth.minusMonths(months);

        LocalDate firstRow = jdbc.queryForObject(
            "SELECT MIN(transaction_date) FROM v_transaction_line WHERE user_id = ? AND ledger_entity_id = ?",
            LocalDate.class, userId, books);
        LocalDate recordsFrom = firstRow == null ? thisMonth : firstRow.withDayOfMonth(1);
        var window = new ArrayList<ProposalMonth>();
        var index = new HashMap<LocalDate, Integer>();
        for (int i = 0; i < months; i++) {
            LocalDate month = first.plusMonths(i);
            index.put(month, i);
            window.add(new ProposalMonth(month, !month.isBefore(recordsFrom)));
        }
        int counted = (int) window.stream().filter(ProposalMonth::onRecord).count();

        Map<Long, List<BigDecimal>> spent = new HashMap<>();
        jdbc.query("""
            SELECT category_id, month, net_amount FROM v_monthly_category_spend
            WHERE user_id = ? AND ledger_entity_id = ? AND category_kind = 'expense'
              AND month >= ? AND month < ?
            """,
            rs -> {
                spent.computeIfAbsent(rs.getLong("category_id"),
                        id -> new ArrayList<>(Collections.nCopies(months, BigDecimal.ZERO)))
                    .set(index.get(rs.getObject("month", LocalDate.class)), rs.getBigDecimal("net_amount"));
            },
            userId, books, first, thisMonth);

        var open = new HashMap<Long, Target>();
        for (Target target : targets.findByUserIdOrderByEffectiveFromDesc(userId)) {
            if (target.getEffectiveTo() == null && target.getLedgerEntity().getId().equals(books)) {
                open.put(target.getCategory().getId(), target);
            }
        }

        var rows = new ArrayList<ProposedTarget>();
        for (Category category : categories.findByUserIdAndKindOrderByName(userId, CategoryKind.EXPENSE)) {
            List<BigDecimal> amounts = spent.get(category.getId());
            Target current = open.get(category.getId());
            if (amounts == null && current == null && !category.isActive()) {
                continue;
            }
            BigDecimal total = amounts == null ? null : amounts.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal average = total == null ? null
                : total.divide(BigDecimal.valueOf(counted), 2, RoundingMode.HALF_UP);
            boolean proposes = average != null && average.signum() > 0;
            // A month whose refunds came to as much as its spending is not one it was spent on.
            long spentIn = amounts == null ? 0 : amounts.stream().filter(a -> a.signum() > 0).count();
            boolean nowAndThen = proposes && counted >= ENOUGH_TO_CALL_YEARLY && spentIn * 2 < counted;
            rows.add(new ProposedTarget(category.getId(), category.getName(),
                category.getParent() == null ? null : category.getParent().getName(),
                amounts == null ? Collections.nCopies(months, BigDecimal.ZERO) : List.copyOf(amounts),
                average, proposes ? average : null,
                proposes ? total.multiply(BigDecimal.valueOf(12))
                    .divide(BigDecimal.valueOf(counted), 2, RoundingMode.HALF_UP) : null,
                (nowAndThen ? Cadence.YEARLY : Cadence.MONTHLY).code(),
                nowAndThen ? "spent in " + spentIn + " of " + counted + " months" : null,
                current == null ? null : current.getAmount(),
                current == null ? null : current.getCadence().code()));
        }
        // Largest first, then the ones with nothing to propose, by name: the sort keeps their order.
        rows.sort(Comparator.comparing(ProposedTarget::proposed,
            Comparator.nullsLast(Comparator.reverseOrder())));

        var waiting = jdbc.queryForMap("""
            SELECT COALESCE(SUM(spent), 0) AS money_out, COUNT(*) AS n FROM v_spending_line
            WHERE user_id = ? AND ledger_entity_id = ? AND category_id IS NULL
              AND transaction_date >= ? AND transaction_date < ?
            """, userId, books, first, thisMonth);

        return new Proposal(months, books, List.copyOf(window), counted, List.copyOf(rows),
            (BigDecimal) waiting.get("money_out"), ((Number) waiting.get("n")).intValue(), summary(months, window, counted));
    }

    private Long books(Long userId, Long ledgerEntityId) {
        if (ledgerEntityId != null) {
            return entities.findByIdAndUserId(ledgerEntityId, userId).map(LedgerEntity::getId)
                .orElseThrow(() -> new DomainRuleViolation("There is no such set of books."));
        }
        return entities.findByUserIdOrderByName(userId).stream()
            .filter(e -> e.getKind() == EntityKind.PERSONAL).findFirst().map(LedgerEntity::getId)
            .orElseThrow(() -> new DomainRuleViolation("There are no household books to make a budget for."));
    }

    private static String summary(int months, List<ProposalMonth> window, int counted) {
        if (counted == 0) {
            return "There is no full month on record yet, so there is no average to start from.";
        }
        String from = window.get(months - counted).month().format(MONTH);
        String to = window.get(months - 1).month().format(MONTH);
        String over = counted == 1 ? "Each amount is what was spent in " + to + ", the one full month"
            : "Each amount is the average of " + counted + " full months, " + from + " to " + to;
        return over + (counted < months ? (counted == 1 ? " on record." : ", which is all there is on record.") : ".")
            + " The month under way is left out.";
    }
}
