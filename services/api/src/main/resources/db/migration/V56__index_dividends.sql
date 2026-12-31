-- V56: what the index paid out, so the investments can be held beside it (D-19, M13j, 2026-12-31).
--
-- An account's own value has its dividends in it. SPY's closing prices do not, so a comparison without
-- these would make the account look better than it did. They are kept here and never in daily_close, which
-- is only what a price source said a share closed at. None of this is money, and nothing in a balance or in
-- net worth reads it. Only PerformanceService does.

CREATE TABLE index_dividend (
    id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id     BIGINT        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    security_id BIGINT        NOT NULL,
    -- The first day a buyer no longer gets it.
    ex_date     DATE          NOT NULL,
    -- Dollars for each share as it was that day. Two on one day are one row, added up.
    amount      NUMERIC(19,6) NOT NULL,
    source      VARCHAR(20)   NOT NULL,
    created_at  TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CONSTRAINT fk_index_dividend_security FOREIGN KEY (security_id, user_id)
        REFERENCES security (id, user_id) ON DELETE CASCADE,
    CONSTRAINT ck_index_dividend_positive CHECK (amount > 0),
    CONSTRAINT ux_index_dividend UNIQUE (security_id, ex_date),
    CONSTRAINT ux_index_dividend_tenant UNIQUE (id, user_id)
);
CREATE INDEX ix_index_dividend_user ON index_dividend (user_id);

-- "Somebody looked at the comparison, and it needs dividends this far back." The price refreshes read them
-- (IndexDividendService). covered_from and covered_to are the days for which every quarter's dividend is in,
-- and a list with a quarter missing covers only what is on one side of it. Both null until there is such a list.
CREATE TABLE index_dividend_lookup (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id         BIGINT      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    security_id     BIGINT      NOT NULL,
    wanted_from     DATE        NOT NULL,
    asked_from      DATE,
    covered_from    DATE,
    covered_to      DATE,
    -- Why there is no newer answer. What is kept stands.
    failure         TEXT,
    -- Counted against the hourly limit price_lookup, close_backfill and symbol_profile share.
    second_asked_at TIMESTAMPTZ,
    ask_again_at    TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT fk_index_dividend_lookup_security FOREIGN KEY (security_id, user_id)
        REFERENCES security (id, user_id) ON DELETE CASCADE,
    CONSTRAINT ck_index_dividend_lookup_range CHECK ((covered_from IS NULL) = (covered_to IS NULL)
        AND (covered_from IS NULL OR covered_from <= covered_to)),
    CONSTRAINT ux_index_dividend_lookup_security UNIQUE (security_id),
    CONSTRAINT ux_index_dividend_lookup_tenant UNIQUE (id, user_id)
);
CREATE INDEX ix_index_dividend_lookup_user ON index_dividend_lookup (user_id);
CREATE TRIGGER trg_index_dividend_lookup_updated BEFORE UPDATE ON index_dividend_lookup
    FOR EACH ROW EXECUTE FUNCTION set_updated_at();

INSERT INTO schema_notes (note)
VALUES ('V56: index_dividend and index_dividend_lookup, what SPY paid out, for holding the investments beside it (M13j).');
