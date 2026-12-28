package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Benefits and insurance, written down (D-28): the plan, what it costs, its deductible.
 *
 * <p>These are facts a person typed. The only arithmetic is what a cost comes to in a year, and
 * nothing here reads or changes the ledger. Identifiers are kept out: any text with nine or more
 * digits in a row is refused.
 */
@Service
public class BenefitService {

    /** In the order they are listed. */
    private static final List<String> KINDS = List.of("medical", "dental", "vision", "hsa", "fsa", "life",
        "disability", "retirement", "equity", "pay", "other");
    private static final List<String> COST_PER = List.of("paycheck", "month", "year");
    private static final Pattern LONG_NUMBER = Pattern.compile("\\d{9}");
    private static final int MOST_FIGURES = 40;

    /** One labelled figure: an amount, words, or both. */
    public record Figure(String label, BigDecimal amount, String text) {
    }

    /**
     * @param status     {@code current}, {@code upcoming} or {@code ended}, on the day asked about
     * @param endsOn     the last day it is in effect, or null
     * @param yearlyCost what the cost comes to in a year; null when no cost is on record
     */
    public record Benefit(Long id, String kind, String name, String provider, String covers, LocalDate startsOn,
                          LocalDate endsOn, String status, BigDecimal costAmount, String costPer,
                          BigDecimal yearlyCost, List<Figure> figures, String notes, OffsetDateTime createdAt,
                          OffsetDateTime updatedAt) {
    }

    /**
     * @param yearlyTotal the yearly cost of what is in effect on the day, whatever else is listed;
     *                    null when none of it has a cost on record
     * @param withoutCost how many in effect have no cost on record and so are not in the total
     * @param upcoming    how many start after the day, listed or not
     * @param ended       how many ended before the day, listed or not
     */
    public record Report(LocalDate on, int paychecksPerYear, List<Benefit> benefits, BigDecimal yearlyTotal,
                         int withoutCost, int upcoming, int ended) {
    }

    public record SaveFigure(String label, BigDecimal amount, String text) {
    }

    /** @param figures the whole list, in order; it replaces what was there */
    public record SaveBenefit(String kind, String name, String provider, String covers, LocalDate startsOn,
                              LocalDate endsOn, BigDecimal costAmount, String costPer, String notes,
                              List<SaveFigure> figures) {
    }

    private final JdbcTemplate jdbc;
    private final Clock clock;

