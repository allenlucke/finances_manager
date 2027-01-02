# CLAUDE.md — finances_manager

> **Read this first, then `docs/DECISIONS.md`.** The stack is now settled — the seven provisional
> defaults left open by the M0 scaffold (D-10 through D-16) were decided with Allen on 2026-08-22.
> Treat `docs/DECISIONS.md` as binding, and read the *Why* under each entry before changing anything
> that depends on it.

---

## What this project is

A personal + small-business finance platform for Allen Lucke (Feeling Froggy LLC). It started in
2020–2021 as an Angular 12 / Spring Boot 2.4 / PostgreSQL budgeting app with a period-based budget
model. That code still exists, untouched, under `legacy/`. This branch is a ground-up modernization
that keeps the **domain model** and throws away the **implementation**.

The destination, in Allen's words: connect all of his finances — personal bank accounts, the Feeling
Froggy LLC business accounts, Fidelity brokerage — read statements, categorize transactions
automatically, and layer AI/ML on top of the whole picture.

### The three-phase arc

1. **Rebuild the budgeting core** on a current stack, importing the legacy domain model.
2. **Ingest real financial data** — statement files first (CSV/OFX/QFX/PDF), then aggregator APIs.
3. **Make it smart** — auto-categorization, anomaly detection, forecasting, and a natural-language
   layer over the user's own financial history.

`docs/ROADMAP.md` breaks this into concrete milestones.

---

## Repo layout

```
├── CLAUDE.md              ← you are here
├── docs/                  ← architecture, domain, roadmap, decisions, security
├── services/
│   ├── api/               ← Java + Spring Boot. System of record. Owns the database.
│   ├── web/               ← Angular SPA. Talks only to services/api.
│   ├── ai/                ← Python + FastAPI. Statement parsing, categorization, ML/LLM work.
│   ├── mcp/               ← Python. MCP server so Claude Code can drive the app (D-17).
│   └── assistant/         ← Python. Runs the owner's own `claude` for the Ask panel (D-27).
├── infra/
│   └── docker-compose.yml ← postgres + api/web/ai for local dev
├── .mcp.json              ← registers services/mcp with Claude Code
├── legacy/                ← the 2021 codebase, frozen. Reference only. Never build it.
└── .github/workflows/     ← CI
```

**Rule:** `services/api` is the only thing that talks to PostgreSQL. `services/ai` is a stateless
worker that receives documents/transactions over HTTP and returns structured results. The web app
never calls the AI service directly. `services/mcp` calls only `services/api`, adds no rules of its
own, and is not part of the compose stack — Claude Code launches it. `services/assistant` is not in it
either: it runs on the Mac with `make assistant`, and only `services/api` calls it.

---

## Working agreements

- **Ask before you swap a pinned version or add a heavyweight dependency.** Versions in this
  scaffold were pinned in August 2026 and are current-stable on purpose.
- **Migrations are additive and forward-only.** Never edit a migration that has been applied.
  New file, new version number.
- **No secrets in the repo, ever.** `.env.example` documents every variable; `.env` is gitignored.
  This project will eventually hold real bank credentials and tokens — see `docs/SECURITY.md`
  before writing anything that touches an access token.
- **Money is `NUMERIC(19,4)` in Postgres and `BigDecimal` in Java.** Never a float, never a double,
  in any language, at any layer. The legacy schema used `NUMERIC(12,2)`; the new one widens it.
- **Every timestamp is `TIMESTAMPTZ` and stored in UTC.** Display conversion happens in the client.
- **Tests are part of "done."** A feature PR with no tests is not finished. The legacy repo had
  ~150 stub `.spec.ts` files that never got written; don't repeat that.
- **Prefer boring.** This is a system that handles real money for one real person. Novelty is a cost.
- **Audit records get their own transaction.** Anything written to explain a failure —
  `import_batch` status, `login_attempt` — must use `REQUIRES_NEW`, or the rollback that follows the
  failure destroys the evidence of it. This has bitten twice. On `login_attempt` the consequence is
  worse than a missing row: failures are what lockout counts, so losing them makes brute-force
  protection **fail open**, silently. `AuditDurabilityTest` pins it.
- **Anything calling `services/ai` must pin HTTP/1.1.** Uvicorn speaks HTTP/1.1 only, while the
  JDK's `HttpClient` defaults to HTTP/2 and opens cleartext connections with an h2c upgrade attempt.
  The upgrade fails, the request framing is mangled, and a multipart body arrives with no parts —
  reported by FastAPI as a *missing field*, which points at entirely the wrong thing. Also never set
  `Content-Type: multipart/form-data` by hand: that pins the header without a boundary and produces
  the identical symptom. Let Spring's form converter write it.
- **Never signal an auth condition by throwing from `loadUserByUsername`.**
  `DaoAuthenticationProvider` catches everything that method throws except `UsernameNotFoundException`
  and rewraps it as `InternalAuthenticationServiceException` — so a `LockedException` raised there
  arrives at the caller looking like a server fault and gets answered as bad credentials. Report the
  condition on the returned `UserDetails` (`accountLocked`, `disabled`) and let Spring's own
  pre-authentication checks raise it; those still run before the password is compared, so nothing is
  leaked by timing. `GapsClosedTest.lockoutAfterRepeatedFailures` asserts the 429.
- **Test fixtures never use Allen's real identifiers.** The browser suite used to create an account
  under his own email address, so a leftover test account was indistinguishable from one he had made
  himself — he hit a sign-in screen for an account he had no memory of creating, whose passphrase
  lived only in a spec file. Suite-owned data is now at a reserved `.invalid` domain, and the suite
  clears up after itself so a passing run never leaves an account nobody can sign in as.
- **A security filter must handle the ERROR dispatch.** `OncePerRequestFilter` skips it by default,
  and Spring sends every controller error back through the chain. A filter that authenticates a
  request will not re-authenticate the error dispatch, so the context is empty by the time the
  authorization filter sees `/error` — and *every* 4xx comes back as **401**. "No such transaction"
  then reads as "your credentials are wrong", which sends you to check the one thing that was never
  broken. Override `shouldNotFilterErrorDispatch()` to return false.
- **`getAuthentication() == null` is not "nobody is signed in."** `AnonymousAuthenticationFilter`
  puts an `AnonymousAuthenticationToken` in the context for every unauthenticated request, so that
  check is false almost everywhere and any filter guarded on it silently does nothing. Use an
  `AuthenticationTrustResolver`.
- **Nothing on the authentication path reads a header the caller controls.** `X-Forwarded-For`
  was read into the login audit and cast to `inet` on insert; a non-address value made the insert
  throw inside the authentication event, the failure row was never written, and lockout — which
  counts rows — never fired. Five wrong passwords with `X-Forwarded-For: nope`, then the right one:
  signed in. Reproduced 2026-08-29. The audit row *is* the control, so its write must not depend on
  anything a caller can put in a request. `GapsClosedTest.lockoutSurvivesAHostileForwardedHeader`.
- **One dedupe implementation, in the API.** The parser still emits a `dedupe_key`; the API does
  not read it. Two implementations in two languages drifted three ways without any test noticing
  (signed vs. magnitude amount, reference-number stripping, account id vs. account hash), and the
  first of those meant no debit entered by hand could ever collide with the same debit imported
  later. `TransactionService.dedupeKey` is the identity; `ImportIdentityTest` pins it.
- **A refund is not a transfer.** A transfer is *not spending* and stays uncategorizable by CHECK
  constraint. A refund is *negative spending* and must be bookable against the category it refunds.
  The parser reports them as two flags (`is_probable_transfer`, `is_probable_refund`) and the API
  only ever marks the first as a transfer. Folding them together made every refund uncategorizable
  forever and left the category overcharged.
