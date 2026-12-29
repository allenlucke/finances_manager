package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import llc.feelingfroggy.finances.domain.Dates;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * A giving plan (D-25): a share of chosen money in, month by month, against what was given.
 * The owner calls it tithing, so every sentence here says tithing; the code keeps the name giving.
 *
 * <p>Arithmetic over the ledger, like the recurring charges, so it lives here and not in the AI
 * service. The rules, each of which changes the answer:
 * <ul>
 *   <li>The base is the money in under the categories the person chose, net of anything taken
 *       back out of them, in every set of books. It is not "all income": a reimbursement is not
 *       pay, and a transfer is never either.</li>
 *   <li>Given is what was spent under the giving category and its sub-categories, net of refunds.</li>
 *   <li>Each month's share is rounded to the cent and the total is the sum of the months, so the
 *       table adds up by hand.</li>
 *   <li>Books held for someone else are in neither side: that money is not this household's to
 *       give from.</li>
 *   <li>When the plan says so, money taken out of investments joins the base: only the gain from
 *       an ordinary account, because what was put in was counted when it was earned, and all of it
 *       from a retirement account, because that never was. Where the gain cannot be worked out the
 *       withdrawal is listed and counted apart, never taken as zero.</li>
 *   <li>An exception is a category left out on purpose, with the reason a person gave. What came
 *       in under it is worked out exactly as the base is, and shown, and is in none of the
 *       plan's figures.</li>
 * </ul>
 */
@Service
public class GivingService {

    private static final DateTimeFormatter MONTH_NAME = DateTimeFormatter.ofPattern("MMMM", Locale.US);

    public record NamedCategory(Long id, String name) {
    }

    /** A category the plan leaves out on purpose, and the reason a person typed. */
    public record PlanException(NamedCategory category, String reason) {
    }

    public record Plan(BigDecimal percent, LocalDate startsOn, NamedCategory givingCategory,
                       List<NamedCategory> incomeCategories, boolean countWithdrawals,
                       List<PlanException> exceptions) {
    }

    /** @param cameIn net money in under one exception in the month */
    public record LeftOutMonth(LocalDate month, BigDecimal cameIn) {
    }

    /**
     * What came in under one exception since the plan started. In none of the plan's figures.
     *
     * @param months   the same months as the report's
     * @param total    the months added up
     * @param sentence all of it as a person reads it, with the reason
     */
    public record LeftOut(NamedCategory category, String reason, List<LeftOutMonth> months,
                          BigDecimal total, String sentence) {
    }

    /**
     * @param income         money in under the chosen categories, and nothing else
     * @param investmentGain what counted of the money taken out of investments in the month
     * @param due            the month's share of the two together
     * @param given          what was given in the month
     */
    public record Month(LocalDate month, BigDecimal income, BigDecimal investmentGain, BigDecimal due,
                        BigDecimal given) {
    }

    /**
     * Money that left the household's investments.
     *
     * @param counted how much of it joins the base; null when that could not be worked out
     * @param how     the arithmetic, or the reason there is none, in a sentence
     */
    public record Withdrawal(Long transactionId, LocalDate date, String accountName, String description,
                             BigDecimal amount, BigDecimal counted, String how) {
    }

    /**
     * @param plan        null when no plan has been set; everything else is then empty
     * @param behind      the share less what was given: positive is short, negative is ahead
     * @param closed      the same to the end of last month; null before a month has finished
     * @param withdrawals oldest first; empty when the plan does not count them
     * @param unresolved  how many withdrawals are in none of these figures, because their gain
     *                    could not be worked out
     * @param exceptions  what the plan leaves out on purpose, and what came in under each
     */
    public record Report(Plan plan, List<Month> months, BigDecimal income, BigDecimal investmentGain,
                         BigDecimal due, BigDecimal given, BigDecimal behind, Closed closed,
                         List<Withdrawal> withdrawals, int unresolved, List<LeftOut> exceptions, String summary) {

        /** A report with nothing to add up yet, only a sentence. */
        static Report only(Plan plan, List<LeftOut> exceptions, String summary) {
            return new Report(plan, List.of(), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                BigDecimal.ZERO, BigDecimal.ZERO, null, List.of(), 0, exceptions, summary);
        }
    }

