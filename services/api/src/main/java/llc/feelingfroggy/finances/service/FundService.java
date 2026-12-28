package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import llc.feelingfroggy.finances.domain.Dates;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Yearly targets that build up from year to year, and how each stands. The figures are {@code
 * v_fund_month}'s; this chooses the month and puts them in words.
 *
 * <p>A fund is a plan over the ledger. Nothing is moved, held or owed because of it.
 */
@Service
public class FundService {

    /**
     * @param perYear   the yearly amount in effect
     * @param since     the day it began, or is to begin
     * @param begun     false for one that starts after the day asked about: nothing is in it yet, and
     *                  {@code year} is its first
     * @param carriedIn what earlier years left; below zero when they were overdrawn
     * @param added     this year's amount
     * @param spent     in {@code year}, to the end of the month asked about
     * @param left      carried in, and added, less spent; below zero when it is overdrawn
     */
    public record Fund(Long categoryId, String name, Long ledgerEntityId, String books, BigDecimal perYear,
                       LocalDate since, boolean begun, int year, BigDecimal carriedIn, BigDecimal added,
                       BigDecimal spent, BigDecimal left, String sentence) {
    }

    public record Funds(LocalDate on, List<Fund> funds, String sentence) {
    }

    private final JdbcTemplate jdbc;
    private final BudgetBooks whichBooks;
    private final Clock clock;

    public FundService(JdbcTemplate jdbc, BudgetBooks whichBooks, Clock clock) {
        this.jdbc = jdbc;
        this.whichBooks = whichBooks;
        this.clock = clock;
    }

    /**
     * @param ledgerEntityId null for every set of books except those held for someone else (V22)
     * @param day            null for today
     */
    @Transactional(readOnly = true)
    public Funds funds(Long userId, Long ledgerEntityId, LocalDate day) {
        LocalDate today = LocalDate.now(clock);
        LocalDate on = day == null ? today : day;
        // As far as the view goes. A year after that is carried from one nobody has spent in yet.
        LocalDate end = LocalDate.of(today.getYear() + 1, 12, 31);
        if (on.isAfter(end)) {
            throw new DomainRuleViolation("Choose a day up to " + Dates.date(end)
                + ". What a fund has after that depends on what is spent before then.");
        }
        var args = new ArrayList<Object>(List.of(on, userId, on));
        String books = "e.kind <> 'held'";
        if (ledgerEntityId != null) {
            books = "e.id = ?";
            args.add(whichBooks.resolve(userId, ledgerEntityId));
        }
        List<Fund> funds = jdbc.query("""
            SELECT f.*, c.name AS category_name, e.name AS books,
                   f.month = date_trunc('month', ?::date) AS begun
            FROM v_fund_month f
            JOIN category c ON c.id = f.category_id
            JOIN ledger_entity e ON e.id = f.ledger_entity_id
            WHERE f.user_id = ?
              AND f.month = GREATEST(date_trunc('month', ?::date), date_trunc('month', f.fund_from::timestamp))
            """ + " AND " + books + "\nORDER BY begun DESC, c.name, e.name",
            (rs, i) -> {
                boolean begun = rs.getBoolean("begun");
                LocalDate since = rs.getObject("fund_from", LocalDate.class);
                int year = rs.getObject("month", LocalDate.class).getYear();
                BigDecimal amount = rs.getBigDecimal("amount");
                BigDecimal carried = rs.getBigDecimal("carried_in");
                BigDecimal spent = rs.getBigDecimal("spent");
                BigDecimal left = rs.getBigDecimal("remaining");
                String name = rs.getString("category_name");
                return new Fund(rs.getLong("category_id"), name, rs.getLong("ledger_entity_id"), rs.getString("books"),
                    amount, since, begun, year, carried, amount, spent, left,
                    begun ? standing(name, amount, since, year, carried, spent, left, on.isAfter(today))
                        : toCome(name, amount, since));
            },
            args.toArray());
        return new Funds(on, funds, funds.isEmpty() ? "No target builds up from year to year."
            : "This is a plan and not an account. The money itself is wherever the household keeps its cash.");
    }

    private static String standing(String name, BigDecimal amount, LocalDate since, int year, BigDecimal carried,
                                   BigDecimal spent, BigDecimal left, boolean ahead) {
        String before = switch (carried.signum()) {
            case 1 -> dollars(carried) + " was carried in from earlier years.";
            case -1 -> "It came into " + year + " overdrawn by " + dollars(carried) + ", and this year's amount went to "
                + "that first.";
            default -> since.getYear() == year ? year + " is its first year, so nothing was carried in."
                : "Nothing was carried in from earlier years.";
        };
        String moved = spent.signum() < 0 ? dollars(spent) + " more came back than was spent"
            : dollars(spent) + " was spent";
        String now = switch (left.signum()) {
            case 1 -> dollars(left) + " is left.";
            case -1 -> "it is overdrawn by " + dollars(left) + ". Next year's amount goes to that first.";
            default -> "nothing is left.";
        };
        return name + ": " + dollars(amount) + " a year since " + Dates.date(since) + ". " + before + " "
            + dollars(amount) + " was added for " + year + " and " + moved + ", so " + now
            + (ahead ? " That is as things stand today, if nothing more is spent before then." : "");
    }

    private static String toCome(String name, BigDecimal amount, LocalDate since) {
        int year = since.getYear();
        return name + ": " + dollars(amount) + " a year from " + Dates.date(since) + ". Its first year is " + year
            + ": the whole amount, less everything spent since January 1, " + year + ". Nothing earlier counts.";
    }

    private static String dollars(BigDecimal amount) {
        return String.format(Locale.US, "$%,.2f", amount.abs());
    }
}
