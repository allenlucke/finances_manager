-- V52: a notebook of ideas, the person's and the assistant's, and why each purchase was made (M13g, D-19).
--
-- An idea is not an order and none of this is money: nothing in a balance or in net worth reads it, and
-- nothing here writes an order. NotebookService works out every figure and JournalService every purchase.

CREATE TABLE idea (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id         BIGINT        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    author          VARCHAR(10)   NOT NULL,
    claim           TEXT          NOT NULL,
    -- What the assistant had read when it formed it. Always there for its own ideas.
    had_read        TEXT,
    -- The three that make it scoreable. Any of them can be missing, and then it is kept and never scored.
    security_id     BIGINT,
    direction       VARCHAR(4),
    horizon_on      DATE,
    sureness        VARCHAR(10)   NOT NULL,
    -- The idea this one is a change of mind about.
    revises_id      BIGINT,
    written_at      TIMESTAMPTZ   NOT NULL,
    -- The first day in New York whose close can be the starting price, when none was kept at the time.
    start_from      DATE          NOT NULL,
    -- The price it is measured from: a trade, a day's close, or what the purchase was made at. Null until known.
    start_price     NUMERIC(19,6),
    start_on        DATE,
    start_kind      VARCHAR(10),
    -- When the trade was. Null for a close and for a purchase.
    start_at        TIMESTAMPTZ,
    start_source    VARCHAR(30),
    withdrawn_at    TIMESTAMPTZ,
    -- What was done about it, by the person: the order that came of it, or that nothing did and why.
    acted           VARCHAR(10),
    acted_order_id  BIGINT,
    not_acted_why   VARCHAR(500),
    acted_said_at   TIMESTAMPTZ,
    CONSTRAINT ux_idea_tenant UNIQUE (id, user_id),
    CONSTRAINT fk_idea_security FOREIGN KEY (security_id, user_id)
        REFERENCES security (id, user_id) ON DELETE CASCADE,
    CONSTRAINT fk_idea_revises FOREIGN KEY (revises_id, user_id) REFERENCES idea (id, user_id),
    CONSTRAINT fk_idea_order FOREIGN KEY (acted_order_id, user_id) REFERENCES trade_order (id, user_id),
    CONSTRAINT ck_idea_author CHECK (author IN ('person', 'assistant')),
    CONSTRAINT ck_idea_claim CHECK (btrim(claim) <> ''),
    CONSTRAINT ck_idea_had_read CHECK (author = 'person' OR btrim(COALESCE(had_read, '')) <> ''),
    CONSTRAINT ck_idea_direction CHECK (direction IN ('up', 'down')),
    CONSTRAINT ck_idea_sureness CHECK (sureness IN ('hunch', 'fairly', 'very')),
    CONSTRAINT ck_idea_start CHECK (num_nulls(start_price, start_on, start_kind) IN (0, 3)
        AND (start_price IS NULL OR (start_price > 0 AND security_id IS NOT NULL))
        AND start_kind IN ('trade', 'close', 'purchase')),
    CONSTRAINT ck_idea_acted CHECK ((acted IS NULL) = (acted_said_at IS NULL)
        AND acted IN ('order', 'not')
        AND (acted_order_id IS NOT NULL) = (acted IS NOT DISTINCT FROM 'order')
        AND (not_acted_why IS NULL OR acted = 'not'))
);
CREATE INDEX ix_idea_user ON idea (user_id, written_at DESC);
CREATE INDEX ix_idea_security ON idea (security_id);

CREATE TABLE idea_reply (
    id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id    BIGINT      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    idea_id    BIGINT      NOT NULL,
    author     VARCHAR(10) NOT NULL,
    kind       VARCHAR(10) NOT NULL,
    body       TEXT        NOT NULL,
    written_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT ux_idea_reply_tenant UNIQUE (id, user_id),
    CONSTRAINT fk_idea_reply_idea FOREIGN KEY (idea_id, user_id) REFERENCES idea (id, user_id) ON DELETE CASCADE,
    CONSTRAINT ck_idea_reply_author CHECK (author IN ('person', 'assistant')),
    CONSTRAINT ck_idea_reply_kind CHECK (kind IN ('agreement', 'objection', 'evidence')),
    CONSTRAINT ck_idea_reply_body CHECK (btrim(body) <> '')
);
CREATE INDEX ix_idea_reply_idea ON idea_reply (idea_id, written_at);

