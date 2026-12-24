package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import llc.feelingfroggy.finances.domain.Account;
import llc.feelingfroggy.finances.domain.Category;
import llc.feelingfroggy.finances.domain.Direction;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import llc.feelingfroggy.finances.domain.Transaction;
import llc.feelingfroggy.finances.repo.TransactionRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Business rules for transactions. Lives here rather than in a controller because
 * docs/ARCHITECTURE.md is explicit that if a calculation determines a number a human will act on,
 * it happens in this service.
 */
@Service
public class TransactionService {

    private final TransactionRepository transactions;

    public TransactionService(TransactionRepository transactions) {
        this.transactions = transactions;
    }

    /** A plain, single-account transaction. */
    @Transactional
    public Transaction record(Long userId, Account account, LocalDate date, BigDecimal amount,
                              Direction direction, String description, Category category) {
        var transaction = new Transaction(userId, account, date, amount, direction, description,
            dedupeKey(account.getId(), date, amount, description));
        if (category != null) {
            transaction.setCategory(category);
        }
        return transactions.save(transaction);
    }

    /**
     * Corrects a hand-entered row. Null leaves a field as it is.
     *
     * <p>The identity is recomputed with the values, by the one implementation: a row that kept its
     * old key would no longer meet its imported twin, and would block entering the thing it used to
     * say. The unique index also covers deleted rows, so the twin may be one nobody can see on the
     * ledger, and the refusal says so.
     *
     * <p>If an import has already recognised the row, the key it did so by is kept apart
     * ({@code transaction_bank_key}, V24) and nothing here touches it. So the bank's version keeps
     * finding this row after any number of corrections, a changed amount included: the row was
     * established to be that transaction, and the person has said what it should read.
     */
    @Transactional
    public Transaction correct(Transaction transaction, LocalDate date, BigDecimal amount, String description) {
        LocalDate newDate = date == null ? transaction.getTransactionDate() : date;
        BigDecimal newAmount = amount == null ? transaction.getAmount() : amount;
        String newDescription = description == null ? transaction.getDescription() : description.strip();
        Long accountId = transaction.getAccount().getId();
        String key = dedupeKey(accountId, newDate, newAmount, newDescription);

        // Asked before the row changes: a query flushes pending changes first, and the flush would
        // meet the unique index before this could say anything readable.
        var twin = transactions.findByAccountIdAndDedupeKey(accountId, key)
            .filter(other -> !other.getId().equals(transaction.getId()));
        transaction.correct(newDate, newAmount, newDescription, key);
        if (twin.isPresent()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, twin.get().isDeleted()
                ? "An identical transaction for that day is among the deleted ones. Restore that one, or add "
                    + "something to the description that tells them apart."
                : "An identical transaction is already recorded for that day. If this is a second one, add "
                    + "something to the description that tells them apart.");
        }
        return transactions.saveAndFlush(transaction);
    }

    /**
     * Records a movement between two of the user's own accounts as <strong>both</strong> legs.
     *
     * <p>This is the manual-entry counterpart to how import works, and the two differ on purpose:
     *
     * <ul>
     *   <li><b>Import is single-sided.</b> A statement describes one account, so each imported file
     *       supplies one leg. Importing both the checking and the card statement yields both legs
     *       naturally, each with its own dedupe key, and {@code transferGroupId} is what later
     *       matches them up.
     *   <li><b>Manual entry must write both.</b> Typing "I paid the card $696.31" and watching the
     *       card balance not move is simply wrong — the user described a complete movement, so both
     *       sides exist and the system should say so.
     * </ul>
     *
     * <p>The second leg carries the opposite direction. Paying a credit card is a debit on checking
     * (money leaves) and a credit on the card (the amount owed shrinks toward zero), which under the
     * project's sign convention is exactly what makes the pair net to zero and leave net worth
     * unchanged — a transfer moves money, it does not create or destroy it.
     *
     * <p>Neither leg is categorized. That is the credit-card double-count rule: the budget was
     * charged when the purchase happened, and a database CHECK enforces it independently of this
     * method.
     *
     * @return both legs, the originating account's first
     */
    @Transactional
    public List<Transaction> recordTransfer(Long userId, Account from, Account to, LocalDate date,
                                            BigDecimal amount, Direction direction,
                                            String description) {
        if (from.getId().equals(to.getId())) {
            throw new DomainRuleViolation("A transfer needs two different accounts");
        }

        UUID group = UUID.randomUUID();

        var outgoing = new Transaction(userId, from, date, amount, direction, description,
            dedupeKey(from.getId(), date, amount, description));
        outgoing.markAsTransfer(to);
        outgoing.setTransferGroupId(group);

        var incoming = new Transaction(userId, to, date, amount, opposite(direction), description,
            dedupeKey(to.getId(), date, amount, description));
        incoming.markAsTransfer(from);
        incoming.setTransferGroupId(group);

        return List.of(transactions.save(outgoing), transactions.save(incoming));
    }

    /**
     * Soft-deletes a transaction, and every other leg of the same transfer.
     *
     * <p>Deleting one half of a transfer would leave the books asymmetric: money would appear to
     * vanish from one account without arriving anywhere. A transfer is one event, so it is removed
     * as one event.
     */
    @Transactional
    public int softDelete(Transaction transaction) {
        Instant now = Instant.now();
        transaction.softDelete(now);
        transactions.save(transaction);
        int deleted = 1;

        if (transaction.getTransferGroupId() != null) {
            for (Transaction leg : transactions.findByTransferGroupId(transaction.getTransferGroupId())) {
                if (!leg.getId().equals(transaction.getId()) && !leg.isDeleted()) {
                    leg.softDelete(now);
                    transactions.save(leg);
                    deleted++;
                }
            }
        }
        return deleted;
    }

    /**
     * Undoes a soft delete, bringing every leg of a transfer back with it.
     *
     * <p>Mirrors {@link #softDelete} exactly, and has to: that method removes the far leg of a
     * transfer along with the near one, so restoring only the row named here would leave money
     * arriving in an account it never left. Legs deleted at a different moment are left alone —
     * they were a separate decision, and reviving them would be this method inventing one.
     *
     * @return how many rows came back
     */
    @Transactional
    public int restore(Transaction transaction) {
        Instant deletedAt = transaction.getDeletedAt();
        transaction.restore();
        transactions.save(transaction);
        int restored = 1;

        if (transaction.getTransferGroupId() != null) {
            for (Transaction leg : transactions.findByTransferGroupId(transaction.getTransferGroupId())) {
                if (!leg.getId().equals(transaction.getId())
                        && leg.isDeleted()
                        && deletedAt.equals(leg.getDeletedAt())) {
                    leg.restore();
                    transactions.save(leg);
                    restored++;
                }
            }
        }
        return restored;
    }

    /** A manually entered row has no institution id. */
    public static String dedupeKey(Long accountId, LocalDate date, BigDecimal amount,
                                   String description) {
        return dedupeKey(accountId, date, amount, description, null);
    }

    private static Direction opposite(Direction direction) {
        return direction == Direction.DEBIT ? Direction.CREDIT : Direction.DEBIT;
    }

    /**
     * A transaction's identity, for idempotent import and for manual/import collision.
     *
     * <p><strong>This is the only implementation.</strong> The parser still emits a
     * {@code dedupe_key} of its own, but the API no longer reads it. Two implementations in two
     * languages had drifted three ways — the Python side hashed the <em>signed</em> amount while
     * this side hashed the magnitude, so no debit entered by hand could ever collide with the same
     * debit imported later; Python stripped trailing reference numbers and Java did not; and for
     * multi-account files Python keyed on a hash of the account number while Java keyed on the
     * account id. The Javadoc here said they "must agree". They never had. One owner, no drift.
     *
     * <p>When the institution supplies its own transaction id, that is the identity: nothing else
     * can distinguish two genuinely separate transactions that match on every visible field, and a
     * real month contained three identical same-day transfers told apart only by that id. Otherwise
     * the account, ISO date, magnitude to four decimals, and the description with only whitespace
     * and case normalized — reference numbers are kept, because {@code CHECK #1234} and
     * {@code CHECK #5678} on the same day for the same amount are two checks.
     *
     * <p>The account id is part of the payload, so the two legs of a transfer, and identical
     * activity in two accounts, get different keys for free.
     */
    public static String dedupeKey(Long accountId, LocalDate date, BigDecimal amount,
                                   String description, String externalId) {
        return dedupeKey(accountId, date, amount, description, externalId, 1);
    }

    /**
     * @param occurrence which one this is among rows identical on every visible field <em>within
     *     one file</em>, counting from 1. Two $5.75 coffees on one day are two coffees; a Chase CSV
     *     has no id to say so, and the second was silently dropped as a duplicate of the first.
     *     Counting makes the second its own identity while a re-import, which counts the same way,
     *     still adds nothing. The first keeps the key it always had, so a row entered by hand still
     *     meets its imported twin.
     */
    public static String dedupeKey(Long accountId, LocalDate date, BigDecimal amount,
                                   String description, String externalId, int occurrence) {
        String payload = externalId != null && !externalId.isBlank()
            ? String.join("|", String.valueOf(accountId), "id", externalId.trim())
            : String.join("|",
                String.valueOf(accountId),
                date.toString(),
                amount.abs().setScale(4, RoundingMode.HALF_UP).toPlainString(),
                description.trim().toUpperCase().replaceAll("\\s+", " "))
                + (occurrence > 1 ? "|occurrence|" + occurrence : "");
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(payload.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 32);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required of every JDK", e);
        }
    }
}
