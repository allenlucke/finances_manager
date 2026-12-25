-- V28 — what has been tested, read from every kept backtest (D-19).
--
-- A backtest is kept per symbol, so one question put to fifty symbols is fifty rows, and a list of
-- runs with a page size shows whichever question was asked last. These two views turn the runs back
-- into the questions. Neither has a limit, and nothing here is stored.
--
-- WHAT MAKES TWO RUNS THE SAME QUESTION: the owner, the rule and its settings, the bars, the dates,
-- the cash, the costs, the share held out, and where the prices came from. The last two are what
-- BacktestRunRepository.findSameQuestion uses to remove a study whole, so a line here and what its
-- remove button takes are the same runs. The provider also keeps a run on fake bars from standing in
-- for a real one because it happens to be newer.
--
-- `params` is TEXT holding JSON and is compared as JSONB, so the same settings written in another
-- order are one question. Its values are strings: "5" and "5.0" are still two.

-- Every run, with the question it belongs to. `question_id` is the id of that question's newest run,
-- so it moves when the question is asked again; it is a handle for one reading, not a key to keep.
-- `counts` marks the newest run of each symbol. The older ones were superseded by it.
CREATE VIEW v_backtest_answer AS
SELECT r.id                                                                    AS run_id,
       r.user_id,
       r.security_id,
       FIRST_VALUE(r.id) OVER (question ORDER BY r.created_at DESC, r.id DESC) AS question_id,
       ROW_NUMBER() OVER (PARTITION BY r.user_id, r.kind, r.params::jsonb, r.timeframe, r.start_date,
                                       r.end_date, r.initial_cash, r.slippage_bps, r.commission,
                                       r.out_of_sample_fraction, r.provider, r.security_id
                          ORDER BY r.created_at DESC, r.id DESC) = 1           AS counts,
       r.trades,
       r.total_return_pct,
       r.benchmark_return_pct
FROM backtest_run r
WINDOW question AS (PARTITION BY r.user_id, r.kind, r.params::jsonb, r.timeframe, r.start_date,
                                 r.end_date, r.initial_cash, r.slippage_bps, r.commission,
                                 r.out_of_sample_fraction, r.provider);

-- One row per question. Every figure but `runs` is over the newest run of each symbol.
-- The medians are the middle symbol, or halfway between the middle two. The hold median is taken on
-- its own, so it is the typical hold and not the hold of the symbol in the middle of the strategy's.
-- `symbol`, `out_of_sample_return_pct` and `warnings` belong to one run, so they are null when the
-- question was put to more than one symbol.
CREATE VIEW v_backtest_question AS
SELECT q.user_id,
       q.question_id                                            AS newest_run_id,
       n.kind,
       n.params,
       n.timeframe,
       n.start_date,
       n.end_date,
       n.initial_cash,
       n.slippage_bps,
       n.commission,
       n.out_of_sample_fraction,
       n.provider,
       q.symbols,
       q.runs,
       q.made_money,
       q.beat_hold,
       q.median_return_pct,
       q.median_benchmark_return_pct,
       q.trades,
       n.created_at                                             AS newest_at,
       CASE WHEN q.symbols = 1 THEN s.symbol END                AS symbol,
       CASE WHEN q.symbols = 1 THEN n.out_of_sample_return_pct END AS out_of_sample_return_pct,
       CASE WHEN q.symbols = 1 THEN n.warnings END              AS warnings
FROM (
    SELECT a.user_id,
           a.question_id,
           COUNT(*)                                                                 AS runs,
           COUNT(*) FILTER (WHERE a.counts)                                         AS symbols,
           COUNT(*) FILTER (WHERE a.counts AND a.total_return_pct > 0)              AS made_money,
           COUNT(*) FILTER (WHERE a.counts AND a.total_return_pct > a.benchmark_return_pct)
                                                                                    AS beat_hold,
           ROUND((PERCENTILE_CONT(0.5) WITHIN GROUP (ORDER BY a.total_return_pct)
                  FILTER (WHERE a.counts))::numeric, 2)                             AS median_return_pct,
           ROUND((PERCENTILE_CONT(0.5) WITHIN GROUP (ORDER BY a.benchmark_return_pct)
                  FILTER (WHERE a.counts))::numeric, 2)                             AS median_benchmark_return_pct,
           SUM(a.trades) FILTER (WHERE a.counts)                                    AS trades
    FROM v_backtest_answer a
    GROUP BY a.user_id, a.question_id
) q
JOIN backtest_run n ON n.id = q.question_id
JOIN security s ON s.id = n.security_id;

INSERT INTO schema_notes (note)
VALUES ('V28: v_backtest_answer and v_backtest_question, every kept backtest grouped by what it asked (D-19).');
