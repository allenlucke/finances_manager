-- V34: what was asked of the assistant inside the app, and what it said (D-27).
--
-- The assistant itself runs outside Docker, through the owner's own Claude Code. This is only the
-- record of it: kept so that the panel can show an earlier conversation and go on with it.

CREATE TABLE assistant_conversation (
    id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id     BIGINT       NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    title       VARCHAR(120) NOT NULL,
    -- The bridge's name for it, known once Claude Code has a session a follow-up can go back to.
    bridge_id   UUID,
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT ux_assistant_conversation_tenant UNIQUE (id, user_id)
);
CREATE INDEX ix_assistant_conversation_user ON assistant_conversation (user_id, updated_at DESC);
CREATE TRIGGER trg_assistant_conversation_updated BEFORE UPDATE ON assistant_conversation
    FOR EACH ROW EXECUTE FUNCTION set_updated_at();

-- One row for each thing said. An answer that failed or was stopped is a row too, with whatever had
-- arrived by then and, for a failure, the reason.
CREATE TABLE assistant_message (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    conversation_id BIGINT      NOT NULL,
    user_id         BIGINT      NOT NULL,
    role            VARCHAR(10) NOT NULL,
    text            TEXT        NOT NULL,
    -- What was on the screen when it was asked. Only on the person's messages.
    context         JSONB,
    -- The finance tools an answer used, by name.
    tools           TEXT[]      NOT NULL DEFAULT '{}',
    outcome         VARCHAR(10),
    error           TEXT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT fk_assistant_message_conversation FOREIGN KEY (conversation_id, user_id)
        REFERENCES assistant_conversation (id, user_id) ON DELETE CASCADE,
    CONSTRAINT ck_assistant_message_role CHECK (role IN ('person', 'assistant')),
    CONSTRAINT ck_assistant_message_outcome CHECK (outcome IN ('answered', 'failed', 'stopped')),
    CONSTRAINT ck_assistant_message_answer CHECK ((role = 'assistant') = (outcome IS NOT NULL)),
    CONSTRAINT ck_assistant_message_error CHECK ((outcome IS NOT DISTINCT FROM 'failed') = (error IS NOT NULL))
);
CREATE INDEX ix_assistant_message_conversation ON assistant_message (conversation_id, id);

INSERT INTO schema_notes (note)
VALUES ('V34: assistant_conversation and assistant_message, what was asked inside the app (D-27).');