- **Nothing is deleted on one click.** What cannot be put back asks first, through `AskFirst` in
  `shared/ask-first.ts` and nothing else: never the browser's own box, never a panel in the row. The
  question says what it is with its figures, what goes, what stays, and "this cannot be undone" only when
  that is so. The keyboard starts on the button that changes nothing, and the other one is labelled with
  its verb. What has an Undo or a list to come back from does not ask. A new delete needs a test that a no
  sends nothing. `ask-first.spec.ts`, `screens.spec.ts`.
- **An order is one thing.** A limit order has a limit price and a market order has none; `TradeOrder`
  refuses either the other way round. `TradingTest.anOrderIsOneThing`.
- **An option order is one of three things, on paper, and counts at what it promises.** (V51, M13f) A
  covered call, a cash-secured put, or one of those bought back; `OptionTerms` refuses everything else,
  whole contracts at a limit for the day. It is a `trade_order` like any other and goes through the same
  confirmation, switch and cap, and what the contract is must be restated too. One that is sold counts
  against the cap at its strike times its shares, never at its premium; one bought back at what it can
  cost. What stands behind it is only what the broker says the paper account has: never the positions
  files. `OptionOrderService.check` asks before a draft is kept and again before it is sent, because a
  call bought back after it was assigned would be a new purchase. The checks are a courtesy and the
  broker's own no is passed on in its words. `OptionMeaning` is the only place that says what one means,
  in figures and never as a chance. What is gone from the paper account is said once from its positions
  (`option_outcome`), with both ways it can have gone. A strategy proposes shares only, and a CHECK says so.
  `TradingTest`, `OptionMeaningTest`, `test_option_orders.py`.
- **Statements that differ only by dates are one sentence, and the one that nothing explains is its own
  line.** `StatementMatchService` is the only place that says which is which, and the digest and the
  dashboard's fold both read it. A run of 2 to 12 statements in a row, none missing between, that comes to
  nothing to the cent is money dated either side of a closing day. Runs are taken from the oldest, the
  shortest first, and a statement is in one at most. None is marked reconciled. A row dated before an account's first statement that the
  statement's own file brought in is counted with that statement (`v_statement_reconciliation`). Hidden, the sentence comes
  back when another statement is left over or the ones left are off by more. `StatementMatchTest`.
- **A failed request is never an empty state.** Four screens used to render "No accounts yet.
  Add one" when the accounts request failed, and the dashboard turned a missing net worth into
  `$0.00`. For someone with years of statements that is the worst possible message. Every request
  sits behind `LoadState` (value / error / loading) and templates branch on all three; a bare
  array plus a boolean cannot tell "nothing here" from "could not ask".
- **A controller's refusal must go through `ApiExceptionHandler`.** Boot's default error body
  omits the exception message, so a `ResponseStatusException(422, "why")` reaches the browser as a
  bare status and the screen shows a generic fallback. The handler turns them into problem details
  with the reason in `detail`, which is the field the web reads. The first HTTP-level import test
  found every import refusal arriving wordless.
- **A CSV row is judged by its date, not its width.** A row with a date is always attempted and
  its failure reported with a line number; a narrow row with no date is footer prose. Dates are
  resolved once per file, never per row — per-row first-fit read `03/04` and `25/04` in the same
  file as different calendars without noticing. Money goes through the one parser in
  `ingest/common.py`; `84,31` is refused, not read as 8,431.
- **A running-balance column decides which end of a file is newest; dates only break a tie.**
  Comparing the first and last dates read a one-day export backwards, so a newest-first file
  stored its oldest balance as the closing balance and the same figure as the opening — no
  warning, and a statement is unique per period with nothing to delete it, so the wrong checkpoint
  was permanent. `_checkpoint_balances` walks each known balance back to a balance-before-everything
  under both orderings; the ordering where every balance agrees is the file's. When nothing
  resolves it, no balance is recorded and the file says so.
- **A PDF row's direction is decided by evidence or the row is left out, and the statement's own
  balances are the proof.** (D-26) The column, then the section heading, then a mark on the figure,
  then the running balance; when none decides, the row is a warning with its page and line, never a
  guess. The opening balance plus the rows must come to the closing balance, and the first warning
  says whether it did or by how much not. The year comes from the statement's period, never from
  today. Column positions hold within one page only. A scan is refused as a picture; there is no OCR.
  A PDF words a purchase differently from the bank's CSV, so it is for months with no other file, and
  the import counts the rows that look like ones already here. `test_pdf_reader.py` writes its own
  PDFs: no real statement is ever a fixture.
- **An order is proposed, confirmed by restating it, and bounded.** Nothing reaches a broker
  without a confirmation that echoes the draft's symbol, side, quantity and limit exactly; then the
  kill switch (`TRADING_ENABLED`, off by default) and the daily notional cap each refuse with a
  sentence. Every transition is a `trade_order_event` with an actor. The paper endpoint is the only
  broker this release knows. A fill is never a ledger row — what is owned comes from the next
  positions import. `TradingTest` and `TradingOffTest` pin the gates; the MCP `confirm_order` tool
  is marked destructive so the client asks before calling it.
- **Every distinct set of mocked beans is its own Spring context, with its own connection pool.**
  The Java suite grew past a dozen such contexts in one afternoon and the late ones failed with
  Postgres's "too many clients already", because Hikari's default ten connections each stayed
  open for the whole run. `PostgresIntegrationTest` caps each pool at four and
  `src/test/resources/spring.properties` bounds the context cache at six, so old contexts close.
  A new test class that mocks a new combination costs a context; prefer an existing combination
  where one fits.
- **A total is not tested until something compares it with an answer worked out by hand.** (D-23)
  Every suite was green while a checking balance ignored the $8,000 it started with and card
  payments counted as spending, because each test looked at one rule. `e2e/family.spec.ts` runs six
  months of a made-up family through the real parsers and database against known totals. Change its
  figures only when the family's own arithmetic changes.
- **A balance is the newest checkpoint plus what came after, never a sum from zero.** (D-23) A
  checkpoint is a statement or a balance a person stated. `v_account_balance` is the only place this
  is computed.
- **Past net worth is worked out from the ledger, and an account is unknown before its data begins,
  never zero.** A balance on a past day is the checkpoint before it plus the rows since, or the
  first one after it with the rows between taken off. An investment account on or after a positions
  file is the newest file on or before the day, at the file's own values and never at a quote.
  Before its first file it is the shares that file lists, walked back through its trade history, at
  each day's unadjusted closing price, with its cash walked back the same way; it is known only as
  far back as that adds up. A closed market uses the last close before it. One exception: a security
  that every price source says it does not carry is priced by what its own history paid for a share,
  held at the last of those prices until the next one, and a note names it and says how many days it was
  priced on. A security any source carries never is, and "could not ask" is not "does not carry". But a
  market day such a source skipped is priced by the account's own history if it traded that day, or else
  held at the close before when the same source has the market days on both sides and no split is near; a
  note names the days (`HoldingsHistoryTest.oneDaySkipped`, `aSkippedDayItTradedOn`). A
  stated balance is compared with what the account held that day; more than a dollar apart is said with
  both figures and moves nothing. Otherwise a day the market was open
  and nobody had a price, two such days running, a split only one side knows of, a row nobody could read, or more shares
  than it held stops the walk there, and the account says why. The daily snapshots knew only the
  days the app was running, and drew two points. The net worth line starts on the first day every
  account is known and says which starts last; the investments line has only the accounts that go
  back before their first file, and names the ones it leaves out. An account taken as zero until its
  file begins is a jump that nobody earned. `v_account_known_since` says from when,
  `HoldingsWalkService` takes an investment account further back, and `NetWorthHistoryService` is
  the only place the figures are put together; today's equals the headline. Before the day somebody
  said it opened (`account.opened_on`) an account is not unknown, it is not there: no line waits for it
  and none says it leaves it out. From that day to its first record it is nothing only when the records,
  walked back to their start, come to nothing. A first statement that opens with $300 says otherwise;
  then those days stay unknown and a note says why. Its first money is said to be that, never a gain.
  `NetWorthHistoryTest`, `HoldingsHistoryTest`. A fourth line, what is known, adds up the accounts known each day, starts with
  the first that is owned, and names and marks each one from the day it is counted; its arrival is never called a
  gain. That day is where its records begin, not when it was opened, unless somebody has said when that
  was, and the screen says so and never
  says "join". A debt somebody has tied to what it is secured by (V37) comes in with it, once, with
  their net, on the first day all of them are known; if one of them never is, the others stay out and
  a note says why and by how much. Nothing guesses the tie.
