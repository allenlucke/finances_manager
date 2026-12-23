-- V22 — a third kind of books: held for someone else.
--
-- Money given to the household's children sits in accounts that are tracked here and are not the
-- household's. Personal books would count it in net worth, and business books would say something
-- untrue about whose it is. Books of kind 'held' keep their own row in every report and are left
-- out of every figure that speaks for the household as a whole; the views say so where they add up.
ALTER TABLE ledger_entity DROP CONSTRAINT ck_ledger_entity_kind;
ALTER TABLE ledger_entity ADD CONSTRAINT ck_ledger_entity_kind
    CHECK (kind IN ('personal', 'business', 'held'));

INSERT INTO schema_notes (note)
VALUES ('V22: ledger_entity.kind ''held'' — books kept for someone else, in no combined total.');