    /**
     * How the plan stands when only finished months are asked for their share. A month still under way
     * is not behind, it is unfinished; what was given in it counts, because it catches up.
     *
     * @param through the first day of the last finished month
     * @param due     the share of those months
     * @param behind  that share less everything given so far: positive is short, negative is ahead
     */
    public record Closed(LocalDate through, BigDecimal due, BigDecimal behind) {
    }

    public record SaveException(Long categoryId, String reason) {
    }

    /**
     * Saving replaces the plan, it does not amend it.
     *
     * @param countWithdrawals null means no
     * @param exceptions       null means none
     */
    public record SavePlan(BigDecimal percent, LocalDate startsOn, Long givingCategoryId,
                           List<Long> incomeCategoryIds, Boolean countWithdrawals,
                           List<SaveException> exceptions) {
    }

    private static final int LONGEST_REASON = 200;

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
            return Report.only(null, List.of(), "No tithing plan is set.");
        }
        Plan plan = plan(planId.get());
        LocalDate today = LocalDate.now(clock);
        String share = percentText(plan.percent());
        String base = names(plan.incomeCategories());
        if (plan.startsOn().isAfter(today)) {
            return Report.only(plan,
                plan.exceptions().stream().map(e -> leftOut(plan, e, List.of(), Map.of())).toList(),
                "Tithing starts on " + Dates.date(plan.startsOn()) + ": " + share
                    + " of what comes in as " + base + leftOutCount(plan) + ".");
        }
        LocalDate firstMonth = plan.startsOn().withDayOfMonth(1);
        LocalDate thisMonth = today.withDayOfMonth(1);
        LocalDate end = thisMonth.plusMonths(1).minusDays(1);

        var income = cameIn(userId, plan.startsOn(), end, plan.incomeCategories());
        var given = new HashMap<LocalDate, BigDecimal>();
        jdbc.query("""
            SELECT date_trunc('month', r.transaction_date)::date AS month, SUM(-r.signed_amount) AS total
            FROM v_transaction_line r
            WHERE r.user_id = ? AND r.is_transfer = false
              AND r.transaction_date >= ? AND r.transaction_date <= ?
              AND r.ledger_entity_id NOT IN (SELECT id FROM ledger_entity WHERE kind = 'held')
              AND r.category_id IN (SELECT c.id FROM category c
                                    WHERE c.user_id = ? AND (c.id = ? OR c.parent_id = ?))
            GROUP BY 1
            """,
            rs -> {
                given.put(rs.getObject("month", LocalDate.class), rs.getBigDecimal("total"));
            },
            userId, plan.startsOn(), end, userId, plan.givingCategory().id(), plan.givingCategory().id());

        List<Withdrawal> withdrawals = plan.countWithdrawals()
            ? withdrawals(userId, plan.startsOn(), end) : List.of();
        var gains = new HashMap<LocalDate, BigDecimal>();
        int unresolved = 0;
        for (Withdrawal w : withdrawals) {
            if (w.counted() == null) {
                unresolved++;
            } else {
                gains.merge(w.date().withDayOfMonth(1), w.counted(), BigDecimal::add);
            }
        }

        var months = new ArrayList<Month>();
        BigDecimal incomeTotal = BigDecimal.ZERO;
        BigDecimal gainTotal = BigDecimal.ZERO;
        BigDecimal dueTotal = BigDecimal.ZERO;
        BigDecimal givenTotal = BigDecimal.ZERO;
        for (LocalDate m = firstMonth; !m.isAfter(thisMonth); m = m.plusMonths(1)) {
            BigDecimal in = cents(income.getOrDefault(m, BigDecimal.ZERO));
            BigDecimal out = cents(given.getOrDefault(m, BigDecimal.ZERO));
            BigDecimal gain = cents(gains.getOrDefault(m, BigDecimal.ZERO));
            BigDecimal due = in.add(gain).multiply(plan.percent())
                .divide(new BigDecimal("100"), 2, RoundingMode.HALF_UP);
            months.add(new Month(m, in, gain, due, out));
            incomeTotal = incomeTotal.add(in);
            gainTotal = gainTotal.add(gain);
            dueTotal = dueTotal.add(due);
            givenTotal = givenTotal.add(out);
        }
        var monthStarts = months.stream().map(Month::month).toList();
        var exceptions = plan.exceptions().stream()
            .map(e -> leftOut(plan, e, monthStarts,
                cameIn(userId, plan.startsOn(), end, List.of(e.category()))))
            .toList();
        BigDecimal behind = dueTotal.subtract(givenTotal);
        String standing = behind.signum() > 0 ? dollars(behind) + " short."
            : behind.signum() < 0 ? dollars(behind.negate()) + " ahead." : "Exactly on it.";
        String summary = "Since " + Dates.date(plan.startsOn()) + ": " + dollars(incomeTotal)
            + " came in as " + base
            + (withdrawals.isEmpty() ? ", "
                : ", and " + dollars(gainTotal) + " of gain came out of investments; ")
            + share + " of that is " + dollars(dueTotal) + ", and "
            + dollars(givenTotal) + " was tithed" + leftOutCount(plan) + ". " + standing;
        if (unresolved > 0) {
            summary += unresolved == 1
                ? " 1 withdrawal from investments could not be worked out and is not in these figures."
                : " " + unresolved + " withdrawals from investments could not be worked out and are not in these figures.";
        }
        return new Report(plan, List.copyOf(months), incomeTotal, gainTotal, dueTotal, givenTotal, behind,
            closed(months, givenTotal), withdrawals, unresolved, exceptions, summary);
    }

    /**
     * Money in under these categories by month, net, in every set of books but those held for
     * someone else. The base and the exceptions are both read here, so they cannot follow
     * different rules. A category counts itself only, not its sub-categories. A month with no
     * rows has no entry.
     */
    private Map<LocalDate, BigDecimal> cameIn(Long userId, LocalDate from, LocalDate to,
                                              List<NamedCategory> categories) {
        var args = new ArrayList<Object>(List.of(userId, from, to));
        categories.forEach(c -> args.add(c.id()));
        var byMonth = new HashMap<LocalDate, BigDecimal>();
        jdbc.query("""
            SELECT date_trunc('month', r.transaction_date)::date AS month, SUM(r.signed_amount) AS total
            FROM v_transaction_line r
            WHERE r.user_id = ? AND r.is_transfer = false
              AND r.transaction_date >= ? AND r.transaction_date <= ?
              AND r.ledger_entity_id NOT IN (SELECT id FROM ledger_entity WHERE kind = 'held')
              AND r.category_id IN (%s)
            GROUP BY 1
            """.formatted(String.join(", ", Collections.nCopies(categories.size(), "?"))),
            rs -> {
                byMonth.put(rs.getObject("month", LocalDate.class), rs.getBigDecimal("total"));
            },
            args.toArray());
        return byMonth;
    }

    private static LeftOut leftOut(Plan plan, PlanException exception, List<LocalDate> monthStarts,
                                   Map<LocalDate, BigDecimal> cameIn) {
        var months = monthStarts.stream()
            .map(m -> new LeftOutMonth(m, cents(cameIn.getOrDefault(m, BigDecimal.ZERO))))
            .toList();
        BigDecimal total = months.stream().map(LeftOutMonth::cameIn).reduce(BigDecimal.ZERO, BigDecimal::add);
        String start = Dates.date(plan.startsOn());
        String what = cameIn.isEmpty() ? "nothing has come in yet, counting from " + start + "."
            : total.signum() < 0 ? dollars(total.negate()) + " more went out than came in since " + start
                + ", and none of it is in the tithe."
            : dollars(total) + " came in since " + start + " and is not tithed here.";
        String reason = exception.reason();
        String stop = reason.matches("(?s).*[.!?]") ? "" : ".";
        return new LeftOut(exception.category(), reason, months, total,
            exception.category().name() + ": " + what + " Why: " + reason + stop);
    }

    /** "; 1 category is left out on purpose", or nothing. */
    private static String leftOutCount(Plan plan) {
        int n = plan.exceptions().size();
        return n == 0 ? "" : n == 1 ? "; 1 category is left out on purpose"
            : "; " + n + " categories are left out on purpose";
    }

    /**
     * Money that left the household's own investment accounts, oldest first.
     *
     * <p>Judged by the ACCOUNT's books, not the row's: a wire to the business is booked to the
     * business and still came out of the household's investments. A transfer with no other account
     * named is cash changing form inside the account (a purchase, a reinvestment, a fee), and one
     * to another investment account has not come out; neither is here, except a transfer worded as
     * a wire or funds transfer whose other side is unknown, which is listed undecided.
     */
    private List<Withdrawal> withdrawals(Long userId, LocalDate from, LocalDate to) {
        return jdbc.query("""
            SELECT r.id, r.account_id, r.account_type, a.name AS account_name, r.transaction_date,
                   r.description, r.amount,
                   (r.is_transfer AND r.transfer_account_id IS NULL) AS destination_unknown
            FROM v_transaction_resolved r
            JOIN account a ON a.id = r.account_id
            JOIN ledger_entity home ON home.id = a.ledger_entity_id AND home.kind = 'personal'
            LEFT JOIN account other ON other.id = r.transfer_account_id
            WHERE r.user_id = ? AND r.direction = 'debit'
              AND r.transaction_date >= ? AND r.transaction_date <= ?
              AND r.account_type IN ('brokerage', 'retirement')
              AND (r.is_transfer = false OR other.account_type NOT IN ('brokerage', 'retirement')
                   OR (r.transfer_account_id IS NULL AND r.description ~* ?))
            ORDER BY r.transaction_date, r.id
            """,
            (rs, i) -> {
                LocalDate date = rs.getObject("transaction_date", LocalDate.class);
                BigDecimal amount = cents(rs.getBigDecimal("amount"));
                Counted counted = rs.getBoolean("destination_unknown")
                    ? new Counted(null, "Not counted yet: this reads as money sent out, and the account that"
                        + " received it is not known. Say which account it went to, or that it is not a transfer.")
                    : "retirement".equals(rs.getString("account_type"))
                    ? new Counted(amount, "Retirement money, counted in full.")
                    : gainIn(rs.getLong("account_id"), date, amount);
                return new Withdrawal(rs.getLong("id"), date, rs.getString("account_name"),
                    rs.getString("description"), amount, counted.amount(), counted.how());
            },
            userId, from, to, SENT_OUT);
    }

    /**
     * The words a brokerage's history uses for money sent to a bank. A transfer that names no other
     * account is nearly always a purchase, but one worded like this left the account, and the
     * importer could not pair it (two candidates, or the bank's side not yet brought in). Skipping
     * it would lose a withdrawal without a word, so it is listed as undecided instead. The same two
     * phrases the history parser reads as a transfer; its catch-all "transfer" is left out because
     * it also matches moves between positions.
     */
    private static final String SENT_OUT = "electronic\\s+funds\\s+transfer|wire\\s+transfer";

    /** @param amount null when it could not be worked out */
    private record Counted(BigDecimal amount, String how) {
    }

    private record Positions(LocalDate asOf, BigDecimal worth, BigDecimal putIn, int withoutBasis) {
    }

    /**
     * How much of a withdrawal was growth, by proportion: the share of the account that was gain in
     * the positions nearest the day, the last on or before it, or the first after it when there is
     * none. Which shares were sold for it is not in the files (D-25), so the account as a whole
     * answers for it.
     */
    private Counted gainIn(long accountId, LocalDate date, BigDecimal amount) {
        // A dollar of cash was put in as a dollar; its missing basis is not an unknown.
        Optional<Positions> found = jdbc.query("""
            SELECT h.as_of, SUM(h.market_value) AS worth,
                   SUM(CASE WHEN s.is_cash THEN h.market_value ELSE h.cost_basis END) AS put_in,
                   COUNT(*) FILTER (WHERE NOT s.is_cash AND h.cost_basis IS NULL) AS without_basis
            FROM holding h JOIN security s ON s.id = h.security_id
            WHERE h.account_id = ?
              AND h.as_of = (SELECT COALESCE(MAX(n.as_of) FILTER (WHERE n.as_of <= ?), MIN(n.as_of))
                             FROM holding n WHERE n.account_id = ?)
            GROUP BY h.as_of
            """,
            (rs, i) -> new Positions(rs.getObject("as_of", LocalDate.class), rs.getBigDecimal("worth"),
                rs.getBigDecimal("put_in"), rs.getInt("without_basis")),
            accountId, date, accountId).stream().findFirst();
        if (found.isEmpty()) {
            return new Counted(null,
                "The gain could not be worked out: no positions have been imported for this account.");
        }
        Positions p = found.get();
        String on = Dates.date(p.asOf());
        if (p.worth().signum() <= 0) {
            return new Counted(null, "The gain could not be worked out: the positions on " + on
                + " say the account was worth nothing.");
        }
        if (p.withoutBasis() > 0) {
            return new Counted(null, "The gain could not be worked out: the positions file gives no cost basis for "
                + p.withoutBasis() + (p.withoutBasis() == 1 ? " holding." : " holdings."));
        }
        BigDecimal gain = p.worth().subtract(p.putIn());
        if (gain.signum() < 0) {
            return new Counted(cents(BigDecimal.ZERO),
                "The account was worth less than was put in on " + on + ", so nothing counts.");
        }
        // Never more than all of it, whatever a file says the basis was.
        gain = gain.min(p.worth());
        // One division, at the end: rounding the share first would move cents on a large withdrawal.
        BigDecimal counted = amount.multiply(gain).divide(p.worth(), 2, RoundingMode.HALF_UP);
        BigDecimal percent = gain.multiply(new BigDecimal("100")).divide(p.worth(), 1, RoundingMode.HALF_UP);
        return new Counted(counted, percent.toPlainString() + "% of the account was gain on " + on
            + " (worth " + dollars(p.worth()) + ", put in " + dollars(p.putIn()) + ").");
    }

    /** The months are oldest first and the last is the one under way. */
    private static Closed closed(List<Month> months, BigDecimal given) {
        if (months.size() < 2) {
            return null;
        }
        var finished = months.subList(0, months.size() - 1);
        BigDecimal due = finished.stream().map(Month::due).reduce(BigDecimal.ZERO, BigDecimal::add);
        return new Closed(finished.get(finished.size() - 1).month(), due, due.subtract(given));
    }

    /** The one sentence for the needs-a-look list, or nothing. Measured to the end of last month. */
    @Transactional(readOnly = true)
    public Optional<Shortfall> shortfall(Long userId) {
        Report report = report(userId);
        Closed closed = report.closed();
        if (closed == null || closed.behind().compareTo(BigDecimal.ONE) < 0) {
            return Optional.empty();
        }
        return Optional.of(new Shortfall("Tithing is " + dollars(closed.behind()) + " short of "
            + percentText(report.plan().percent()) + " of what came in through " + closed.through().format(MONTH_NAME),
            closed.behind(), closed.through()));
    }

    /** @param through the last full month it is measured to */
    public record Shortfall(String text, BigDecimal shortBy, LocalDate through) {
    }

    @Transactional
    public Report save(Long userId, SavePlan request) {
        if (request.percent() == null || request.percent().signum() <= 0
                || request.percent().compareTo(new BigDecimal("100")) > 0) {
            throw new DomainRuleViolation("The tithe is a percentage above 0 and at most 100.");
        }
        if (request.percent().scale() > 2) {
            throw new DomainRuleViolation("The tithe takes at most two decimal places.");
        }
        if (request.startsOn() == null) {
            throw new DomainRuleViolation("A tithing plan needs the day it starts.");
        }
        List<Long> incomeIds = request.incomeCategoryIds() == null ? List.of()
            : request.incomeCategoryIds().stream().distinct().toList();
        if (incomeIds.isEmpty()) {
            throw new DomainRuleViolation("Choose at least one category whose money in the tithe is taken from.");
        }
        if (request.givingCategoryId() == null || !owns(userId, request.givingCategoryId())) {
            throw new DomainRuleViolation("Choose the category that tithing is booked to.");
        }
        for (Long id : incomeIds) {
            if (!owns(userId, id)) {
                throw new DomainRuleViolation("One of the chosen categories does not exist.");
            }
            if (id.equals(request.givingCategoryId())) {
                throw new DomainRuleViolation("The tithing category cannot also be money the tithe is taken from.");
            }
        }
        List<SaveException> exceptions = request.exceptions() == null ? List.of() : request.exceptions();
        checkExceptions(userId, request.givingCategoryId(), incomeIds, exceptions);
        jdbc.update("DELETE FROM giving_plan WHERE user_id = ?", userId);
        Long planId = jdbc.queryForObject("""
            INSERT INTO giving_plan (user_id, percent, starts_on, giving_category_id, count_withdrawals)
            VALUES (?, ?, ?, ?, ?) RETURNING id
            """, Long.class, userId, request.percent(), request.startsOn(), request.givingCategoryId(),
            Boolean.TRUE.equals(request.countWithdrawals()));
        for (Long id : incomeIds) {
            jdbc.update("INSERT INTO giving_plan_income (plan_id, user_id, category_id) VALUES (?, ?, ?)",
                planId, userId, id);
        }
        for (SaveException e : exceptions) {
            jdbc.update("INSERT INTO giving_plan_exception (plan_id, user_id, category_id, reason) VALUES (?, ?, ?, ?)",
                planId, userId, e.categoryId(), e.reason().strip());
        }
        return report(userId);
    }

    private void checkExceptions(Long userId, Long givingCategoryId, List<Long> incomeIds,
                                 List<SaveException> exceptions) {
        var seen = new HashSet<Long>();
        for (SaveException e : exceptions) {
            if (e == null || e.categoryId() == null || !owns(userId, e.categoryId())) {
                throw new DomainRuleViolation("One of the categories left out on purpose does not exist.");
            }
            String name = jdbc.queryForObject("SELECT name FROM category WHERE id = ?", String.class, e.categoryId());
            if (incomeIds.contains(e.categoryId())) {
                throw new DomainRuleViolation(name + " cannot be both counted and left out on purpose. Choose one.");
            }
            // A sub-category of it counts as tithed, so money under one is already in the figures.
            Integer tithing = jdbc.queryForObject(
                "SELECT count(*) FROM category WHERE id = ? AND (id = ? OR parent_id = ?)",
                Integer.class, e.categoryId(), givingCategoryId, givingCategoryId);
            if (tithing != null && tithing > 0) {
                throw new DomainRuleViolation(name + " is where the tithe is filed, so it cannot be left out on purpose.");
            }
            if (!seen.add(e.categoryId())) {
                throw new DomainRuleViolation(name + " is listed twice as left out on purpose.");
            }
            String reason = e.reason() == null ? "" : e.reason().strip();
            if (reason.isEmpty()) {
                throw new DomainRuleViolation("Say why " + name + " is left out on purpose.");
            }
            if (reason.length() > LONGEST_REASON) {
                throw new DomainRuleViolation("The reason " + name + " is left out can be at most "
                    + LONGEST_REASON + " characters.");
            }
        }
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
        List<PlanException> exceptions = jdbc.query("""
            SELECT c.id, c.name, e.reason FROM giving_plan_exception e JOIN category c ON c.id = e.category_id
            WHERE e.plan_id = ? ORDER BY c.name
            """, (rs, i) -> new PlanException(new NamedCategory(rs.getLong("id"), rs.getString("name")),
                rs.getString("reason")), planId);
        return jdbc.queryForObject("""
            SELECT p.percent, p.starts_on, p.count_withdrawals, c.id, c.name
            FROM giving_plan p JOIN category c ON c.id = p.giving_category_id WHERE p.id = ?
            """,
            (rs, i) -> new Plan(rs.getBigDecimal("percent"), rs.getObject("starts_on", LocalDate.class),
                new NamedCategory(rs.getLong("id"), rs.getString("name")), incomeCategories,
                rs.getBoolean("count_withdrawals"), exceptions),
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
