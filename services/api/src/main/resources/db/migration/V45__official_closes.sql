-- V45: what a share officially closed at, beside its last trade (D-18 addendum, 2026-12-29).
--
-- A quote is the last trade on a small exchange's feed, so after the bell each share showed the time of
-- its own last trade there, at a price a few cents off the close everybody else quotes. Once a day is
-- over its official close is asked for once and kept here.
--
-- A table of its own and not a row of `quote`: alerts and orders read the newest quote, and a close that
-- arrives in the evening is not a trade that crossed anything. Nor is it `daily_close`, which prices past
-- holdings from the same feed as the days before it. `v_latest_quote` chooses between the two.
CREATE TABLE official_close (
    id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id        BIGINT        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    security_id    BIGINT        NOT NULL,
    close_date     DATE          NOT NULL,
    -- When the exchange closed that day.
    as_of          TIMESTAMPTZ   NOT NULL,
    price          NUMERIC(19,6) NOT NULL,
    -- The close before it. Null across a split, where the two are in different shares.
    previous_close NUMERIC(19,6),
    source         VARCHAR(30)   NOT NULL,
    created_at     TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CONSTRAINT fk_official_close_security FOREIGN KEY (security_id, user_id)
        REFERENCES security (id, user_id) ON DELETE CASCADE,
    CONSTRAINT ck_official_close_positive CHECK (price > 0),
    CONSTRAINT ux_official_close UNIQUE (security_id, close_date),
    CONSTRAINT ux_official_close_tenant UNIQUE (id, user_id)
);
CREATE INDEX ix_official_close_user ON official_close (user_id);

-- Which day's official close was last asked for and when. One that did not come is asked for again in an
-- hour, and a new day's at once.
ALTER TABLE price_lookup ADD COLUMN official_asked_at TIMESTAMPTZ;
ALTER TABLE price_lookup ADD COLUMN official_asked_for DATE;

INSERT INTO schema_notes (note)
VALUES ('V45: official_close, what a share closed at once its day is over, shown until the next session (D-18).');
