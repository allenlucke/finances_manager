-- V20 — one purchase, more than one category (M11).
--
-- A split is a carve-out, not a replacement. The row keeps its own category, and each line here
-- takes a stated amount of it to another: $212.40 at a big-box store is Groceries, of which $45.00
-- is Clothing and $30.00 is Household. What is left stays with the row's category. That shape was
-- chosen so that nothing which asks "does this row have a category" has to learn about splits:
-- a split row is categorized, it is never in the review queue, and every balance still reads the
-- one bank row. Only the sums by category read the lines (v_transaction_line).
--
-- The lines must add up to less than the row; the service enforces it and the view only counts
-- lines on a row that has a category and is not a transfer, so a stray line cannot move a total.
CREATE TABLE transaction_split (
    id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id        BIGINT        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    transaction_id BIGINT        NOT NULL,
    category_id    BIGINT        NOT NULL,
    amount         NUMERIC(19,4) NOT NULL,
    note           TEXT,
    version        BIGINT        NOT NULL DEFAULT 0,
    created_at     TIMESTAMPTZ   NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CONSTRAINT ck_transaction_split_amount CHECK (amount > 0),
    CONSTRAINT ck_transaction_split_note CHECK (note IS NULL OR char_length(note) BETWEEN 1 AND 200),
    CONSTRAINT fk_transaction_split_transaction FOREIGN KEY (transaction_id, user_id)
        REFERENCES transaction (id, user_id) ON DELETE CASCADE,
    CONSTRAINT fk_transaction_split_category FOREIGN KEY (category_id, user_id)
        REFERENCES category (id, user_id)
);
CREATE INDEX ix_transaction_split_transaction ON transaction_split (transaction_id);
CREATE INDEX ix_transaction_split_category ON transaction_split (category_id);
CREATE TRIGGER trg_transaction_split_updated BEFORE UPDATE ON transaction_split
    FOR EACH ROW EXECUTE FUNCTION set_updated_at();

INSERT INTO schema_notes (note)
VALUES ('V20: transaction_split — parts of one purchase carved out to other categories (M11).');
