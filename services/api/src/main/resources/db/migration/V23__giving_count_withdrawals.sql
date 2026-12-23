-- V23 — a giving plan can count what is taken out of investments (D-25, 2026-12-23).
--
-- Off unless chosen, so a plan that exists today keeps the figures it had.
ALTER TABLE giving_plan ADD COLUMN count_withdrawals BOOLEAN NOT NULL DEFAULT FALSE;

INSERT INTO schema_notes (note)
VALUES ('V23: giving_plan.count_withdrawals — the gain in money taken out of investments joins the base (D-25).');
