package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import llc.feelingfroggy.finances.domain.Cadence;
import llc.feelingfroggy.finances.domain.CategoryKind;
import llc.feelingfroggy.finances.domain.Dates;
import llc.feelingfroggy.finances.domain.Target;
import llc.feelingfroggy.finances.repo.TargetRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Does the plan add up? A year of the targets in effect on one day, against a year's income, and what
 * was spent under categories that have no target. The only place these figures are worked out.
 *
 * <p>A target becomes a yearly figure by how often it comes round: 52 weeks, 12 months, 4 quarters.
 * Income is what the income targets say when there are any, and otherwise what came in; the answer
 * says which, and never adds the two.
 */
@Service
public class BudgetPlanService {

    private static final int YEAR = 12;
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("MMMM uuuu", Locale.US);

    /** The targets of one cadence: {@code amount} as entered, {@code perYear} the same for a year. */
    public record Part(Cadence cadence, int count, BigDecimal amount, BigDecimal perYear) {
    }

    /** Of the planned spending, the yearly targets that build up from year to year. */
    public record SetAside(int count, BigDecimal perYear, String sentence) {
    }

    /**
     * One category's target for spending, as entered and for a year.
     *
     * @param carriesForward it is a fund; what it carried in is not in {@code perYear}
     * @param position       its place among all categories by everything ever spent, which picks its colour;
     *                       null when nothing ever was
     */
    public record Planned(Long categoryId, String name, Cadence cadence, BigDecimal amount, BigDecimal perYear,
                          boolean carriesForward, Integer position) {
    }

    /**
     * @param setAside   null when no target builds up. What a fund carried in is not in any of it
     * @param categories every one of the targets, the largest first; they add up to {@code perYear}
     */
    public record Spending(int count, BigDecimal perYear, List<Part> parts, String sentence, SetAside setAside,
                           List<Planned> categories) {
    }

    /**
     * @param basis     "targets", "received", or "none" when neither says anything
     * @param perYear   null when the basis is "none"
     * @param received  what came in under income categories over the months on record, whatever the basis
     * @param notCounted with income targets, what came in under income categories that have none
     */
    public record Income(String basis, BigDecimal perYear, List<Part> parts, BigDecimal received,
                         BigDecimal notCounted, String sentence) {
    }

    public record Unplanned(Long categoryId, String name, BigDecimal spent) {
    }

    /** Spending over the months on record under categories with no target, the largest first. */
    public record NotPlanned(BigDecimal total, List<Unplanned> categories, BigDecimal uncategorizedOut,
                             int uncategorizedCount, String sentence) {
    }

    /** Targets that begin after the plan's day, and so are not in it. */
    public record Later(int count, LocalDate first, String sentence) {
    }

    /**
     * @param on          the day whose targets these are
     * @param when        the same in words
     * @param targetCount how many targets are in effect that day, income included; 0 is no plan at all
     * @param monthsOnRecord how many of the last 12 full months, {@code from} to {@code to}, there is a
     *                    record of
     * @param difference  income less planned spending for a year; null with no income to go by, or no plan
     * @param verdict     the difference in words
     * @param later       null when nothing starts later
     */
    public record Plan(Long ledgerEntityId, LocalDate on, String when, int targetCount, LocalDate from,
                       LocalDate to, int monthsOnRecord, Spending spending, Income income,
                       BigDecimal difference, String verdict, NotPlanned notPlanned, Later later) {
    }

    private record Moved(Long categoryId, String name, BigDecimal amount) {
    }

    private final JdbcTemplate jdbc;
    private final TargetRepository targets;
    private final BudgetBooks whichBooks;
    private final Clock clock;

    public BudgetPlanService(JdbcTemplate jdbc, TargetRepository targets, BudgetBooks whichBooks, Clock clock) {
        this.jdbc = jdbc;
        this.targets = targets;
        this.whichBooks = whichBooks;
        this.clock = clock;
    }

