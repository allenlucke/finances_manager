package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import llc.feelingfroggy.finances.domain.Dates;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Which statements disagree with the ledger because something is missing or wrong, and which only because
 * of dates. The digest and the dashboard's list both read it, so they never disagree about which.
 *
 * <p>A card's download dates a purchase the 14th and its statement counts it after the 14th. Then one
 * statement is over by exactly what the next is under. So a run of 2 to {@value #LONGEST} statements in a
 * row, none missing between them, whose differences come to nothing to the cent is money dated across a
 * closing day. Runs are taken from the oldest, the shortest first, and a statement is in one at most.
 *
 * <p>Nothing is marked reconciled by this: each of them still differs, and still says by how much.
 */
@Service
public class StatementMatchService {

    /** A year of statements. Real cards run to six in a row before the two sides agree again. */
    static final int LONGEST = 12;
    /** Days a bank may leave between two statements that carry the same balance across. */
    private static final int QUIET_DAYS = 7;
    private static final int MOST_NAMED = 4;
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("MMM uuuu", Locale.US);

    /** One statement beside what the ledger comes to on its closing day. */
    public record Statement(long id, long accountId, String accountName, String accountType, LocalDate start,
                            LocalDate end, BigDecimal opening, BigDecimal closing, BigDecimal computed,
                            BigDecimal difference, boolean reconciled, String baseline) {

        /**
         * Held against a balance some statement gives. One summed from the ledger's beginning may differ only
         * because the earlier history was never imported, and one a person stated has nothing to differ from.
         */
        boolean held() {
            return !reconciled && ("opening_balance".equals(baseline) || "previous_checkpoint".equals(baseline));
        }

        boolean differs() {
            return difference.signum() != 0;
        }
    }

    /**
     * One account's statements that differ only by dates.
     *
     * @param dated those, oldest first
     * @param left  the account's others that differ, oldest first; each is a mismatch of its own
     * @param text  the sentence that says both
     */
    public record Dated(long accountId, List<Statement> dated, List<Statement> left, String text) {
    }

    /**
     * @param all       every statement, newest first
     * @param unmatched the ones held against a balance that differ and no neighbour explains, newest first
     * @param dated     an entry for each account that has statements differing only by dates
     */
    public record Report(List<Statement> all, List<Statement> unmatched, List<Dated> dated) {
    }

    private final JdbcTemplate jdbc;

    public StatementMatchService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Report report(Long userId) {
        var all = jdbc.query("""
            SELECT r.statement_id, r.account_id, a.name, a.account_type, r.period_start, r.period_end,
                   r.opening_balance, r.closing_balance, r.computed_balance, r.difference,
                   r.reconciled_at IS NOT NULL AS reconciled, r.baseline
            FROM v_statement_reconciliation r JOIN account a ON a.id = r.account_id
            WHERE r.user_id = ?
            ORDER BY r.period_end DESC, r.statement_id DESC
            """,
            (rs, i) -> new Statement(rs.getLong("statement_id"), rs.getLong("account_id"), rs.getString("name"),
                rs.getString("account_type"), rs.getObject("period_start", LocalDate.class),
                rs.getObject("period_end", LocalDate.class), rs.getBigDecimal("opening_balance"),
                rs.getBigDecimal("closing_balance"), rs.getBigDecimal("computed_balance"),
                rs.getBigDecimal("difference"), rs.getBoolean("reconciled"), rs.getString("baseline")),
            userId);

        var dated = new ArrayList<Dated>();
        var explained = new HashSet<Long>();
        for (var account : all.reversed().stream()
                .collect(Collectors.groupingBy(Statement::accountId, LinkedHashMap::new, Collectors.toList())).values()) {
            Set<Long> ids = datedAcross(account);
            if (!ids.isEmpty()) {
                explained.addAll(ids);
                var in = account.stream().filter(s -> ids.contains(s.id())).toList();
                var left = account.stream().filter(s -> s.held() && s.differs() && !ids.contains(s.id())).toList();
                dated.add(new Dated(in.getFirst().accountId(), in, left, sentence(in, left)));
            }
        }
        return new Report(all,
            all.stream().filter(s -> s.held() && s.differs() && !explained.contains(s.id())).toList(), dated);
    }

    /** The ids of one account's statements that a run of their neighbours cancels. Oldest first. */
    static Set<Long> datedAcross(List<Statement> account) {
        var found = new HashSet<Long>();
        int from = 0;
        while (from < account.size()) {
            int past = account.get(from).held() && account.get(from).differs() ? endOfRun(account, from) : 0;
            for (var s : account.subList(from, Math.max(from, past))) {
                // One in the middle that agrees is no part of what differs.
                if (s.differs()) {
                    found.add(s.id());
                }
            }
            from = Math.max(from + 1, past);
        }
        return found;
    }

    /** Where the shortest run from here that comes to nothing ends, or 0 when none does. */
    private static int endOfRun(List<Statement> account, int from) {
        BigDecimal sum = account.get(from).difference();
        for (int i = from + 1; i < account.size() && i < from + LONGEST; i++) {
            if (!account.get(i).held() || !follows(account.get(i - 1), account.get(i))) {
                return 0;
            }
            sum = sum.add(account.get(i).difference());
            if (sum.signum() == 0) {
                return i + 1;
            }
        }
        return 0;
    }

    /** Whether no statement is missing between the two. */
    private static boolean follows(Statement before, Statement next) {
        long days = ChronoUnit.DAYS.between(before.end(), next.start());
        return days == 0 || days == 1
            || days > 1 && days <= QUIET_DAYS && next.opening() != null
                && next.opening().compareTo(before.closing()) == 0;
    }

    private static String sentence(List<Statement> dated, List<Statement> left) {
        var first = dated.getFirst();
        String money = "credit_card".equals(first.accountType()) ? "purchases" : "money";
        String from = first.end().format(MONTH);
        String to = dated.getLast().end().format(MONTH);
        String said = first.accountName() + ": " + dated.size() + " statements differ from the ledger only by " + money
            + " dated either side of a closing day, " + (from.equals(to) ? "in " + to : from + " to " + to)
            + ". Together they come to nothing.";
        if (left.isEmpty()) {
            return said;
        }
        BigDecimal net = left.stream().map(Statement::difference).reduce(BigDecimal.ZERO, BigDecimal::add);
        if (left.size() == 1) {
            return said + " Apart from those, " + dollars(net) + " is not accounted for, in the statement ending "
                + Dates.date(left.getFirst().end()) + ".";
        }
        String named = left.stream().skip(Math.max(0, left.size() - MOST_NAMED))
            .map(s -> Dates.date(s.end()) + " (" + dollars(s.difference()) + ")").collect(Collectors.joining(", "));
        int more = left.size() - MOST_NAMED;
        // Several can come to nothing without being neighbours. "$0.00 is not accounted for" would hide them.
        return said + " Apart from those, " + (net.signum() == 0 ? "" : dollars(net) + " is not accounted for, in ")
            + left.size() + " statements" + (net.signum() == 0 ? " differ and no neighbour explains it" : "") + ": "
            + (more > 0 ? "the newest end " : "ending ") + named + (more > 0 ? ", and " + more + " more before them" : "")
            + ".";
    }

    /** How far the ones left over are from the ledger, each counted by its size. */
    static BigDecimal total(Collection<Statement> left) {
        return left.stream().map(s -> s.difference().abs()).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    static String dollars(BigDecimal amount) {
        return (amount.signum() < 0 ? "-$" : "$")
            + String.format(Locale.US, "%,.2f", amount.abs().setScale(2, RoundingMode.HALF_UP));
    }
}
