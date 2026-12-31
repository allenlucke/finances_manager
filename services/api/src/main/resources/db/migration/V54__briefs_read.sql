-- V54: the app is where a brief is kept and read (M13i, D-20).
--
-- A brief, a price alert and an unusual move are kept whether or not anything was sent. These columns say
-- when a person read one, which channel took it, and that none was set up, which is not a failure.
-- v_brief_feed puts the three together.

-- When a person opened it, or marked them all read. Null is unread.
ALTER TABLE digest_run          ADD COLUMN read_at TIMESTAMPTZ;
ALTER TABLE alert_event         ADD COLUMN read_at TIMESTAMPTZ;
ALTER TABLE unusual_move_notice ADD COLUMN read_at TIMESTAMPTZ;

-- The channels that took it, by name and never by address. Null for one from before this, and when one of
-- them failed: delivery_error then says which did not and which did.
ALTER TABLE digest_run          ADD COLUMN delivered_to TEXT;
ALTER TABLE alert_event         ADD COLUMN delivered_to TEXT;
ALTER TABLE unusual_move_notice ADD COLUMN delivered_to TEXT;

-- Why no channel took it. The others have had this from the start.
ALTER TABLE unusual_move_notice ADD COLUMN delivery_error TEXT;

-- No channel was set up, so it is kept here and nothing failed. It used to be a sentence in
-- delivery_error. An unusual move is never looked for with no channel, so it has no such column.
ALTER TABLE digest_run  ADD COLUMN no_channel BOOLEAN NOT NULL DEFAULT false;
ALTER TABLE alert_event ADD COLUMN no_channel BOOLEAN NOT NULL DEFAULT false;
UPDATE digest_run SET no_channel = true, delivery_error = NULL
    WHERE NOT sent AND delivery_error LIKE 'No notification channel is configured%';
UPDATE alert_event SET no_channel = true, delivery_error = NULL
    WHERE NOT delivered AND delivery_error LIKE 'No notification channel is configured%';
ALTER TABLE digest_run ADD CONSTRAINT ck_digest_run_no_channel
    CHECK (NOT (no_channel AND (sent OR delivery_error IS NOT NULL)));
ALTER TABLE alert_event ADD CONSTRAINT ck_alert_event_no_channel
    CHECK (NOT (no_channel AND (delivered OR held OR delivery_error IS NOT NULL)));

-- Nobody starts with months of unread ones. The last three days stay unread: those may never have been seen.
UPDATE digest_run          SET read_at = now() WHERE ran_at   < now() - INTERVAL '3 days';
UPDATE alert_event         SET read_at = now() WHERE fired_at < now() - INTERVAL '3 days';
UPDATE unusual_move_notice SET read_at = now() WHERE sent_at  < now() - INTERVAL '3 days';

INSERT INTO schema_notes (note)
VALUES ('V54: when a brief, a price alert or an unusual move was read, which channel took it, and "no channel" apart from a failure (M13i).');