- **A line with only debts in it is not net worth.** The line of what is known begins on the first day
  something owned is in it. The days before, when only debts are on record, are in `known.debtOnly`.
  One sentence under the graph says so, and a fold draws them as "What was owed". They are never called
  net worth, because nobody knows what was owned then. With only debts ever on record there is no line,
  and the net worth line has none either. An account that says when it opened is something owned from
  that day, as nothing. `NetWorthHistoryTest.onlyADebtAtFirst`, `onlyDebtsEver`, `onlyADebtUntilOneOpened`.
- **The Dashboard is three figures, net worth over time, what needs a look beside where the money went,
  then folds.** How far back the net worth graph goes only chooses which days are drawn, never what is
  in a line. It is drawn from the figure nearest the day asked for, and a range that goes back past the
  line says so under it. The choice is kept for the tab. `dashboard.spec.ts`.
- **Property is beside the line of what is known, never in it.** A house has a value on the
  few days somebody stated one, so in a line over time it can only be a wall. Every `property`
  account and every debt tied to one is in `known.apart` with today's balance and the day it was
  stated, and one sentence under the graph says so. Each is drawn beneath it from the day it is known,
  the value in steps and the debt as a line, with their net from when both are. "No past to draw" is
  said only of an account with one stated figure and no rows. The line's last point plus what is apart is the
  headline. A debt tied to nothing stays in the line. The net worth line and the headline have
  everything, as before. `NetWorthHistoryTest.propertyIsApart`, `apartHasAPast`.
- **A history's shares are kept beside the ledger, never in it.** (V26) `security_movement` has what
  each row of a brokerage history did to shares and to cash. A split is a movement and never a
  transaction. Shares and cash move opposite ways in a trade; when both move the same way no cash
  moved, and the dollar figure is only what the file thinks the shares are worth. The same file
  again adds each movement once and changes nothing in the ledger. The price a history states is kept on
  its movement (V42), never in `daily_close`, which is only for what a price source said. A share count of
  0 whose dollars are no more than rounding hides moved nothing the file can show: it is left out, counted
  in one sentence, and drops the unreadable row an earlier import kept for it. An empty count is still a
  hole. A fee taken in shares too few to show is not a fee paid in cash. A row's shares and cash are part of its
  identity, so when a file is read again and reads a row another way, the old reading is taken out and said;
  otherwise both are counted. `MovementImportTest.roundedToZero`, `readAnotherWayBefore`, `test_share_history.py`.
- **One account's money comes from one file, and its shares may come from another.** A history of shares
  imported as shares only adds movements and never a transaction. Its dollars are compared with the
  ledger month by month, and a month that differs is named with both figures as a warning. Two or three
  months running whose differences come to nothing are money dated across a month's end, counted and
  not named, and a ledger is said to lack dividends or fees only when no month agrees just with them
  counted. The same kind of file without shares only is refused when the account already has other
  money for those days, because two files word one contribution differently and it would be counted twice.
  `MovementImportTest`, `test_share_history.py`.
- **Past closing prices are filled in a few at a time, never by the request that draws the graph.**
  `CloseHistoryService` runs with a quote refresh and shares the second source's hourly allowance
  with `PriceLookupService`. "Not carried", "nothing in those dates", "could not ask" and a day
  missing from an answer are four different things, and only the first two are settled.
- **What a history calls a security is matched by being told, and checked before it is used.** (V27) A
  plan names its funds in words and a merger lists a CUSIP. Nothing suggests what one is, not even
  when a holding's name is nearly the same. Somebody says it (`security_name_match`, with who and
  when), and `SecurityNameService` holds it against what the history's own rows paid for a share on
  each day, or, for an exchange with no price in it, against the shares the account held. Prices
  that disagree refuse it; prices not in yet leave it `waiting`, and a waiting match moves no figure.
  Every price refresh checks again, and a dropped one says why. `SecurityNameTest`.
  A fund's earlier ticker is said and checked the same way (V43), one step only: the walk takes both as one
  holding, a note says so, and the rows keep the ticker their file gave. Share-moving rows for the old one
  more than 7 days after the first for the new one are two holdings, and refuse it.
  `SecurityNameTest.twoHoldings`, `HoldingsHistoryTest.anEarlierTicker`.
- **Crypto closes every day, at the hour its source says.** Its days are calendar days and never the
  exchange's. Alpaca does not document when its daily bar begins, so the hour is read from the bar,
  kept in `daily_close.closes_at`, and said under the graph.
- **Household money put into a business is a record, never a debt.** (D-24) Allen's decision, with no
  formation date and no tax mapping. Do not word it as owed or reopen it.
- **A suggestion is applied at 0.90, waits below it, and every decision resolves it.** (D-22)
  `CategorizationService` runs the person's history first and the rules second; `applied` is a
  resolution of its own so precision can tell a machine's call from a person's. A suggestion of
  nothing is never a row; a suggestion of "transfer" follows the same bar (D-23).
  A rule naming a category the person lacks waits by name — nothing is created behind their back.
  The categorizer being down is a note on the import. `AutoCategorizationTest` pins it.
- **A giving plan takes its share from chosen money in, never from "all income".** (D-25) The base is
  the categories the person picked, net, in every set of books: pay counts, a reimbursement does
  not, and what a business pays its owners is a credit in an expense category of that business's
  books. Transfers are never in it, so invested money is not counted while it stays invested. When
  the plan says so (V23), money taken OUT of the household's investments joins it: only the gain
  from an ordinary account, by the account's own proportion in the nearest positions, and all of
  it from a retirement account, wherever the money went. Where the gain cannot be worked out, or a
  wire's other side is unknown, the withdrawal is listed and counted apart, never taken as zero.
  Money left out on purpose is an exception (V39) with the reason a person typed: what came in under
  it is read by the same query as the base, is shown, and is in none of the figures. Each
  month's share is rounded to the cent and the total is the months added up. Short is measured to
  the end of last month. `GivingService` is the only place this is computed; `GivingTest` pins the
  table against figures worked out by hand.
- **A benefit is a fact somebody typed, and nothing is worked out from it but its cost in a year.** (V38,
  D-28) It is in no total of the ledger. Never add a field for a member, policy or account number;
  `BenefitService` refuses nine digits in a row in any text. A benefit with no cost on record is left out
  of the yearly total and counted, never taken as zero. One that has not started is "starting later" and
  is always mentioned: next year's plans are written down before next year. The screen opens on those three:
  the cost, how many are in effect, and how many start later. `BenefitTest`, `benefits.spec.ts`.
- **Books held for someone else are in no total that speaks for the household.** (V22) Money given
  to the children is tracked in books of kind `held`. Those books keep their own row everywhere,
  and the net worth total, the combined month, "all books" in the year and over time, targets,
  cash flow and giving all leave them out. Net worth names the amount kept apart
  (`held_for_others`) so it is never quietly missing. A new "all books" figure must make the same
  choice on purpose. `HeldBooksTest`.
- **Setting a row aside is not deciding it.** A row waiting for a category that nobody can answer
  yet can be set aside with a note (V19). It stays uncategorized in every total, because that is
  what it is; it only moves to the end of the queue and is counted apart, so a number that has not
  moved in a month cannot hide what arrived yesterday. Categorizing it or calling it a transfer
  ends it and keeps the note. `SetAsideTest`.
- **Files are fetched by asking, and the app writes the request.** No aggregator is connected, by
  Allen's choice. `RefreshService` is the only place the request for a browser assistant is
  written. Its rules are fixed text and one of them cost a day: it never says to sign out, because
  signing back in needs a code sent to someone else's phone. An account is judged by when
  something was last brought in, not by its newest transaction, or a quiet savings account is
  stale for ever. `RefreshTest` pins the sentences and the prompt.
