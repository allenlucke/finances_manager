-- V39: a tithing plan can name money it leaves out on purpose (D-25, 2026-12-28).
--
-- A category that is simply not chosen says nothing about why. An exception is a decision: the
-- category and the reason a person gave for it. It never joins the base.
CREATE TABLE giving_plan_exception (
    plan_id     BIGINT NOT NULL,
    user_id     BIGINT NOT NULL,
    category_id BIGINT NOT NULL,
    reason      TEXT   NOT NULL,
    PRIMARY KEY (plan_id, category_id),
    CONSTRAINT ck_giving_exception_reason CHECK (length(btrim(reason)) BETWEEN 1 AND 200),
    CONSTRAINT fk_giving_exception_plan FOREIGN KEY (plan_id, user_id)
        REFERENCES giving_plan (id, user_id) ON DELETE CASCADE,
    CONSTRAINT fk_giving_exception_category FOREIGN KEY (category_id, user_id)
        REFERENCES category (id, user_id)
);

INSERT INTO schema_notes (note)
VALUES ('V39: giving_plan_exception: categories a tithing plan leaves out on purpose, each with its reason (D-25).');
