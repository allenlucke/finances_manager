-- V47: up to three briefs a day, and a cap on what interrupts between them (M13b, D-20).
--
-- The digest went out once a day. A brief goes out at up to three times the person sets, and says what
-- changed since the one before it. digest_time stays the first of the three, so nobody's one time moves.
ALTER TABLE notice_preference ADD COLUMN first_on    BOOLEAN NOT NULL DEFAULT true;
ALTER TABLE notice_preference ADD COLUMN second_time TIME    NOT NULL DEFAULT '12:00';
ALTER TABLE notice_preference ADD COLUMN second_on   BOOLEAN NOT NULL DEFAULT true;
ALTER TABLE notice_preference ADD COLUMN third_time  TIME    NOT NULL DEFAULT '16:30';
ALTER TABLE notice_preference ADD COLUMN third_on    BOOLEAN NOT NULL DEFAULT true;
ALTER TABLE notice_preference ALTER COLUMN digest_time SET DEFAULT '08:30';
-- Price alerts sent on their own in a day. One past it waits for the next brief.
ALTER TABLE notice_preference ADD COLUMN alert_cap INTEGER NOT NULL DEFAULT 3;
ALTER TABLE notice_preference ADD CONSTRAINT ck_notice_alert_cap CHECK (alert_cap BETWEEN 0 AND 50);

-- Somebody whose one time is already noon or 4:30 would be sent two at once.
UPDATE notice_preference SET second_on = false WHERE digest_time = '12:00';
UPDATE notice_preference SET third_on = false WHERE digest_time = '16:30';

-- Which of the day's briefs a run was, and the time it was set for then. Null when somebody asked for it.
ALTER TABLE digest_run ADD COLUMN slot SMALLINT;
ALTER TABLE digest_run ADD COLUMN slot_time TIME;
ALTER TABLE digest_run ADD CONSTRAINT ck_digest_run_slot CHECK (slot BETWEEN 1 AND 3);
-- The keys of what needed a look then, which is how the next one knows what is new. Null for a run from
-- before this, when nobody kept them.
ALTER TABLE digest_run ADD COLUMN item_keys TEXT[];
-- False when a channel is set up and none took it. The next brief then starts from the one before, or
-- what this one said would never be heard.
ALTER TABLE digest_run ADD COLUMN told BOOLEAN NOT NULL DEFAULT true;

-- The one time there was is now the first, so a day already spoken for is not spoken for again.
UPDATE digest_run SET slot = 1 WHERE id IN (
    SELECT DISTINCT ON (user_id, for_date) id FROM digest_run WHERE NOT manual
    ORDER BY user_id, for_date, ran_at DESC, id DESC);
CREATE UNIQUE INDEX ux_digest_run_slot ON digest_run (user_id, for_date, slot) WHERE slot IS NOT NULL;

-- Held for the next brief because the day's cap was reached: neither delivered nor a failure.
ALTER TABLE alert_event ADD COLUMN held BOOLEAN NOT NULL DEFAULT false;
ALTER TABLE alert_event ADD CONSTRAINT ck_alert_event_held CHECK (NOT (held AND delivered));
-- When a brief named it. Null until one has.
ALTER TABLE alert_event ADD COLUMN briefed_at TIMESTAMPTZ;
UPDATE alert_event SET briefed_at = now();
CREATE INDEX ix_alert_event_unbriefed ON alert_event (user_id) WHERE briefed_at IS NULL;

INSERT INTO schema_notes (note)
VALUES ('V47: up to three briefs a day, what each one held, and price alerts held past the day''s cap (D-20).');
