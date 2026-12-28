-- V42: what a share changed hands at, by the account's own history (D-21 addendum, 2026-12-28).
--
-- A retirement plan's own trusts have codes that no price source carries, so an account that holds one
-- was known only from its first positions file. A share-level history lists a price on every trade, and
-- on that day it is what the fund closed at.
--
-- Here and not in daily_close: that table is what the price sources said, and this is what the account's
-- own rows say. HoldingsWalkService reads it only for a security that no source carries, so it never
-- stands in for a source's price, or fills a day a source has none for.
ALTER TABLE security_movement ADD COLUMN price NUMERIC(19,6);
ALTER TABLE security_movement ADD CONSTRAINT ck_security_movement_price CHECK (price IS NULL OR price > 0);

INSERT INTO schema_notes (note)
VALUES ('V42: security_movement.price, what a share changed hands at in the account''s own history, for a fund no price source carries (D-21).');
