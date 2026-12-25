-- V29: a person can answer what the app found (D-20, D-21).
--
-- Two answers. "I have seen this, hide it", for a line of the needs-a-look list or a line under
-- Looks wrong. And "this one is ending", for a recurring series that will come a few more times
-- and then stop.

-- One row per time something was hidden. Bringing it back, or hiding it again after it changed,
-- ends the row and does not delete it, so who hid what and when is never lost.
--
-- item_key says what the finding is about and never holds a figure that drifts. facts, size and
-- severity are what it said when it was hidden. HiddenFindings.covers compares them with what is
-- found now, and DigestService says per kind what goes in them.
CREATE TABLE hidden_finding (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id         BIGINT        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    item_key        VARCHAR(400)  NOT NULL,
    said            TEXT          NOT NULL,
    severity        VARCHAR(10)   NOT NULL,
    facts           TEXT          NOT NULL,
    size            NUMERIC(19,4),
    note            VARCHAR(300),
    hidden_by       VARCHAR(10)   NOT NULL,
    hidden_at       TIMESTAMPTZ   NOT NULL DEFAULT now(),
    ended_by        VARCHAR(10),
    ended_at        TIMESTAMPTZ,
    CONSTRAINT ck_hidden_finding_severity CHECK (severity IN ('high', 'medium', 'low')),
    CONSTRAINT ck_hidden_finding_hidden_by CHECK (hidden_by IN ('person', 'assistant')),
    CONSTRAINT ck_hidden_finding_ended_by CHECK (ended_by IN ('person', 'assistant')),
    CONSTRAINT ck_hidden_finding_ended CHECK ((ended_by IS NULL) = (ended_at IS NULL))
);
CREATE UNIQUE INDEX ux_hidden_finding_active ON hidden_finding (user_id, item_key) WHERE ended_at IS NULL;

-- A series the person says will stop: after so many more, or after a day. One of the two.
-- counted_from is the last occurrence on record when it was said, and "more" is counted from it.
CREATE TABLE recurring_ending (
    id            BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id       BIGINT       NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    series_key    VARCHAR(240) NOT NULL,
    label         TEXT,
    expect_more   INTEGER,
    nothing_after DATE,
    counted_from  DATE         NOT NULL,
    said_by       VARCHAR(10)  NOT NULL,
    said_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT ux_recurring_ending UNIQUE (user_id, series_key),
    CONSTRAINT ck_recurring_ending_one CHECK ((expect_more IS NULL) <> (nothing_after IS NULL)),
    CONSTRAINT ck_recurring_ending_more CHECK (expect_more BETWEEN 0 AND 60),
    CONSTRAINT ck_recurring_ending_said_by CHECK (said_by IN ('person', 'assistant'))
);

INSERT INTO schema_notes (note)
VALUES ('V29: hidden_finding and recurring_ending, a person''s answers to what the app found (D-20, D-21).');
