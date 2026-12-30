-- V50: what a share's options did in a session, one row a share a session (M13e).
--
-- Kept so that a share is held against its own history: the service has nothing here from before the
-- share was first looked at, and nothing is asked of the past. Every figure is an estimate from a delayed
-- feed. None of this is money, and nothing in a balance or in net worth reads it.
CREATE TABLE option_reading (
    id                  BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id             BIGINT        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    security_id         BIGINT        NOT NULL,
    -- The session, on New York's calendar, and when it was read.
    day                 DATE          NOT NULL,
    read_at             TIMESTAMPTZ   NOT NULL,
    source              VARCHAR(30)   NOT NULL,
    -- The share's official close that day, which picks the strikes.
    price               NUMERIC(19,6) NOT NULL,
    call_volume         BIGINT        NOT NULL,
    put_volume          BIGINT        NOT NULL,
    -- Puts for each call. Null when no call traded.
    put_call_ratio      NUMERIC(19,4),
    call_open_interest  BIGINT,
    put_open_interest   BIGINT,
    -- Open interest is a day old by nature: the day it is as of.
    open_interest_date  DATE,
    -- The move the nearest expiration that could say prices in, and which one that was.
    move_pct            NUMERIC(9,2),
    move_expires_on     DATE,
    implied_volatility  NUMERIC(19,6),
    -- False when there were more contracts than are read. Such totals are never ranked.
    whole               BOOLEAN       NOT NULL,
    -- The answer as it came, for the page.
    summary             JSONB         NOT NULL,
    -- When a brief had it. Null until one has.
    briefed_at          TIMESTAMPTZ,
    CONSTRAINT fk_option_reading_security FOREIGN KEY (security_id, user_id)
        REFERENCES security (id, user_id) ON DELETE CASCADE,
    CONSTRAINT ck_option_reading_price CHECK (price > 0),
    CONSTRAINT ck_option_reading_volume CHECK (call_volume >= 0 AND put_volume >= 0),
    CONSTRAINT ck_option_reading_move CHECK ((move_pct IS NULL) = (move_expires_on IS NULL)),
    CONSTRAINT ux_option_reading UNIQUE (security_id, day),
    CONSTRAINT ux_option_reading_tenant UNIQUE (id, user_id)
);
CREATE INDEX ix_option_reading_user ON option_reading (user_id, day DESC);

-- When each share was last asked about and how that went. `outcome` is the last real answer. When the
-- source could not be asked, `failure` says why, and what is kept stands.
CREATE TABLE option_lookup (
    id            BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id       BIGINT      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    security_id   BIGINT      NOT NULL,
    -- found, or nothing_listed: the source answered, and the share has no options.
    outcome       VARCHAR(20),
    failure       TEXT,
    last_asked_at TIMESTAMPTZ NOT NULL,
    ask_again_at  TIMESTAMPTZ NOT NULL,
    CONSTRAINT fk_option_lookup_security FOREIGN KEY (security_id, user_id)
        REFERENCES security (id, user_id) ON DELETE CASCADE,
    CONSTRAINT ck_option_lookup_outcome CHECK (outcome IN ('found', 'nothing_listed')),
    CONSTRAINT ck_option_lookup_answer CHECK (outcome IS NOT NULL OR failure IS NOT NULL),
    CONSTRAINT ux_option_lookup_security UNIQUE (security_id),
    CONSTRAINT ux_option_lookup_tenant UNIQUE (id, user_id)
);
CREATE INDEX ix_option_lookup_user ON option_lookup (user_id);

INSERT INTO schema_notes (note)
VALUES ('V50: option_reading and option_lookup, what a share''s options did in each session (M13e).');
