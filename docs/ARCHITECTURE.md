# Architecture

```
                ┌─────────────────┐            ┌──────────────────────────┐
                │  Angular 22 SPA │  :4200     │  Claude Code + MCP       │  services/mcp
                └────────┬────────┘            │  (D-17, runs natively)   │
                         │ REST, session cookie └────────────┬─────────────┘
                         │ + CSRF token                      │ REST, bearer token
                ┌────────▼───────────────────────────────────▼──┐
                │  Spring Boot 4.1 API                          │   services/api  :8080
                │  · domain + business rules                    │
                │  · owns the database                          │
                │  · Flyway migrations, reporting views         │
                └───┬──────────────────────────────┬────────────┘
                    │ JDBC                         │ HTTP/1.1 (compose network only)
          ┌─────────▼──────┐              ┌────────▼─────────────────┐
          │ PostgreSQL 18  │              │ FastAPI AI service       │  services/ai  :8000
          └────────────────┘              │ · statement parsing      │
                                          │ · categorization (M3)    │
                                          └──────────────────────────┘
```

The API has one more neighbour, on the Mac itself and outside Docker: `services/assistant` on
127.0.0.1:8010, which answers the Ask panel (D-27).

## Boundaries

**services/api owns the truth.** All persistence, all business rules, all authorization. If a
calculation determines a number a human will act on, it happens here. Reporting SQL lives in
Flyway-created views (D-11), read through `JdbcTemplate`.

**services/ai is stateless and advisory.** It takes a document and returns normalized rows with
flags (`is_probable_transfer`, `is_probable_refund`) and per-row warnings; later, batches of rows
and returns category suggestions with confidence. It has no database credentials, holds no state
between calls, and its output is never applied without passing back through the API's rules. It is
reachable only on the compose network — never exposed to the browser. One configured secret,
`ACCOUNT_KEY_SECRET`, keys the one-way account ids it derives (docs/SECURITY.md).

**services/web is a client.** No business logic beyond presentation. Every number it displays came
from the API; nothing in the browser does arithmetic on money.

**services/mcp is a second client** (D-17): an MCP server over the same REST API, launched by Claude
Code, authenticating with a loopback-only bearer token. It adds no rules of its own and is not part
of the compose stack.

**services/assistant is a host process** (D-27), like the MCP server and for a firmer reason: it runs
the owner's own `claude`, and that sign-in is in the macOS keychain, which no container can read. It
holds no rules and no figures. It turns one question into one run of Claude Code and passes the answer
back. The browser never talks to it; only the API does, at `host.docker.internal` with a shared secret.

## Authentication

Server-side sessions in Postgres (Spring Session JDBC) carried by an `HttpOnly`, `SameSite=Lax`
cookie, with CSRF protection via the `XSRF-TOKEN` cookie the SPA echoes as a header. Passkeys are a
self-enforcing second factor: registering one makes it required. No JWTs anywhere — D-12 explains
why. The local automation token is the one deliberate bypass, and SECURITY.md describes its
boundaries.

## Why the split

Java carries the money math, transaction integrity, and the schema — it's good at that and the
existing domain knowledge is already written in it. Python carries parsing and inference, because
that's where those libraries live. The seam between them is a plain HTTP contract with typed
payloads — hand-mirrored records on the Java side, pinned by a captured fixture — so either side can
be rewritten without the other noticing.

## Request flow: importing a statement

1. Browser uploads a file to `POST /api/v1/imports` on the API, naming an account or leaving the
   file to name its own.
2. API opens an `import_batch` in its own transaction — so the record survives whatever happens
   next — and forwards the bytes to the AI service. **The file itself is never stored**
   (docs/SECURITY.md).
3. AI service parses it into normalized transaction candidates, each with its direction, the
   institution's own id when there is one, the account it belongs to when the file says, and the
   file's own row-type hints; plus per-row warnings for anything it could not read. A PDF is known
   by its first bytes, whatever its name, and its first warning says whether its rows add up to the
   balances printed on it (D-26).
4. API resolves each row's account (creating nothing — unknown accounts are reported back for the
   person to create), computes the one dedupe identity, persists what is new, marks the file's
   payments as transfers, records the statement's closing balance as a reconciliation checkpoint,
   and keeps the parser's warnings on the batch.
5. Rows without a category wait in the review queue. Automatic categorization is M3: the API does
   not yet call `/categorize`.
