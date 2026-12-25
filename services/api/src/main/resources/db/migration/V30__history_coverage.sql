-- V30: which days each brokerage history file speaks for (D-21 addendum, 2026-12-25).
--
-- Histories are brought in one after another, and a stretch that none of them covers looks the same
-- as a stretch in which nothing happened. One row for each account a file names, with the file's own
-- range when it states one and its first and last rows otherwise. The range is the whole file's, not
-- the account's rows': an account quiet for a month inside a file is not a gap.
CREATE TABLE history_coverage (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id         BIGINT      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    account_id      BIGINT      NOT NULL,
    import_batch_id BIGINT      NOT NULL,
    first_day       DATE        NOT NULL,
    last_day        DATE        NOT NULL,
    -- True when the file gives the range itself. Otherwise the ends are rows, and a few quiet days
    -- on either side of them would not show.
    stated          BOOLEAN     NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT fk_history_coverage_account FOREIGN KEY (account_id, user_id)
        REFERENCES account (id, user_id) ON DELETE CASCADE,
    CONSTRAINT fk_history_coverage_batch FOREIGN KEY (import_batch_id, user_id)
        REFERENCES import_batch (id, user_id) ON DELETE CASCADE,
    CONSTRAINT ck_history_coverage_range CHECK (first_day <= last_day),
    CONSTRAINT ux_history_coverage UNIQUE (import_batch_id, account_id)
);
CREATE INDEX ix_history_coverage_account ON history_coverage (user_id, account_id, first_day);

-- Files brought in before this, from the rows each one added. A row an earlier file already had is
-- counted with that file, so the days are still covered. Importing a file again records its range.
INSERT INTO history_coverage (user_id, account_id, import_batch_id, first_day, last_day, stated)
WITH rows_of AS (
    SELECT m.user_id, m.account_id, m.import_batch_id, m.trade_date AS day
    FROM security_movement m WHERE m.import_batch_id IS NOT NULL
    UNION ALL
    SELECT t.user_id, t.account_id, t.import_batch_id, t.transaction_date
    FROM transaction t
    WHERE t.import_batch_id IN (SELECT import_batch_id FROM security_movement)
), files AS (
    SELECT import_batch_id, MIN(day) AS first_day, MAX(day) AS last_day FROM rows_of GROUP BY import_batch_id
)
SELECT DISTINCT r.user_id, r.account_id, r.import_batch_id, f.first_day, f.last_day, FALSE
FROM rows_of r JOIN files f USING (import_batch_id);

INSERT INTO schema_notes (note)
VALUES ('V30: history_coverage, the days each brokerage history file speaks for, so a gap between two can be named (D-21).');