    /**
     * @param ledgerEntityId null for the household's own books
     * @param day            null for today, or the first day any target starts when none is in effect today
     */
    @Transactional(readOnly = true)
    public Plan plan(Long userId, Long ledgerEntityId, LocalDate day) {
        Long books = whichBooks.resolve(userId, ledgerEntityId);
        LocalDate today = LocalDate.now(clock);
        List<Target> all = targets.findByUserIdOrderByEffectiveFromDesc(userId).stream()
            .filter(t -> t.getLedgerEntity().getId().equals(books)).toList();

        LocalDate on = day == null ? today : day;
        boolean noneToday = day == null && all.stream().noneMatch(t -> t.appliesOn(today));
        if (noneToday) {
            on = firstAfter(all, today) == null ? today : firstAfter(all, today);
        }
        LocalDate chosen = on;
        List<Target> inEffect = all.stream().filter(t -> t.appliesOn(chosen)).toList();
        List<Target> expenses = ofKind(inEffect, CategoryKind.EXPENSE);
        List<Target> incomes = ofKind(inEffect, CategoryKind.INCOME);

        LocalDate thisMonth = today.withDayOfMonth(1);
        LocalDate first = thisMonth.minusMonths(YEAR);
        LocalDate known = whichBooks.firstMonth(userId, books).orElse(thisMonth);
        LocalDate from = known.isAfter(first) ? known : first;
        int months = (int) Math.max(0, ChronoUnit.MONTHS.between(from, thisMonth));
        String span = months == YEAR ? "the last 12 full months"
            : months == 1 ? "the one full month on record" : "the " + months + " full months on record";

        Spending spending = spending(expenses, positions(userId));
        Income income = income(incomes, moved(userId, books, CategoryKind.INCOME, first, thisMonth), months, span, from,
            thisMonth.minusMonths(1));
        // Nothing planned is not a plan that leaves everything over.
        BigDecimal difference = inEffect.isEmpty() || income.perYear() == null ? null : income.perYear().subtract(spending.perYear());

        return new Plan(books, on, inEffect.isEmpty() ? noPlan(on, today) : when(on, today, noneToday), inEffect.size(), first, thisMonth.minusDays(1), months,
            spending, income, difference,
            inEffect.isEmpty() ? "With no target in effect there is no plan to add up." : verdict(difference),
            notPlanned(userId, books, expenses, first, thisMonth, months, span), later(all, on));
    }

    private static List<Target> ofKind(List<Target> targets, CategoryKind kind) {
        return targets.stream().filter(t -> t.getCategory().getKind() == kind).toList();
    }

    private static LocalDate firstAfter(List<Target> targets, LocalDate day) {
        return targets.stream().map(Target::getEffectiveFrom).filter(from -> from.isAfter(day))
            .min(LocalDate::compareTo).orElse(null);
    }

    private static String noPlan(LocalDate on, LocalDate today) {
        return "No target is in effect " + (on.equals(today) ? "today" : "on " + Dates.date(on)) + ".";
    }

    private static String when(LocalDate on, LocalDate today, boolean noneToday) {
        if (on.equals(today)) {
            return "This is the plan by the targets in effect today.";
        }
        if (on.isBefore(today)) {
            return "This is the plan as it stood on " + Dates.date(on) + ".";
        }
        return (noneToday ? "No target is in effect today. " : "") + "This is the plan from " + Dates.date(on) + ".";
    }

    private static Later later(List<Target> all, LocalDate on) {
        LocalDate first = firstAfter(all, on);
        if (first == null) {
            return null;
        }
        int count = (int) all.stream().filter(t -> t.getEffectiveFrom().isAfter(on)).count();
        return new Later(count, first, count == 1
            ? "1 target starts later, on " + Dates.date(first) + ". It is not in this plan."
            : count + " targets start later, the first on " + Dates.date(first) + ". They are not in this plan.");
    }

    private static Spending spending(List<Target> expenses, Map<Long, Integer> positions) {
        List<Part> parts = parts(expenses);
        BigDecimal perYear = perYear(parts);
        return new Spending(expenses.size(), perYear, parts, expenses.isEmpty()
            ? "No spending has a target." : words(parts, perYear), setAside(expenses), planned(expenses, positions));
    }

    private static List<Planned> planned(List<Target> expenses, Map<Long, Integer> positions) {
        return expenses.stream()
            .map(t -> new Planned(t.getCategory().getId(), t.getCategory().getName(), t.getCadence(), t.getAmount(),
                aYear(t.getAmount(), t.getCadence()), t.isCarriesForward(), positions.get(t.getCategory().getId())))
            .sorted(Comparator.comparing(Planned::perYear).reversed().thenComparing(Planned::name)).toList();
    }

