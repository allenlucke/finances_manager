package llc.feelingfroggy.finances.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import java.math.BigDecimal;

/**
 * A stated amount of one transaction that belongs to a category other than the row's own (V20).
 * Created and removed only through {@link Transaction#split}, which holds the rules.
 */
@Entity
@Table(name = "transaction_split")
public class TransactionSplit extends UserOwned {

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "transaction_id", nullable = false)
    private Transaction transaction;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "category_id", nullable = false)
    private Category category;

    @Column(name = "amount", nullable = false, precision = 19, scale = 4)
    private BigDecimal amount;

    @Column(name = "note")
    private String note;

    /** Null means the row's own books. Set to count this part in another set (V21). */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "ledger_entity_id")
    private LedgerEntity ledgerEntity;

    protected TransactionSplit() {
    }

    TransactionSplit(Transaction transaction, Category category, BigDecimal amount, String note,
                     LedgerEntity ledgerEntity) {
        super(transaction.getUserId());
        this.transaction = transaction;
        this.category = category;
        this.amount = amount;
        this.note = note;
        this.ledgerEntity = ledgerEntity;
    }

    public LedgerEntity getLedgerEntity() {
        return ledgerEntity;
    }

    public Category getCategory() {
        return category;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public String getNote() {
        return note;
    }
}
