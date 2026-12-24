-- V25: a second price source, for what the first does not carry (D-18 addendum, 2026-12-24).
--
-- A mutual fund has one price a day and the stock feed has none of them, so a symbol the first
-- source lacks is asked of a second. Two things have to be kept for that.

-- The trading day a price closed on, set only when the price is a daily close and not a trade. The
-- screen then says "close of" that day. as_of still carries a moment (4 PM in New York), so closes
-- and trades sort together; a DATE beside it because the day must not move with a reader's clock.
ALTER TABLE quote ADD COLUMN close_date DATE;

-- Who answered for a symbol last time, and when a second source may be asked about it again.
--
-- The service that calls the vendors remembers nothing between requests, so this is what stands
-- between six funds and a free plan's 50 requests an hour. One row per security, written by the
-- quote refresh:
--
--   trade  the first source has it. The second is not asked while that keeps being true.
--   close  the second source has it. Asked again a few times a day; the price changes once.
--   none   every source there is answered and none carries it: a plan's own trust, private
--          shares. Asked again after a day, then a week, then monthly. Never an error, and never a
--          zero. With second_asked_at blank only the first source has said so, and it is asked
--          again as soon as there is a second.
--   failed the second source could not be asked. Not a no. Tried again in an hour.
CREATE TABLE price_lookup (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id         BIGINT      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    security_id     BIGINT      NOT NULL,
    outcome         VARCHAR(10) NOT NULL,
    -- How many times in a row the answer was none.
    misses          INTEGER     NOT NULL DEFAULT 0,
    -- When the second source was last sent this symbol. Counted against the hourly limit.
    second_asked_at TIMESTAMPTZ,
    ask_again_at    TIMESTAMPTZ NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT fk_price_lookup_security FOREIGN KEY (security_id, user_id)
        REFERENCES security (id, user_id) ON DELETE CASCADE,
    CONSTRAINT ck_price_lookup_outcome CHECK (outcome IN ('trade', 'close', 'none', 'failed')),
    CONSTRAINT ck_price_lookup_misses CHECK (misses >= 0),
    CONSTRAINT ux_price_lookup_security UNIQUE (security_id),
    CONSTRAINT ux_price_lookup_tenant UNIQUE (id, user_id)
);
CREATE TRIGGER trg_price_lookup_updated BEFORE UPDATE ON price_lookup
    FOR EACH ROW EXECUTE FUNCTION set_updated_at();

INSERT INTO schema_notes (note)
VALUES ('V25: quote.close_date and price_lookup, a second price source for what the first does not carry (D-18).');