    /** The same places the spending donut takes its colours from. */
    private Map<Long, Integer> positions(Long userId) {
        var positions = new HashMap<Long, Integer>();
        jdbc.query("SELECT category_id, position FROM v_category_position WHERE user_id = ?",
            rs -> {
                positions.put(rs.getLong("category_id"), rs.getInt("position"));
            }, userId);
        return positions;
    }

    private static BigDecimal aYear(BigDecimal amount, Cadence cadence) {
        return amount.multiply(BigDecimal.valueOf(cadence.timesAYear()));
    }

    private static SetAside setAside(List<Target> expenses) {
        List<Target> funds = expenses.stream().filter(Target::isCarriesForward)
            .sorted(Comparator.comparing(t -> t.getCategory().getName())).toList();
        if (funds.isEmpty()) {
            return null;
        }
        BigDecimal perYear = sum(funds.stream().map(Target::getAmount).toList());
        return new SetAside(funds.size(), perYear, "Of that, " + dollars(perYear) + " a year is set aside in "
            + (funds.size() == 1 ? "1 fund that builds" : funds.size() + " funds that build") + " up from year to year ("
            + funds.stream().map(t -> t.getCategory().getName()).collect(Collectors.joining(", ")) + ").");
    }

    private static List<Part> parts(List<Target> targets) {
        var parts = new ArrayList<Part>();
        for (Cadence cadence : List.of(Cadence.MONTHLY, Cadence.WEEKLY, Cadence.QUARTERLY, Cadence.YEARLY)) {
            List<BigDecimal> amounts = targets.stream().filter(t -> t.getCadence() == cadence)
                .map(Target::getAmount).toList();
            if (!amounts.isEmpty()) {
                BigDecimal amount = sum(amounts);
                parts.add(new Part(cadence, amounts.size(), amount, aYear(amount, cadence)));
            }
        }
        return parts;
    }

    private static BigDecimal perYear(List<Part> parts) {
        return sum(parts.stream().map(Part::perYear).toList());
    }

    private static BigDecimal sum(List<BigDecimal> amounts) {
        return amounts.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /** "$4,210.00 a month in 14 monthly targets, and $9,800.00 a year in 6 yearly ones: $60,320.00 a year." */
    private static String words(List<Part> parts, BigDecimal perYear) {
        var said = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            Part part = parts.get(i);
            if (i > 0) {
                said.append(i == parts.size() - 1 ? ", and " : ", ");
            }
            said.append(dollars(part.amount())).append(switch (part.cadence()) {
                case WEEKLY -> " a week";
                case MONTHLY -> " a month";
                case QUARTERLY -> " a quarter";
                case YEARLY -> " a year";
            }).append(" in ").append(part.count()).append(' ').append(part.cadence().code()).append(i == 0
                ? (part.count() == 1 ? " target" : " targets") : (part.count() == 1 ? " one" : " ones"));
            if (part.cadence() == Cadence.WEEKLY) {
                said.append(" (52 weeks to a year)");
            } else if (part.cadence() == Cadence.QUARTERLY) {
                said.append(" (4 quarters to a year)");
            }
        }
        boolean yearlyOnly = parts.size() == 1 && parts.getFirst().cadence() == Cadence.YEARLY;
        return said + (yearlyOnly ? "." : ": " + dollars(perYear) + " a year.");
    }

    private static Income income(List<Target> expected, List<Moved> moved, int months, String span, LocalDate from,
                                 LocalDate lastMonth) {
        // The view says "spent", so what came in is negative there.
        List<Moved> came = moved.stream().map(m -> new Moved(m.categoryId(), m.name(), m.amount().negate())).toList();
        BigDecimal received = sum(came.stream().map(Moved::amount).toList());

        if (!expected.isEmpty()) {
            var named = expected.stream().map(t -> t.getCategory().getId()).collect(Collectors.toSet());
            List<Moved> others = came.stream().filter(m -> !named.contains(m.categoryId()))
                .filter(m -> m.amount().signum() > 0).toList();
            BigDecimal notCounted = sum(others.stream().map(Moved::amount).toList());
            List<Part> parts = parts(expected);
            BigDecimal perYear = perYear(parts);
            return new Income("targets", perYear, parts, received, notCounted,
                "From your income targets. " + words(parts, perYear) + (others.isEmpty() ? ""
                    : " Not counted: " + dollars(notCounted) + " that came in over " + span
                        + " under income categories with no target ("
                        + others.stream().map(Moved::name).collect(Collectors.joining(", ")) + ")."));
        }
        if (months == 0 || received.signum() <= 0) {
            return new Income("none", null, List.of(), received, BigDecimal.ZERO, months == 0
                ? "No income has a target, and there is no full month on record to go by."
                : "No income has a target, and none came in over " + span + ".");
        }
        if (months == YEAR) {
            return new Income("received", received, List.of(), received, BigDecimal.ZERO,
                "This is what came in over the last 12 full months, " + from.format(MONTH) + " to "
                    + lastMonth.format(MONTH) + ". No income has a target.");
        }
        BigDecimal atThatRate = received.multiply(BigDecimal.valueOf(YEAR))
            .divide(BigDecimal.valueOf(months), 2, RoundingMode.HALF_UP);
        return new Income("received", atThatRate, List.of(), received, BigDecimal.ZERO,
            "Only " + months + " of the last 12 full months " + (months == 1 ? "is" : "are") + " on record. "
                + dollars(received) + " came in over " + (months == 1 ? "it" : "them")
                + ", and this is the same rate for 12 months. No income has a target.");
    }

