package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import llc.feelingfroggy.finances.domain.Categorization;
import llc.feelingfroggy.finances.domain.CategorizationMethod;
import llc.feelingfroggy.finances.domain.Dates;
import llc.feelingfroggy.finances.repo.CategorizationRepository;
import llc.feelingfroggy.finances.repo.TransactionRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Finds the other half of a transfer (D-23).
 *
 * <p>One movement between two of the person's accounts arrives as two rows, one per statement: same
 * amount, opposite directions, a few days apart. When both are already known to be transfers they
 * are linked to each other's account. When only one is, the other is <em>suggested</em> as a
 * transfer and waits: an equal amount in the same week is good evidence, not proof, and calling a
 * real purchase a transfer removes it from the budget without a word.
 *
 * <p>Only an unambiguous pair counts. Two candidates for one row and neither is touched.
 */
@Service
public class TransferMatcher {

    private static final BigDecimal PAIR_CONFIDENCE = new BigDecimal("0.8500");

    private record Pair(long known, long other, boolean otherIsTransfer, String accountName, LocalDate date) {
    }

    private final JdbcTemplate jdbc;
    private final TransactionRepository transactions;
    private final CategorizationRepository categorizations;

    public TransferMatcher(JdbcTemplate jdbc, TransactionRepository transactions,
                           CategorizationRepository categorizations) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.categorizations = categorizations;
    }

    @Transactional
    public void match(Long userId) {
        for (Pair pair : pairs(userId)) {
            var known = transactions.findLive(pair.known(), userId).orElseThrow();
            var other = transactions.findLive(pair.other(), userId).orElseThrow();
            if (pair.otherIsTransfer()) {
                if (known.getTransferAccount() == null && other.getTransferAccount() == null) {
                    known.markAsTransfer(other.getAccount());
                    other.markAsTransfer(known.getAccount());
                    transactions.save(known);
                    transactions.save(other);
                }
                continue;
            }
            if (!categorizations.findByTransactionIdOrderByIdDesc(other.getId()).stream()
                    .filter(Categorization::isSuggestedTransfer).toList().isEmpty()) {
                continue; // already asked, or already answered
            }
            categorizations.findOpenFor(other.getId()).ifPresent(open -> {
                categorizations.delete(open);
                categorizations.flush();
            });
            var suggestion = new Categorization(other, null, PAIR_CONFIDENCE, CategorizationMethod.RULE);
            suggestion.setUserId(userId);
            suggestion.setSuggestedTransfer(true);
            suggestion.setRationale("Same amount, opposite direction, on " + pair.accountName()
                + " on " + Dates.date(pair.date()));
            categorizations.save(suggestion);
        }
    }

    private List<Pair> pairs(Long userId) {
        return jdbc.query("""
            SELECT * FROM (
                SELECT k.id AS known_id, o.id AS other_id, o.is_transfer, a.name, k.transaction_date,
                       count(*) OVER (PARTITION BY k.id) AS for_known,
                       count(*) OVER (PARTITION BY o.id) AS for_other
                FROM transaction k
                JOIN account a ON a.id = k.account_id
                JOIN transaction o ON o.user_id = k.user_id AND o.account_id <> k.account_id
                    AND o.amount = k.amount AND o.direction <> k.direction
                    AND o.transaction_date BETWEEN k.transaction_date - 5 AND k.transaction_date + 5
                WHERE k.user_id = ? AND k.is_transfer AND k.amount > 0
                  AND k.transfer_account_id IS NULL AND k.transfer_group_id IS NULL AND k.deleted_at IS NULL
                  AND o.deleted_at IS NULL AND o.transfer_account_id IS NULL AND o.transfer_group_id IS NULL
                  AND (o.is_transfer OR o.category_id IS NULL)
            ) p WHERE for_known = 1 AND for_other = 1
            """,
            (rs, i) -> new Pair(rs.getLong("known_id"), rs.getLong("other_id"), rs.getBoolean("is_transfer"),
                rs.getString("name"), rs.getObject("transaction_date", LocalDate.class)),
            userId);
    }
}
