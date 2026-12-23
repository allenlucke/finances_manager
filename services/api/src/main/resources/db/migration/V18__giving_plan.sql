-- V18 — a giving plan: a share of what comes in, set against what was given (D-25).
--
-- One plan per person: a percentage, the day it starts, the category that giving is booked to
-- (its sub-categories count too), and the categories whose money in is the base. The base is a
-- chosen list, not "all income": take-home pay counts, a tax refund or a reimbursement may not,
-- and money a business pays its owners lives in that business's books under its own category.

CREATE TABLE giving_plan (
    id                 BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id            BIGINT       NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    percent            NUMERIC(5,2) NOT NULL,
    starts_on          DATE         NOT NULL,
    giving_category_id BIGINT       NOT NULL,
    created_at         TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at         TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT ux_giving_plan_user UNIQUE (user_id),
    CONSTRAINT ux_giving_plan_tenant UNIQUE (id, user_id),
    CONSTRAINT ck_giving_plan_percent CHECK (percent > 0 AND percent <= 100),
    CONSTRAINT fk_giving_plan_category FOREIGN KEY (giving_category_id, user_id)
        REFERENCES category (id, user_id)
);
CREATE TRIGGER trg_giving_plan_updated BEFORE UPDATE ON giving_plan
    FOR EACH ROW EXECUTE FUNCTION set_updated_at();

CREATE TABLE giving_plan_income (
    plan_id     BIGINT NOT NULL,
    user_id     BIGINT NOT NULL,
    category_id BIGINT NOT NULL,
    PRIMARY KEY (plan_id, category_id),
    CONSTRAINT fk_giving_income_plan FOREIGN KEY (plan_id, user_id)
        REFERENCES giving_plan (id, user_id) ON DELETE CASCADE,
    CONSTRAINT fk_giving_income_category FOREIGN KEY (category_id, user_id)
        REFERENCES category (id, user_id)
);

INSERT INTO schema_notes (note)
VALUES ('V18: giving_plan and giving_plan_income — a share of chosen money in, against what was given (D-25).');