6. Every human correction will be written back as training signal (the `categorization` table
   exists for it; M3 fills it).

Steps 3–5 are the whole product. The rest is CRUD.

## Request flow: an order (M7b, D-18)

Order execution is the one path in this system where a wrong request loses money irreversibly, so
it has its own record and its own gates rather than the ledger's trust model.

1. **Propose.** A person on the Markets screen, or the assistant through the MCP `propose_order`
   tool, drafts an order: symbol, side, quantity, market or limit, paper or manual, and a reason.
   The API sizes it against the latest stored quote (or the limit price) and records a `trade_order`
   in `draft` with a `trade_order_event` naming who proposed it. Nothing is sent.
2. **Confirm by restating.** `POST /api/v1/orders/{id}/confirm` carries an echo — symbol, side,
   quantity, limit — that must match the draft exactly; the browser has the person type the symbol
   back, the MCP tool is marked destructive so the client asks first. A mismatch is a 422 that
   quotes the draft. A manual order stops here, `confirmed`, waiting to be carried to Fidelity.
3. **The switch, then the cap.** `TRADING_ENABLED=false` (the default) keeps the confirmation and
   refuses to send, naming the variable. `TRADING_DAILY_CAP` is checked against what reached the
   broker today; over it, the order is cancelled with the figures on record. Both refusals commit —
   the state after a refusal is the evidence of it.
4. **The wire.** `BrokerClient` posts to the Python service's `/broker/orders` with our own
   `client_order_id`, so a retry after a timeout cannot place the order twice. The Python side holds
   the Alpaca keys and knows only the paper host. The broker's answer is folded into the state
   machine and recorded as a `broker` event.
5. **Sync.** Every market-refresh tick, and on demand, open orders are looked up and their fills,
   cancellations and rejections recorded. A fill changes nothing in the ledger: what is owned is
   learned from the next positions import, as it always was.

An option order (M13f) is the same path with two more steps. Before the draft is kept, and again between
the cap and the wire, `OptionOrderService` asks the Python service about the contract
(`/broker/options/contract`) and the paper account (`/broker/paper-account`), and refuses with the figures.
On sync, what was sold is held against the broker's positions, and what is gone is written to
`option_outcome`.

## Request flow: a question to the assistant (D-27)

1. The panel posts the question to `POST /api/v1/assistant/ask`, with what is on the screen: the page,
   its filters and the thing asked about.
2. The API checks the hour's limit and that the conversation is not still answering, records the
   question in its own transaction, and sends it to `services/assistant`.
3. That starts `claude --print` with the finance MCP server and a list of tools that only read. The
   tools call the same API over the same bearer token as D-17.
4. The answer comes back as one JSON object a line (`status`, `text`, then `done` or `error`), and the
   API writes each line to the browser as it arrives. nginx is told not to hold it back.
5. The answer is recorded, with the tools it used. So is one that failed, with the reason, and one that
   was stopped. A browser that hangs up ends the request, and that ends Claude Code.

## Strategies and backtests (M7c, D-19)

The Python service owns the arithmetic; the API owns the record and the only side effect.

- **Bars** come from the market-data provider seam (`services/ai/.../market/provider.py`):
  Alpaca's paged bars endpoint, or the fake provider's deterministic random walk. A backtest reads
  the `sip` history through `market/history.py`, regular hours only, adjusted for splits and
  dividends. A live strategy reads the configured feed (`ALPACA_FEED`, IEX by default).
  Nothing is stored; a backtest fetches what it needs.
- **Strategies** (`market/strategies.py`) are pure: `prepare(bars)` computes indicators once,
  `on_bar(index, position)` returns buy, sell or nothing having seen bars up to `index`. The
  catalog (`GET /strategies`) describes each one's parameters with defaults and bounds, and the
  web form and the MCP tools are built from it.
- **The backtester** (`market/backtest.py`, `POST /backtests`) simulates with next-bar fills,
  costs, whole shares, a buy-and-hold benchmark, an out-of-sample tail, and returns metrics, the
  equity curve, every trade with its reasons, and the warnings. The API stores the result whole
  in `backtest_run` with a summary beside it for lists, and never recomputes it.
- **What has been tested** (`GET /backtests/questions`) is one row per question over every kept run,
  from `v_backtest_question`, with no page size. `GET /backtests/questions/{runId}/runs` lists the
  newest run of each symbol for one of them. `GET /backtests` is only the newest runs.
