-- V51: options on paper (M13f, D-18 and D-19 addenda).
--
-- An option order is a row of trade_order like any other: the same life, the same events, the same gates.
-- These columns are all empty for a share order, whose row means what it always did. For an option order
-- they are all filled, and three columns that were there before are read in contracts:
--   security_id        the underlying share
--   quantity           contracts, each of 100 shares
--   limit_price        the premium for one share
--   notional_estimate  the strike times the shares for one that is sold, because that is what is promised,
--                      and the premium for one that is bought back. This is what the daily cap adds up.
ALTER TABLE trade_order
    ADD COLUMN option_intent     VARCHAR(20),
    -- The contract's name at the broker, which is what is sent. It says the same as the three below.
    ADD COLUMN option_contract   VARCHAR(21),
    ADD COLUMN option_expires_on DATE,
    ADD COLUMN option_strike     NUMERIC(19,4),
    ADD COLUMN option_kind       VARCHAR(4),
    -- The other side of the arithmetic, a share: what the paper account paid for the shares that cover a
    -- call, or what was taken in for a contract being bought back. Null when the broker did not say.
    ADD COLUMN option_basis      NUMERIC(19,6);

ALTER TABLE trade_order
    ADD CONSTRAINT ck_trade_order_option_whole CHECK (
        num_nulls(option_intent, option_contract, option_expires_on, option_strike, option_kind) IN (0, 5)
        AND (option_basis IS NULL OR option_intent IS NOT NULL)),
    ADD CONSTRAINT ck_trade_order_option CHECK (
        option_intent IS NULL
        OR (venue = 'paper' AND order_type = 'limit' AND limit_price > 0 AND time_in_force = 'day'
            AND quantity = trunc(quantity) AND option_strike > 0
            -- A strategy proposes shares only.
            AND strategy_id IS NULL
            AND ((option_intent = 'covered_call' AND side = 'sell' AND option_kind = 'call')
              OR (option_intent = 'cash_secured_put' AND side = 'sell' AND option_kind = 'put')
              OR (option_intent = 'buy_to_close' AND side = 'buy' AND option_kind IN ('call', 'put')))));

CREATE INDEX ix_trade_order_option ON trade_order (user_id, option_contract) WHERE option_contract IS NOT NULL;

-- Contracts this app sold that the paper account no longer has, and that this app did not buy back: they
-- expired, were assigned, or were closed elsewhere. Written from what the broker's positions said, once,
-- and never changed. Nothing here is a ledger row.
CREATE TABLE option_outcome (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id         BIGINT        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    option_contract VARCHAR(21)   NOT NULL,
    contracts       NUMERIC(28,8) NOT NULL,
    noticed_at      TIMESTAMPTZ   NOT NULL,
    note            TEXT          NOT NULL,
    CONSTRAINT ck_option_outcome_contracts CHECK (contracts > 0),
    CONSTRAINT ux_option_outcome_tenant UNIQUE (id, user_id)
);
CREATE INDEX ix_option_outcome_user ON option_outcome (user_id, noticed_at DESC);

INSERT INTO schema_notes (note)
VALUES ('V51: option columns on trade_order, and option_outcome (M13f). Paper only.');
