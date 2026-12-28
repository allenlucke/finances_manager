-- V40: a stretch no history file covers, in which a person says nothing happened (D-21 addendum,
-- 2026-12-28).
--
-- Beside history_coverage and not in it: that table is what the files say, and this is what somebody
-- said after looking at the broker's own site. HistoryCoverageService takes one from the other.
-- Taking it back ends the row and keeps it, so who said what and when is never lost.
--
-- The day an account opened needs no column: account.opened_on has been there since V2, unused.
CREATE TABLE quiet_stretch (
    id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id    BIGINT      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    account_id BIGINT      NOT NULL,
    first_day  DATE        NOT NULL,
    last_day   DATE        NOT NULL,
    note       VARCHAR(300),
    said_by    VARCHAR(10) NOT NULL,
    said_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    undone_at  TIMESTAMPTZ,
    CONSTRAINT fk_quiet_stretch_account FOREIGN KEY (account_id, user_id)
        REFERENCES account (id, user_id) ON DELETE CASCADE,
    CONSTRAINT ck_quiet_stretch_range CHECK (first_day <= last_day),
    CONSTRAINT ck_quiet_stretch_said_by CHECK (said_by IN ('person', 'assistant'))
);
CREATE INDEX ix_quiet_stretch_account ON quiet_stretch (user_id, account_id, first_day) WHERE undone_at IS NULL;

INSERT INTO schema_notes (note)
VALUES ('V40: quiet_stretch, days no history file covers that a person says were quiet, so the gap is not named again (D-21).');