- **A split is a carve-out, and only sums by category read it.** (V20) The row keeps its category
  and the parts take stated amounts to others, leaving something behind. So a split row is
  categorized everywhere that asks, and a balance still reads the one bank row. A part may sit in another set of books (V21). Anything that sums
  **by category or by set of books** reads `v_transaction_line`, never `v_transaction_resolved`: the first would put
  a $212 store run wholly under Groceries again. Anything that counts rows or sums by account
  keeps reading the resolved view (or filters `split_id IS NULL`), because the line view has one
  line per part. `SplitTest` works
  a month by hand.
- **"Where it went" is one figure from one place.** `SpendingController` over `v_spending_line` is the
  only source of the spending donut on the Dashboard, Transactions, an account, the Year and for a month on the Budget screen:
  transfers are out, a refund comes off its own category, a split goes to its parts, and books held for
  someone else are left out unless their account or their books are what is named. `SpendingDonut` says
  what goes in it and `Donut` draws it. A category that came to nothing or
  less is listed under the chart and never a slice. The table beside the chart is its legend, and a
  category keeps its colour by its all-time place, not by its size in the month being looked at.
  `SpendingByCategoryTest` works a month by hand.
- **A starting budget is proposed, never set.** `BudgetProposalService` averages full months only, says
  how many it had, and leaves blank what has no spending or already has a target. Nothing is a target
  until a person saves it, and then all are saved or none. Categories with nothing spent in the chosen
  books and no target there are folded under their count.
- **The investments as a whole are worked out in one place, at the positions files' own values.** (V46)
  `PortfolioService` puts together the newest file of every open `brokerage` and `retirement` account, by
  security, and says which days the files are from. A quote is in none of it. Books held for someone else are
  in none of the figures and their amount is named apart; an account with no file is named too. No file at all
  is `total: null` and a sentence, never $0.00. What a holding is, is never guessed (`v_investment_holding`):
  a person says it (`security.type_said_by`, with when), or the price source's own name for it has "Common
  Stock" or the word ETF in it, and the person outranks the source. The rest are "not known", are never taken
  for a company, and are counted in one sentence. `SymbolProfileService.fillNames` asks for a few names with
  each scheduled refresh. Only taxable holdings are compared with their cost, one with no cost is counted and
  never taken as zero, and one that had shares added in any household account in the 30 days before today says
  so with the date. Those are facts: nothing says to sell. A company over 10.0% of the whole is a low item in
  Needs a look and over 25.0% a medium one, by the share as the screen writes it; hidden, it comes back when it
  has grown by more than 2.0 points or passed 25.0%, and not because a newer file came in. `PortfolioTest`,
  `DigestTest.concentration`, `investments.spec.ts`, `e2e/investments.spec.ts`.
- **The investments are held beside the same money put into SPY on the same days, and only money that crossed an
  account's edge is money put in.** (V56, D-19) `PerformanceService` is the only place it is worked out. An
  account's value comes from the walk and the positions files as everywhere else, never from a quote, and its
  value on its first day counts as put in that day. `AccountEdge` says by the file's own words which rows
  crossed: contributions, deposits, transfers, withdrawals and what was paid straight out. A trade, a dividend,
  interest, a tax held back and a fee are how the account did. A row it cannot tell is counted in a sentence.
  From the first file on, both sides stand still between files. A file that holds more than its history explains is not
  taken as growth: the account is counted up to the file before it, with the dollars said. SPY's dividends are
  in `index_dividend`, never in `daily_close`, and the list is good only for the stretch in which every quarter
  has one, because a list with a hole makes the index look worse. Opening the screen leaves a request; a price
  refresh fills it. Until then there is a sentence and no figure. An account not known for a period is left out by
  name, and books held for someone else have rows apart, with the reason on the row when one cannot be measured yet.
  The household is one pool of money: an account that took out more than its own money in SPY had come to took it
  from the rest, and only the pool itself running out is said of the household. An account with under $1.00 in it and
  no money moved is counted and not listed. Periods that come to the same days are shown once, with both names. A rate takes the timing of the money into account and
  is never stretched to a year from less than one. A holding is compared only when every share is traced to
  what was paid; the rest are named with why. Ours is blue, SPY is grey, and ahead or behind has no colour.
  `PerformanceTest` works it by hand; `AccountEdgeTest`, `IndexTrackTest`, `performance-card.spec.ts`,
  `e2e/investments.spec.ts`.
- **A yearly target is an allowance for the calendar year, and no month is judged by it.**
  `v_spend_vs_target` leaves its monthly columns empty and fills the `year_` ones: spent since January 1
  to the end of the shown month, months before the target began included, against the yearly amount in
  effect for that month. A new reader uses those or says nothing; it never divides by twelve. The
  proposal suggests one for what was bought in fewer than half of at least 6 counted months, and says
  why. Over it is amber. `ReportingViewsTest` works two years by hand.
- **A fund is a yearly target that carries what was not spent, and it is a plan, never an account.** (V44)
  `target.carries_forward`, off unless somebody sets it, and only on a yearly target for spending.
  `v_fund_month` is the only place its figures are worked out: carried in, plus the year's amount, less
  what was spent. No money moves and no balance reads it. A fund is a run of such targets, each starting
  the day the last one ended; a gap, or one that does not carry, ends it, and the next starts from
  nothing. Its first year is the calendar year it starts in, whole, as for any yearly target, and
  nothing earlier counts. `year_remaining` has what was carried in, so "over" is the fund's answer. A
  new yearly amount that does not say keeps it going. Overdrawn is amber and comes off the next year.
  The plan counts the yearly amount and never what was carried in. `ReportingViewsTest`,
  `SpendingByCategoryTest`, `BudgetPlanTest`, `budget.spec.ts`.
- **A target typed on a category's row is for the whole of this month, and always takes.**
  `TargetService` is the one place that works it out: one from an earlier month ends on the 1st and is
  kept, one that started this month is replaced, one set for a later month still starts then. An empty
  box ends it. A finished month's target is only read. The form and the bulk save refuse an overlap by
  date with a target that has begun. `SpendingByCategoryTest`, `budget.spec.ts`.
- **A target that has not begun has no history, so it is replaced or removed.** Setting one for the same
  category, books and start day replaces it, and its note stays unless a new one is given;
  `DELETE /targets/{id}` removes it, and gives the one before it back the time it was cut short by. With
  nothing in effect the category's row edits the later one on its own day; with both, a second button
  does. One that has begun, today's included, is refused in words. A first budget starts today or on the
  1st of next month, and says the day. `SpendingByCategoryTest`, `budget.spec.ts`,
  `start-budget.spec.ts`.
- **Whether the plan adds up is worked out in one place, and says what its income is.**
  `BudgetPlanService` takes the targets in effect on one day, a year of each (52 weeks, 12 months, 4
  quarters), against the income targets, or what came in over the last 12 full months when there are
  none. It says which, and never adds the two. What was spent with no target is named beside the
  answer. No target is no plan, never "everything is left". With none in effect today it is the plan
  from the first day one starts, and a target not begun is never shown as in effect. `BudgetPlanTest`.
- **The Budget screen is three figures, then one table by kind of target, then folds.** A group's total
  adds only figures on its rows, and names each target it leaves out because it starts later or is set by
  another period. Before a plan begins there are no spent or left columns. A category is listed only with a
  target in these books or money there this month or in the 12 before it; the rest are under "Categories
  not listed above", where a target can still be set. A past month is the same table, read only, and the
  month under way is in no average. `budget-groups.ts`, `budget.spec.ts`.
- **The plan's donut is a year of the targets, and the server works out every slice.**
  `BudgetPlanService` gives each target for a year (`spending.categories`) and they add up to its own
  total; a fund counts what a year adds. The whole is the plan's income, and the card says which kind. When
  more is planned than comes in, or no income is known, it is the planned spending, and says so. What
  is not planned is a quiet grey slice with that name, never amber: leaving money unplanned is a choice.
  No plan is no donut. `BudgetPlanTest`, `plan-donut.spec.ts`.
