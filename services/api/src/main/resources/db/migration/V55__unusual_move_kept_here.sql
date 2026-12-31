-- V55: an unusual move is kept in the app when no channel is set up, as a price alert is (M13i, D-20).
--
-- It used to be looked for only when there was a channel to send it to, so V54 gave it no such column.
ALTER TABLE unusual_move_notice ADD COLUMN no_channel BOOLEAN NOT NULL DEFAULT false;
ALTER TABLE unusual_move_notice ADD CONSTRAINT ck_unusual_move_notice_no_channel
    CHECK (NOT (no_channel AND (delivered OR delivery_error IS NOT NULL)));

INSERT INTO schema_notes (note)
VALUES ('V55: an unusual move with no channel set up is kept in the app, and is no failure (M13i).');
