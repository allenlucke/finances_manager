-- V31: when the close a crypto price is compared with was (D-18 addendum, 2026-12-25).
--
-- A coin has no closing bell, so "today's move" says nothing until the hour the day began is known.
-- The source's own bar says it, and it is kept beside the close as daily_close.closes_at is (V27).
-- Null for what closes with the exchange, and for a coin whose source did not say.
ALTER TABLE quote ADD COLUMN previous_close_at TIMESTAMPTZ;

INSERT INTO schema_notes (note)
VALUES ('V31: quote.previous_close_at, the hour the day before ended for what trades around the clock (D-18).');