- **Planned against spent goes by the target each month had, on one axis.** Every bar and line is on a
  row of `v_spend_vs_target`, and the table below it has the same figures. A month with no monthly target is
  an outline of all its spending, and a sentence says from when there is a plan. A yearly target is never
  divided: its months have a chart of their own, the year so far against what there was for the year, with
  what a fund carried in. `SpendingByCategoryTest.replacedInTheThirdMonth`, `budget.spec.ts`.
- **Each kind of target has its colour on the Budget screen** (`--budget-monthly`, `--budget-yearly`,
  `--budget-funds`, and blue for income), on its heading and its bars. Over is still amber, whatever the
  kind. A new colour is checked with the others on both cards before it is used.
- **The Dashboard is three figures, then three things, then folds.** Net worth with what is kept apart, the
  month so far beside the household's monthly targets, and how many things need a look. Under them what
  needs a look, where the month's money went, and net worth over time. Statements that do not match,
  accounts and reminders are folded, and a fold opens itself when it has a failure to say. The month is the
  donut's own total from `SpendingController`. The budget there is only what is over or nearly used (nine
  tenths gone and some left), as figures and a bar, and one line counts the rest. How far over is said by
  `DigestService` in Needs a look and by nothing else on the screen. Low items beside worse ones, and three
  or more notes under a graph, fold under their count. One line under the figures has the first
  words of the newest unread brief or notification and leads to the Briefs page; with none unread it is not
  there. Each card has its own request and says its own failure; there is no banner for all of them. `dashboard.spec.ts`, `needs-a-look.spec.ts`,
  `e2e/dashboard.spec.ts`.
- **Cash flow is three figures, then what looks wrong, then what is coming, then the list in a fold.** What
  is expected in and out comes from the report's own totals, and the weeks under them are its expected
  rows added up, so they come to the same. A series is on the screen once: what is missing is under
  Looks wrong, first, with the server's sentence, and is not in the list until it is hidden there. What a
  week holds is said when it is pointed at, never listed again. `Series.missing` in `RecurringService` has
  the sentence, the key and whether it is hidden, and `DigestService` says the same one. An answer that
  is not taken is a line at the top, and the figures stay. When the expected charges come to more than the
  cash, `RecurringService` says it with each figure (`shortfall`); the web words nothing about money. `CashflowTest`, `cashflow.spec.ts`,
  `coming-weeks.spec.ts`, `e2e/cashflow.spec.ts`.
- **A row of the ledger has its category and one menu.** Sorting is the daily job, so the category is changed
  on the row; whose books it is in shows only when they are not the account's. Everything else is in the
  menu, by name. The keyboard goes into the editor a choice opens, and back to the row after it, or to
  the row that took its place; that needs the rows tracked by id. The donut stays above the rows, and what
  was deleted is a fold. A part of a split is said to be unfinished only once its field was left or a save
  was tried.
  `transactions.spec.ts`, `e2e/transactions.spec.ts`.
- **Money out is not red, and neither is a debt, on any screen.** A debit and a balance that is owed have their
  minus and the colour of the text. Money in is green, and red is for a failure. `toneClass` in `money.ts` is
  the only place a figure gets a colour. A tile is blue for money held and orange for money out or owed.
- **A year is compared like for like, or in words.** The Year's three figures are the year's own.
  `compareYears` holds only its finished months against the same ones of the year before, says which, and says
  when there is nothing to compare with. The months under the donut are Money over time's and add up to
  the figures above. A year with nothing on record is a sentence, never $0.00. The picker has the years on
  record in the chosen books. `compare-years.spec.ts` works
  it by hand; `reports.spec.ts`, `e2e/year.spec.ts`.
- **Accounts are grouped by kind, and a total never mixes whose money it is.** Books held for someone else are
  each a group of their own, after the rest and in none of the figures above them. When the sets of books did
  not load there are no totals. Net worth is the server's, and owned less owed must come to it. A row has one
  menu. `account-groups.spec.ts`, `e2e/accounts.spec.ts`.
- **An account's page opens on its balance and why, then its main thing.** For one that is spent from, that is
  where it went and its rows; for an investment account, what it holds; for the rest, its balance over time.
  Months, balances on record, files, earlier numbers, quiet stretches and what its history calls things are
  folds, and one with a failure to say opens itself. A balance that is only ever stated, as a house's is, is
  drawn in steps from the day it was stated. The month chart ends with the last month something moved, and
  says so, because a phone opens on the newest months. `account.spec.ts`, `e2e/screens.spec.ts`.
- **Tithing opens on three figures to the end of last month.** The tithe, what was tithed, and the difference,
  from `closed` in `GivingService`, which is also what the digest's sentence uses. The month under way is one
  line under them, in the server's words. Everything paid so far counts, this month's too. `GivingTest`,
  `e2e/screens.spec.ts`.
- **A refused import stays on the screen until the next try.** It is said under the form that was refused, in
  the parser's words, never in a message that goes away. What a file brought in is three figures with its
  notes in full, and a note is amber. New files counts what is due from `RefreshService` and judges nothing.
  `import.spec.ts`, `refresh.spec.ts`.
- **Markets is what is followed, the alerts and the drafts, and Orders opens itself.** Orders is folded only
  when no draft waits, nothing failed and the broker is paper. Confirm is on the row and cancel is in its
  menu. A symbol's page is its price, what is owned by the positions file and its range, then the graph; what
  could not be asked opens its own fold. A figure whose request failed has no tile. `markets.spec.ts`,
  `orders-card.spec.ts`, `symbol.spec.ts`.
- **A rule's return is drawn over holding's, from one zero on one scale.** Neither has a colour that says good or
  bad: the rule is blue and holding is grey, and a gain that trails holding is not green. An opened result has its
  doubts, then the two returns side by side. The path of its account is drawn alone, because holding's is not
  kept, and the sentence under it says where holding ended. `strategies.spec.ts`.
- **A month under way is not a month.** Money over time marks the current month incomplete, draws
  it fainter, and leaves it out of every average: three weeks of December is not a cheap December.
  What was kept is income less spending, and a transfer is neither, so money moved to savings or a
  brokerage counts as kept. The averages are the figures at the top, with a line that says which months they are
  of. `MoneyMonths` draws the months and lists them, there and on the Year. `OverTimeTest` works two full months and a part of one by hand.
- **Recurring charges are found, with their evidence, never declared.** (D-21) `RecurringService`
  groups by a normalized merchant and direction and calls three steady occurrences a series; a
  series always shows how many times, the typical amount and the last date, and a status in words.
  It is arithmetic over the ledger and lives in the API, not the AI service. An exact same-day
  duplicate never reaches the ledger (the dedupe rule refuses it), so the duplicate check looks at
  the next two days. A charge missed once is "missing" and
  is news; missed twice running it has "ended" and leaves the list and every forecast. A payee
  with three or more same-price pairs bills that way and is not flagged, and "needs a look" drops
  an anomaly after 30 days: all three were burying the one line that mattered. `CashflowTest` pins
  the sentences.
- **What needs a look is one list, read by three things.** (D-20) `DigestService.compose` is the
  only place the "needs a look" sentences are made; the dashboard card, the MCP tool and the briefs
  all call it, so a new kind of item is added once and they can never disagree. Items are
  sentences with the number in them and a link. A run is recorded whether or not it was delivered.
  `DigestTest` pins the sentences.
