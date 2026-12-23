-- V19 — a note on a row, and "come back to this" (M11).
--
-- note: what a person knows about a row that the bank did not say ("cash for the fence", "asked
-- the credit union, waiting"). Kept whatever becomes of the row.
--
-- set_aside: the row is still waiting for a category, and the person has looked at it and cannot
-- answer yet. It stays uncategorized in every total — setting aside is not deciding — but it goes
-- to the end of the review queue and is counted apart, so the queue shows what is new. Only a row
-- that is waiting can be set aside; categorizing it or calling it a transfer ends that.
ALTER TABLE transaction ADD COLUMN note TEXT;
ALTER TABLE transaction ADD COLUMN set_aside BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE transaction ADD CONSTRAINT ck_transaction_note_length CHECK (note IS NULL OR char_length(note) BETWEEN 1 AND 500);
ALTER TABLE transaction ADD CONSTRAINT ck_transaction_set_aside_waiting
    CHECK (NOT set_aside OR (category_id IS NULL AND NOT is_transfer));

INSERT INTO schema_notes (note)
VALUES ('V19: transaction.note and transaction.set_aside — a row waiting for a category can be set aside with a note (M11).');
