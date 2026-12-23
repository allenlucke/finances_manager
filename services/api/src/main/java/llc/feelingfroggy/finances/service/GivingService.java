package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * A giving plan (D-25): a share of chosen money in, month by month, against what was given.
 *
 * <p>Arithmetic over the ledger, like the recurring charges, so it lives here and not in the AI
 * service. Three rules, each of which changes the answer:
 * <ul>
 *   <li>The base is the money in under the categories the person chose, net of anything taken
 *       back out of them, in every set of books. It is not "all income": a reimbursement is not
 *       pay, and a transfer is never either.</li>
 *   <li>Given is what was spent under the giving category and its sub-categories, net of refunds.</li>
 *   <li>Each month's share is rounded to the cent and the total is the sum of the months, so the
 *       table adds up by hand.</li>
 * </ul>
 */
@Service
public class GivingService {

    private static final DateTimeFormatter LONG_DATE = DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.US);
    private static final DateTimeFormatter MONTH_NAME = DateTimeFormatter.ofPattern("MMMM", Locale.US);

    public record NamedCategory(Long id, String name) {
    }

    public record Plan(BigDecimal percent, LocalDate startsOn, NamedCategory givingCategory,
                       List<NamedCategory> incomeCategories) {
    }

    /** @param due this month's share of what came in; @param given what was given in the month */
    public record Month(LocalDate month, BigDecimal income, BigDecimal due, BigDecimal given) {
    }

    /**
     * @param plan   null when no plan has been set; everything else is then empty
     * @param behind the share less what was given: positive is short, negative is ahead
     */
    public record Report(Plan plan, List<Month> months, BigDecimal income, BigDecimal due,
                         BigDecimal given, BigDecimal behind, String summary) {
    }

    public record SavePlan(BigDecimal percent, LocalDate startsOn, Long givingCategoryId,
                           List<Long> incomeCategoryIds) {
    }

    private final JdbcTemplate jdbc;
    private final Clock clock;

    public GivingService(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public Report report(Long userId) {
        Optional<Long> planId = planId(userId);
        if (planId.isEmpty()) {
            return new Report(null, List.of(), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                BigDecimal.ZERO, "No giving plan is set.");
        }
        Plan plan = plan(planId.get());
        LocalDate today = LocalDate.now(clock);
        String share = percentText(plan.percent());
        String base = names(plan.incomeCategories());
        if (plan.startsOn().isAfter(today)) {
            return new Report(plan, List.of(), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                BigDecimal.ZERO, "Giving starts on " + plan.startsOn().format(LONG_DATE) + ": " + share
                    + " of what comes in as " + base + ".");
        }
        LocalDate firstMonth = plan.startsOn().withDayOfMonth(1);
        LocalDate thisMonth = today.withDayOfMonth(1);
        LocalDate end = thisMonth.plusMonths(1).minusDays(1);

        var income = new HashMap<LocalDate, BigDecimal>();
        jdbc.query("""
            SELECT date_trunc('month', r.transaction_date)::date AS month, SUM(r.signed_amount) AS total
            FROM v_transaction_resolved r
            WHERE r.user_id = ? AND r.is_transfer = false
              AND r.transaction_date >= ? AND r.transaction_date <= ?
              AND r.category_id IN (SELECT category_id FROM giving_plan_income WHERE plan_id = ?)
            GROUP BY 1
            """,
            rs -> {
                income.put(rs.getObject("month", LocalDate.class), rs.getBigDecimal("total"));
            },
            userId, plan.startsOn(), end, planId.get());
        var given = new HashMap<LocalDate, BigDecimal>();
        jdbc.query("""
            SELECT date_trunc('month', r.transaction_date)::date AS month, SUM(-r.signed_amount) AS total
            FROM v_transaction_resolved r
            WHERE r.user_id = ? AND r.is_transfer = false
              AND r.transaction_date >= ? AND r.transaction_date <= ?
              AND r.category_id IN (SELECT c.id FROM category c
                                    WHERE c.user_id = ? AND (c.id = ? OR c.parent_id = ?))
            GROUP BY 1
            """,
            rs -> {
                given.put(rs.getObject("month", LocalDate.class), rs.getBigDecimal("total"));
            },
            userId, plan.startsOn(), end, userId, plan.givingCategory().id(), plan.givingCategory().id());

        var months = new ArrayList<Month>();
        BigDecimal incomeTotal = BigDecimal.ZERO;
        BigDecimal dueTotal = BigDecimal.ZERO;
        BigDecimal givenTotal = BigDecimal.ZERO;
        for (LocalDate m = firstMonth; !m.isAfter(thisMonth); m = m.plusMonths(1)) {
            BigDecimal in = cents(income.getOrDefault(m, BigDecimal.ZERO));
            BigDecimal out = cents(given.getOrDefault(m, BigDecimal.ZERO));
            BigDecimal due = in.multiply(plan.percent()).divide(new BigDecimal("100"), 2, RoundingMode.HALF_UP);
            months.add(new Month(m, in, due, out));
            incomeTotal = incomeTotal.add(in);
            dueTotal = dueTotal.add(due);
            givenTotal = givenTotal.add(out);
        }
        BigDecimal behind = dueTotal.subtract(givenTotal);
        String standing = behind.signum() > 0 ? dollars(behind) + " short."
            : behind.signum() < 0 ? dollars(behind.negate()) + " ahead." : "Exactly on it.";
        String summary = "Since " + plan.startsOn().format(LONG_DATE) + ": " + dollars(incomeTotal)
            + " came in as " + base + ", " + share + " of that is " + dollars(dueTotal) + ", and "
            + dollars(givenTotal) + " was given. " + standing;
        return new Report(plan, List.copyOf(months), incomeTotal, dueTotal, givenTotal, behind, summary);
    }

    /**
     * The one sentence for the needs-a-look list, or nothing. Measured to the end of last month:
     * a month still under way is not behind, it is unfinished.
     */
    @Transactional(readOnly = true)
    public Optional<String> shortfall(Long userId) {
        Report report = report(userId);
        if (report.plan() == null || report.months().size() < 2) {
            return Optional.empty();
        }
        var closed = report.months().subList(0, report.months().size() - 1);
        BigDecimal due = closed.stream().map(Month::due).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal shortBy = due.subtract(report.given());
        if (shortBy.compareTo(BigDecimal.ONE) < 0) {
            return Optional.empty();
        }
        LocalDate last = closed.get(closed.size() - 1).month();
        return Optional.of("Giving is " + dollars(shortBy) + " short of " + percentText(report.plan().percent())
            + " of what came in through " + last.format(MONTH_NAME));
    }

    @Transactional
    public Report save(Long userId, SavePlan request) {
        if (request.percent() == null || request.percent().signum() <= 0
                || request.percent().compareTo(new BigDecimal("100")) > 0) {
            throw new DomainRuleViolation("The share is a percentage above 0 and at most 100.");
        }
        if (request.percent().scale() > 2) {
            throw new DomainRuleViolation("The share takes at most two decimal places.");
        }
        if (request.startsOn() == null) {
            throw new DomainRuleViolation("A giving plan needs the day it starts.");
        }
        List<Long> incomeIds = request.incomeCategoryIds() == null ? List.of()
            : request.incomeCategoryIds().stream().distinct().toList();
        if (incomeIds.isEmpty()) {
            throw new DomainRuleViolation("Choose at least one category whose money in the share is taken from.");
        }
        if (request.givingCategoryId() == null || !owns(userId, request.givingCategoryId())) {
            throw new DomainRuleViolation("Choose the category that giving is booked to.");
        }
        for (Long id : incomeIds) {
            if (!owns(userId, id)) {
                throw new DomainRuleViolation("One of the chosen categories does not exist.");
            }
            if (id.equals(request.givingCategoryId())) {
                throw new DomainRuleViolation("The giving category cannot also be money the share is taken from.");
            }
        }
        jdbc.update("DELETE FROM giving_plan WHERE user_id = ?", userId);
        Long planId = jdbc.queryForObject("""
            INSERT INTO giving_plan (user_id, percent, starts_on, giving_category_id)
            VALUES (?, ?, ?, ?) RETURNING id
            """, Long.class, userId, request.percent(), request.startsOn(), request.givingCategoryId());
        for (Long id : incomeIds) {
            jdbc.update("INSERT INTO giving_plan_income (plan_id, user_id, category_id) VALUES (?, ?, ?)",
                planId, userId, id);
        }
        return report(userId);
    }

    @Transactional
    public void remove(Long userId) {
        jdbc.update("DELETE FROM giving_plan WHERE user_id = ?", userId);
    }

    private Optional<Long> planId(Long userId) {
        return jdbc.query("SELECT id FROM giving_plan WHERE user_id = ?",
            (rs, i) -> rs.getLong("id"), userId).stream().findFirst();
    }

    private Plan plan(Long planId) {
        List<NamedCategory> incomeCategories = jdbc.query("""
            SELECT c.id, c.name FROM giving_plan_income i JOIN category c ON c.id = i.category_id
            WHERE i.plan_id = ? ORDER BY c.name
            """, (rs, i) -> new NamedCategory(rs.getLong("id"), rs.getString("name")), planId);
        return jdbc.queryForObject("""
            SELECT p.percent, p.starts_on, c.id, c.name
            FROM giving_plan p JOIN category c ON c.id = p.giving_category_id WHERE p.id = ?
            """,
            (rs, i) -> new Plan(rs.getBigDecimal("percent"), rs.getObject("starts_on", LocalDate.class),
                new NamedCategory(rs.getLong("id"), rs.getString("name")), incomeCategories),
            planId);
    }

    private boolean owns(Long userId, Long categoryId) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM category WHERE id = ? AND user_id = ?",
            Integer.class, categoryId, userId);
        return n != null && n == 1;
    }

    private static String names(List<NamedCategory> categories) {
        var names = categories.stream().map(NamedCategory::name).toList();
        return names.size() == 1 ? names.get(0)
            : String.join(", ", names.subList(0, names.size() - 1)) + " and " + names.get(names.size() - 1);
    }

    private static String percentText(BigDecimal percent) {
        return percent.stripTrailingZeros().toPlainString() + "%";
    }

    private static BigDecimal cents(BigDecimal amount) {
        return amount.setScale(2, RoundingMode.HALF_UP);
    }

    private static String dollars(BigDecimal amount) {
        return "$" + String.format(Locale.US, "%,.2f", amount);
    }
}