- **A brief says what changed since the one before it, and `BriefService` is the only place one is made.**
  (V47, D-20) Up to three a day, each once, at times a person sets. A move is of a share the household
  holds or watches: 2.0% or more is named with its price and when, the rest are counted, and a price the
  brief before could have had is not said again. Never what a holding is worth at a quote. An item is new
  when its key was not in the last brief (`digest_run.item_keys`). One with nothing new is kept and not
  sent, and a day of small moves is nothing new. A brief no channel took is not the one the next is
  measured from (`told`). At most 12 lines, and what is left out is counted. Price alerts past the day's
  cap are `held` for the next brief, which is not a failure and is never counted as one; with no brief on,
  none is held. The channel is a setting: `ChannelNotifier` sends to each that is set up, one that fails
  does not stop another, and a channel's address is never logged or in an answer. `BriefTest` works the
  days by hand on its own clock; `SlackNotifierTest` posts to a real server.
- **A brief is kept in the app and read on the Briefs page, whether or not a channel took it.** (V54, D-20)
  `v_brief_feed`, read by `BriefFeedService`, is the only place the feed is made: every brief, every price
  alert that fired and every unusual move said on its own, newest first, with how many there are in all. The
  page, the mark in the navigation and the Dashboard's line all read it. One is unread until a person opens it
  or presses "Mark all read", which stops at the newest one on their screen; opening the page reads nothing. A
  brief with nothing new is never unread, and those are folded under their count. No channel is `no_channel`,
  said as "Kept here", and is not a failure: never red or amber, and not under Needs a look. An unusual move
  is kept this way too (V55), still once a share a day, and the day's cap neither stops nor counts it. A tab left alone
  for 12 hours stops asking for the count, or it would keep its session alive. `BriefFeedTest`,
  `BriefReadMigrationTest`, `briefs.spec.ts`, `e2e/briefs.spec.ts`.
- **Hidden means hidden while it is the same finding.** (V29) An item's key is its kind and its
  subject, never its sentence. `HiddenFindings.covers` is the one rule: a new fact, a higher severity,
  or worse by more than its slack brings it back. `DigestService` says per kind what those are, so a
  new kind of item must say it too. Hiding again or bringing back ends a row and never deletes it.
- **A series said to be ending is never missing once it has run out.** (V29) It is forecast for what is
  still expected and then "ended as expected". One missed with another still to come is news, and one
  that comes after its end is forecast as usual again. `CashflowTest` works it by hand.
- **A backtest is a claim, and a strategy proposes.** (D-19) The backtester fills on the next
  bar's open, charges slippage and commission, sizes in whole shares, computes buy and hold over
  the same bars with the same costs, holds the last part of the period out of sample, and returns
  warnings a person is meant to read first — fake bars, too few trades, buy-and-hold won,
  in-sample beat out-of-sample, what trading within one day asks of an account (intraday margin since
  FINRA's rule of June 4, 2026; Alpaca has been on it since that day, and another broker may keep the old
  $25,000 rule until October 20, 2027, so the warning says to ask that one). Never show a strategy's return without the buy-and-hold return beside it. A live strategy turns a signal into a *draft*
  through the order pipeline and tells the person; it never confirms, sends or fills. The one
  thing found while building: an intraday exit signalled on a session's last bar filled the next
  morning under the next-open rule, so the opening-range breakout exits on the second-to-last bar.
  `test_backtest.py`, `test_strategies.py` and `StrategyTest` pin it.
- **"N of M beat buying and holding" counts questions, and is said to be a claim.** M is the questions put
  to more than one symbol or run as one portfolio. N is those whose rule returned more than holding on at
  least half their symbols, or whose portfolio returned more than its whole list held equally: the whole
  period, after costs. No number expected by luck is given, because the tests share symbols and years.
  One that beat holding is "a lead worth testing further", never a win, and leads that are one rule with
  other settings over the same days are said to be closer to one finding. Blue is the rule and grey is
  holding, and a return is never green.
  What a word means is in `strategy-words.ts`, for the tooltip and the fold alike.
- **The Dashboard's donut can cover another period, and nothing beside it does.** The headline tile and
  "Against the budget" are about the month under way, so the budget is taken away, with a link to it, when
  another period is shown. An empty past period is "no spending is on record", never "nothing was spent".
  The choice is kept in the tab only. `spending-period.ts`.
- **What has been tested is counted over every run, never read from a page of them.** (D-19) One
  question put to fifty symbols is fifty runs, so a list capped at 50 can hold a single question: with
  151 runs kept, two thirds of what had been tried was missing from it and nothing said so.
  `v_backtest_question` (V28) has one row per question with no limit, a symbol counts once by its
  newest run, and the screen, the studies card and the MCP `tested_so_far` tool all read it. "Nothing
  beat holding" is said only when that is true of every question put to more than one symbol.
  `BacktestQuestionTest` works the counts and medians by hand.
- **An event study is a claim with a count, measured from a close somebody could have had.** (V49, D-19)
  `EventStudyService` is the only place it is worked out, from `daily_close` only, against SPY over the same
  sessions. Day 0 is the first session whose close came after the event was public, and a time nobody knows
  is taken as after the close. The figures from the close of day 0 lead; those from the close before it
  have the move the news made. An event without a close it needs, or with a split inside its days, is left
  out of that horizon, counted and named, never zero. History that is missing is asked for with a
  `close_request`, never fetched. The cautions come before the figures, under 30 events is "too few to say",
  and t is "could easily be chance" or "unlikely to be chance alone", never "significant". A list of events
  is saved whole or not at all. A kept study outlives its set, is in its own list, and is never counted
  among the backtests. A brief quotes one only with 30 events counted at 5 sessions. Results days are
  also shown in two, by whether the share did better or worse than SPY from the close before the news to the
  close of day 0: a group is named by that fact and never as good or bad news, has its own count, and adds to
  the averages the cautions count. A set about the market itself has only SPY in it, and is measured against
  SPY's average over every stretch as long in the same dates. `EventStudyTest` works it by hand;
  `event-studies.spec.ts`.
- **The watch of insider filings keeps a record, and nothing may come of it.** (V57, M13l) No order, draft, alert,
  brief or item under Needs a look reads it. `InsiderWatchService` is the only writer, in the regular session only:
  the SEC's list every 2 to 3 seconds and one request for each new filing, at the pace `SecFilings` shares with every
  other reader of the SEC. A refusal is an hour with nothing sent, kept with its time and obeyed after a restart. A
  filing is kept once. Its seconds count only when it was accepted in the session and the list had been read within
  10 seconds before, or they would measure this app and not the SEC. What is a purchase worth recording is
  `InsiderPurchaseRules` alone, fixed before the first one; changing a rule after seeing what came of it makes the
  record worthless. A price not had says why and is never zero, and a moment that was missed is not asked for later. No person's name is
  kept. The cautions come first, no average under 30 cases, and never the share's move without SPY's. It is off in
  every test and in the e2e stack. `InsiderWatchTest`, `InsiderPurchaseRulesTest`, `test_insider.py`,
  `insider-watch-card.spec.ts`.
- **An idea is kept as it was written, and is scored whether or not anyone acted on it.** (V52, D-19) The
  database refuses an edit: a change of mind is a new idea by the same author, and the old one is still
  scored. So is one that was withdrawn. The person's ideas and the AI's are never added together, and the
  AI's say whose they are and what it had read wherever they are shown. `NotebookService` is the only place
  one is measured, from the price kept when it was written, or from the first close after when there was
  none, and never without SPY over the same days. A split inside the days is written as not measured; a
  close not in yet waits and says so. Neither is zero. Without a symbol, a direction and a horizon it is
  "not scoreable". Under 10 finished ideas is "too few to say", and no rate is given, for a split of them
  either. An idea makes no order: one that exists is linked, by the person. `NotebookTest`,
  `notebook.spec.ts`.
- **A purchase is asked about once, and nobody has to answer.** (V52) `v_purchase` is the only place that
  says what a purchase is: shares bought with cash, in a history or in an order filled here, and never an
  exchange inside a plan, a reinvested dividend, a coin or an option. The same one in both is asked about once. One from the last 90 days with no
  reason is on the Notebook page and in one line of one brief a day, last. It is never why a brief goes out
  and never under Needs a look. Older ones are only counted. No sale is asked about. `JournalTest`.
