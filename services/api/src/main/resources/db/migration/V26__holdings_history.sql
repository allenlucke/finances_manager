-- V26: what an investment account held on a past day, and what it closed at (D-21 addendum, 2026-12-24).
--
-- A positions file says what is held on one day. Two more things take that back in time: the
-- shares that moved before it, and the price on each day. Neither is money and neither is in the
-- ledger: no balance, no spending figure and no headline net worth reads any table here.

-- What each row of a brokerage history did to the shares and the cash in its account.
--
-- Beside `transaction`, never instead of it. A stock split moves shares and no cash, so it is a
-- movement and must never be a transaction. The cash is kept here as well because the ledger's
-- amount is not always cash: shares that arrive in kind carry a dollar figure nobody paid.
CREATE TABLE security_movement (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id         BIGINT        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    account_id      BIGINT        NOT NULL,
    -- Null when no shares moved, or when the file gave no symbol. security_name then says what the
    -- file called it, and it is matched to a holding of that name when it is read.
    security_id     BIGINT,
    security_name   VARCHAR(255),
    -- The day it was traded, for the shares and the cash alike. The ledger's posted date is the
    -- settlement, a day or two later, and using both would count a trade twice in between.
    trade_date      DATE          NOT NULL,
    kind            VARCHAR(10)   NOT NULL,
    -- Signed: in is positive. Money market shares are cash at a dollar each and are never here.
    quantity        NUMERIC(28,8) NOT NULL DEFAULT 0,
    cash            NUMERIC(19,4) NOT NULL DEFAULT 0,
    -- False when the row moved something and its figures made no sense. What was held before that
    -- day is then unknown, so the hole is kept rather than left out.
    readable        BOOLEAN       NOT NULL DEFAULT TRUE,
    description     TEXT          NOT NULL,
    import_batch_id BIGINT,
    -- The same identity a transaction has, with the shares in it, so the same file again adds none.
    dedupe_key      VARCHAR(64)   NOT NULL,
    created_at      TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CONSTRAINT fk_security_movement_account FOREIGN KEY (account_id, user_id)
        REFERENCES account (id, user_id) ON DELETE CASCADE,
    CONSTRAINT fk_security_movement_security FOREIGN KEY (security_id, user_id)
        REFERENCES security (id, user_id) ON DELETE CASCADE,
    CONSTRAINT fk_security_movement_batch FOREIGN KEY (import_batch_id, user_id)
        REFERENCES import_batch (id, user_id),
    CONSTRAINT ck_security_movement_kind CHECK (kind IN ('trade', 'split', 'in_kind', 'cash')),
    CONSTRAINT ck_security_movement_moves CHECK (quantity <> 0 OR cash <> 0 OR NOT readable),
    CONSTRAINT ux_security_movement UNIQUE (account_id, dedupe_key),
    CONSTRAINT ux_security_movement_tenant UNIQUE (id, user_id)
);
CREATE INDEX ix_security_movement_day ON security_movement (user_id, account_id, trade_date);
CREATE INDEX ix_security_movement_security ON security_movement (security_id);
CREATE INDEX ix_security_movement_batch ON security_movement (import_batch_id);

-- What one share closed at on one day, as it was that day: not adjusted for later splits or
-- dividends, because it is multiplied by the shares held then.
CREATE TABLE daily_close (
    id           BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id      BIGINT        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    security_id  BIGINT        NOT NULL,
    close_date   DATE          NOT NULL,
    close        NUMERIC(19,6) NOT NULL,
    -- Shares after for each share before, on the first day priced in the new shares. 1 on an
    -- ordinary day, null when the source did not say.
    split_factor NUMERIC(18,8),
    source       VARCHAR(20)   NOT NULL,
    created_at   TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CONSTRAINT fk_daily_close_security FOREIGN KEY (security_id, user_id)
        REFERENCES security (id, user_id) ON DELETE CASCADE,
    CONSTRAINT ck_daily_close_positive CHECK (close > 0),
    CONSTRAINT ck_daily_close_split CHECK (split_factor IS NULL OR split_factor > 0),
    CONSTRAINT ux_daily_close UNIQUE (security_id, close_date),
    CONSTRAINT ux_daily_close_tenant UNIQUE (id, user_id)
);
CREATE INDEX ix_daily_close_user ON daily_close (user_id);

-- How far each security's closes have been filled in, and when to ask again.
--
--   found   closes are in for covered_from to covered_to, except the days in `missing`: the market
--           was open and no source had a price. Nothing is carried across those.
--   empty   the symbol is not refused, and there is nothing in those dates.
--   none    every source answered and none carries the symbol.
--   failed  could not ask. Never a no: tried again in an hour, and what was covered stays covered.
CREATE TABLE close_backfill (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id         BIGINT      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    security_id     BIGINT      NOT NULL,
    outcome         VARCHAR(10) NOT NULL,
    covered_from    DATE,
    covered_to      DATE,
    missing         DATE[]      NOT NULL DEFAULT '{}',
    -- How many times in a row the answer was empty or none.
    misses          INTEGER     NOT NULL DEFAULT 0,
    -- Counted against the same hourly limit as price_lookup's.
    second_asked_at TIMESTAMPTZ,
    ask_again_at    TIMESTAMPTZ NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT fk_close_backfill_security FOREIGN KEY (security_id, user_id)
        REFERENCES security (id, user_id) ON DELETE CASCADE,
    CONSTRAINT ck_close_backfill_outcome CHECK (outcome IN ('found', 'empty', 'none', 'failed')),
    CONSTRAINT ck_close_backfill_range CHECK ((covered_from IS NULL) = (covered_to IS NULL)
        AND (outcome <> 'found' OR covered_from IS NOT NULL)),
    CONSTRAINT ux_close_backfill_security UNIQUE (security_id),
    CONSTRAINT ux_close_backfill_tenant UNIQUE (id, user_id)
);
CREATE INDEX ix_close_backfill_user ON close_backfill (user_id);
CREATE TRIGGER trg_close_backfill_updated BEFORE UPDATE ON close_backfill
    FOR EACH ROW EXECUTE FUNCTION set_updated_at();

INSERT INTO schema_notes (note)
VALUES ('V26: security_movement, daily_close and close_backfill — what an account held on a past day and what it closed at (D-21).');
