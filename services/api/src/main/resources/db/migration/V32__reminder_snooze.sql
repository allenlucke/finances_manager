-- V32: "remind me tomorrow" (D-20 addendum, 2026-12-25).
--
-- A reminder put off is quiet until a day and is still due when it was due. Moving due_on instead
-- would have moved every later date of one that repeats, and a bill put off once would never again
-- have been called overdue.
ALTER TABLE reminder ADD COLUMN snoozed_until DATE;

INSERT INTO schema_notes (note)
VALUES ('V32: reminder.snoozed_until, the day a put-off reminder is mentioned again; its due date does not move (M8).');