-- What the share and SPY had done by 1 month, 3 months, 1 year and the horizon. Written once each, when the
-- day is over and both closes are kept, and never changed. A split inside the days is written as not measured.
CREATE TABLE idea_mark (
    id           BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id      BIGINT        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    idea_id      BIGINT        NOT NULL,
    mark         VARCHAR(10)   NOT NULL,
    due_on       DATE          NOT NULL,
    -- The session whose close was used: the last one on or before due_on.
    measured_on  DATE,
    -- Percent, as shown, which is what right and beat go by.
    share_return NUMERIC(12,2),
    index_return NUMERIC(12,2),
    went_right   BOOLEAN,
    -- Null for an idea about SPY itself, which cannot beat it.
    beat_index   BOOLEAN,
    fake         BOOLEAN       NOT NULL DEFAULT false,
    not_measured TEXT,
    recorded_at  TIMESTAMPTZ   NOT NULL,
    CONSTRAINT ux_idea_mark UNIQUE (idea_id, mark),
    CONSTRAINT fk_idea_mark_idea FOREIGN KEY (idea_id, user_id) REFERENCES idea (id, user_id) ON DELETE CASCADE,
    CONSTRAINT ck_idea_mark_mark CHECK (mark IN ('month_1', 'months_3', 'year_1', 'horizon')),
    -- Never a return without the index beside it.
    CONSTRAINT ck_idea_mark_whole CHECK (
        num_nulls(measured_on, share_return, index_return, went_right) = CASE WHEN not_measured IS NULL THEN 0 ELSE 4 END
        AND (not_measured IS NULL OR beat_index IS NULL))
);

-- What was written is never edited: a change of mind is a new entry. Nor is a starting price moved once known.
CREATE FUNCTION idea_words_stay() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.author, NEW.claim, NEW.had_read, NEW.security_id, NEW.direction, NEW.horizon_on, NEW.sureness,
        NEW.revises_id, NEW.written_at, NEW.start_from)
       IS DISTINCT FROM
       (OLD.author, OLD.claim, OLD.had_read, OLD.security_id, OLD.direction, OLD.horizon_on, OLD.sureness,
        OLD.revises_id, OLD.written_at, OLD.start_from)
       OR (OLD.start_price IS NOT NULL AND (NEW.start_price, NEW.start_on, NEW.start_kind)
           IS DISTINCT FROM (OLD.start_price, OLD.start_on, OLD.start_kind)) THEN
        RAISE EXCEPTION 'an idea is never edited: write a new one that points at it';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER trg_idea_words_stay BEFORE UPDATE ON idea FOR EACH ROW EXECUTE FUNCTION idea_words_stay();

CREATE FUNCTION written_once() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% is written once and never edited', TG_TABLE_NAME;
END $$;
CREATE TRIGGER trg_idea_reply_once BEFORE UPDATE ON idea_reply FOR EACH ROW EXECUTE FUNCTION written_once();
CREATE TRIGGER trg_idea_mark_once BEFORE UPDATE ON idea_mark FOR EACH ROW EXECUTE FUNCTION written_once();

-- What somebody said about a purchase (v_purchase): the idea that has its reason, or no idea when there was
-- no particular reason. A purchase out of a history is known by its account, security and day and not by its
-- rows, because reading the file again can replace those.
CREATE TABLE purchase_answer (
    id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id        BIGINT      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    account_id     BIGINT,
    trade_order_id BIGINT,
    security_id    BIGINT      NOT NULL,
    bought_on      DATE        NOT NULL,
    idea_id        BIGINT,
    answered_at    TIMESTAMPTZ NOT NULL,
    CONSTRAINT ux_purchase_answer_tenant UNIQUE (id, user_id),
    CONSTRAINT fk_purchase_answer_account FOREIGN KEY (account_id, user_id)
        REFERENCES account (id, user_id) ON DELETE CASCADE,
    CONSTRAINT fk_purchase_answer_order FOREIGN KEY (trade_order_id, user_id)
        REFERENCES trade_order (id, user_id) ON DELETE CASCADE,
    CONSTRAINT fk_purchase_answer_security FOREIGN KEY (security_id, user_id)
        REFERENCES security (id, user_id) ON DELETE CASCADE,
    CONSTRAINT fk_purchase_answer_idea FOREIGN KEY (idea_id, user_id) REFERENCES idea (id, user_id) ON DELETE CASCADE,
    CONSTRAINT ck_purchase_answer_one CHECK (num_nonnulls(account_id, trade_order_id) = 1),
    CONSTRAINT ux_purchase_answer_bought UNIQUE (account_id, security_id, bought_on),
    CONSTRAINT ux_purchase_answer_order UNIQUE (trade_order_id),
    CONSTRAINT ux_purchase_answer_idea UNIQUE (idea_id)
);
CREATE INDEX ix_purchase_answer_user ON purchase_answer (user_id);

-- Whether a brief said how many purchases have no reason, which one brief a day does.
ALTER TABLE digest_run ADD COLUMN purchases_said BOOLEAN NOT NULL DEFAULT false;

INSERT INTO schema_notes (note)
VALUES ('V52: idea, idea_reply, idea_mark and purchase_answer, a notebook of ideas and why each purchase was made (M13g, D-19).');