- **A study may trade at a close only if it did not read that close to decide, and its tests must catch
  a rule that peeks.** `test_study_daily.py` replaces every price after a day and requires the decisions
  up to it to stand. A portfolio rule is judged against the whole list held equally, is kept as one run
  under SPY, and takes no list of symbols. One that trades its own funds takes no list either, says what it
  holds and what it is judged against (`held`, `against`), and its drop is said beside its return.
  `test_study_allocation.py`.
- **A price is not money.** Quotes (M7) have no direction, never enter the ledger, and never change
  a balance. A holding at its latest quote is shown beside its snapshot value, labelled as a
  moment; `v_account_balance` and net worth use the snapshot only. A quote from the `fake`
  provider says so on every row. An alert on a symbol implies quoting that symbol: the first
  refresh asked only for watched and held symbols, and an alert on anything else could never fire.
  `MarketTest` pins all of it.
- **A share shows its official close once the day is over, and an alert never reads it.** (V45) From 8:16 pm
  in New York until the next session's first trade, `v_latest_quote` gives the close from the consolidated
  feed, labelled "close of" its day, with the move from the close before it. During the session, and until
  the close is had, it is the last trade with its time. `OfficialCloseService` asks for all the shares in one
  go, once a day, and again in an hour for what did not come; it never spends the second source. The close
  is kept in `official_close`, never in `quote`, which alerts and orders read, and never in `daily_close`,
  whose IEX prices value past days. `MarketTest`, `test_official.py`.
- **A share is named beside its ticker, once a message, and no name is ever guessed.** `SymbolNames` is the only
  place a name is made fit to show and the only one that puts it into a sentence. It is the price source's own,
  or else the positions file's, less what kind of share it is ("Class A Common Stock") and a last "Inc."; with
  neither the ticker stands alone. In a brief the first line that is really in it, after the cut to 12, has the
  name. An item's key never has it, so a name that comes in makes nothing new. What is kept is never rewritten:
  the feed says what the shares a text has by ticker only are called (`names`), found as whole words among what
  was ever held, watched, alerted on or ordered, and never from capital letters. Only the items about shares are
  read for tickers in a new brief, because the rest quote payees and what a person typed. Nothing is fetched to
  draw a page: `SymbolProfileService.fillNames` asks for what is watched or alerted on too. A name is outside
  text, bound as text. `SymbolNamesTest`, `BriefTest.namedOnce`, `sameItemWithAName`,
  `BriefFeedTest.namesForAnOldOne`, `briefs.spec.ts`, `e2e/briefs.spec.ts`.
- **A filing is said once, and nothing is said of it that the SEC's list does not say.** (V48) `FilingService`
  asks about what is held or watched and is a company or not known to be anything, a few with each price
  refresh; opening a page asks nobody. What was filed before a share was first asked about is history and never
  news. A Form 4 is an "insider filing", counted, with no word about buying or selling. A form with no plain
  name is counted and is no reason to send a brief. Bankruptcy, a material impairment and earlier statements
  that cannot be relied on (8-K items 1.03, 2.06, 4.02) need a look for 30 days, and one that was hidden never
  comes back. Results days back to 2016 are kept apart (V53): a study leaves a request, `ResultsHistoryService`
  reads a few after the ordinary look, and only a study reads `results_filing`, so none of it is ever news.
  The SEC is sent the contact in `SEC_CONTACT_EMAIL` and a company's number, nothing with the
  setting blank, and no test ever asks it. An unusual move is `UnusualMoveService`'s alone: larger than 97.5%
  of the share's own days, from at least 120 closes, never a fixed percent and never across a split nobody has
  spoken of. Sent on its own, it is inside the one daily cap (`Interruptions`). A coming dividend is dollars a
  share, never what the holding would get. `FilingsTest`, `UnusualMoveTest`, `test_filings.py`.
- **Options are watched, never traded, and every sentence about them is a fact with its figures.** (V50)
  `OptionWatchService` is the only place one is made: never "bullish", never that somebody is betting, never a
  company's results day, which the app does not know. A share is read once a session, when `OfficialCloseService`
  has its close and before the next session opens, because after that the service's figures are the next
  day's. A contract's daily bar is of the last day it traded: only one of the session's own day is its volume.
  Only the `indicative` feed is asked for, and the screen, the brief and the MCP tool each say it is estimated.
  Unusual is more than on 95% of the share's own earlier sessions, from at least 20, and one of which only a
  part was read is never ranked. A single contract is named at 500 traded and five times what was open; two at
  most in a brief, and none is a reason to send one. Asked about: what is watched, and what is held and known
  to be a company. `OptionWatchTest`, `test_options.py`, `symbol.spec.ts`.
- **"Could not ask" is never "does not have it".** Mutual funds come from a second price source, a
  free plan with an hourly limit. A clean no from both sources backs a symbol off for days and the
  holding says nobody prices it; a refusal, a timeout or an unreadable answer is a warning and is
  tried again in an hour. Mix the two and one bad afternoon marks every fund unpriceable. Who
  answered is kept in `price_lookup` (V25) by `PriceLookupService`, never in the AI service. A
  daily close has a `close_date`, and is always shown as "close of" that day.
- **A symbol's page draws what is kept and asks for the rest to be fetched later.** (V33)
  `/markets/{symbol}` has nine parts, each with its own request and its own failure. Opening it never
  fetches a price history: it leaves a `close_request` that `CloseHistoryService` fills in after what
  the accounts need. The symbol is a query parameter in the API, because a crypto pair has a slash and
  an encoded one in a path is refused. "The plan does not cover it" (`not_in_plan`) joins "not
  carried", "nothing in those dates" and "could not ask" as an answer of its own, and what the free
  plan never gives is a sentence on the page. Closes are drawn in today's shares; a trade keeps the
  shares and price of its day. `SymbolPageTest`.
