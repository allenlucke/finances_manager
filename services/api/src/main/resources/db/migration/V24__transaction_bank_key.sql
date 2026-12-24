-- V24 — what the bank called a hand-entered row, kept when the row is corrected (M11, 2026-12-23).
--
-- A row typed by hand is recognised when a file brings the bank's version of it, because both work
-- out to the same dedupe_key. Correcting the row changes that key, so the next overlapping file
-- found nothing and added the bank's version beside it. The key an import recognised the row by is
-- written here at that moment, and stays with the row whatever it is corrected to later.
--
-- Written by the import and not by the correction: only the import knows that the bank used the key.
-- A row typed wrongly and corrected before any file named it has no line here, so a real
-- transaction that happens to match the mistake is still added.
--
-- A key starts from the account id, so one per person is one per account.
CREATE TABLE transaction_bank_key (
    id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id        BIGINT      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    transaction_id BIGINT      NOT NULL,
    dedupe_key     VARCHAR(64) NOT NULL,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT fk_transaction_bank_key_transaction FOREIGN KEY (transaction_id, user_id)
        REFERENCES transaction (id, user_id) ON DELETE CASCADE,
    CONSTRAINT ux_transaction_bank_key UNIQUE (user_id, dedupe_key)
);
CREATE INDEX ix_transaction_bank_key_transaction ON transaction_bank_key (transaction_id);

-- Rows recognised before today left no trace beyond a count on the batch. A hand-entered row
-- keeps its key if a file that recognised something arrived for its account after it was typed.
INSERT INTO transaction_bank_key (user_id, transaction_id, dedupe_key)
SELECT t.user_id, t.id, t.dedupe_key
FROM transaction t
WHERE t.source = 'manual'
  AND EXISTS (SELECT 1 FROM import_batch b
              WHERE b.user_id = t.user_id
                AND b.status = 'applied'
                AND b.duplicate_count > 0
                AND b.started_at >= t.created_at
                AND (b.account_id IS NULL OR b.account_id = t.account_id));

INSERT INTO schema_notes (note)
VALUES ('V24: transaction_bank_key — the identity an import recognised a hand-entered row by, kept through corrections (M11).');
