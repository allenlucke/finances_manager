-- V33: what a symbol's own page needs kept (D-18 addendum, 2026-12-25).
--
-- Neither table holds money, and nothing in a balance or in net worth reads them.

-- "Somebody looked at this symbol, and wants its closing prices this far back." Closes are filled in
-- by the price refreshes, a few symbols at a time and inside the second source's hourly allowance
-- (CloseHistoryService). The accounts' own histories come first: this only widens what is asked.
CREATE TABLE close_request (
    id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id     BIGINT      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    security_id BIGINT      NOT NULL,
    wanted_from DATE        NOT NULL,
    wanted_to   DATE        NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT fk_close_request_security FOREIGN KEY (security_id, user_id)
        REFERENCES security (id, user_id) ON DELETE CASCADE,
    CONSTRAINT ck_close_request_range CHECK (wanted_from <= wanted_to),
    CONSTRAINT ux_close_request_security UNIQUE (security_id),
    CONSTRAINT ux_close_request_tenant UNIQUE (id, user_id)
);
CREATE INDEX ix_close_request_user ON close_request (user_id);
CREATE TRIGGER trg_close_request_updated BEFORE UPDATE ON close_request
    FOR EACH ROW EXECUTE FUNCTION set_updated_at();

-- The last answer a source gave about a symbol besides its price: what it is, its dividends and
-- splits, its headlines. Kept so that opening a page is not a request to a vendor every time.
--
-- `answer` is the last real answer and `answered_at` its time, both null until there is one. When the
-- source cannot be asked, `failure` says why and the earlier answer stands: not being able to ask is
-- not an answer.
CREATE TABLE symbol_profile (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id         BIGINT      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    security_id     BIGINT      NOT NULL,
    part            VARCHAR(10) NOT NULL,
    answer          JSONB,
    answered_at     TIMESTAMPTZ,
    failure         TEXT,
    -- When the second source was last sent it for this part. Counted against the hourly limit that
    -- price_lookup and close_backfill share.
    second_asked_at TIMESTAMPTZ,
    ask_again_at    TIMESTAMPTZ NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT fk_symbol_profile_security FOREIGN KEY (security_id, user_id)
        REFERENCES security (id, user_id) ON DELETE CASCADE,
    CONSTRAINT ck_symbol_profile_part CHECK (part IN ('about', 'actions', 'news')),
    CONSTRAINT ck_symbol_profile_answer CHECK ((answer IS NULL) = (answered_at IS NULL)
        AND (answer IS NOT NULL OR failure IS NOT NULL)),
    CONSTRAINT ux_symbol_profile_part UNIQUE (security_id, part),
    CONSTRAINT ux_symbol_profile_tenant UNIQUE (id, user_id)
);
CREATE INDEX ix_symbol_profile_user ON symbol_profile (user_id);
CREATE TRIGGER trg_symbol_profile_updated BEFORE UPDATE ON symbol_profile
    FOR EACH ROW EXECUTE FUNCTION set_updated_at();

INSERT INTO schema_notes (note)
VALUES ('V33: close_request and symbol_profile, what a symbol''s own page asks for and was told (D-18).');
