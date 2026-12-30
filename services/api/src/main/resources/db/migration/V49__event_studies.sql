-- V49: dated events, the sets a person puts them in, and what a study of a set found (M13d, D-19).
--
-- None of this is money, and nothing in a balance or in net worth reads it. A study's figures are worked
-- out from daily_close by EventStudyService and nowhere else.

CREATE TABLE event_set (
    id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id    BIGINT      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    name       VARCHAR(80) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ck_event_set_name CHECK (btrim(name) <> ''),
    CONSTRAINT ux_event_set_tenant UNIQUE (id, user_id)
);
CREATE UNIQUE INDEX ux_event_set_name ON event_set (user_id, lower(name));

CREATE TABLE market_event (
    id           BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id      BIGINT       NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    event_set_id BIGINT       NOT NULL,
    security_id  BIGINT       NOT NULL,
    -- The person's own words for what it is: 'tv pick', 'fund bought'. 'results' is also the kind of the
    -- results days read from company_filing.
    kind         VARCHAR(40)  NOT NULL,
    who          VARCHAR(120),
    -- What the event says the share will do, if it says anything.
    direction    VARCHAR(4),
    -- The day in New York it became public, and when in that day. Null when nobody knows.
    public_on    DATE         NOT NULL,
    timing       VARCHAR(10),
    link         VARCHAR(500),
    note         VARCHAR(500),
    said_by      VARCHAR(10)  NOT NULL,
    entered_at   TIMESTAMPTZ  NOT NULL,
    -- When a brief had it. Null until one has, and always null for one entered long after its day.
    briefed_at   TIMESTAMPTZ,
    CONSTRAINT fk_market_event_set FOREIGN KEY (event_set_id, user_id)
        REFERENCES event_set (id, user_id) ON DELETE CASCADE,
    CONSTRAINT fk_market_event_security FOREIGN KEY (security_id, user_id)
        REFERENCES security (id, user_id) ON DELETE CASCADE,
    CONSTRAINT ck_market_event_kind CHECK (btrim(kind) <> ''),
    CONSTRAINT ck_market_event_direction CHECK (direction IN ('up', 'down')),
    CONSTRAINT ck_market_event_timing CHECK (timing IN ('before', 'during', 'after')),
    CONSTRAINT ck_market_event_link CHECK (link ~* '^https?://'),
    CONSTRAINT ck_market_event_said_by CHECK (said_by IN ('person', 'assistant')),
    CONSTRAINT ux_market_event_tenant UNIQUE (id, user_id)
);
CREATE UNIQUE INDEX ux_market_event_once
    ON market_event (event_set_id, security_id, public_on, lower(kind), lower(COALESCE(who, '')));
CREATE INDEX ix_market_event_user ON market_event (user_id, public_on DESC);
CREATE INDEX ix_market_event_security ON market_event (security_id);

-- One run of a study, kept whole. It outlives its set: taking the events away does not take back what
-- was found, or a set that disappointed could be tried again as if for the first time.
CREATE TABLE event_study (
    id           BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id      BIGINT      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    event_set_id BIGINT,
    -- What makes two runs the same question: 'set 12', or 'results AAPL MSFT'.
    question     TEXT        NOT NULL,
    -- The one kind all of its events are, in lower case, or null when they are of several.
    kind         VARCHAR(40),
    ran_at       TIMESTAMPTZ NOT NULL,
    result       JSONB       NOT NULL,
    CONSTRAINT fk_event_study_set FOREIGN KEY (event_set_id, user_id)
        REFERENCES event_set (id, user_id) ON DELETE SET NULL (event_set_id),
    CONSTRAINT ux_event_study_tenant UNIQUE (id, user_id)
);
CREATE INDEX ix_event_study_question ON event_study (user_id, question, ran_at DESC);

INSERT INTO schema_notes (note)
VALUES ('V49: event_set, market_event and event_study, dated events and what shares did after them (M13d, D-19).');
