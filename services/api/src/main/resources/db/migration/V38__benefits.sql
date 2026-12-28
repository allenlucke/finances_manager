-- V38: benefits and insurance, written down (D-28, 2026-12-28).
--
-- Facts a person typed or had typed for them: the plan, what it costs, its deductible. No total of
-- the ledger reads these tables, and there is no column for a member, policy or account number.
CREATE TABLE benefit (
    id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id     BIGINT        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    kind        VARCHAR(20)   NOT NULL,
    name        VARCHAR(120)  NOT NULL,
    provider    VARCHAR(120),
    covers      VARCHAR(200),
    starts_on   DATE          NOT NULL,
    -- The last day it is in effect. One that has ended is history and is kept.
    ends_on     DATE,
    cost_amount NUMERIC(19,4),
    cost_per    VARCHAR(10),
    notes       TEXT,
    created_at  TIMESTAMPTZ   NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CONSTRAINT ck_benefit_kind CHECK (kind IN ('medical', 'dental', 'vision', 'hsa', 'fsa', 'life',
        'disability', 'retirement', 'equity', 'pay', 'other')),
    CONSTRAINT ck_benefit_dates CHECK (ends_on >= starts_on),
    CONSTRAINT ck_benefit_cost_per CHECK (cost_per IN ('paycheck', 'month', 'year')),
    CONSTRAINT ck_benefit_cost_whole CHECK ((cost_amount IS NULL) = (cost_per IS NULL)),
    CONSTRAINT ck_benefit_cost_amount CHECK (cost_amount >= 0)
);
CREATE INDEX ix_benefit_user ON benefit (user_id);
CREATE TRIGGER trg_benefit_updated BEFORE UPDATE ON benefit
    FOR EACH ROW EXECUTE FUNCTION set_updated_at();

-- "Family deductible", 3,400.00. "After the deductible", "the plan pays 80%".
CREATE TABLE benefit_figure (
    id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    benefit_id BIGINT       NOT NULL REFERENCES benefit (id) ON DELETE CASCADE,
    position   INTEGER      NOT NULL,
    label      VARCHAR(120) NOT NULL,
    amount     NUMERIC(19,4),
    text_value VARCHAR(300),
    CONSTRAINT ux_benefit_figure_position UNIQUE (benefit_id, position),
    CONSTRAINT ck_benefit_figure_says CHECK (amount IS NOT NULL OR text_value IS NOT NULL)
);

-- How many times a year this person is paid, so a cost per paycheck has a yearly figure.
ALTER TABLE app_user ADD COLUMN paychecks_per_year INTEGER NOT NULL DEFAULT 24;
ALTER TABLE app_user ADD CONSTRAINT ck_app_user_paychecks CHECK (paychecks_per_year BETWEEN 1 AND 53);

INSERT INTO schema_notes (note)
VALUES ('V38: benefit, benefit_figure and app_user.paychecks_per_year, a record of benefits and insurance (D-28).');
