-- V21 — a part of a split can sit in another set of books.
--
-- The case that asked for it: $2,500 of cash drawn from the household's checking, $2,000 of which
-- bought animals for the business and $500 of which stayed in a wallet. A transaction has one set
-- of books, so before this the whole withdrawal was either the household's or the business's.
-- Null means the row's own books, the same rule transaction.ledger_entity_id follows for its account.
ALTER TABLE transaction_split ADD COLUMN ledger_entity_id BIGINT;
ALTER TABLE transaction_split ADD CONSTRAINT fk_transaction_split_entity
    FOREIGN KEY (ledger_entity_id, user_id) REFERENCES ledger_entity (id, user_id);

INSERT INTO schema_notes (note)
VALUES ('V21: transaction_split.ledger_entity_id — a part of a split can be booked to another set of books.');
