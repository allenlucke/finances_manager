-- Reporting views (D-11).
--
-- A REPEATABLE migration (R__), not a versioned one: Flyway re-applies it whenever its checksum
-- changes and always after the versioned migrations. Views get edited far more often than tables,
-- and a new V-number per tweak would bury the schema history in noise. Every statement is
-- CREATE OR REPLACE so re-running is a no-op when nothing changed.
--
-- WHY VIEWS AT ALL: D-11 chose JPA, and Hibernate does not generate this SQL. Rather than scatter
-- native @Query strings through repository interfaces, the reporting SQL lives here — versioned,
-- reviewable, and next to the schema it depends on. Spring Data projections read these.
--
-- EVERY view below obeys two invariants. Getting either wrong produces a plausible wrong number:
--   1. deleted_at IS NULL          — deletion is soft; unfiltered queries count deleted money.
--   2. debit negative, credit positive, for all account types (see V2's SIGN CONVENTION).
--      Balances are therefore summed, never CASEd on account_type; a liability is simply negative.

-- ---------------------------------------------------------------------------------------------
-- Effective entity: a transaction may override its account's entity.
-- ---------------------------------------------------------------------------------------------

-- The one place the COALESCE lives. Everything downstream reads it, so "which entity does this
-- transaction belong to" has exactly one answer — the personal-card-business-expense case from
-- docs/DOMAIN.md is resolved once rather than in each report.
CREATE OR REPLACE VIEW v_transaction_resolved AS
SELECT t.id,
       t.user_id,
       t.account_id,
       a.account_type,
       COALESCE(t.ledger_entity_id, a.ledger_entity_id) AS ledger_entity_id,
       t.category_id,
       t.transaction_date,
       t.posted_date,
       t.amount,
       t.direction,
       t.currency,
       t.description,
       t.merchant,
       t.is_transfer,
       t.transfer_account_id,
       t.pending,
       t.source,
       -- The signed contribution. Computed once here so no downstream view re-derives the sign.
       CASE WHEN t.direction = 'debit' THEN -t.amount ELSE t.amount END AS signed_amount
FROM transaction t
JOIN account a ON a.id = t.account_id
WHERE t.deleted_at IS NULL;


-- One line per category a transaction counts toward (V20).
--
-- An unsplit row is one line, itself. A split row is its own category for what the parts leave,
-- plus one line per part. Same columns as v_transaction_resolved, so a query that sums BY CATEGORY
-- reads this instead and changes nothing else; split_id says which lines are parts.
--
-- Everything that is not a sum by category keeps reading v_transaction_resolved: a balance, a
-- running balance, money in and out, the uncategorized counts. Summing this view by account gives
-- the same figure (the lines add up to the row), but counting it counts lines, not bank rows.
--
-- A part may sit in another set of books than its row (V21): cash drawn from the household, some
-- of it spent for the business. So anything that sums BY SET OF BOOKS reads this view too, and
-- counts bank rows with FILTER (WHERE split_id IS NULL).
--
-- Parts only count on a row that has a category and is not a transfer. The service never leaves
-- parts on any other row; this makes it true of the totals even if something else did.
CREATE OR REPLACE VIEW v_transaction_line AS
SELECT r.id, r.user_id, r.account_id, r.account_type, r.ledger_entity_id,
       r.category_id, r.transaction_date, r.posted_date,
       (r.amount - COALESCE(s.carved, 0))::NUMERIC(19,4) AS amount,
       r.direction, r.currency, r.description, r.merchant, r.is_transfer, r.transfer_account_id,
       r.pending, r.source,
       (CASE WHEN r.direction = 'debit' THEN -(r.amount - COALESCE(s.carved, 0))
             ELSE r.amount - COALESCE(s.carved, 0) END)::NUMERIC(19,4) AS signed_amount,
       NULL::BIGINT AS split_id
FROM v_transaction_resolved r
LEFT JOIN (
    SELECT transaction_id, SUM(amount) AS carved FROM transaction_split GROUP BY transaction_id
) s ON s.transaction_id = r.id AND r.category_id IS NOT NULL AND r.is_transfer = FALSE
UNION ALL
SELECT r.id, r.user_id, r.account_id, r.account_type,
       COALESCE(p.ledger_entity_id, r.ledger_entity_id) AS ledger_entity_id,
       p.category_id, r.transaction_date, r.posted_date,
       p.amount,
       r.direction, r.currency, r.description, r.merchant, r.is_transfer, r.transfer_account_id,
       r.pending, r.source,
       (CASE WHEN r.direction = 'debit' THEN -p.amount ELSE p.amount END)::NUMERIC(19,4) AS signed_amount,
       p.id AS split_id
FROM v_transaction_resolved r
JOIN transaction_split p ON p.transaction_id = r.id
WHERE r.category_id IS NOT NULL AND r.is_transfer = FALSE;


-- ---------------------------------------------------------------------------------------------
-- Holdings (M4). Owned here rather than in V5 so the definition can evolve without a migration.
-- ---------------------------------------------------------------------------------------------

CREATE OR REPLACE VIEW v_latest_holding_snapshot AS
SELECT DISTINCT ON (account_id)
       user_id,
       account_id,
       as_of
FROM holding
ORDER BY account_id, as_of DESC;

-- What an account's latest snapshot is worth.
--
-- cost_basis is NULL unless it is known for EVERY position. SQL's SUM skips NULLs, and the export
-- writes "--" for cash and money-market rows, meaning not-applicable — so a naive SUM over ten
-- positions with two unknowns reported the other eight as *the* basis, and market value minus that
-- understated figure overstated the gain with nothing to mark it. A partial basis is not a basis.
-- cost_basis_complete says which case you are in.
CREATE OR REPLACE VIEW v_account_market_value AS
SELECT h.user_id,
       h.account_id,
       s.as_of                                                     AS as_of,
       SUM(h.market_value)::NUMERIC(19,4)                          AS market_value,
       CASE WHEN bool_or(h.cost_basis IS NULL) THEN NULL
            ELSE SUM(h.cost_basis) END::NUMERIC(19,4)              AS cost_basis,
       COUNT(*)                                                    AS holding_count,
       NOT bool_or(h.cost_basis IS NULL)                           AS cost_basis_complete
FROM holding h
JOIN v_latest_holding_snapshot s
  ON s.account_id = h.account_id AND s.as_of = h.as_of
GROUP BY h.user_id, h.account_id, s.as_of;


-- ---------------------------------------------------------------------------------------------
-- Balances
-- ---------------------------------------------------------------------------------------------

-- Current balance per account. LEFT JOIN so an account with no transactions reports 0 rather than
-- vanishing from the list.
--
-- TWO SOURCES, and which one wins matters (M4, V5). For most accounts the balance is the sum of
-- its transactions. For an account with a holdings snapshot — a brokerage — it is the market value
-- of those holdings instead, because the transaction sum is the cash that went *in*, not what it
-- grew to. Summing deposits would understate a brokerage by every dollar of gain, and would do it
-- with a figure that looks perfectly reasonable.
--
-- Fidelity's positions export lists money-market and cash rows (SPAXX, USD) as holdings, so the
-- snapshot covers uninvested cash too — switching sources drops nothing.
--
-- ANCHORED TO WHAT THE BANK SAID (D-23). Nobody imports from the day an account opened, so a sum
-- of imported rows is only the movement since the first import, not the balance: an account that
-- started with money in it was wrong by exactly that much, on every screen, while reconciliation
-- reported zero difference. So the newest checkpoint (a statement's closing balance, or a balance a
-- person typed in) is the starting point and only rows after it are added. Without a checkpoint the
-- sum of the rows is all there is. "After" is by posted date where there is one, because that is
-- the date a statement's cut-off uses.
--
-- A holdings snapshot and a checkpoint can both exist; the newer one wins, a tie goes to holdings.
--
-- `checkpoint_balance`, `checkpoint_source`, `moved_since` and `moved_count` are the parts the figure
-- was made from when a checkpoint is the start, so a screen can say how it was worked out without
-- working it out a second time.
--
-- `balance_source` and `balance_as_of` are exposed rather than hidden. A market value is only as
-- current as its last snapshot, and a stale figure whose date you can see beats a fresh-looking one
-- that is wrong.
CREATE OR REPLACE VIEW v_account_balance AS
SELECT a.user_id,
       a.id                AS account_id,
       a.name              AS account_name,
       a.account_type,
       a.ledger_entity_id,
       a.currency,
       a.is_active,
       (CASE WHEN x.use_holdings THEN mv.market_value
             WHEN cp.period_end IS NOT NULL THEN cp.closing_balance + COALESCE(after.moved, 0)
             ELSE COALESCE(t.transaction_balance, 0) END)::NUMERIC(19,4)  AS balance,
       COALESCE(t.transaction_count, 0)                                   AS transaction_count,
       t.last_activity,
       CASE WHEN x.use_holdings THEN 'holdings'
            WHEN cp.period_end IS NOT NULL THEN 'checkpoint'
            ELSE 'transactions' END                                       AS balance_source,
       CASE WHEN x.use_holdings THEN mv.as_of ELSE cp.period_end END      AS balance_as_of,
       CASE WHEN x.use_holdings THEN mv.cost_basis END::NUMERIC(19,4)     AS cost_basis,
       a.mask,
       a.owner,
       cp.closing_balance                                                 AS checkpoint_balance,
       cp.source                                                          AS checkpoint_source,
       COALESCE(after.moved, 0)::NUMERIC(19,4)                            AS moved_since,
       COALESCE(after.n, 0)                                               AS moved_count,
       a.secured_by_account_id,
       a.opened_on
FROM account a
LEFT JOIN (
    SELECT r.account_id,
           SUM(r.signed_amount)   AS transaction_balance,
           COUNT(r.id)            AS transaction_count,
           MAX(r.transaction_date) AS last_activity
    FROM v_transaction_resolved r
    GROUP BY r.account_id
) t ON t.account_id = a.id
LEFT JOIN v_account_market_value mv ON mv.account_id = a.id
LEFT JOIN LATERAL (
    SELECT st.period_end, st.closing_balance, st.source
    FROM statement st
    WHERE st.account_id = a.id
    ORDER BY st.period_end DESC
    LIMIT 1
) cp ON TRUE
CROSS JOIN LATERAL (
    SELECT mv.market_value IS NOT NULL
           AND (cp.period_end IS NULL OR mv.as_of >= cp.period_end) AS use_holdings
) x
LEFT JOIN LATERAL (
    SELECT SUM(r.signed_amount) AS moved, COUNT(*) AS n
    FROM v_transaction_resolved r
    WHERE r.account_id = a.id
      AND COALESCE(r.posted_date, r.transaction_date) > cp.period_end
) after ON TRUE;


-- Net worth, per entity and overall. Because liabilities are already negative this is a plain SUM:
-- no CASE on account_type, which is the payoff of the sign convention.
--
-- A brokerage account is worth what its last positions import said, and nothing in the ledger
-- moves that number: a deposit made after the snapshot is not in net worth until the next one.
-- The figure is only honest with its date beside it, so the view says how many accounts are
-- valued from a snapshot and how old the oldest such snapshot is. (Adding post-snapshot cash
-- movements to the market value is the better fix and waits on M5, transfer pairing: until a
-- "YOU BOUGHT" row is known to be cash changing form rather than leaving, summing the ledger on
-- top of a snapshot would subtract every purchase from the balance.)
--
-- Books of kind 'held' (V22) are someone else's money. They keep their own row and are not in the
-- total; `held_for_others` on the total row says how much was kept apart, so the money is named
-- and never quietly missing. Two SELECTs rather than GROUPING SETS, because the total is no longer
-- the sum of the rows. The total filters each aggregate, not the rows, so a person whose only
-- accounts are held still gets a total row, of zero.
CREATE OR REPLACE VIEW v_net_worth AS
SELECT b.user_id,
       b.ledger_entity_id,
       SUM(b.balance)::NUMERIC(19,4)                                      AS net_worth,
       COUNT(*) FILTER (WHERE b.balance_source = 'holdings')              AS snapshot_accounts,
       MIN(b.balance_as_of) FILTER (WHERE b.balance_source = 'holdings')  AS oldest_snapshot,
       (CASE WHEN e.kind = 'held' THEN SUM(b.balance) ELSE 0 END)::NUMERIC(19,4) AS held_for_others
FROM v_account_balance b
JOIN ledger_entity e ON e.id = b.ledger_entity_id
GROUP BY b.user_id, b.ledger_entity_id, e.kind
UNION ALL
SELECT b.user_id,
       NULL::BIGINT,
       COALESCE(SUM(b.balance) FILTER (WHERE e.kind <> 'held'), 0)::NUMERIC(19,4),
       COUNT(*) FILTER (WHERE e.kind <> 'held' AND b.balance_source = 'holdings'),
       MIN(b.balance_as_of) FILTER (WHERE e.kind <> 'held' AND b.balance_source = 'holdings'),
       COALESCE(SUM(b.balance) FILTER (WHERE e.kind = 'held'), 0)::NUMERIC(19,4)
FROM v_account_balance b
JOIN ledger_entity e ON e.id = b.ledger_entity_id
GROUP BY b.user_id;


-- Running balance per account, computed at read time and never stored.
--
-- The legacy app tried to materialize this in an `accountTracker` table and abandoned it. That
-- approach cannot survive statement import: it derived each row's balance from "the last row on or
-- before this date", so inserting March after April silently corrupted everything after it. A
-- window function has no such failure mode. See docs/DOMAIN.md → The accountTracker lesson.
CREATE OR REPLACE VIEW v_running_balance AS
SELECT r.id AS transaction_id,
       r.user_id,
       r.account_id,
       r.transaction_date,
       r.description,
       r.signed_amount,
       SUM(r.signed_amount) OVER (
           PARTITION BY r.account_id
           ORDER BY r.transaction_date, r.id
           ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW
       )::NUMERIC(19,4) AS running_balance
FROM v_transaction_resolved r;


-- ---------------------------------------------------------------------------------------------
-- Spending
-- ---------------------------------------------------------------------------------------------

-- Monthly net spend per category and entity.
--
-- Transfers are excluded, and that exclusion IS the credit-card double-count rule: a payment to a
-- card is not spending, because the budget was charged when the purchase happened. Including
-- transfers here would double-count every card payment — the exact bug the 2021 schema's comments
-- warned about.
--
-- Reads the LINES (V20): a split purchase counts toward each category by its part, and
-- transaction_count is the number of lines, so a split row counts once in each category it touches.
--
-- Sign is flipped back to "positive means spent" because that is how a spend report reads; refunds
-- arrive as credits and correctly reduce the total.
CREATE OR REPLACE VIEW v_monthly_category_spend AS
SELECT r.user_id,
       r.ledger_entity_id,
       r.category_id,
       c.name  AS category_name,
       c.kind  AS category_kind,
       DATE_TRUNC('month', r.transaction_date)::DATE AS month,
       SUM(-r.signed_amount)::NUMERIC(19,4)          AS net_amount,
       COUNT(*)                                      AS transaction_count
FROM v_transaction_line r
JOIN category c ON c.id = r.category_id
WHERE r.is_transfer = FALSE
  AND r.category_id IS NOT NULL
GROUP BY r.user_id, r.ledger_entity_id, r.category_id, c.name, c.kind,
         DATE_TRUNC('month', r.transaction_date);


-- How each fund stands at the end of each month it governs. The only place a fund is worked out.
--
-- A FUND IS A RUN OF YEARLY TARGETS THAT CARRY FORWARD (V44) for one category in one set of books, each
-- starting on the day the one before it ended. A day with no such target, or a target that does not
-- carry, ends it; one that carries after that is another fund, and starts from nothing.
--
-- ITS FIRST YEAR IS THE CALENDAR YEAR IT STARTS IN, by the rule every yearly target has (see
-- v_spend_vs_target): the whole amount, and everything spent since January 1. Nothing earlier counts.
--
--   * amount is the yearly amount in effect for the month, by the same rule as there; a finished
--     year's is the one that governed its December;
--   * spent is January 1 to the end of the month, from the same lines;
--   * carried_in is what every earlier year of the fund left, amount less spent, added up. It is below
--     zero when they were overdrawn, and the new amount goes to that first;
--   * remaining is carried_in + amount - spent.
--
-- It runs to the end of next year, for a plan that asks about January. A year still under way is
-- carried as it stands.
CREATE OR REPLACE VIEW v_fund_month AS
SELECT y.user_id, y.ledger_entity_id, y.category_id, y.fund_from, y.month, y.amount, y.spent,
       y.carried_in,
       (y.carried_in + y.amount - y.spent)::NUMERIC(19,4) AS remaining
FROM (
  SELECT m.*,
         -- One December a year, so every row before this year's January adds each finished year once.
         COALESCE(SUM(CASE WHEN EXTRACT(MONTH FROM m.month) = 12 THEN m.amount - m.spent END) OVER (
             PARTITION BY m.user_id, m.ledger_entity_id, m.category_id, m.fund_from
             ORDER BY DATE_TRUNC('year', m.month::TIMESTAMP)
             RANGE BETWEEN UNBOUNDED PRECEDING AND INTERVAL '1 day' PRECEDING), 0)::NUMERIC(19,4) AS carried_in
  FROM (
    SELECT f.user_id, f.ledger_entity_id, f.category_id, f.fund_from, f.amount, g.month::DATE AS month,
           COALESCE(SUM(s.net_amount), 0)::NUMERIC(19,4) AS spent
    FROM (
      SELECT r.*,
             MAX(r.effective_from) FILTER (WHERE r.starts) OVER (
                 PARTITION BY r.user_id, r.ledger_entity_id, r.category_id
                 ORDER BY r.effective_from) AS fund_from
      FROM (
        SELECT t.id, t.user_id, t.ledger_entity_id, t.category_id, t.amount, t.effective_from, t.effective_to,
               LAG(t.effective_to) OVER (
                   PARTITION BY t.user_id, t.ledger_entity_id, t.category_id
                   ORDER BY t.effective_from) IS DISTINCT FROM t.effective_from AS starts
        FROM target t
        JOIN category c ON c.id = t.category_id AND c.kind = 'expense'
        WHERE t.carries_forward
      ) r
    ) f
    CROSS JOIN LATERAL generate_series(
        DATE_TRUNC('month', f.effective_from::TIMESTAMP),
        COALESCE(f.effective_to - 1,
                 GREATEST(DATE_TRUNC('year', CURRENT_DATE::TIMESTAMP) + INTERVAL '2 years' - INTERVAL '1 day',
                          f.effective_from::TIMESTAMP)),
        INTERVAL '1 month') AS g(month)
    LEFT JOIN v_monthly_category_spend s
           ON s.user_id = f.user_id AND s.ledger_entity_id = f.ledger_entity_id
          AND s.category_id = f.category_id
          AND s.month BETWEEN DATE_TRUNC('year', g.month) AND g.month
    -- The latest target to touch a month governs it, whatever kind it is.
    WHERE NOT EXISTS (
        SELECT 1 FROM target l
        WHERE l.user_id = f.user_id AND l.ledger_entity_id = f.ledger_entity_id
          AND l.category_id = f.category_id
          AND l.effective_from > f.effective_from
          AND l.effective_from < g.month + INTERVAL '1 month')
    GROUP BY f.user_id, f.ledger_entity_id, f.category_id, f.fund_from, f.id, f.amount, g.month
  ) m
) y;


-- Spend against the target in force for that month.
--
-- A WEEKLY OR QUARTERLY TARGET IS NORMALIZED TO A MONTHLY FIGURE: weekly × 52/12, quarterly ÷ 3.
-- `target_cadence` still says what was entered.
--
-- A YEARLY TARGET IS AN ALLOWANCE FOR THE CALENDAR YEAR and is never held against one month. As a
-- twelfth, one large purchase read as over budget and the quiet months as under. So target_amount
-- and remaining are NULL for it, which leaves a reader of the monthly columns nothing to judge by,
-- and the year_ columns, NULL for every other cadence, say how the year stands at the end of the
-- shown month:
--   * year_spent is everything in the category since January 1, by the same rules as net_amount,
--     the months before the target began included: the allowance is for the year, not for what was
--     left of it when somebody wrote it down;
--   * when the target changed during the year, the one in effect for the shown month is the whole
--     year's allowance. Nothing is prorated, and an earlier month keeps the one it had;
--   * a month before the target began has no target, monthly or yearly.
-- year_remaining is NULL for income, which has nothing to be left of.
--
-- A YEARLY TARGET THAT BUILDS UP (V44, a fund) also has what earlier years left: year_carried_in, from
-- v_fund_month, NULL for any other target, and below zero when they were overdrawn. It is part of
-- year_remaining, so a reader that asks whether the year is over gets the fund's answer.
--
-- WHICH TARGET GOVERNS A MONTH: the most recently started one that had begun before the month
-- ended and had not ended before the month began. The previous `effective_from <= month` compared
-- against the 1st, so a target set on the 15th did not apply to its own month at all. Two targets
-- can now touch one month (one ending mid-month, its replacement starting the same day), so the
-- LATERAL picks exactly one — the later — rather than producing two rows.
--
-- user_id is part of the join. It was safe without it only because category ids are globally
-- unique; every other view here states the tenant rule rather than relying on a transitive one.
--
-- target_amount is NULL where no target exists, which is the normal case: targets are optional and
-- most categories are better served by a baseline derived from history (M3/M6).
CREATE OR REPLACE VIEW v_spend_vs_target AS
SELECT s.user_id,
       s.ledger_entity_id,
       s.category_id,
       s.category_name,
       s.category_kind,
       s.month,
       s.net_amount,
       s.transaction_count,
       tg.monthly_amount AS target_amount,
       tg.cadence        AS target_cadence,
       CASE WHEN tg.monthly_amount IS NULL THEN NULL
            ELSE (tg.monthly_amount - s.net_amount)::NUMERIC(19,4)
       END AS remaining,
       tg.year_amount    AS year_target,
       CASE WHEN tg.year_amount IS NOT NULL THEN s.year_to_month END AS year_spent,
       CASE WHEN s.category_kind = 'expense'
            THEN (COALESCE(fd.carried_in, 0) + tg.year_amount - s.year_to_month)::NUMERIC(19,4)
       END AS year_remaining,
       fd.carried_in     AS year_carried_in
FROM (
  SELECT m.*,
         -- A category has one row a month here, so this is January through the row's own month.
         (SUM(m.net_amount) OVER (
             PARTITION BY m.user_id, m.ledger_entity_id, m.category_id, DATE_TRUNC('year', m.month)
             ORDER BY m.month))::NUMERIC(19,4) AS year_to_month
  FROM (
    SELECT user_id, ledger_entity_id, category_id, category_name, category_kind, month,
           net_amount, transaction_count
    FROM v_monthly_category_spend
    UNION ALL
    -- A target in a month with no spending is $0 of the budget used, not a missing budget. Only
    -- months that have begun; a budget for next year is not a report.
    SELECT DISTINCT t.user_id, t.ledger_entity_id, t.category_id, c.name, c.kind, m.month::DATE,
           0::NUMERIC(19,4), 0::BIGINT
    FROM target t
    JOIN category c ON c.id = t.category_id
    CROSS JOIN LATERAL generate_series(
        DATE_TRUNC('month', t.effective_from::TIMESTAMP),
        LEAST(CURRENT_DATE, COALESCE(t.effective_to - 1, CURRENT_DATE))::TIMESTAMP,
        INTERVAL '1 month') AS m(month)
    WHERE NOT EXISTS (
        SELECT 1 FROM v_monthly_category_spend x
        WHERE x.user_id = t.user_id AND x.ledger_entity_id = t.ledger_entity_id
          AND x.category_id = t.category_id AND x.month = m.month::DATE)
  ) m
) s
LEFT JOIN LATERAL (
    SELECT t.cadence,
           (CASE t.cadence
                WHEN 'weekly'    THEN t.amount * 52 / 12
                WHEN 'monthly'   THEN t.amount
                WHEN 'quarterly' THEN t.amount / 3
            END)::NUMERIC(19,4) AS monthly_amount,
           CASE WHEN t.cadence = 'yearly' THEN t.amount END AS year_amount
    FROM target t
    WHERE t.user_id          = s.user_id
      AND t.category_id      = s.category_id
      AND t.ledger_entity_id = s.ledger_entity_id
      AND t.effective_from   <  s.month + INTERVAL '1 month'
      AND (t.effective_to IS NULL OR t.effective_to > s.month)
    ORDER BY t.effective_from DESC
    LIMIT 1
) tg ON TRUE
LEFT JOIN v_fund_month fd
       ON fd.user_id = s.user_id AND fd.ledger_entity_id = s.ledger_entity_id
      AND fd.category_id = s.category_id AND fd.month = s.month;


-- What moved in a month, categorized or not.
--
-- Every other spend figure in this file is CATEGORIZED spend: v_monthly_category_spend joins the
-- category, so a row still waiting in the review queue is in none of them. A month where most rows
-- are uncategorized therefore looked like a cheap month, on every screen, with nothing to say so.
-- This view is the denominator: money out, money in, and how much of the month is still
-- uncategorized. Transfers are excluded here for the same reason as everywhere else — they are not
-- spending — and refunds land in money_in, which is why money_in is not called income.
--
-- Reads the lines, because a part of a split can sit in another set of books (V21) and this view
-- is per set of books. An uncategorized row is never split, so the uncategorized figures are the
-- same as before; transaction_count counts bank rows, not lines.
--
-- A combined row (ledger_entity_id NULL) sits beside the per-entity rows, so the dashboard can show
-- one figure without summing in the browser. The combined row leaves out books held for someone
-- else (V22), which is why this is two SELECTs and not GROUPING SETS.
CREATE OR REPLACE VIEW v_monthly_totals AS
SELECT r.user_id,
       r.ledger_entity_id,
       DATE_TRUNC('month', r.transaction_date)::DATE AS month,
       SUM(CASE WHEN r.direction = 'debit'  THEN r.amount ELSE 0 END)::NUMERIC(19,4) AS money_out,
       SUM(CASE WHEN r.direction = 'credit' THEN r.amount ELSE 0 END)::NUMERIC(19,4) AS money_in,
       SUM(CASE WHEN r.category_id IS NULL AND r.direction = 'debit' THEN r.amount ELSE 0 END)
           ::NUMERIC(19,4)                                                          AS uncategorized_out,
       COUNT(*) FILTER (WHERE r.category_id IS NULL)                                 AS uncategorized_count,
       COUNT(*) FILTER (WHERE r.split_id IS NULL)                                    AS transaction_count
FROM v_transaction_line r
WHERE r.is_transfer = FALSE
GROUP BY r.user_id, r.ledger_entity_id, DATE_TRUNC('month', r.transaction_date)
UNION ALL
SELECT r.user_id,
       NULL::BIGINT,
       DATE_TRUNC('month', r.transaction_date)::DATE,
       SUM(CASE WHEN r.direction = 'debit'  THEN r.amount ELSE 0 END)::NUMERIC(19,4),
       SUM(CASE WHEN r.direction = 'credit' THEN r.amount ELSE 0 END)::NUMERIC(19,4),
       SUM(CASE WHEN r.category_id IS NULL AND r.direction = 'debit' THEN r.amount ELSE 0 END)
           ::NUMERIC(19,4),
       COUNT(*) FILTER (WHERE r.category_id IS NULL),
       COUNT(*) FILTER (WHERE r.split_id IS NULL)
FROM v_transaction_line r
JOIN ledger_entity e ON e.id = r.ledger_entity_id
WHERE r.is_transfer = FALSE AND e.kind <> 'held'
GROUP BY r.user_id, DATE_TRUNC('month', r.transaction_date);


-- ---------------------------------------------------------------------------------------------
-- Reconciliation
-- ---------------------------------------------------------------------------------------------

-- Does the ledger agree with what the institution said?
--
-- This is the point of keeping statement checkpoints at all. A non-zero difference means the
-- ledger is missing transactions, has duplicates, or has a wrong amount — and it says so in
-- dollars rather than requiring a manual tally.
--
-- TWO BASELINES. When the statement carries an opening balance, the computed figure is that
-- balance plus the period's movements: correct from any starting point, which is how every real
-- account arrives — nobody imports from the day the account opened. Without one, the only
-- possible check is the whole history summed against the closing balance, which is right only if
-- the whole history is present. `baseline` says which was used, so a difference on a
-- 'full_history' row can be read for what it is: not necessarily an error, possibly just an
-- account whose early history is not here.
--
-- Computed once, in a LATERAL, and referenced twice. The previous version wrote the correlated
-- subquery out twice, which is the kind of duplication that drifts on the next edit.
--
-- A THIRD, since D-23: with no opening balance but an earlier checkpoint for the same account, the
-- earlier closing balance is the opening one ('previous_checkpoint'). OFX/QFX files carry only a
-- closing balance, so without this every one of them after the first was compared to the whole
-- history. A balance a person typed in ('stated') asserts a figure rather than testing one.
--
-- A FOURTH: an account's first statement lists purchases made a day or two before its first day, and
-- no earlier statement is there to count them. A row dated before the period that the statement's own
-- file brought in is on that statement, so it is counted with it. Only for the first statement: with
-- an earlier one, the row is in that one's days and the two differ by dates, which
-- StatementMatchService says.
CREATE OR REPLACE VIEW v_statement_reconciliation AS
SELECT st.id AS statement_id,
       st.user_id,
       st.account_id,
       st.period_start,
       st.period_end,
       st.opening_balance,
       st.closing_balance,
       c.computed_balance,
       (st.closing_balance - c.computed_balance)::NUMERIC(19,4) AS difference,
       st.reconciled_at,
       CASE WHEN st.source = 'manual'           THEN 'stated'
            WHEN st.opening_balance IS NOT NULL THEN 'opening_balance'
            WHEN prev.period_end IS NOT NULL    THEN 'previous_checkpoint'
            ELSE 'full_history' END AS baseline
FROM statement st
LEFT JOIN LATERAL (
    SELECT p.period_end, p.closing_balance
    FROM statement p
    WHERE p.account_id = st.account_id AND p.period_end < st.period_end
    ORDER BY p.period_end DESC
    LIMIT 1
) prev ON TRUE
CROSS JOIN LATERAL (
    SELECT (CASE
        WHEN st.source = 'manual' THEN st.closing_balance
        WHEN st.opening_balance IS NOT NULL THEN
            st.opening_balance + COALESCE((
                SELECT SUM(r.signed_amount) FROM v_transaction_resolved r
                WHERE r.account_id = st.account_id
                  AND COALESCE(r.posted_date, r.transaction_date) <= st.period_end
                  AND (COALESCE(r.posted_date, r.transaction_date) >= st.period_start
                       OR (prev.period_end IS NULL AND st.import_batch_id IS NOT NULL
                           AND EXISTS (SELECT 1 FROM transaction t
                                       WHERE t.id = r.id AND t.import_batch_id = st.import_batch_id)))), 0)
        WHEN prev.period_end IS NOT NULL THEN
            prev.closing_balance + COALESCE((
                SELECT SUM(r.signed_amount) FROM v_transaction_resolved r
                WHERE r.account_id = st.account_id
                  AND COALESCE(r.posted_date, r.transaction_date) >  prev.period_end
                  AND COALESCE(r.posted_date, r.transaction_date) <= st.period_end), 0)
        ELSE
            COALESCE((
                SELECT SUM(r.signed_amount) FROM v_transaction_resolved r
                WHERE r.account_id = st.account_id
                  AND COALESCE(r.posted_date, r.transaction_date) <= st.period_end), 0)
    END)::NUMERIC(19,4) AS computed_balance
) c;


-- ---------------------------------------------------------------------------------------------
-- Market (M7a). A price is not money: nothing here touches the ledger or a balance.
-- ---------------------------------------------------------------------------------------------

-- What is shown as each security's latest price, with the move against the close before.
--
-- The newest quote, unless the official close of the newest finished day (V45) stands in its place: it does
-- until something trades in the regular session of a later day. So a trade after the bell or before the next
-- open does not push the close aside, and during the session it is the last trade. A fund's quote is a day's
-- close already and a coin has no official one, so neither is touched. Alerts and orders read `quote`.
CREATE OR REPLACE VIEW v_latest_quote AS
WITH newest AS (
    SELECT DISTINCT ON (security_id) *
    FROM quote ORDER BY security_id, as_of DESC, id DESC
), closed AS (
    SELECT DISTINCT ON (security_id) *
    FROM official_close ORDER BY security_id, close_date DESC
), shown AS (
    SELECT q.id, q.user_id, q.security_id,
           CASE WHEN c.id IS NULL THEN q.as_of ELSE c.as_of END                   AS as_of,
           CASE WHEN c.id IS NULL THEN q.price ELSE c.price END                   AS price,
           CASE WHEN c.id IS NULL THEN q.previous_close ELSE c.previous_close END AS previous_close,
           CASE WHEN c.id IS NULL THEN q.source ELSE c.source END                 AS source,
           CASE WHEN c.id IS NULL THEN q.close_date ELSE c.close_date END         AS close_date,
           q.previous_close_at,
           c.id IS NOT NULL                                                       AS official
    FROM newest q
    LEFT JOIN closed c ON c.security_id = q.security_id AND q.close_date IS NULL
         AND NOT EXISTS (
             SELECT 1 FROM quote later
             WHERE later.security_id = c.security_id AND later.as_of > c.as_of
               AND (later.as_of AT TIME ZONE 'America/New_York')::date > c.close_date
               AND (later.as_of AT TIME ZONE 'America/New_York')::time >= TIME '09:30')
)
SELECT id AS quote_id,
       user_id,
       security_id,
       as_of,
       price::NUMERIC(19,6) AS price,
       previous_close::NUMERIC(19,6) AS previous_close,
       source::VARCHAR(30) AS source,
       CASE WHEN previous_close IS NULL OR previous_close = 0 THEN NULL
            ELSE ((price - previous_close) / previous_close * 100)::NUMERIC(9,4)
       END AS change_pct,
       -- Set when the price is a day's close and not a trade (V25).
       close_date,
       -- When the close it is compared with was, for what trades around the clock (V31).
       previous_close_at,
       -- The close is the exchange's for a share (V45), and not a fund's one price a day.
       official
FROM shown;


-- Each position in the latest snapshot, valued two ways: as the positions file said, and at the
-- latest quote. The second is shown BESIDE the first, labelled, and never replaces it in
-- v_account_balance or net worth — a quote is a moment, a snapshot is what the broker asserted.
-- Cash rows keep their snapshot value under both headings: a dollar is worth a dollar.
CREATE OR REPLACE VIEW v_holding_live_value AS
SELECT h.user_id,
       h.account_id,
       a.name          AS account_name,
       h.security_id,
       s.symbol,
       s.name          AS security_name,
       s.is_cash,
       h.as_of         AS snapshot_as_of,
       h.quantity,
       h.last_price    AS snapshot_price,
       h.market_value  AS snapshot_value,
       q.price         AS live_price,
       q.as_of         AS quote_as_of,
       q.source        AS quote_source,
       CASE WHEN s.is_cash THEN h.market_value
            WHEN h.quantity IS NOT NULL AND q.price IS NOT NULL THEN (h.quantity * q.price)::NUMERIC(19,4)
            ELSE NULL
       END             AS live_value,
       q.close_date    AS quote_close_date,
       -- Every source was asked and none has it (V25). An old quote still counts as having one.
       (NOT s.is_cash AND q.price IS NULL AND COALESCE(p.outcome = 'none', FALSE)) AS not_carried
FROM holding h
JOIN v_latest_holding_snapshot ls ON ls.account_id = h.account_id AND ls.as_of = h.as_of
JOIN account a ON a.id = h.account_id
JOIN security s ON s.id = h.security_id
LEFT JOIN v_latest_quote q ON q.security_id = h.security_id
LEFT JOIN price_lookup p ON p.security_id = h.security_id;


-- What a security is and whose word that is.
--
-- `kind` rests on, in this order: the file, for cash; a person (V46); the price source's own name for
-- it, when that says "Common Stock" or has ETF as a word of its own. As a word, because NETFLIX has the
-- three letters in it. A name with both says neither. Nothing else is a reason, so the rest is
-- 'unknown', and a made-up name from the stand-in source is no reason either.
CREATE OR REPLACE VIEW v_security_kind AS
SELECT s.user_id,
       s.id                                     AS security_id,
       s.symbol,
       CASE WHEN s.is_cash THEN 'cash'
            WHEN s.type_said_by IS NOT NULL THEN s.security_type
            WHEN n.company AND NOT n.etf THEN 'equity'
            WHEN n.etf AND NOT n.company THEN 'etf'
            ELSE 'unknown' END::VARCHAR(20)     AS kind,
       CASE WHEN s.is_cash THEN 'file'
            WHEN s.type_said_by IS NOT NULL THEN 'person'
            WHEN n.company <> n.etf THEN 'source' END::VARCHAR(10) AS kind_from,
       n.name                                   AS source_name
FROM security s
LEFT JOIN LATERAL (
    SELECT p.answer ->> 'name'                      AS name,
           p.answer ->> 'name' ~* '\mcommon stock\M' AS company,
           p.answer ->> 'name' ~* '\metf\M'          AS etf
    FROM symbol_profile p
    WHERE p.security_id = s.id AND p.part = 'about'
      AND p.answer ->> 'name' IS NOT NULL AND p.answer ->> 'source' <> 'fake'
) n ON TRUE;


-- What is held in the household's own books, by the newest positions files, or watched. Books of kind
-- 'held' are someone else's, so what only they hold is not here. Cash is not.
CREATE OR REPLACE VIEW v_followed_security AS
SELECT f.*
FROM (
    SELECT k.user_id, k.security_id, k.symbol, k.kind,
           EXISTS (SELECT 1 FROM v_holding_live_value h
                   JOIN account a ON a.id = h.account_id
                   JOIN ledger_entity e ON e.id = a.ledger_entity_id
                   WHERE h.security_id = k.security_id AND a.is_active AND e.kind <> 'held') AS held,
           EXISTS (SELECT 1 FROM watchlist w WHERE w.security_id = k.security_id)            AS watched
    FROM v_security_kind k
    WHERE k.kind <> 'cash'
) f
WHERE f.held OR f.watched;


-- Each position in the latest snapshot of every open investment account, at the file's own value, with
-- what the security is and whose word that is (PortfolioService). One in books of kind 'held' is someone
-- else's: it is here with `held_for_others`, and is in no figure of the household's.
CREATE OR REPLACE VIEW v_investment_holding AS
SELECT h.user_id,
       h.account_id,
       a.name                                   AS account_name,
       a.account_type,
       e.kind = 'held'                          AS held_for_others,
       h.security_id,
       s.symbol,
       COALESCE(s.name, k.source_name)          AS security_name,
       s.is_cash,
       h.as_of,
       h.market_value,
       h.cost_basis,
       k.kind,
       k.kind_from,
       s.type_said_by,
       s.type_said_at,
       k.source_name
FROM holding h
JOIN v_latest_holding_snapshot ls ON ls.account_id = h.account_id AND ls.as_of = h.as_of
JOIN account a ON a.id = h.account_id
JOIN ledger_entity e ON e.id = a.ledger_entity_id
JOIN security s ON s.id = h.security_id
JOIN v_security_kind k ON k.security_id = h.security_id
WHERE a.is_active AND a.account_type IN ('brokerage', 'retirement');


-- ---------------------------------------------------------------------------------------------
-- One account's own page
-- ---------------------------------------------------------------------------------------------

-- What went through an account in a month. Transfers count here, unlike everywhere else in this
-- file: a card payment is not spending, and it did leave the checking account.
--
-- Except cash changing form inside an investment account. A purchase, a sale and a reinvestment are
-- transfers that name no other account; counted, a year of rebalancing would read as money put in
-- and taken out many times over. They are left out and counted apart in inside_count. One worded as
-- a wire or a funds transfer did leave, whether or not its other side was found: the same two
-- phrases GivingService lists a withdrawal by.
--
-- Reads the resolved view: this is a sum by account, and a split row is one bank row.
CREATE OR REPLACE VIEW v_account_month AS
SELECT x.user_id,
       x.account_id,
       DATE_TRUNC('month', x.transaction_date)::DATE AS month,
       COALESCE(SUM(x.amount) FILTER (WHERE x.direction = 'credit' AND NOT x.inside), 0)::NUMERIC(19,4) AS money_in,
       COALESCE(SUM(x.amount) FILTER (WHERE x.direction = 'debit' AND NOT x.inside), 0)::NUMERIC(19,4)  AS money_out,
       COUNT(*) FILTER (WHERE x.inside)                                                                AS inside_count
FROM (
    SELECT r.*,
           (r.is_transfer AND r.transfer_account_id IS NULL
            AND r.account_type IN ('brokerage', 'retirement')
            AND r.description !~* 'electronic\s+funds\s+transfer|wire\s+transfer') AS inside
    FROM v_transaction_resolved r
) x
GROUP BY x.user_id, x.account_id, DATE_TRUNC('month', x.transaction_date);


-- Which files brought something in for an account. A batch names an account only when the file was
-- for one; a brokerage export covers several, and then the rows it left behind are what say so. A
-- file that held nothing new still counts for the account it was imported into: it was looked at.
CREATE OR REPLACE VIEW v_account_import AS
SELECT b.user_id,
       x.account_id,
       b.id                           AS import_batch_id,
       b.original_filename,
       b.completed_at,
       SUM(x.transactions)::BIGINT    AS transaction_count,
       SUM(x.holdings)::BIGINT        AS holding_count
FROM import_batch b
JOIN (
    SELECT id AS import_batch_id, account_id, 0::BIGINT AS transactions, 0::BIGINT AS holdings
    FROM import_batch WHERE account_id IS NOT NULL
    UNION ALL
    SELECT import_batch_id, account_id, COUNT(*), 0
    FROM transaction WHERE import_batch_id IS NOT NULL AND deleted_at IS NULL
    GROUP BY import_batch_id, account_id
    UNION ALL
    SELECT import_batch_id, account_id, 0, COUNT(*)
    FROM holding WHERE import_batch_id IS NOT NULL
    GROUP BY import_batch_id, account_id
    UNION ALL
    SELECT import_batch_id, account_id, 0, 0
    FROM statement WHERE import_batch_id IS NOT NULL
) x ON x.import_batch_id = b.id
WHERE b.status = 'applied'
GROUP BY b.user_id, x.account_id, b.id, b.original_filename, b.completed_at;


-- ---------------------------------------------------------------------------------------------
-- What was owned on a past day
-- ---------------------------------------------------------------------------------------------

-- The first day each account can be spoken for, and which history lines it belongs to.
-- NetWorthHistoryService works out the figures; this says from when it may.
--
-- An account is UNKNOWN before that day, which is not the same as zero: taken as zero, the line
-- jumps on the day an account's data happens to begin.
--
--   * Valued from holdings: from its first snapshot. Rows older than that are cash that went in,
--     not what it was worth, and a value is never carried backwards. HoldingsWalkService may know it
--     from an earlier day, by the shares it held and that day's closing prices. That is worked out
--     and not stored, so it is not in this view, and NetWorthHistoryService puts the two together.
--   * An investment account with only stated balances: from the first one, for the same reason.
--   * Everything else: from its first row or first checkpoint, whichever is earlier. The ledger
--     says how to walk back from a checkpoint to a row before it.
--   * Nothing on record at all: NULL. It adds zero to v_net_worth and holds nothing back.
--
-- `counts` is the choice v_net_worth's total row makes: every type of account, no held books.
-- `is_bank` leaves out investments, and property and loans. A house or a mortgage has one stated
-- figure and no rows; in the bank line, a balance stated this month cut two years of checking
-- history down to this month.
--
-- `known_from` never reads `opened_on`. The columns after it are what NetWorthHistoryService needs to
-- decide whether an account was worth nothing from the day it opened until its first record:
--   * first_record: the first day anything at all is on record. It cannot have opened after that.
--   * first_money: the first day any of it is not zero. A statement of $0 is a record and not money.
--   * carried: what the rows leave before the first of them, from the oldest checkpoint walked back.
--     Not zero means money the records do not show coming in. Zero with no checkpoint.
--   * first_opening: the opening balance the oldest statement gives, when it gives one.
CREATE OR REPLACE VIEW v_account_known_since AS
SELECT a.user_id,
       a.id                                                          AS account_id,
       a.name                                                        AS account_name,
       e.kind <> 'held'                                              AS counts,
       x.investment                                                  AS investment,
       NOT x.investment AND a.account_type NOT IN ('property', 'loan') AS is_bank,
       held.first_day IS NOT NULL                                    AS from_holdings,
       CASE WHEN held.first_day IS NOT NULL THEN held.first_day
            WHEN x.investment AND cp.first_day IS NOT NULL THEN cp.first_day
            ELSE LEAST(cp.first_day, moved.first_day) END            AS known_from,
       a.opened_on,
       LEAST(held.first_day, cp.first_day, moved.first_seen, traded.first_day)          AS first_record,
       LEAST(held.first_money, cp.first_money, moved.first_money, traded.first_money)   AS first_money,
       cp.first_day                                                  AS first_checkpoint,
       (COALESCE(cp.closing_balance, 0) - COALESCE((
           SELECT SUM(r.signed_amount) FROM v_transaction_resolved r
           WHERE r.account_id = a.id AND COALESCE(r.posted_date, r.transaction_date) <= cp.first_day
       ), 0))::NUMERIC(19,4)                                         AS carried,
       cp.closing_balance                                            AS first_balance,
       cp.opening_balance                                            AS first_opening
FROM account a
JOIN ledger_entity e ON e.id = a.ledger_entity_id
LEFT JOIN (SELECT account_id, MIN(as_of) AS first_day,
                  MIN(as_of) FILTER (WHERE market_value <> 0) AS first_money
           FROM holding GROUP BY account_id) held
       ON held.account_id = a.id
LEFT JOIN LATERAL (
    SELECT st.period_end AS first_day, st.closing_balance, st.opening_balance,
           (SELECT MIN(m.period_end) FROM statement m
            WHERE m.account_id = a.id AND m.closing_balance <> 0) AS first_money
    FROM statement st WHERE st.account_id = a.id
    ORDER BY st.period_end LIMIT 1
) cp ON TRUE
LEFT JOIN (SELECT account_id, MIN(COALESCE(posted_date, transaction_date)) AS first_day,
                  MIN(LEAST(posted_date, transaction_date)) AS first_seen,
                  MIN(COALESCE(posted_date, transaction_date)) FILTER (WHERE amount <> 0) AS first_money
           FROM v_transaction_resolved GROUP BY account_id) moved
       ON moved.account_id = a.id
LEFT JOIN (SELECT account_id, MIN(trade_date) AS first_day,
                  MIN(trade_date) FILTER (WHERE quantity <> 0 OR cash <> 0 OR NOT readable) AS first_money
           FROM security_movement GROUP BY account_id) traded
       ON traded.account_id = a.id
CROSS JOIN LATERAL (
    SELECT a.account_type IN ('brokerage', 'retirement') OR held.first_day IS NOT NULL AS investment
) x;


-- ---------------------------------------------------------------------------------------------
-- Where the money went
-- ---------------------------------------------------------------------------------------------

-- One line per piece of spending, for the donut: any dates, one account, a search. The reader sums
-- it, so this is the one place that says what counts as spending there.
--
-- Reads the LINES, because it is summed by category. Positive is money out and a refund is negative,
-- so a category comes out net of its refunds. Transfers are not spending. A line with no category
-- counts only when it is money out: uncategorized money in may be pay, and nobody has said it is a
-- refund. The same choice v_monthly_totals makes for uncategorized_out.
--
-- description and note are here so a search on the Transactions screen can be applied to the sum.
CREATE OR REPLACE VIEW v_spending_line AS
SELECT l.id AS transaction_id,
       l.user_id,
       l.account_id,
       l.ledger_entity_id,
       l.transaction_date,
       l.category_id,
       c.name                            AS category_name,
       (-l.signed_amount)::NUMERIC(19,4) AS spent,
       l.description,
       t.note
FROM v_transaction_line l
JOIN transaction t ON t.id = l.id
LEFT JOIN category c ON c.id = l.category_id
WHERE l.is_transfer = FALSE
  AND (c.kind = 'expense' OR (l.category_id IS NULL AND l.direction = 'debit'));


-- Where each category comes among all of a person's categories, by everything ever spent under it.
-- It decides a colour and nothing else: the largest six own the chart's six colours, so a category
-- looks the same whatever the dates, the account or the search. Never shown as a figure.
CREATE OR REPLACE VIEW v_category_position AS
SELECT s.user_id,
       s.category_id,
       (ROW_NUMBER() OVER (PARTITION BY s.user_id ORDER BY SUM(s.spent) DESC, s.category_id))::INT AS position
FROM v_spending_line s
WHERE s.category_id IS NOT NULL
GROUP BY s.user_id, s.category_id;


-- Every purchase of a share or a fund, and what was said about it (JournalService, M13g).
--
-- From a brokerage history: a row that brought shares in and took cash out and whose own words say it was
-- bought. A reinvested dividend is a trade as well and says so; a split and shares that arrived in kind are
-- other kinds of row. One account's rows for one security on one day are one purchase, however many lots it was
-- filled in, at what its shares cost on average. Books held for someone else are left out, and so is what has
-- no ticker: a bond, a coin, an option.
--
-- From the app: an order to buy shares that filled, or that ended with some of it filled. One placed by hand
-- at a broker comes in again with that broker's history, and from then on it is the history's.
CREATE OR REPLACE VIEW v_purchase AS
WITH bought AS (
    SELECT m.user_id, m.account_id, a.name AS account_name, m.security_id, s.symbol, m.trade_date AS bought_on,
           SUM(m.quantity) AS quantity,
           SUM(COALESCE(m.price * m.quantity, -m.cash)) / SUM(m.quantity) AS price
    FROM security_movement m
    JOIN account a ON a.id = m.account_id
    JOIN ledger_entity e ON e.id = a.ledger_entity_id
    JOIN security s ON s.id = m.security_id
    WHERE m.kind = 'trade' AND m.readable AND m.quantity > 0 AND m.cash < 0
      AND m.description ~* '\m(buy|bought|purchased?)\M' AND m.description !~* '\mreinvest'
      AND e.kind <> 'held' AND NOT s.is_cash
      AND s.symbol ~ '^[A-Z][A-Z0-9.\-]{0,15}$' AND s.symbol !~ '^([A-Z]{3}XX|[0-9A-Z]{8}[0-9]|.*-USD)$'
    GROUP BY m.user_id, m.account_id, a.name, m.security_id, s.symbol, m.trade_date
), ordered AS (
    SELECT o.user_id, o.id, o.venue, o.security_id, s.symbol,
           (COALESCE(o.filled_at, o.closed_at) AT TIME ZONE 'America/New_York')::date AS bought_on,
           o.filled_quantity AS quantity, o.filled_avg_price AS price
    FROM trade_order o JOIN security s ON s.id = o.security_id
    WHERE o.side = 'buy' AND o.option_intent IS NULL AND o.filled_quantity > 0 AND o.closed_at IS NOT NULL
)
SELECT b.user_id,
       ('h-' || b.account_id || '-' || b.security_id || '-' || b.bought_on)::TEXT AS purchase_key,
       b.account_id, b.account_name::TEXT AS account_name, NULL::BIGINT AS trade_order_id, false AS paper,
       b.security_id, b.symbol, b.bought_on, b.quantity::NUMERIC(28,8) AS quantity, b.price::NUMERIC(19,6) AS price,
       said.id AS answer_id, said.idea_id
FROM bought b
LEFT JOIN LATERAL (
    SELECT p.id, p.idea_id FROM purchase_answer p
    LEFT JOIN ordered o ON o.id = p.trade_order_id AND o.venue = 'manual'
    WHERE p.security_id = b.security_id
      AND ((p.account_id = b.account_id AND p.bought_on = b.bought_on)
           OR b.bought_on BETWEEN o.bought_on - 1 AND o.bought_on + 5)
    ORDER BY p.account_id NULLS LAST, p.id LIMIT 1) said ON true
UNION ALL
SELECT o.user_id, ('o-' || o.id)::TEXT, NULL, NULL, o.id, o.venue = 'paper', o.security_id, o.symbol, o.bought_on,
       o.quantity::NUMERIC(28,8), o.price::NUMERIC(19,6), p.id, p.idea_id
FROM ordered o
LEFT JOIN purchase_answer p ON p.trade_order_id = o.id
WHERE NOT (o.venue = 'manual' AND EXISTS (
    SELECT 1 FROM bought b WHERE b.security_id = o.security_id
      AND b.bought_on BETWEEN o.bought_on - 1 AND o.bought_on + 5));

-- ---------------------------------------------------------------------------------------------
-- Briefs, and what was said on its own between them
-- ---------------------------------------------------------------------------------------------

-- One row for each brief, each price alert that fired and each unusual move said on its own. The Briefs page,
-- the count in the navigation and the line on the Dashboard all read this and nothing else.
--
-- outcome: sent; kept_here (no channel was set up, which is no failure); failed; held (past the day's
-- limit, so the next brief has it); nothing_new (a brief kept quiet on purpose, which is never unread).
CREATE OR REPLACE VIEW v_brief_feed AS
SELECT f.*, f.read_at IS NULL AND f.outcome <> 'nothing_new' AS unread
FROM (
    SELECT user_id, 'brief'::TEXT AS kind, id AS source_id, 'brief:' || id AS entry_key, ran_at AS said_at,
           slot::INTEGER AS slot, slot_time, manual, NULL::TEXT AS symbol, body,
           CASE WHEN sent THEN 'sent' WHEN no_channel THEN 'kept_here'
                WHEN delivery_error IS NOT NULL THEN 'failed' ELSE 'nothing_new' END AS outcome,
           delivered_to, delivery_error, NULL::TIMESTAMPTZ AS briefed_at, read_at
    FROM digest_run
    UNION ALL
    SELECT e.user_id, 'alert', e.id, 'alert:' || e.id, e.fired_at, NULL, NULL, false, s.symbol::TEXT, e.message,
           CASE WHEN e.delivered THEN 'sent' WHEN e.held THEN 'held' WHEN e.no_channel THEN 'kept_here'
                ELSE 'failed' END,
           e.delivered_to, e.delivery_error, e.briefed_at, e.read_at
    FROM alert_event e
    JOIN price_alert a ON a.id = e.alert_id
    JOIN security s ON s.id = a.security_id
    UNION ALL
    SELECT n.user_id, 'move', n.id, 'move:' || n.id, n.sent_at, NULL, NULL, false, s.symbol::TEXT, n.message,
           CASE WHEN n.delivered THEN 'sent' WHEN n.no_channel THEN 'kept_here' ELSE 'failed' END,
           n.delivered_to, n.delivery_error, NULL, n.read_at
    FROM unusual_move_notice n
    JOIN security s ON s.id = n.security_id
) f;
