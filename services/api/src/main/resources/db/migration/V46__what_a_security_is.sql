-- V46: what a person says a security is (D-20 addendum, 2026-12-30).
--
-- security_type has been there since V5 and is 'unknown' for nearly everything, because a positions
-- file does not say what a holding is and nothing guesses. A person can say it now. These two say that
-- the type is somebody's word, whose, and since when. Both are null when nobody has said.
--
-- What a price source's own name for it says is never written here: v_investment_holding reads that
-- where it is kept, and a person's word outranks it.
ALTER TABLE security ADD COLUMN type_said_by VARCHAR(10);
ALTER TABLE security ADD COLUMN type_said_at TIMESTAMPTZ;
ALTER TABLE security ADD CONSTRAINT ck_security_type_said_by CHECK (type_said_by IN ('person', 'assistant'));
ALTER TABLE security ADD CONSTRAINT ck_security_type_said
    CHECK ((type_said_by IS NULL) = (type_said_at IS NULL) AND (type_said_by IS NULL OR security_type <> 'unknown'));

INSERT INTO schema_notes (note)
VALUES ('V46: security.type_said_by and type_said_at, who said what a security is and when (D-20).');
