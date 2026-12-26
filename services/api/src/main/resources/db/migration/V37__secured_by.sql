-- V37: what a debt is secured by (D-21 addendum, 2026-12-25).
--
-- Optional, and only ever said by a person. The key carries the set of books as well as the user, so
-- a debt cannot point into somebody else's accounts or into other books. That the other end is
-- something owned and not another debt is a rule across two rows, which a CHECK cannot see:
-- AccountController holds it.
ALTER TABLE account ADD CONSTRAINT ux_account_books UNIQUE (id, ledger_entity_id, user_id);

ALTER TABLE account ADD COLUMN secured_by_account_id BIGINT;
ALTER TABLE account
    ADD CONSTRAINT fk_account_secured_by FOREIGN KEY (secured_by_account_id, ledger_entity_id, user_id)
        REFERENCES account (id, ledger_entity_id, user_id),
    ADD CONSTRAINT ck_account_secured_by_other CHECK (secured_by_account_id <> id),
    ADD CONSTRAINT ck_account_secured_is_debt CHECK (
        secured_by_account_id IS NULL OR account_type IN ('loan', 'credit_card'));
CREATE INDEX ix_account_secured_by ON account (secured_by_account_id) WHERE secured_by_account_id IS NOT NULL;

INSERT INTO schema_notes (note)
VALUES ('V37: account.secured_by_account_id, the asset a debt is secured by; the two join the known line together.');