    public BenefitService(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** What is in effect on a day, today when none is named; with {@code all}, the rest too. */
    @Transactional(readOnly = true)
    public Report report(Long userId, LocalDate on, boolean all) {
        LocalDate day = on == null ? LocalDate.now(clock) : on;
        int paychecks = paychecksPerYear(userId);
        List<Benefit> every = read(userId, day, paychecks);
        List<Benefit> current = every.stream().filter(b -> b.status().equals("current")).toList();
        List<BigDecimal> costs = current.stream().map(Benefit::yearlyCost).filter(c -> c != null).toList();
        return new Report(day, paychecks, all ? every : current,
            costs.isEmpty() ? null : costs.stream().reduce(BigDecimal.ZERO, BigDecimal::add),
            current.size() - costs.size(), count(every, "upcoming"), count(every, "ended"));
    }

    @Transactional
    public Benefit create(Long userId, SaveBenefit request) {
        SaveBenefit b = checked(request);
        Long id = jdbc.queryForObject("""
            INSERT INTO benefit (user_id, kind, name, provider, covers, starts_on, ends_on, cost_amount, cost_per, notes)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
            """, Long.class, userId, b.kind(), b.name(), b.provider(), b.covers(), b.startsOn(), b.endsOn(),
            b.costAmount(), b.costPer(), b.notes());
        saveFigures(id, b.figures());
        return one(userId, id).orElseThrow();
    }

    /** Replaces the whole record, its figures included. Empty when this person has no such benefit. */
    @Transactional
    public Optional<Benefit> replace(Long userId, Long id, SaveBenefit request) {
        if (request.figures() == null) {
            throw new DomainRuleViolation(
                "Saving replaces every figure, so send the whole list, or an empty one for none.");
        }
        SaveBenefit b = checked(request);
        int changed = jdbc.update("""
            UPDATE benefit SET kind = ?, name = ?, provider = ?, covers = ?, starts_on = ?, ends_on = ?,
                               cost_amount = ?, cost_per = ?, notes = ?
            WHERE id = ? AND user_id = ?
            """, b.kind(), b.name(), b.provider(), b.covers(), b.startsOn(), b.endsOn(), b.costAmount(),
            b.costPer(), b.notes(), id, userId);
        if (changed == 0) {
            return Optional.empty();
        }
        jdbc.update("DELETE FROM benefit_figure WHERE benefit_id = ?", id);
        saveFigures(id, b.figures());
        return one(userId, id);
    }

    @Transactional
    public boolean remove(Long userId, Long id) {
        return jdbc.update("DELETE FROM benefit WHERE id = ? AND user_id = ?", id, userId) == 1;
    }

    @Transactional
    public void setPaychecksPerYear(Long userId, Integer paychecks) {
        if (paychecks == null || paychecks < 1 || paychecks > 53) {
            throw new DomainRuleViolation("Paychecks in a year is a whole number from 1 to 53.");
        }
        jdbc.update("UPDATE app_user SET paychecks_per_year = ? WHERE id = ?", paychecks, userId);
    }

    // ---------- reading ----------

    private int paychecksPerYear(Long userId) {
        return jdbc.queryForObject("SELECT paychecks_per_year FROM app_user WHERE id = ?", Integer.class, userId);
    }

    private Optional<Benefit> one(Long userId, Long id) {
        return read(userId, LocalDate.now(clock), paychecksPerYear(userId)).stream()
            .filter(b -> b.id().equals(id)).findFirst();
    }

    /** Every benefit of one person. There are a dozen, not thousands. */
    private List<Benefit> read(Long userId, LocalDate day, int paychecks) {
        Map<Long, List<Figure>> figures = new HashMap<>();
        jdbc.query("""
            SELECT f.benefit_id, f.label, f.amount, f.text_value
            FROM benefit_figure f JOIN benefit b ON b.id = f.benefit_id
            WHERE b.user_id = ? ORDER BY f.benefit_id, f.position
            """,
            rs -> {
                figures.computeIfAbsent(rs.getLong("benefit_id"), k -> new ArrayList<>())
                    .add(new Figure(rs.getString("label"), rs.getBigDecimal("amount"), rs.getString("text_value")));
            }, userId);
        var found = new ArrayList<>(jdbc.query("SELECT * FROM benefit WHERE user_id = ? ORDER BY starts_on, name, id",
            (rs, i) -> benefit(rs, day, paychecks, figures), userId));
        found.sort(Comparator.comparingInt(b -> KINDS.indexOf(b.kind())));
        return found;
    }

    private static Benefit benefit(ResultSet rs, LocalDate day, int paychecks, Map<Long, List<Figure>> figures)
            throws SQLException {
        long id = rs.getLong("id");
        LocalDate starts = rs.getObject("starts_on", LocalDate.class);
        LocalDate ends = rs.getObject("ends_on", LocalDate.class);
        String status = ends != null && ends.isBefore(day) ? "ended" : starts.isAfter(day) ? "upcoming" : "current";
        BigDecimal cost = rs.getBigDecimal("cost_amount");
        String per = rs.getString("cost_per");
        return new Benefit(id, rs.getString("kind"), rs.getString("name"), rs.getString("provider"),
            rs.getString("covers"), starts, ends, status, cost, per, yearly(cost, per, paychecks),
            figures.getOrDefault(id, List.of()), rs.getString("notes"),
            rs.getObject("created_at", OffsetDateTime.class), rs.getObject("updated_at", OffsetDateTime.class));
    }

    private static BigDecimal yearly(BigDecimal cost, String per, int paychecks) {
        if (cost == null) {
            return null;
        }
        return cost.multiply(BigDecimal.valueOf(switch (per) {
            case "paycheck" -> paychecks;
            case "month" -> 12;
            default -> 1;
        }));
    }

    private static int count(List<Benefit> all, String status) {
        return (int) all.stream().filter(b -> b.status().equals(status)).count();
    }

    // ---------- writing ----------

    private void saveFigures(Long id, List<SaveFigure> figures) {
        for (int i = 0; i < figures.size(); i++) {
            SaveFigure f = figures.get(i);
            jdbc.update("INSERT INTO benefit_figure (benefit_id, position, label, amount, text_value) VALUES (?, ?, ?, ?, ?)",
                id, i, f.label(), f.amount(), f.text());
        }
    }

    /** The request with its text trimmed and blanks as null, or a refusal in a sentence. */
    private static SaveBenefit checked(SaveBenefit b) {
        if (b.kind() == null || !KINDS.contains(b.kind())) {
            throw new DomainRuleViolation("The kind of benefit is one of " + String.join(", ", KINDS) + ".");
        }
        String name = text(b.name(), "The name", 120);
        if (name == null) {
            throw new DomainRuleViolation("A benefit needs a name.");
        }
        if (b.startsOn() == null) {
            throw new DomainRuleViolation("A benefit needs the day it starts.");
        }
        if (b.endsOn() != null && b.endsOn().isBefore(b.startsOn())) {
            throw new DomainRuleViolation("A benefit cannot end before it starts.");
        }
        String per = text(b.costPer(), "What the cost is per", 20);
        if ((b.costAmount() == null) != (per == null)) {
            throw new DomainRuleViolation("A cost needs both an amount and whether it is per paycheck, month or year.");
        }
        if (per != null && !COST_PER.contains(per)) {
            throw new DomainRuleViolation("A cost is per paycheck, month or year.");
        }
        List<SaveFigure> given = b.figures() == null ? List.of() : b.figures();
        if (given.size() > MOST_FIGURES) {
            throw new DomainRuleViolation("A benefit can have " + MOST_FIGURES + " figures at most.");
        }
        var figures = new ArrayList<SaveFigure>();
        for (SaveFigure f : given) {
            String label = f == null ? null : text(f.label(), "A figure's label", 120);
            if (label == null) {
                throw new DomainRuleViolation("Every figure needs a label.");
            }
            String words = text(f.text(), "A figure's words", 300);
            if (f.amount() == null && words == null) {
                throw new DomainRuleViolation("\"" + label + "\" needs an amount or some words.");
            }
            figures.add(new SaveFigure(label, amount(f.amount()), words));
        }
        return new SaveBenefit(b.kind(), name, text(b.provider(), "The provider", 120),
            text(b.covers(), "Who it covers", 200), b.startsOn(), b.endsOn(), amount(b.costAmount()), per,
            text(b.notes(), "The notes", 4000), figures);
    }

    private static String text(String value, String what, int limit) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String text = value.strip();
        if (text.length() > limit) {
            throw new DomainRuleViolation(what + " can be " + limit + " characters at most.");
        }
        refuseLongNumber(text);
        return text;
    }

    private static BigDecimal amount(BigDecimal amount) {
        if (amount == null) {
            return null;
        }
        if (amount.signum() < 0) {
            throw new DomainRuleViolation("An amount cannot be below zero.");
        }
        // Its size first: written out in full, 1e999999999 would not fit in memory.
        if ((long) amount.precision() - amount.scale() > 8) {
            throw longNumber();
        }
        if (amount.stripTrailingZeros().scale() > 2) {
            throw new DomainRuleViolation("An amount takes at most two decimal places.");
        }
        return amount;
    }

    private static void refuseLongNumber(String text) {
        if (LONG_NUMBER.matcher(text).find()) {
            throw longNumber();
        }
    }

    private static DomainRuleViolation longNumber() {
        return new DomainRuleViolation("That has 9 or more digits in a row, which looks like a member or account "
            + "number. Leave those out. Nothing was saved.");
    }
}
