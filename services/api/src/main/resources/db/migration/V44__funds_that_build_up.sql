-- V44: a yearly target that builds up from year to year, called a fund (M11).
--
-- What a year's target did not use is still there on January 1, with the new year's amount on top of
-- it, and buying the thing takes from it. It is a plan over the ledger: no account, no transfer, and
-- no balance changes.
--
-- Only this choice is stored. What has built up is worked out from the targets and the ledger each time
-- (`v_fund_month`), so a purchase entered late or a category corrected puts every later year right.
ALTER TABLE target ADD COLUMN carries_forward BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE target ADD CONSTRAINT ck_target_carries_forward
    CHECK (NOT carries_forward OR cadence = 'yearly');

INSERT INTO schema_notes (note)
VALUES ('V44: target.carries_forward, a yearly target whose unspent part is there the next year.');
