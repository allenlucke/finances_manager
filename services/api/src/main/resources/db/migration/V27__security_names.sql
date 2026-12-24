-- V27: what a brokerage history calls a security, and what that is (D-21 addendum, 2026-12-24).
--
-- A plan's history names its funds and gives no symbol, and a share that left through a merger is
-- listed by its CUSIP. What such a row moved cannot be priced until somebody says what it is.

-- "In this account's history, this name (or this CUSIP) is this symbol." Always stated, never
-- guessed, and used only while it is `confirmed`.
--
--   waiting    accepted and not used: its prices are not in yet, or cannot settle it
--   confirmed  the history's own prices agree with the symbol's closes, or its shares do with the
--              shares held. `evidence` says which, with the figures.
--   dropped    they turned out not to agree. Kept so the reason can be read; the name is unmatched.
CREATE TABLE security_name_match (
    id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id     BIGINT       NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    account_id  BIGINT       NOT NULL,
    kind        VARCHAR(5)   NOT NULL,
    -- Upper case with single spaces, as it is compared.
    called      VARCHAR(255) NOT NULL,
    security_id BIGINT       NOT NULL,
    status      VARCHAR(10)  NOT NULL,
    evidence    TEXT         NOT NULL,
    said_by     VARCHAR(10)  NOT NULL,
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT fk_security_name_match_account FOREIGN KEY (account_id, user_id)
        REFERENCES account (id, user_id) ON DELETE CASCADE,
    CONSTRAINT fk_security_name_match_security FOREIGN KEY (security_id, user_id)
        REFERENCES security (id, user_id) ON DELETE CASCADE,
    CONSTRAINT ck_security_name_match_kind CHECK (kind IN ('name', 'cusip')),
    CONSTRAINT ck_security_name_match_status CHECK (status IN ('waiting', 'confirmed', 'dropped')),
    CONSTRAINT ck_security_name_match_said_by CHECK (said_by IN ('person', 'assistant')),
    CONSTRAINT ux_security_name_match UNIQUE (account_id, kind, called),
    CONSTRAINT ux_security_name_match_tenant UNIQUE (id, user_id)
);
CREATE INDEX ix_security_name_match_user ON security_name_match (user_id);
CREATE INDEX ix_security_name_match_security ON security_name_match (security_id);
CREATE TRIGGER trg_security_name_match_updated BEFORE UPDATE ON security_name_match
    FOR EACH ROW EXECUTE FUNCTION set_updated_at();

-- The dollar figure a history puts beside shares that moved with no cash, such as a plan's
-- contribution. Not cash and in no total: it is what each share was said to be worth, which is what
-- a match can be checked with. Rows kept by V26 have none until their file is imported again.
ALTER TABLE security_movement ADD COLUMN stated_value NUMERIC(19,4);
ALTER TABLE security_movement ADD CONSTRAINT ck_security_movement_stated CHECK (stated_value > 0);

-- When the day ended, for what trades around the clock. Null for what closes with the exchange.
ALTER TABLE daily_close ADD COLUMN closes_at TIMESTAMPTZ;

-- A crypto pair was written down as carried by nobody without anybody having been asked.
DELETE FROM close_backfill b USING security s
WHERE s.id = b.security_id AND b.outcome = 'none' AND s.symbol LIKE '%/%';

INSERT INTO schema_notes (note)
VALUES ('V27: security_name_match, security_movement.stated_value, and daily_close.closes_at for crypto (D-21).');
