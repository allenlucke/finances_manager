-- V43: a fund that changed its ticker (D-21 addendum, 2026-12-28).
--
-- A history lists purchases under the old ticker up to a day and under the new one after it, with no
-- exchange, no split and nothing that says so. The positions file has only the new one.
--
-- "In this account's history, this ticker is an earlier ticker of that symbol" is a match like the
-- others (V27): stated, never guessed, checked with the same prices, and used only while `confirmed`.
-- `called` is the earlier ticker. The movements keep what the file said, so removing the match puts
-- everything back.
ALTER TABLE security_name_match ALTER COLUMN kind TYPE VARCHAR(10);
ALTER TABLE security_name_match DROP CONSTRAINT ck_security_name_match_kind;
ALTER TABLE security_name_match ADD CONSTRAINT ck_security_name_match_kind
    CHECK (kind IN ('name', 'cusip', 'ticker'));

INSERT INTO schema_notes (note)
VALUES ('V43: security_name_match.kind ''ticker'', an earlier ticker of a security in one account''s history (D-21).');