- **Live** (`POST /strategies/evaluate`, `StrategyService.evaluateAll`, `StrategyScheduler`):
  the API asks each active strategy for its opinion on the newest bars, passing whether it is
  long (learned from its own filled orders). A new signal becomes a draft through
  `OrderService.propose` — proposed by the assistant, sized by the signal's bar, rationale from
  the strategy — and an ntfy note goes out. From there it is an M7b order: echo, switch, cap.

**Day studies** are the strategies that read years of bars from before and after hours (catalog
entries with `study: true`). They do not fit one request or one list of bars, so they run apart:

- `market/history.py` reads Alpaca's `sip` feed a page at a time, whatever `ALPACA_FEED` says, with
  prices adjusted for splits, dividends and spin-offs. `market/sessions.py` reduces each New York
  day to about ten prices and drops the bars. `market/studies.py` holds the rules and the report.
- `POST /studies` in the Python service does one symbol. `StudyService` in the API drives it from
  one background thread, a symbol at a time, and keeps each answer as an ordinary `backtest_run`.
- There is no study table. A study is the runs that asked the same question of different symbols:
  same rule, settings, bars, dates and costs. Progress is in memory; after a restart, starting the
  same study again asks only for what is missing. `GET /studies/summary/{backtestId}` pools them,
  and `DELETE /studies/{backtestId}?kind=&symbols=` removes them all once both are said back.
- `market/universe.py` has the fixed, named lists of symbols, each dated and written before any result
  on it. A study takes a list by name (`universe`) and never a list of its own. A list that is not the
  default is kept in the run's `params`, so the same rule on two lists is two questions.

## The app speaks up (M8, D-20)

`DigestService.compose(userId)` reads the views and tables the system already has —
`v_statement_reconciliation`, `v_spend_vs_target`, `trade_order`, `reminder`, `statement` and
`holding` dates, `alert_event`, `strategy` — and returns one list of items: kind, severity, a
sentence with the number in it, and the screen to go to. Three callers, no other producer:

- `GET /api/v1/digest/preview`, behind the dashboard's Needs-a-look card and the MCP `needs_a_look` tool.
- `BriefService.send`, which puts what changed since the last brief before it, sends that through the
  `Notifier` to every channel that is set up (ntfy, Slack) and records a `digest_run` with the body,
  the keys of what needed a look and the outcome, whether or not anything went out.
- `DigestScheduler`, every ten minutes behind `finances.digest.scheduled`, which sends each
  person's briefs, up to three a day, each once after its time.

`BriefFeedService` over `v_brief_feed` reads back what was written, with the price alerts and unusual
moves said on their own: `GET /api/v1/briefs` (a page at a time), `/briefs/unread`, and the two that mark
them read (V54).

Reminders (`/api/v1/reminders`) are the person's own dated items and feed the same list once they
are within their lead time. One can be put off until tomorrow (`POST /reminders/{id}/snooze`, V35)
without moving the day it is due. The web app lists what is due today or overdue in a dialog when it
is opened, once a day in each browser (`DueReminders`).

## The ledger's rhythm (M9, D-21)

`RecurringService.report(userId, days)` reads `v_transaction_resolved` for the last four hundred
days (transfers and pending rows excluded), groups by account, direction and a normalized
merchant key, and turns steady groups into series with their evidence and status. It projects
them over the window into expected charges with totals, and lists anomalies. `GET /api/v1/cashflow`
serves the Cash flow screen and the MCP `recurring_charges` tool; `DigestService` reads the same
report for the needs-a-look list. `SnapshotService` writes `net_worth_snapshot` once a day from
the `DigestScheduler` tick (and on request), read by `GET /api/v1/reports/net-worth/history`. The
dashboard's graph is `NetWorthHistoryService` instead: past days worked out from the ledger on
request (`GET /api/v1/reports/net-worth/worked-history`), so it is not limited to the days the app
was running. Its `netWorth` line starts only when every account is known; its `known` line goes back
to the first one, and names each account, the day its records begin and its amount then, so the jump is
not read as a gain. Property and the debts tied to it (`account.secured_by_account_id`) are not in that
line but beside it, in `known.apart`, with a sentence and the past of each and of their net, which the
dashboard draws in a chart of its own; its last point plus their net is net worth. A debt
tied to anything else is counted there together with it.
`GET /api/v1/accounts/{id}/worked-history` is the same for one account. `HoldingsWalkService` takes an investment account back past its first positions file,
from `security_movement` (what a brokerage history says moved, written by the import) and
`daily_close` (filled in by `CloseHistoryService` with each quote refresh, never by the graph). A row
that names its security in words or by a CUSIP is resolved by `security_name_match`, which
`SecurityNameService` writes when told (`/api/v1/security-names`, and the MCP `match_security_name`
tool) and checks against those closes before the walk may use it. An earlier ticker of a security is a
match there too (kind `ticker`, V43), and the walk then takes the rows under both as one holding.

