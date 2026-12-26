package llc.feelingfroggy.finances.repo;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import llc.feelingfroggy.finances.domain.Transaction;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * Every query here filters {@code deletedAt is null}. Deletion is soft (the dedupe key stays
 * claimed so a re-import cannot resurrect a row), which means a query that forgets the filter
 * silently counts deleted money.
 */
public interface TransactionRepository extends JpaRepository<Transaction, Long> {

    @Query("""
        select t from Transaction t
        where t.userId = :userId and t.deletedAt is null
          and t.transactionDate >= :from and t.transactionDate <= :to
          and (:accountId is null or t.account.id = :accountId)
          and (:categoryId is null or t.category.id = :categoryId
               or exists (select 1 from TransactionSplit s where s.transaction = t and s.category.id = :categoryId))
          and (:uncategorized = false or (t.category is null and t.transfer = false))
          and (:text = '' or lower(t.description) like concat('%', :text, '%') escape '!'
               or lower(t.note) like concat('%', :text, '%') escape '!')
        order by t.transactionDate desc, t.id desc
        """)
    Page<Transaction> findInRange(@Param("userId") Long userId,
                                  @Param("from") LocalDate from,
                                  @Param("to") LocalDate to,
                                  @Param("accountId") Long accountId,
                                  @Param("categoryId") Long categoryId,
                                  @Param("uncategorized") boolean uncategorized,
                                  @Param("text") String text,
                                  Pageable pageable);

    @Query("select t from Transaction t where t.id = :id and t.userId = :userId and t.deletedAt is null")
    Optional<Transaction> findLive(@Param("id") Long id, @Param("userId") Long userId);

    /** One deleted row, for restoring it. The only finder here that wants {@code deletedAt}. */
    @Query("select t from Transaction t where t.id = :id and t.userId = :userId and t.deletedAt is not null")
    Optional<Transaction> findDeleted(@Param("id") Long id, @Param("userId") Long userId);

    /**
     * The recycle bin: recently deleted rows, newest deletion first.
     *
     * <p>Exists so a delete is reviewable rather than merely reversible-in-principle. Undo is not
     * much use if there is no way to see what was removed.
     */
    @Query("""
        select t from Transaction t
        where t.userId = :userId and t.deletedAt is not null
        order by t.deletedAt desc, t.id desc
        """)
    Page<Transaction> findDeletedFor(@Param("userId") Long userId, Pageable pageable);

    /** Import idempotency check, mirroring the {@code (account_id, dedupe_key)} unique index. */
    Optional<Transaction> findByAccountIdAndDedupeKey(Long accountId, String dedupeKey);

    /**
     * Whether a live row from anywhere but this import has the same money on the same day.
     *
     * <p>Not an identity check. A PDF words a purchase differently from the bank's CSV or OFX file,
     * so the same purchase from both has two identities, and this is only how that is noticed.
     */
    @Query("""
        select count(t) > 0 from Transaction t
        where t.account.id = :accountId and t.deletedAt is null
          and t.amount = :amount and t.direction = :direction
          and (t.transactionDate in (:days) or t.postedDate in (:days))
          and (t.importBatch is null or t.importBatch.id <> :batchId)
        """)
    boolean existsLikeIt(@Param("accountId") Long accountId, @Param("amount") java.math.BigDecimal amount,
                         @Param("direction") llc.feelingfroggy.finances.domain.Direction direction,
                         @Param("days") List<LocalDate> days, @Param("batchId") Long batchId);

    /**
     * The hand-entered row an earlier import recognised by this key, whatever it has been corrected
     * to since (V24). Deleted rows are included, as they are above. Asked second: a row that has the
     * key today is the better answer.
     */
    @Query(value = """
        SELECT t.* FROM transaction t
        JOIN transaction_bank_key k ON k.transaction_id = t.id AND k.user_id = t.user_id
        WHERE k.user_id = :userId AND k.dedupe_key = :key
        """, nativeQuery = true)
    Optional<Transaction> findByBankKey(@Param("userId") Long userId, @Param("key") String key);

    /** Keeps the key an import has just recognised a row by. A key already kept stays where it is. */
    @Modifying
    @Query(value = """
        INSERT INTO transaction_bank_key (user_id, transaction_id, dedupe_key)
        VALUES (:userId, :transactionId, :key)
        ON CONFLICT (user_id, dedupe_key) DO NOTHING
        """, nativeQuery = true)
    void keepBankKey(@Param("userId") Long userId, @Param("transactionId") Long transactionId,
                     @Param("key") String key);

    /**
     * Every leg of one transfer. Includes soft-deleted rows so a partially deleted transfer can be
     * detected rather than silently half-applied.
     */
    List<Transaction> findByTransferGroupId(java.util.UUID transferGroupId);

    /**
     * The review queue: live, uncategorized, and not a transfer.
     *
     * <p>Transfers are excluded because an uncategorized transfer is <em>correct</em>, not pending
     * — categorizing a card payment would double-count the spend. Rows a person set aside come
     * last: they have been looked at, and the queue should lead with what has not.
     */
    @Query("""
        select t from Transaction t
        where t.userId = :userId and t.deletedAt is null
          and t.category is null and t.transfer = false
        order by t.setAside asc, t.transactionDate desc, t.id desc
        """)
    Page<Transaction> findNeedingReview(@Param("userId") Long userId, Pageable pageable);
}
