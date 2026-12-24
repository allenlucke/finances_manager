package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import llc.feelingfroggy.finances.domain.Dates;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * What is behind one account: how its balance was reached in a sentence, the balances on record
 * for it, the files that brought something in, and what went through it month by month.
 *
 * <p>Read-only, and nothing is worked out here that a view does not already know: the sentence is
 * made of the parts {@code v_account_balance} added up, so it can never disagree with the figure
 * it explains.
 */
@Service
public class AccountHistoryService {

    /** The month under way and the eleven before it. */
    private static final int MONTHS = 12;

    /** @param source {@code import} from a file, {@code manual} when a person stated it */
    public record Checkpoint(Long id, LocalDate asOf, BigDecimal balance, String source, String filename) {
    }

    /** One file that touched this account. Both counts zero means it held nothing new. */
    public record BroughtIn(Long importId, String filename, Instant at, int transactions, int holdings) {
    }

    /** @param complete false for the month under way, which is not a month yet */
    public record MonthMoved(LocalDate month, BigDecimal moneyIn, BigDecimal moneyOut, boolean complete) {
    }

    /**
     * @param basis       how the balance was worked out
     * @param checkpoints newest first
     * @param files       newest first
     * @param months      newest first, from the first month there is a row for
     * @param insideCount rows in those months that moved money inside an investment account and are
     *                    in neither figure
     */
    public record History(String basis, List<Checkpoint> checkpoints, List<BroughtIn> files,
                          List<MonthMoved> months, int insideCount) {
    }

    private final JdbcTemplate jdbc;
    private final Clock clock;

    public AccountHistoryService(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** Empty when the person has no such account. */
    @Transactional(readOnly = true)
    public Optional<History> of(Long userId, Long accountId) {
        Optional<String> basis = jdbc.query("""
            SELECT balance_source, balance_as_of, checkpoint_balance, checkpoint_source,
                   moved_since, moved_count, transaction_count
            FROM v_account_balance WHERE user_id = ? AND account_id = ?
            """,
            (rs, i) -> basis(rs.getString("balance_source"), rs.getObject("balance_as_of", LocalDate.class),
                rs.getBigDecimal("checkpoint_balance"), rs.getString("checkpoint_source"),
                rs.getBigDecimal("moved_since"), rs.getInt("moved_count"), rs.getInt("transaction_count")),
            userId, accountId).stream().findFirst();
        if (basis.isEmpty()) {
            return Optional.empty();
        }

        List<Checkpoint> checkpoints = jdbc.query("""
            SELECT s.id, s.period_end, s.closing_balance, s.source, b.original_filename
            FROM statement s LEFT JOIN import_batch b ON b.id = s.import_batch_id
            WHERE s.user_id = ? AND s.account_id = ?
            ORDER BY s.period_end DESC
            """,
            (rs, i) -> new Checkpoint(rs.getLong("id"), rs.getObject("period_end", LocalDate.class),
                rs.getBigDecimal("closing_balance"), rs.getString("source"), rs.getString("original_filename")),
            userId, accountId);

        List<BroughtIn> files = jdbc.query("""
            SELECT import_batch_id, original_filename, completed_at, transaction_count, holding_count
            FROM v_account_import WHERE user_id = ? AND account_id = ?
            ORDER BY completed_at DESC NULLS LAST, import_batch_id DESC
            """,
            (rs, i) -> {
                var at = rs.getObject("completed_at", OffsetDateTime.class);
                return new BroughtIn(rs.getLong("import_batch_id"), rs.getString("original_filename"),
                    at == null ? null : at.toInstant(), rs.getInt("transaction_count"), rs.getInt("holding_count"));
            },
            userId, accountId);

        LocalDate thisMonth = LocalDate.now(clock).withDayOfMonth(1);
        LocalDate first = thisMonth.minusMonths(MONTHS - 1L);
        var moved = new HashMap<LocalDate, MonthMoved>();
        int[] inside = {0};
        jdbc.query("""
            SELECT month, money_in, money_out, inside_count FROM v_account_month
            WHERE user_id = ? AND account_id = ? AND month >= ? AND month <= ?
            """,
            rs -> {
                LocalDate month = rs.getObject("month", LocalDate.class);
                moved.put(month, new MonthMoved(month, rs.getBigDecimal("money_in"), rs.getBigDecimal("money_out"),
                    month.isBefore(thisMonth)));
                inside[0] += rs.getInt("inside_count");
            },
            userId, accountId, first, thisMonth);
        // A month before the first row is one nobody knows about, not one where nothing moved.
        LocalDate recordsFrom = jdbc.queryForObject(
            "SELECT MIN(month) FROM v_account_month WHERE user_id = ? AND account_id = ?",
            LocalDate.class, userId, accountId);
        var months = new ArrayList<MonthMoved>();
        if (recordsFrom != null) {
            for (LocalDate m = thisMonth; !m.isBefore(first) && !m.isBefore(recordsFrom); m = m.minusMonths(1)) {
                months.add(moved.getOrDefault(m,
                    new MonthMoved(m, BigDecimal.ZERO, BigDecimal.ZERO, m.isBefore(thisMonth))));
            }
        }
        return Optional.of(new History(basis.get(), checkpoints, files, List.copyOf(months), inside[0]));
    }

    private static String basis(String source, LocalDate asOf, BigDecimal checkpoint, String checkpointSource,
                                BigDecimal movedSince, int movedCount, int transactionCount) {
        if ("holdings".equals(source)) {
            return "What its holdings were worth on " + Dates.date(asOf)
                + ", from the newest positions file. Money moved since then is not in it until the next one.";
        }
        if ("checkpoint".equals(source)) {
            String start = "It was " + dollars(checkpoint) + " at the end of " + Dates.date(asOf)
                + ("manual".equals(checkpointSource) ? ", a balance that was typed in. " : ", from a statement. ");
            if (movedCount == 0) {
                return start + "Nothing has moved since.";
            }
            String rows = movedCount == 1 ? "The 1 transaction since then " : "The " + movedCount
                + " transactions since then ";
            boolean one = movedCount == 1;
            return start + rows + (movedSince.signum() > 0 ? (one ? "adds " : "add ") + dollars(movedSince) + "."
                : movedSince.signum() < 0 ? (one ? "takes off " : "take off ") + dollars(movedSince.negate()) + "."
                : (one ? "changes nothing." : "cancel out."));
        }
        if (transactionCount == 0) {
            return "Nothing is on record for this account yet.";
        }
        return "No balance is on record for this account, so this is its "
            + (transactionCount == 1 ? "1 transaction" : transactionCount + " transactions added up")
            + ". It is right only if the first one is from the day the account opened.";
    }

    private static String dollars(BigDecimal amount) {
        BigDecimal cents = amount.setScale(2, RoundingMode.HALF_UP);
        return (cents.signum() < 0 ? "-$" : "$") + String.format(Locale.US, "%,.2f", cents.abs());
    }
}