A history with the fund, shares and price of every row (`share_history.py` in the parser, recognised by
its header) can be imported with `sharesOnly=true` on `POST /api/v1/imports`, by the "Shares only" box on
the Import screen, or with `shares_only` on the MCP `import_statement` tool. It writes `security_movement`
and no transactions. `LedgerDollarsService` compares its dollars with the ledger's by month, for the
import's `warnings`. The price each row states is in `security_movement.price` (V42). The walk reads those
for a security whose `close_backfill` says no source carries it, and for a day in that row's `missing` on
which the account traded a security a source does carry. `investmentNotes` names both. Rows whose shares the
file rounded to 0 come back apart, in the parser's `rounded_to_zero`, and are not kept.

## Categorization (M3a, D-22)

`CategorizationService.suggestFor` runs after every import's rows are saved and on demand for the
review queue. Tier one is the person's own history: categorized rows from the last two years,
grouped by the recurring detector's merchant key; two agreeing rows are the minimum, and the
confidence rises with the count and falls with disagreement. Tier two is the rules table in the
Python service, asked over `POST /categorize` by `CategorizerClient` and answering by category
*name*, which the API maps to the person's categories. The higher confidence wins. At 0.90 with a
category the person has, the row is categorized and the `categorization` row is `applied`; below
that, or naming a category they lack, the suggestion waits on the review row with its reason.
`TransactionController.categorize` resolves the suggestion with the person's decision, and
`categorization-stats` reports precision from those decisions. The categorizer being down is a
note on the import, never a failed import.

## When an account opened, and quiet stretches

`account.opened_on` (there since V2, first used 2026-12-28) is set with `PUT /api/v1/accounts/{id}`
(`openedOn`, or `openedNotKnown` to take it off) and refused when anything is on record before it.
`v_account_known_since` carries it with the first record, the first day there was money and what the
oldest checkpoint leaves when it is walked back. `NetWorthHistoryService` decides from those whether the
account was nothing until its first record or is still not known.

`quiet_stretch` (V40) holds days no history file covers in which somebody said nothing happened.
`HistoryCoverageService` takes them off the gaps in `history_coverage`. `GET`, `POST` and `DELETE
/api/v1/quiet-stretches`; an undo sets `undone_at` and keeps the row. The gaps still open are in `gaps`
on the worked history and on an import's result.

`account_former_mask` (V41) holds the last fours an account had before it was given a new number.
`PUT /api/v1/accounts/{id}` adds one (`addFormerMask`, with `mask` and `note`) and takes them off
(`removeFormerMasks`); `formerMasks` on an account lists them. `FormerMaskService` holds that a number
belongs to one account. An import into the chosen account accepts a file that names one, says so in
`warnings`, and leaves the account's import link as it was.

`known.debtOnly` on the worked history has the days before anything owned is on record, with `from`,
`to`, `sentence`, `accounts` and `points`. Those days are in neither `known` nor `netWorth`.

## Benefits and insurance (D-28)

`benefit` and `benefit_figure` (V38) hold what a person wrote down about a plan: who it covers, when it
runs, what it costs and a list of labelled figures. `GET /api/v1/benefits` gives what is in effect on a
day (`?on=`), or everything (`?all=true`), with each yearly cost and their total. `POST`, `PUT /{id}`
(the whole record, figures included) and `DELETE /{id}` change it, and `PUT /paychecks-per-year` sets
`app_user.paychecks_per_year`. No view, balance or report reads these tables.

## The system's account of itself

`GET /api/v1/system/status` gathers what `make doctor` prints from the outside — the AI service's
health, the market-data provider and the last refresh, the broker and the trading switch, the
digest's schedule and last run, the last net-worth snapshot, the live strategies, the notification
channel — for the System card on Sign-in security and the MCP `system_status` tool.