- **What the parser says reaches the person.** Row warnings ("line 3: 'nope' cannot be read as a
  date …") and the 422 verdicts ("The columns of this CSV are not ones that can be read here …") were counted into a log line and replaced
  with one fixed sentence, so an import that lost rows looked identical to one that did not, and
  the one HTTP test claiming otherwise mocked the sentence it asserted. Warnings live on
  `import_batch.warnings` and on `ImportResult`; a parser's 422 `detail` is the
  `AiServiceException` message. `AiServiceClientTest` drives a real HTTP server, not a mock.
- **Merchant rules live in `merchant_rules.json` and carry their own examples.** Every rule lists
  descriptions it must match and near-misses it must refuse, and a table test runs both. A rule
  that cannot match a real description cannot be added. Confidences are one scale across tiers;
  arbitration is by confidence alone.
- **A message a person has to read is not tested until something reads the DOM.** The setup form
  had a mismatch test that passed for weeks while the screen said nothing: it asserted the form was
  invalid and that nothing was posted, both true, while the error text was never rendered. Assert
  the text is present, and assert it is absent when it should be — the pair is what proves it.
  (The cause: a group-level validator's error never reaches `MatFormField`, which reads the
  *control's* error state. An `ErrorStateMatcher` bridges them.)
- **A second factor must add to the first.** Spring's `AbstractAuthenticationProcessingFilter`
  puts the new authentication in an *empty* context on success, so a passkey presented on a
  password session replaced the password factor instead of joining it, and the session was still
  one factor short — a different one. `FactorMergingAuthenticationManager` wraps the WebAuthn
  login filter's manager and unions the authorities for the same user. Only the browser suite's
  real ceremony could show this; `PasskeyMfaConfig` tests seed rows and never sign in twice.
- **Sign-out discards the CSRF cookie; fetch a new token before the next sign-in.** The token
  was only primed at bootstrap, so sign out then sign in without a reload was a 403 that the form
  blamed on the passphrase. `Auth.logout` re-primes, and a 403 on sign-in is reported as a stale
  page, never as bad credentials.
- **Read `TIMESTAMPTZ` as `OffsetDateTime`, never `Instant`, from a `ResultSet`.** The Postgres
  driver refuses the Instant conversion, and a row mapper that only runs when rows exist hides
  the failure until the first real row. The passkey list did exactly that.
- **Passkey settings must reach the container.** `WEBAUTHN_RP_ID`, `WEBAUTHN_ALLOWED_ORIGINS` and
  `COOKIE_SECURE` are passed through compose and set per stack; the e2e stack on 4201 needs its
  own origins or no ceremony can succeed there.
- **A section's colour says what its figures are.** The `accent-` classes in `styles.scss` put a square
  before a card's title: blue for what is owned or came in, orange for what was spent, green for what was
  kept or is held, purple for what is planned, asked for or tested, amber only while something in it needs
  a look. A card for setting something up, or with both money in and money out in it, has none.
- **What a recurring charge comes to in a month is worked out once, in the API.** `Series.perMonth` is to
  the cent and `monthlyRecurringOut` is those added up, so the chart on Cash flow, its total and the weeks
  the cash covers agree. Money in, and what is missing or has stopped, has none. `CashflowTest.perMonth`.
- **A screen is not checked until someone has looked at it on a phone.** Every suite was green
  while the phone nav showed three overlapping links of twelve, the ledger hid its amounts behind a
  sideways scroll, and money columns were left-aligned in every table (Material's cell rule
  outranks `.amount`). Corrections to Material's own views live in `styles.scss`, because a
  component-scoped rule never reaches them. A caution is amber (`--app-warn`); red is for a
  failure, and the theme's green tertiary is never used to mean "attention". A table that cannot
  fit a phone becomes a list there (the ledger) or drops its secondary columns, never a clipped
  table.
- **A file that names its account is held to it.** A statement's own last four digits are compared
  with the account chosen, and a mismatch is refused with both endings named and nothing saved. The
  import form preselects nothing: the first account in a list is not a choice anyone made. A file
  that states no number, or an account with no last four on record, imports as before. An account
  can have earlier last fours (`account_former_mask`, V41, with who and when), for a card that was
  replaced. A file that names one is accepted for the account chosen, and a warning says which number
  it named. Only a person says it, never a guess from a refusal, and one number belongs to one account,
  now or before. With no account chosen an earlier number decides nothing.
  `MultiAccountImportTest`.
- **A stretch no history file covers is said, never assumed quiet.** (V30) `history_coverage` keeps
  what each brokerage history covered, and a gap of more than 7 days between an account's files is
  named with its dates in the import result and in the investments notes. It is a caution and does
  not stop the walk. A quiet stretch inside one file is not a gap. Somebody who has seen the broker show
  nothing can say so (`quiet_stretch`, V40, with who and when): it is asked once, taken only for days
  inside a named gap with nothing on record, and undone from the account's page, which names the gap
  again. It is kept beside what the files say, never in it.
- **Crypto moves "since" a time, never "today".** (V31) A pair is written with a slash (`BTC/USD`),
  can be watched and alerted on, and its change is measured from when its last daily bar ended,
  which is read from the bar and said on the screen. Orders, strategies and studies take share
  tickers only.
- **The assistant runs on the owner's own sign-in, for the owner, on this Mac.** (D-27) It is the
  unmodified `claude`, listening on 127.0.0.1 only. A second user, or hosting it anywhere else, means an
  API key first. Never pass `--bare` (it drops the sign-in), and never pass `ANTHROPIC_API_KEY` on:
  Claude Code prefers a key whenever it finds one, and the bill comes with no sign of why. The child's
  environment is a list of what to pass, not of what to remove.
- **The assistant reads and never changes anything.** The control is the command line, not the prompt.
  Every MCP tool is named in `services/assistant`'s `tools.py` as reading, writing or withheld, and
  `test_tools.py` fails when a new one is not, so a tool added to `services/mcp` needs a line there
  too. Order tools are never given.
- **What the model writes is text.** The panel draws an answer through its own small formatter and
  ordinary bindings. Never `innerHTML`, and never a link the app's router did not make: an answer
  quotes payee names, and those come from outside.
- **An answer that did not finish says so.** A stream that ends without `done` was cut off, and is
  shown and recorded as a failure with what had arrived. "Not running", "not signed in" and "could not
  ask" are three different sentences. `AssistantTest`, `assistant-panel.spec.ts`.
- **Browser tests run on their own stack, never the dev one.** `make e2e` builds a separate compose
  project (`finances-e2e`, ports 4201/8081) with its own volume, and Playwright's defaults point
  there. The suite truncates, and a truncate against a database in use destroys real statements with
  no undo — so the separation is structural rather than a guard promising to behave.

## Commands

All from the repo root:

```bash
make doctor      # toolchain, secrets, and which stacks are running — run this first on a new shell
make up          # docker compose up: postgres + api + web + ai
make down        # tear it all down
make db          # postgres only, for running services natively
make api         # run the Spring Boot API on :8080
make web         # run the Angular dev server on :4200
make ai          # run the FastAPI service on :8000
make test        # run every test suite
make e2e         # browser tests on their own throwaway stack (4201/8081)
make e2e-down    # dispose of that stack
make mcp-token   # generate LOCAL_API_TOKEN into .env, for Claude Code (D-17)
make assistant-token  # generate ASSISTANT_TOKEN into .env, for the Ask panel (D-27)
make assistant   # run the in-app assistant on this Mac; leave it running
make backup      # dump + .env to backups/, encrypted and copied off-disk when configured
make backup-key  # generate the backup encryption key (outside the repo; copy it to a password manager)
make restore FILE=backups/x.enc    # restore into the scratch stack and verify row counts (or a .dump)
make bundle      # the whole repository as one file in backups/ — copy it to another disk

make nuke        # like clean, but also deletes the dev database volume (asks first)
make fmt         # format everything
```

## Where things live

| Concern | Path |
|---|---|
| Domain entities | `services/api/src/main/java/llc/feelingfroggy/finances/domain/` |
| REST controllers | `services/api/src/main/java/llc/feelingfroggy/finances/api/` |
| DB migrations | `services/api/src/main/resources/db/migration/` |
| Angular features | `services/web/src/app/features/` |
| Statement parsers | `services/ai/src/finances_ai/ingest/` |
| MCP tools for Claude Code | `services/mcp/src/finances_mcp/server.py` |
| Categorization | `services/ai/src/finances_ai/categorize/` |
| Investments as a whole | `PortfolioService` in the API; `services/web/src/app/features/investments/` |
| Investments beside the index | `PerformanceService` in the API; `performance-card` in the same folder |
| Benefits and insurance | `BenefitService` in the API; `services/web/src/app/features/benefits/` |
| The in-app assistant | `services/assistant/src/finances_assistant/`; the panel is `services/web/src/app/features/assistant/` |

---

## First session checklist

When Allen starts a session on this repo, the useful opening moves are:

1. Read `docs/DECISIONS.md`. **All of D-10 through D-16 were resolved on 2026-08-22** — there are no
   OPEN items left. Do not re-litigate them; several carry downstream consequences recorded in that
   file, so re-opening one means re-checking what depends on it.
2. Read `docs/DOMAIN.md` — the legacy budget model is more subtle than it looks, especially the
   credit-card handling. Confirm the parts he still wants before you migrate them.
3. Confirm milestone 1 scope in `docs/ROADMAP.md`, then build it.

Do not start writing feature code before steps 1–3.

### Carried into M1 from the decisions session

* **Reporting SQL lives in Flyway-created views** (D-11), not `@Query` strings. JPA will not
  generate the balance-sheet queries; that is expected, not a surprise.
* **CSRF protection is on** (D-12, done in M1a) — cookie token, echoed as a header by the SPA,
  pinned by `ApiFlowTest.csrfIsEnforced`. Sign-out re-primes it; see the agreement above.
* **The transaction schema must be aggregator-ready in M2** (D-14) — pending-transaction linkage
  above all, or the dedupe key double-counts pending→posted.
* **A tested restore path precedes real data** (D-16). It does not depend on the hosting choice.
