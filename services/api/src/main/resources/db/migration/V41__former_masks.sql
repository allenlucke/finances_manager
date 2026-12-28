-- V41: the last fours an account used to have (D-21 addendum, 2026-12-28).
--
-- A card replaced as lost keeps its history under its old number, and a file that names that number is
-- for the same account. Only ever said by a person. The form is account.mask's own: up to four digits.
-- Taking one off ends the row and keeps it, so who said what and when is never lost.
--
-- That it is no other account's number now is a rule across two tables, which an index cannot see:
-- FormerMaskService holds it.
CREATE TABLE account_former_mask (
    id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id    BIGINT      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    account_id BIGINT      NOT NULL,
    mask       VARCHAR(4)  NOT NULL,
    note       VARCHAR(300),
    said_by    VARCHAR(10) NOT NULL,
    said_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    undone_at  TIMESTAMPTZ,
    CONSTRAINT fk_account_former_mask_account FOREIGN KEY (account_id, user_id)
        REFERENCES account (id, user_id) ON DELETE CASCADE,
    CONSTRAINT ck_account_former_mask_digits CHECK (mask ~ '^[0-9]{1,4}$'),
    CONSTRAINT ck_account_former_mask_said_by CHECK (said_by IN ('person', 'assistant'))
);
CREATE UNIQUE INDEX ux_account_former_mask ON account_former_mask (user_id, mask) WHERE undone_at IS NULL;
CREATE INDEX ix_account_former_mask_account ON account_former_mask (user_id, account_id) WHERE undone_at IS NULL;

INSERT INTO schema_notes (note)
VALUES ('V41: account_former_mask, the last fours an account had before it was given a new number, so its older files are accepted (D-21).');