    private static String verdict(BigDecimal difference) {
        if (difference == null) {
            return "There is no income to hold the plan against, so it cannot say what is left.";
        }
        return switch (difference.signum()) {
            case 1 -> "The plan leaves " + dollars(difference) + " a year unplanned.";
            case -1 -> "The plan is " + dollars(difference) + " a year more than comes in.";
            default -> "The plan uses exactly what comes in.";
        };
    }

    private NotPlanned notPlanned(Long userId, Long books, List<Target> expenses, LocalDate first, LocalDate thisMonth,
                                  int months, String span) {
        var planned = new HashSet<Long>();
        expenses.forEach(t -> planned.add(t.getCategory().getId()));
        List<Unplanned> without = moved(userId, books, CategoryKind.EXPENSE, first, thisMonth).stream()
            // Refunds that came to as much as the spending leave nothing to plan for.
            .filter(m -> !planned.contains(m.categoryId()) && m.amount().signum() > 0)
            .map(m -> new Unplanned(m.categoryId(), m.name(), m.amount())).toList();
        BigDecimal total = sum(without.stream().map(Unplanned::spent).toList());

        var waiting = jdbc.queryForMap("""
            SELECT COALESCE(SUM(spent), 0) AS money_out, COUNT(*) AS n FROM v_spending_line
            WHERE user_id = ? AND ledger_entity_id = ? AND category_id IS NULL
              AND transaction_date >= ? AND transaction_date < ?
            """, userId, books, first, thisMonth);
        BigDecimal waitingOut = (BigDecimal) waiting.get("money_out");
        int waitingCount = ((Number) waiting.get("n")).intValue();

        String said;
        if (months == 0) {
            said = "There is no full month on record, so it cannot say what is spent without a target.";
        } else if (without.isEmpty()) {
            said = "No category had spending in " + span + " without having a target.";
        } else {
            said = (without.size() == 1 ? "1 category has" : without.size() + " categories have")
                + " no target and had spending in " + span + ". It came to " + dollars(total)
                + ", and none of it is in the plan.";
        }
        if (waitingCount > 0) {
            said += " " + (waitingCount == 1 ? "1 transaction" : waitingCount + " transactions") + " worth "
                + dollars(waitingOut) + " in those months " + (waitingCount == 1 ? "has" : "have")
                + " no category yet, so " + (waitingCount == 1 ? "it is" : "they are") + " not counted here either.";
        }
        return new NotPlanned(total, without, waitingOut, waitingCount, said);
    }

    /** By category over the window, transfers out and splits in their parts, the largest first. */
    private List<Moved> moved(Long userId, Long books, CategoryKind kind, LocalDate from, LocalDate until) {
        return jdbc.query("""
            SELECT category_id, category_name, SUM(net_amount) AS net FROM v_monthly_category_spend
            WHERE user_id = ? AND ledger_entity_id = ? AND category_kind = ? AND month >= ? AND month < ?
            GROUP BY category_id, category_name
            ORDER BY ABS(SUM(net_amount)) DESC, category_name
            """,
            (rs, i) -> new Moved(rs.getLong("category_id"), rs.getString("category_name"), rs.getBigDecimal("net")),
            userId, books, kind.code(), from, until);
    }

    private static String dollars(BigDecimal amount) {
        return String.format(Locale.US, "$%,.2f", amount.abs());
    }
}
