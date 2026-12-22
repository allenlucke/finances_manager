-- V17 — balances anchored to what the bank said, and accounts a family actually has (D-23).
--
-- statement.source: 'import' came from a file; 'manual' is a balance a person typed in ("the card
-- owes 612.40 today", "the 401(k) was worth X on the 1st", "the house is worth Y"). Both anchor the
-- account's balance. A manual one asserts a figure rather than testing the ledger, so the
-- reconciliation view never reports it as a mismatch.
ALTER TABLE statement ADD COLUMN source VARCHAR(10) NOT NULL DEFAULT 'import';
ALTER TABLE statement ADD CONSTRAINT ck_statement_source CHECK (source IN ('import', 'manual'));

-- Retirement and property are kinds of account; neither needs a transaction to have a value.
ALTER TABLE account DROP CONSTRAINT ck_account_type;
ALTER TABLE account ADD CONSTRAINT ck_account_type CHECK (account_type IN
    ('checking', 'savings', 'credit_card', 'brokerage', 'retirement', 'property', 'loan', 'cash'));

-- Whose it is: a label ("Allen", "Joint"), not a login.
ALTER TABLE account ADD COLUMN owner VARCHAR(60);

-- How many rows of an import were recognised as money moving between the person's own accounts.
ALTER TABLE import_batch ADD COLUMN transfers_marked INTEGER NOT NULL DEFAULT 0;

INSERT INTO schema_notes (note)
VALUES ('V17: statement.source, account.owner, retirement/property accounts, import_batch.transfers_marked (D-23).');
