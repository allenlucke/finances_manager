# Roadmap

Milestones, not dates. Each one ends with something Allen can actually use.

## M0 — Scaffold stands up *(this commit)*
`make up` brings postgres, api, web, and ai online. Health checks pass. CI is green. Nothing does
anything useful yet, and that's fine.

**Done when:** all four containers healthy, `/actuator/health` and `/health` return OK, the Angular
app loads and shows live status from both backends.

## M1 — Budgeting core, reimagined

**Scope revised 2026-08-22.** The original wording was "do everything the 2021 app did." That is no
longer the goal: Allen's call is that the old workflow was a chore, so the domain is rebuilt rather
than ported. See `docs/DOMAIN.md` → *The rebuilt model* for what changed and why. The legacy
reporting SQL (`legacy/db/budgetBalanceSheet.sql`, `acctBalScratch.sql`) is still the reference for
*what the numbers mean* — not for how they are computed.

Split into two halves. The seam is deliberate: it front-loads the decisions that are expensive to
reverse, and gives Allen something exercisable before any UI exists.

### M1a — Schema, auth, API, reporting

1. **Flyway `V2`** — the rebuilt core: `app_user`, `ledger_entity`, `institution`, `connection`,
   `account`, `category`, `transaction`, `target`, `statement`, `import_batch`, `categorization`.
   Aggregator-ready per D-14. Credit-card double-count rule enforced by CHECK constraint.
2. **Auth** (`V3`) — Spring Security 7, session cookies + WebAuthn passkeys per D-12. CSRF back on.
3. **REST + JPA** — accounts, categories, targets, transactions.
4. **Manual transaction entry** — so the system is usable before M2's import exists.
5. **Reporting as Flyway-created SQL views** per D-11 — spend vs. target by date range, account
   balances via window function (never materialized — see the `accountTracker` lesson in
   `docs/DOMAIN.md`), net position.

**Done when:** Allen can create accounts and categories, enter transactions, set targets, and pull
correct spend-vs-target and balance figures over an arbitrary date range — authenticated, tested,
and reconciling against a statement closing balance.

**Status (2026-08-24): M1a complete.** 45 Java tests green against Postgres 18 via Testcontainers.
Verified end to end over HTTP: first-run setup → login → accounts → categories → target →
transactions → balances, net worth, and spend-vs-target.

All four gaps from the first pass are closed:

* **Manual transfers write both legs**, linked by a shared `transfer_group_id`, so paying a card
  reduces what the card says you owe. Deleting either leg removes both — half a transfer would make
  money appear to leave one account without arriving anywhere. Import stays single-sided, because
  there each statement supplies its own leg.
* **Passkeys are a self-enforcing second factor.** No configuration flag: the requirement is
  derived from whether a credential is registered. No passkey → password alone (which it must be,
  since enrolling the first one requires being signed in); a passkey registered → both factors, at
  once, on the existing session. Removing the last passkey drops back to single factor, which is
  the recovery path when every authenticator is lost.
* **Login lockout** — five failures in fifteen minutes, counted only since the last success so
  signing in clears the count, and time-based rather than sticky (a permanent lock on a single-user
  system locks out its only administrator). `login_attempt` audits successes too.
* **`/api/v1/status` is gone**, replaced by the real dashboard.

### M1b — UI

6. **Angular Material** per D-13 — dashboard, transaction list, accounts, categories and targets.

**Status (2026-08-27): built and exercised in a real browser.** Six screens on Angular Material 22,
lazily routed, 15 unit tests and 7 Playwright journeys green.

Running it for the first time found five real defects that no API test could have caught:

* **Signing in bounced you straight back to the login screen.** `login` called `auth.refresh()` and
  navigated immediately; the route guard then read the *previous* auth state, which is not
  `unknown`, so it passed the filter and redirected. The nav bar rendered over the login form.
  `refresh()` now returns an observable that completes once state has settled, and callers wait.
* **The REST API spoke Java enum names.** The UI sent `direction: "debit"` — the spelling Postgres,
  the Python service and the TypeScript client all use — and Jackson wanted `DEBIT`, so *every*
  transaction the UI created came back 400. Fixed with `@JsonValue`/`@JsonCreator` on the coded
  enums: lenient in, canonical lowercase out, which is what `CodedEnum` existed to guarantee.
* **Ticking "Transfer" did nothing.** `computed(() => control.value)` over a reactive form control
  never re-evaluates — a form control is not a signal, so there is nothing to track. Replaced with
  `toSignal(control.valueChanges)`.
* **A created category vanished into a dropdown** with nowhere to see it. The Budget screen now
  lists categories.
* **Fields flashed red "required" errors immediately after a successful save**, because
  `patchValue` leaves a control touched. Now `reset`.

Two smaller ones: over-budget progress bars rendered the same blue as under-budget (Material 3
ignores `[color]="warn"`, and the token override loses to Material's own rule — the fix has to be
global, since view encapsulation stops a component style reaching Material's inner element), and
`mat-icon` ligature text was leaking into button accessible names, so a screen reader announced
"add Add". Roboto and Material Symbols are bundled locally rather than pulled from Google Fonts,
because a VPN-only host (D-16) has no outbound internet and a CDN font would simply never load.

* **Login / first-run setup** — which one appears is decided by the API, not by a link the user has
  to find. A fresh database has no account to sign in with. Also renders a distinct
  `passkey-required` state, because sending someone back to a password form they already satisfied
  is the kind of dead end that makes people switch MFA off.
* **Dashboard** — net worth (combined and per entity), account balances, this month's spend against
  target, and a prominent warning for any statement that does not reconcile.
* **Transactions** — date-range ledger, inline recategorization, and an entry form where ticking
  "Transfer" swaps the category field for a destination account and clears the category, mirroring
  the server rule rather than letting the user hit a 422.
* **Accounts** and **Budget** — creation forms plus balances, targets in effect, and closed targets
  kept visible as budget history.

**Done when:** Allen would rather use this than a spreadsheet.

Remaining in M1b:

* **The WebAuthn ceremonies are still Spring Security's own endpoints**, linked to rather than
  driven from the SPA. Registering and presenting a passkey needs the browser
  `navigator.credentials` calls wired into an Angular service.
* ~~No passkey management screen yet~~ — built (`/security`), and as of 2026-09-05 it says when it
  could not check rather than asserting "passphrase only".
* **The review queue is unused.** `GET /api/v1/transactions/review` is implemented and indexed, but
  it stays empty until M2/M3 produce uncategorized rows, so no screen reads it yet.
* **Statements are API-only.** `v_statement_reconciliation` drives the dashboard warning, but there
  is no UI for entering a closing balance; that arrives with M2's import.
* **Initial bundle is ~540 kB**, over the default 500 kB budget, which was raised to 750 kB rather
  than silenced. The bulk is the full Material Symbols icon font for about eight icons — subsetting
  it is the obvious win if that ever matters on a LAN.

### Testing

**Browser tests (`make e2e`)** run against a live stack via Playwright, deliberately outside
`make test`: they need four containers and a real database, and a suite that silently passes when
the stack is down is worse than none. `globalSetup` waits for the API to report healthy and
truncates the database first — both learned the hard way. Without the health wait, nginx serves the
SPA while the API is still migrating and the first test fails with a 401 that reads exactly like a
credentials bug; without the truncate, a broken run leaves the test account locked out for fifteen
minutes and every later run fails the same way.

Testcontainers against **Postgres 18** — not H2. The reporting views lean on Postgres-specific SQL
(window functions, `daterange` exclusion constraints) and an in-memory stand-in will lie.

## M2 — Statement ingestion
CSV first (the legacy Django `reader_chase.py` shows the shape), then OFX/QFX, then PDF. The
`transaction` table, the `import_batch` table, idempotent re-import, and a review UI for
unmatched rows. No AI yet — deterministic parsing only.

**Done when:** Allen drops a real Chase export and a real Fidelity export in and the transactions
land correctly, twice in a row, with no duplicates.

**Status (2026-08-26): CSV and OFX/QFX complete, end to end through the real Python parser.**
Uploading the same statement twice adds nothing the second time, in both formats.

**PDF, built 2026-12-25 (D-26).** One generic reader for bank and card statements that have a text
layer, proved by the statement's own opening and closing balance. Tested only on made-up statements;
the first real ones will show which layouts it cannot read. Not read: scans, and one PDF covering
several accounts.

OFX earns its place over CSV by removing guesses rather than by parsing more rows:

* **`FITID`** — the institution's own permanent transaction id, kept as `external_id`. It survives a
  description later being cleaned up, which a hash of date/amount/description does not.
* **A period and closing balance**, which become a `statement` checkpoint. An imported OFX now
  reconciles to **zero** against the bank's own figure — the ledger proves itself instead of being
  assumed correct. This is what `v_statement_reconciliation` was built for and had nothing to check
  against until now.
* **`TRNTYPE`**, used conservatively: only `XFER` is treated as a transfer. `PAYMENT` is deliberately
  excluded because it is ambiguous without knowing the account — a card payment on a credit card,
  but usually a real bill payment on a checking account. A false positive here silently removes a
  genuine expense from the budget, which is far worse than a card payment landing in the review
  queue.

**Dependency added:** `ofxtools` 1.1.1 (actively maintained, no runtime dependencies of its own).
OFX is SGML-ish with a header block, optional closing tags and per-institution quirks — the kind of
format where a hand-rolled reader works on the sample file and fails on a real export. The trade is
strict spec validation, so a malformed file raises rather than yielding partial data; for money that
is the right failure, but it means some real-world exports may need handling.

* **The file's own row type is now used.** `looks_like_non_expense()` had been parsed and thrown
  away since M0. Chase marking a row `Payment` or `Return` is the institution stating what it is,
  which beats any regex over the description — so imported card payments are flagged as transfers
  and never counted as spending. The categorizer checks it ahead of its own patterns.
* **Import is idempotent at the database**, not by convention: the unique index on
  `(account_id, dedupe_key)` covers soft-deleted rows too, so deleting an imported row is not undone
  by re-importing.
* **A failed import leaves a record.** Found by test: the batch row was written inside the same
  transaction that applies the rows, so a rollback destroyed the evidence of the failure it was
  describing. `ImportBatchRecorder` now writes batch lifecycle in `REQUIRES_NEW` transactions.
* **The wire contract is pinned by a fixture** captured from the real Python service
  (`fixtures/parse-result-chase.json`). The Java DTOs are hand-mirrored from `finances_ai.models`,
  and a renamed field would otherwise deserialize to null and import as missing data.

### What real bank files changed (2026-08-27)

> **This repository is public.** The findings below came from real exports, so they are recorded as
> *shapes and counts* — never balances, amounts, account digits, or the names on an account. Row
> counts and ratios carry the engineering lesson and identify nobody; the figures would identify
> somebody and teach nothing. Every fixture in `services/ai/tests/` is synthesized on the same
> principle: real quirks, invented data.

Allen supplied a real Community America checking export. It parses cleanly — 40 transactions, no
warnings — but only after three fixes, and it disproved an assumption that had a test defending it.

* **Metadata above the header.** The file opens with `"Account Name : ..."`, `"Account Number : ..."`
  and `"Date Range : ..."` before the real header row. A reader that assumes row one is the header
  sees one nonsense column and rejects the file. The header is now searched for, and the lines above
  are kept — they carry the statement period, which nothing else in the file does.
* **Split debit/credit columns** instead of one signed amount, with debits *already negative*.
  Negating unconditionally would have turned every withdrawal into a deposit.
* **The closing balance is not the last row.** This export is newest-first, so the final row holds
  the *oldest* balance. Reading it as the closing balance produced a figure wrong by a full month's
  movement — and a plausible-looking one, which would have had the reconciliation view accusing a
  correct ledger of being out. The balance is now taken from the newest-dated row, whichever end of
  the file that is. (Figures deliberately not quoted: this repo is public. See the note at the top
  of this section.)
* **The merchant is in the memo.** Eight of forty rows had the description "Point Of Sale
  Withdrawal" with the actual merchant only in the memo field. Categorizing on the description alone
  left them permanently unidentifiable, so the merchant string is now built from both.

**The assumption that was wrong.** A test asserted that any row containing "AUTOPAY" is a transfer —
true on a card statement, where autopay means paying the card. On a checking account it means
auto-paying a bill, and it matched `ACH PAYMENT EVERGY METRO ... AUTOPAY`: an electric bill,
silently removed from spending. Two changes followed:

1. The bare `AUTOPAY` rule is gone. "Thank you" now has to accompany a payment word to count.
2. **Merchant rules run before transfer patterns.** Identifying *who* was paid is stronger evidence
   than phrasing describing *how*. With the weaker check first, a named utility lost to a generic
   word.

Also found: **eight transfers to Fidelity Brokerage in a single month** (`ACH PAYMENT FID BKG SVC
LLC`) were being counted as spending. Money moved into an investment account has not been spent, and
counting it inflates the budget by everything being invested.

On this real month the rules now reach **14 of 40 categorized, 9 correctly excluded as transfers,
17 to review** — a genuine measurement rather than an estimate, and the baseline M3 has to beat.

### Fidelity Accounts History (2026-08-27)

The brokerage transaction export, verified against a real file: 32 rows, 5 accounts, no warnings.

**A brokerage history contains no spending.** Every row is cash moving in or out, or an investment
action — a purchase, an exchange. Importing it as ordinary expenses inflates a budget by the entire
amount being invested, which in a single month was several multiples of the entire monthly budget.
All 32 rows are correctly excluded, and a test asserts that property over the whole file rather than
row by row, because one leak distorts a budget by its full value and brokerage amounts are large.

Three things this format forced:

* **The `Description` column is useless** — it reads "No Description" on every cash movement. The
  real text is in `Action`, which is also the type: free text like `YOU BOUGHT ... (Cash)` rather
  than a short enum, so non-expense detection gained regex patterns alongside exact matching.
* **One file, several accounts.** `ParsedTransaction` now carries `account_mask` and a hashed
  `account_key` for exports that name an account per row, and the dedupe key is scoped to it — two
  children receiving the same amount on the same day is ordinary and must not merge into one row.
* **Footer prose** arrives as one-field rows. Without skipping narrow rows, each became a warning
  about an unreadable date.

**The cross-file check that validated the design.** The checking export showed 8 outflows to
Fidelity; the brokerage export showed the matching deposits. All **8 of 8 matched** on amount and
date — the same movements seen from both sides. That is exactly what `transfer_group_id` exists to
link, and why neither side may be counted as spending.

Where the three real files now stand:

| File | Format | Rows | Warnings | Result |
|---|---|---|---|---|
| Community America checking | `cacu` | 40 | 0 | 14 categorized, 9 transfers, 17 to review |
| Fidelity Accounts History | `fidelity_history` | 32 | 0 | all 32 correctly non-spending |
| Fidelity Portfolio Positions | `fidelity_positions` | 29 | 0 | 8 accounts of holdings |

### Two bugs found by importing real files (2026-08-27)

**Dedupe silently lost four transactions.** A first import of a real month reported
`added=36 skipped=4` — four transactions discarded as duplicates on a completely empty database.
They were not duplicates: three identical transfers to the same payee on the same day, and three
more on another, identical in date, amount and description. Only the bank's Transaction Number
distinguished them, and the dedupe key ignored it.

The key now **uses the institution's own transaction id whenever the export provides one**, falling
back to the date/amount/description hash only for formats that do not (a Chase card CSV). This is
what an id is for; hashing visible fields cannot separate transactions that are genuinely identical
on all of them. The failure mode is the worst kind — money missing from a ledger with nothing to
indicate anything happened.

**Making people type their own account digits.** The first version of account linking required the
user to know the last four digits of their account and enter them into a "mask" field, because that
was how imports matched. Every one of these files already names its own account — CACU in a metadata
line above the header, Fidelity on every row. The parser now reads it, and an import that finds
unknown accounts returns them with the institution's own names for the UI to offer to create:

> This file covers 5 accounts you haven't set up yet.
> **Long Term Investment (Joint WROS - TOD)** ending 1111 · 4 transactions …
> [Create these accounts and import]

Creating them records the stable key, so every later import matches exactly with nobody typing
anything.

**A build lesson.** The test that broke when a record gained a field compiled fine locally and failed
in the container. Maven's incremental build skipped recompiling tests because only main sources had
changed; the container's clean build caught it. `mvnw compile` is not evidence that the image will
build — and the image kept serving old code while reporting success.

### The HTTP/2 bug, recorded because it will happen again

Statement upload failed with FastAPI reporting the `file` field as *missing*, which points squarely
at the client's form building. It was not that. The JDK's `HttpClient` defaults to HTTP/2 and, over
cleartext, opens with an h2c upgrade attempt; uvicorn speaks HTTP/1.1 only, logged
`Unsupported upgrade request`, and the mangled framing meant the multipart body arrived with no
parts at all.

It was invisible until M2 because the health check has no body to mangle. `AiServiceClient` now pins
HTTP/1.1, and `AiServiceMultipartTest` asserts against the JDK's own HTTP/1.1 server that a boundary
is present and the `file` part actually arrives.

A second, independent half of the same failure: setting `Content-Type: multipart/form-data` by hand
pins the header *without* a boundary, so the receiver finds no parts either. Spring's form converter
must be left to write that header itself.

### Being locked out of your own app (2026-08-28)

Allen set a passphrase, got locked out within minutes, and had no way back in. Three separate
defects stacked up, and none of them was the lockout policy itself doing anything wrong.

**The setup form had no confirmation field.** A passphrase typed once, never echoed, becomes the
only way into the account. A single typo is unrecoverable and gives no sign it happened — the next
sign-in just fails.

**The browser never offered to save it.** This is the part that looks like a browser problem and
isn't. Chrome and Safari decide to offer a save from a *form submission that navigates*; an SPA
posts with `fetch` and re-renders, so the heuristic never fires and no prompt appears. The fix is to
ask explicitly — `navigator.credentials.store()` with a `PasswordCredential`, feature-detected,
after a successful login and after setup. A second-order effect: the missing confirm field also made
the form look less like account creation to the password manager. `services/web/src/app/core/passwords.ts`.

**The lockout lied about itself.** Being locked out was reported as *"That email and passphrase
combination was not accepted"* — indistinguishable from a wrong passphrase, so the natural response
is to keep trying, which extends the lockout. The intent was to return 401 for bad credentials and
something distinct for a lock, and `AppUserDetailsService` did throw `LockedException` — but from
inside `loadUserByUsername`, where `DaoAuthenticationProvider` catches everything except
`UsernameNotFoundException` and rewraps it as `InternalAuthenticationServiceException`. The lock
arrived at the controller disguised as a server fault and fell through to the 401 branch. Reporting
it as `accountLocked` on the returned `UserDetails` instead lets Spring's pre-authentication check
raise it properly; that check still runs before the password comparison, so the lock cannot be
probed by timing. Now a 429, and the UI says to wait.

Worth noting how it was found: the first fix asserted 429 and still got 401, and rather than
reaching for a second guess, one log line printing `e.getClass().getName()` named the wrapper
immediately. The wrapping is not visible at the call site and is not what the code appears to say.

**And the account he was locked out of was not his.** It had been created by the browser suite,
which hardcoded his real email address — see the `.invalid` change below.

### The test suite that took the app hostage (2026-08-28)

The Playwright suite created its account under Allen's real email address and left it there. Two
consequences, both bad:

* Allen found a sign-in screen for an account he had no memory of creating, with a passphrase that
  existed only in a spec file. I initially told him he must have created it, which was wrong.
* Because an account existed, the app stopped offering first-run setup — so a *passing* test run
  locked the owner out of his own application.

Suite-owned data now lives at `e2e@finances.invalid` (RFC 2606 reserves `.invalid` precisely so it
can never be real), the constants are shared with the reset guard so the two cannot drift, and a
global teardown clears up after the run. The teardown re-runs the same "does this look real?" guard
first, so it can never delete anything a test did not create — and if the database has grown real
data, it warns and leaves it alone rather than failing the run.

### `make test` did not work on a clean shell (2026-08-28)

Every suite had been passing all week — with `JAVA_HOME` and a newer Node exported by hand in my
shell, which is not a thing the repo knows about. From a fresh terminal `make test` died on
*"Unable to locate a Java Runtime"*: Homebrew's `openjdk@25` is not registered with macOS's
`java_home` unless it has been symlinked into `/Library/Java/JavaVirtualMachines`. Angular 22
likewise needs a newer Node than nvm's default here, and its failure reads like a broken test run
rather than a wrong shell. The `Makefile` now resolves both — `java_home`, then the Homebrew prefix;
`nvm use` from `.nvmrc` when nvm is present — and says what to install if it finds nothing.

A green suite is only evidence if it is green for someone who has not been configuring their shell
for a week.

### "Invalid Date" — the first thing a new user sees (2026-08-28)

Allen signed in for the first time and the dashboard greeted him with **Invalid Date**.

The spending card took its month label from the data: `monthLabel(thisMonth()[0]?.month ?? '')`.
A brand new account has no rows, so that is `monthLabel('')`. The author saw the risk and wrote
`|| 'This month'` after it — which never fires, because `toLocaleDateString` on an unparseable date
does not throw and does not return empty. It returns the **string** `"Invalid Date"`, which is
truthy. The `?? ''` and the `|| fallback` were both dead code, guarding against a null that never
comes while the real failure walked straight past them.

Two fixes, because either alone would leave the trap armed:

* `monthLabel` returns `''` for anything it cannot parse, so no caller can render that text.
  `budget.html` had the identical latent bug and is now covered by the same change.
* The dashboard subtitle uses the month it actually displays — the card always shows the current
  month — instead of reading it off whichever row happened to arrive first. The label is knowable
  without any data, so deriving it from data was the mistake underneath the mistake.

The lesson worth keeping: **a fallback is only a fallback if you know what the failure actually
returns.** Guarding with `||` assumed a falsy failure value. One line in a REPL would have shown
otherwise.

Pinned twice — `money.spec.ts` asserts the empty return across seven malformed inputs, and the
browser suite asserts no dashboard reachable by a new account contains that string. The browser
test was verified by reintroducing the bug and watching it fail (`Expected: 0, Received: 1`).

### The tests and the app stopped being able to share a database (2026-08-28)

The browser suite truncated the dev database before every run, mitigated by a guard that refused if
the data "looked real". The moment Allen created a genuine account, that guard did its job and the
entire suite became unrunnable — correctly, but it meant *no browser testing at all* for as long as
he used the app.

Scoping the deletes per-user was tempting and would not have worked: `/api/v1/setup` only creates a
user on a **first run**, so with a real account present the suite cannot create its own through the
UI at all.

The suite now gets its own stack — a separate compose **project** (`finances-e2e`) built from the
same `docker-compose.yml`, so Docker namespaces the containers, network and volume away from the
dev stack for free. No second compose file, no duplicated YAML; only the published ports differ
(4201/8081). `make e2e` brings it up and runs against it, `make e2e-down` disposes of it.

The safety property is now structural rather than procedural: Playwright's defaults point at the
e2e stack, so a bare `npx playwright test` typed by hand cannot reach the dev database — it is not
pointed at it. If the test stack is not running, the suite fails saying so, which is a far better
outcome than truncating a database somebody is using. The "does this look real" guard stays as a
second line of defence, because the check costs one query and being wrong costs real statements.

## M3 — Categorization
The three tiers from D-15: rules, then similarity against his own history, then LLM fallback.
Corrections captured and fed back. Accuracy measured against a held-out set of his own transactions,
not vibes.

**Groundwork already in place (2026-09-24), and two rules for whoever wires it:**

* The rules engine returns `method="none"` when no tier had anything to say. **That is a signal to
  escalate, never a row**: `categorization.method` admits `rule`, `similarity` and `model` by CHECK,
  and a "suggestion" of nothing would sit in the review queue as if a rule had decided. The
  persistence path must skip `none`.
* `transaction.source_type` (V9) keeps the file's own word for each row — Chase's `Payment`,
  OFX's `XFER`, a brokerage's action. It is what the transfer and refund hints were read from, the
  review queue shows it ("file says Return"), and it is a free tier-1 feature for the categorizer:
  the institution's classification, not an inference over the description.
* The baseline to beat is the real month recorded under M2: 14 of 40 categorized by rules, 9
  correctly excluded as transfers, 17 to review. Measure against that, on a synthetic twin of that
  file, before and after each tier.

**Done when:** a month of new transactions comes in and the majority are correctly categorized
without intervention, and the number is *measured*.

**M3a built 2026-09-26 (D-22).** The first two tiers run on every import and on demand: the
person's own history by merchant key, then the rules in the Python service, the higher confidence
winning. At 0.90 or better with a category the person has, the suggestion is applied and recorded
as `applied` (V15); below that, or naming a category they lack, it waits in the review queue with
its confidence, tier and reason, and the screen offers Accept or "Create X and apply". Every
decision on a row resolves its suggestion; `GET /api/v1/transactions/categorization-stats` reports
precision from those decisions with its denominator. The categorizer being down is a note on the
import, never a failed import. `AutoCategorizationTest` pins all of it. **Measured** (rules tier
alone, `services/ai/tests/test_rules_coverage.py`, 2026-09-26): 4 of 4 rows on the OFX sample, 4
of 5 on the card twin (`SOME NEW MERCHANT LLC` is the miss), 2 of 5 on the checking twin (payroll,
a Wal-Mart refund and a transfer worded as one are the misses). Those floors fail a test if a rule
change loses coverage. The real month's baseline — 14 of 40 by rules — has no synthetic twin yet;
the history tier is what closes that gap in use, and `categorization-stats` reports it.

## M4 — Multi-entity + investments

**Started 2026-08-27, from a real Fidelity export.** The parser is built and verified against
Allen's actual `Portfolio_Positions` file — 29 holdings across 8 accounts, no warnings. Persisting
them still needs the `security` / `holding` schema.

**A positions export is not a transaction history.** It is a snapshot: quantity, price, market value
and cost basis at a moment. It contains no money movements, so it cannot feed the ledger and does
not advance M2. Fidelity's *Accounts History* export is the transaction one.

Quirks the parser handles, every one found in the real file rather than imagined:

* A **UTF-8 BOM** on the header, so the first column reads `\ufeffAccount number` and every row
  silently loses its account.
* **Legal prose after the data** — quoted paragraphs and a `Date downloaded ...` line. Parsed as
  rows by any naive reader. That line is also the only "as of" the file carries, so it is read
  rather than discarded.
* **Footnote markers glued to tickers**: `SPAXX**`, `USD***`.
* **A `Type` column that does not mean what it looks like.** It is the account's *registration*
  (Cash or Margin), not whether the row is cash — reading it as the latter classified **AAPL as a
  cash holding**. Cash is decided by symbol instead. This one is invisible without a real file.
* **Cash rows with a value but no quantity, price or cost basis**, and `--` for not-applicable,
  which is not the same as zero.
* **Several accounts in one file**, so the importer cannot assume a single nominated account.

**Security:** the parser never returns a full account number — only the last four plus a one-way
`account_key` that lets re-imports match the same account. An early version leaked the full number
through the `raw` passthrough, which defeated the masking beside it; that is now filtered and
tested. Real exports are gitignored, and every fixture in the repo is synthesized.

### Built 2026-08-29: securities, holdings, and the balance rule they change

`V5__securities_and_holdings.sql` adds `security` and `holding`, and rewrites `v_account_balance`.
That rewrite is the substance; the tables are the easy part.

**A brokerage is worth its holdings, not the cash paid into it.** The balance view summed
transactions for every account. For a brokerage that is the money that went *in* — deposit $10,000
over three years, watch it become $14,000, and the ledger still says $10,000. Understated by every
dollar of growth, silently, with a figure that looks entirely reasonable. So an account with a
holdings snapshot now takes its balance from the snapshot; everything else still sums transactions.
`v_net_worth` inherits it with no case of its own, which is the payoff of keeping the rule in one
view. `HoldingsTest.brokerageValueComesFromHoldingsNotDeposits` is the test that matters here.

Switching sources drops nothing, because Fidelity lists money-market and cash rows (SPAXX, USD) as
holdings — uninvested cash is inside the snapshot. Verified end to end: a fixture across three
accounts imported to the right two, refused to guess the third, and produced a market value that
included the cash sweep.

**A snapshot has a date, and the view says so.** `balance_source` and `balance_as_of` are exposed
rather than hidden. A market value is only as current as the last file imported, and a stale figure
whose date you can see is worth far more than a fresh-looking one that is wrong.

Two smaller decisions worth keeping:

* **`quantity` is `NUMERIC(28,8)`, not `(19,4)`.** A share count is not money. Funds settle to three
  decimals and crypto to eight; rounding to cents would change what someone owns.
* **The snapshot key is (account, security, as_of).** Re-importing updates in place, while a file
  downloaded later lands beside the old one. Keeping both is the only way a position acquires a
  history — a positions file contains none.

*Found while building:* `/api/v1/holdings` answered 500 on its first call. `open-in-view` is off, so
the lazy `security` association threw when the response was built outside the transaction. Fetch
joins fixed it and removed an N+1 at the same time. Worth noting the unit tests were green — it took
calling the endpoint.

### Still to build for M4
Personal vs. Feeling Froggy LLC separation, and business expense flagging with an eye toward tax
time. Holdings are not yet shown in the UI; they are reachable over the API and through the MCP
server (`list_holdings`, `import_positions`).

## M5 — Aggregator connection
Whichever vendor wins D-14, behind the `AccountConnector` port built in M2. Automatic sync,
credential handling per `docs/SECURITY.md`, reconciliation against imported statements.

## M7 — Market data and trade support

**M7a built 2026-09-26 (D-18).** Watching, not trading yet. `watchlist`, `quote`, `price_alert` and
`alert_event` (V10); the Python service's market-data provider with Alpaca behind it and a labelled
fake for tests; the API's five-minute poll, its alert edge detector and ntfy delivery; a Markets
screen with the watchlist, alerts, their history and every holding valued at the latest quote
beside its snapshot value; MCP tools for all of it. The rule that governs the whole milestone is
in the schema comment: a price is not money. Nothing here enters the ledger or moves a balance.

**M7b built 2026-09-26.** `trade_order` and `trade_order_event` (V11): draft → confirmed →
submitted → accepted → filled, with cancelled, rejected, expired, failed and placed_manually as the
ways out, and every transition an event with an actor. The confirmation is an echo of the draft;
then the kill switch (`TRADING_ENABLED`, off by default), then the daily notional cap
(`TRADING_DAILY_CAP`), then the broker — Alpaca's paper endpoint through the Python service, and
only that endpoint. A manual ticket stops at confirmed, goes to Fidelity in the person's hands, and
is marked placed with its fill. The orders card on the Markets screen and seven MCP tools, whose
`confirm_order` is marked destructive so the client asks first. Nothing here is a ledger row.

**M7c built 2026-09-26 (D-19).** Strategies as pure functions over bars in the Python service —
buy and hold, moving-average crossover, RSI mean reversion, opening-range breakout — and a
backtester built to be hard on itself: next-bar fills, slippage and commission, whole shares, buy
and hold beside every result, an out-of-sample tail, same-session round trips counted, and a list
of warnings the person reads before the numbers. `strategy` and `backtest_run` (V12) keep the
rules and the claims whole; `trade_order.strategy_id` says which rule proposed an order. A live
strategy is asked on a timer and turns a new signal into a *draft* through the M7b pipeline, with
a notification; it never sends. A Strategies screen (form from the catalog, the result with its
doubts first, an equity curve, the in-sample/out-of-sample halves, past runs, saved strategies
with a live switch) and nine MCP tools.

**M7d, not started:** auto-execution within limits, once the paper record earns it (D-18); a
funded account as a configuration change; more rules (breakout with volume, an earnings-date
filter), short entries, per-strategy risk limits.

*The original sketch, kept for what it got right:*

Raised by Allen 2026-08-24, explicitly as a future possibility rather than scope. Recorded so the
earlier milestones do not accidentally design it out.

The shape: a section that watches the market, and eventually supports making more precise trades —
possibly through this app, possibly in combination with something else. Fidelity's Active Trader
Pro is the "beyond the base app" surface Allen has in mind.

What this means for the work already done:

* **Nothing needs building now.** M1–M6 are unaffected.
* **`security` / `holding` / `position` (M4) are the foundation**, not a separate track. Quotes and
  trades hang off instruments and positions; get those right and market data is additive.
* **`services/ai` is probably the right home for a market-data feed**, not the Java API — it already
  owns outbound network access to external endpoints (docs/ARCHITECTURE.md), and streaming quotes
  are a polling/socket workload rather than a system-of-record concern. No new sidecar needed.
* **Order execution is a different risk class from everything else here.** Reading balances wrong
  shows a bad number; sending an order wrong loses money irreversibly. If this is ever built it
  needs its own decision record covering authorization, confirmation, rate limits, and a kill
  switch — do not let it inherit the trust model of the read-only ledger.
* **Market values are prices, not money movements.** They do not belong in `transaction`, and the
  sign convention does not apply to them.

## M8 — The app speaks up (D-20), built 2026-09-26

`reminder`, `notice_preference` and `digest_run` (V13). One list of what needs a look — mismatched
statements, orders waiting or refused, reminders coming due, categories over target this month,
accounts nobody has imported for a while, undelivered alerts, strategies that could not be
evaluated — composed from what the system already knows, worst first, as sentences with the number
in them and a screen to go to. The dashboard's "Needs a look" card, the MCP `needs_a_look` tool and
the daily ntfy push all read that one list. The push goes once a day at the person's chosen time,
stays quiet on a quiet day, and every run is recorded with what it said and whether it got
through. Reminders live beside the list: once or on a cadence, with a lead time, done advancing a
recurring one. Eight MCP tools.

## M10 — A family's books (D-23), built 2026-12-22

A scan with a made-up family and known answers found the checking balance off by its starting money
and spending overstated by every card payment and investment. Fixed: anchored balances, transfers
believed and matched, identical same-day charges kept, a chosen account linked, the year's
uncategorized money in and out kept apart, targets shown at $0. Added: stated balances, retirement and
property accounts, an owner label, account editing and closing, category renaming (API and MCP), marking
a transfer from any row, moving a row to another set of books with the yearly total of what the
household put in, and filtering the ledger by account or text. V17.

**Next:** real Chase and CommunityAmerica files; the Feeling Froggy pull (D-24); splitting one
purchase; positions from other custodians; allocation, returns and dividends across accounts; a
second login if it is wanted.

## M11 — What a family asks of its books, started 2026-12-23

Real statements are in; these are the things using them showed were missing.

* **A giving plan (D-25), built 2026-12-23.** A share of chosen money in, month by month, against
  what was given: `giving_plan` (V18), `GivingService`, `/api/v1/giving`, the Tithing screen, three
  MCP tools, and one sentence in the needs-a-look list when last month closed short.
* **A budget for things bought now and then, built 2026-12-27.** A yearly target is measured over the
  calendar year, so one large purchase is not over budget and eleven quiet months are not under. The
  first budget suggests one where it fits and says why, and folds away the categories with nothing
  spent in the chosen books.
* **Whether the plan adds up, built 2026-12-28.** The Budget screen opens with a year of targets
  against a year's income, what that leaves, and what was spent under categories with no target.
  `BudgetPlanService`, `GET /api/v1/targets/plan`, one MCP tool. A target that has not begun is
  listed under the day it starts.
* **Changing a target before it begins, built 2026-12-28.** A target that starts later is changed or
  removed on its own row, in the list of targets, by saving a whole budget again for that day, or by
  MCP (`list_targets`, `set_target`, `remove_target`). It has governed no month, so nothing is kept of it. A first
  budget can start today or on the 1st of next month, and starts next month after the 20th.
* **A note on a row, and "come back to this", built 2026-12-23.** `transaction.note` and
  `transaction.set_aside` (V19). A set-aside row is still uncategorized in every total; it goes to
  the end of the review queue and is counted apart ("13 transactions need a category, 5 of them
  set aside for later"). Deciding the row ends it and keeps the note. The ledger's search reads
  notes. One MCP tool.
* **Splitting a purchase, built 2026-12-23.** `transaction_split` (V20) and
  `PUT /api/v1/transactions/{id}/split`. A split is a carve-out: the row keeps its category and
  each part takes a stated amount to another, so nothing that asks "does this row have a
  category" had to change. The sums by category read `v_transaction_line`: the spend views, the
  year, money over time and the giving plan. Balances, money in and out, and the uncategorized
  counts still read the bank row. Clearing the category or calling the row a transfer removes the
  parts; giving the row the category of one of its parts folds that part back. The Transactions
  screen has the editor, which says what the row keeps as the parts are typed. One MCP tool.
  A part can sit in another set of books (V21): $2,500 of cash drawn at home, $2,000 of it spent
  for the business. So the totals per set of books (`v_monthly_totals`, paid-for-business) read
  the lines as well.
* **What to fetch next, built 2026-12-23.** No aggregator: Allen looked at SimpleFIN and chose to
  keep having a browser assistant download files (2026-12-23). `GET /api/v1/refresh` says when
  each account was last brought up to date, which are past a week (bank, card, brokerage) or a
  month (loan, retirement), and returns the whole request to paste, with the standing rules and
  one dated line per account. A line in "needs a look" appears when anything is due. The New
  files screen has the request and a copy button. One MCP tool.
* **Less noise in "needs a look", 2026-12-23.** With real data the list was nineteen "possible
  duplicate" lines for a shop's own repeated sales and eight "missing" lines for subscriptions
  dropped months ago. A series two due dates overdue is `ended`; a payee with three or more
  same-price pairs is not flagged; anomalies leave the digest after 30 days (they stay on Cashflow).
* **A lost passphrase, 2026-12-23.** `make reset-passphrase` asks for a new one twice, hashes it in
  the api container with the encoder sign-in uses, writes it, and ends open sessions.
* **Correcting a hand-entered transaction, built 2026-12-23.** `PUT /api/v1/transactions/{id}`
  changes the date, amount or description of a row typed by hand, and its identity is worked out
  again with them, so it still meets its imported twin. An imported row is what the bank said and
  is refused; so is one side of a two-sided transfer, an amount a split's parts would use up, and a
  change that makes two rows identical (409). A pencil on the Transactions screen. One MCP tool.
* **A corrected row is still the bank's row, built 2026-12-23.** `transaction_bank_key` (V24).
  Correcting a hand-entered row changed its identity, so a file that had already recognised it no
  longer did, and added the bank's version beside it. The import now keeps the key it recognised a
  row by, and that key finds the row after any correction, a changed amount included, deleted or
  not. A row corrected before any file named it keeps nothing, so a mistake typed and put right
  cannot hide a real transaction. The limit that leaves: a row reworded before its first import
  meets the bank's version only if the new wording matches.
* **Sets of books on the Accounts screen, built 2026-12-23.** The list with each one's kind in words
  and how many accounts are in it, a form to add one, and a rename (`PUT /api/v1/entities/{id}`,
  the name only: the kind decides which totals its accounts count in). One MCP tool.
* **Three leftovers from the visual pass, built 2026-12-23.** Save and Cancel stay together when a
  category is edited, "up to date" stays on one line on New files, and on a phone a ledger row has
  its category and its buttons on one line, or on two where the phone is too narrow for both.
* **Renaming and nesting categories, built 2026-12-23.** `PUT /api/v1/categories/{id}` takes a
  parent (or `topLevel`) as well as a name. Same kind, one level deep, never itself, because a
  giving plan counts a category and its children and no further. The Categories card on the Budget
  screen shows children under their parent and edits both. One MCP tool.
* **One item per site in the request to paste, built 2026-12-23.** A brokerage gives all its
  accounts in one download, so accounts at one site that need the same thing are one item, asked
  from the earliest date any of them needs. The site is the institution, or the first word of the
  account's name.
* **Money over time, built 2026-12-23.** `GET /api/v1/reports/over-time`: income, spending and
  what was kept for each of the last N full months and the month under way, every category's
  figures by month, and averages over full months only. The Over time screen opens on the
  household's own books, draws the months as paired bars with the table of the same figures
  beneath, and shows any one category by month. One MCP tool.
* **Books held for someone else, built 2026-12-23.** A third kind of books, `held` (V22), for money
  that has been given away and is only tracked here. It keeps its own row in net worth and the
  monthly totals and is in no combined figure: not the net worth total (`held_for_others` says how
  much was kept apart), the all-books month, year, over-time or spending by category, the cash
  flow, or a giving plan. An account moves in or out by changing its set of books. The daily net
  worth snapshot copies the view, so from here on the stored total is the household's own; history
  already stored is not rewritten, and the trend steps down on the day an account is moved.
* **Money taken out of investments counts toward giving, built 2026-12-23.** `count_withdrawals` on
  the plan (V23, off unless chosen). The gain from an ordinary investment account, by proportion
  from the nearest positions, and the whole amount from a retirement account; each withdrawal is
  listed with its arithmetic, and one that cannot be worked out is counted apart (D-25 addendum).
* **Money left out of tithing on purpose, built 2026-12-28.** A plan names exceptions (V39), each with a
  typed reason. The Tithing screen says what came in under each and why it is not tithed (D-25).

## M9 — The ledger's rhythm (D-21), built 2026-09-26

`net_worth_snapshot` (V14). `RecurringService` finds recurring charges in the last four hundred
days — normalized merchant plus direction, three or more occurrences at a steady interval — and
reports each with its evidence and a status (upcoming, on track, missing), projects them over the
next 30/60/90 days with totals in and out, and flags possible double charges and amounts far from
usual. The needs-a-look list (M8) carries the missing series, the anomalies and a one-line
summary of the week ahead. A Cash flow screen, a net-worth trend on the dashboard from daily
snapshots taken by the housekeeping tick, and three MCP tools.

**Also built 2026-09-26:** a year in review (`GET /api/v1/reports/year`, the Year screen, the
`year_in_review` tool) — income and spending by category for one set of books or all, transfers
excluded, refunds reducing their category, and the uncategorized amount named before the totals.

**Also 2026-09-26:** a runway figure — the positive balances of checking, savings and cash
against the monthly rate of what recurs, in weeks, with a digest item under four — and "not
recurring", remembered by series key (`recurring_mute`, V16) and undoable.

**Built 2026-12-24: net worth on past days.** The dashboard's graph is worked out from the ledger,
not from the daily snapshots, which knew only the days the app was running. A balance on a day is
the checkpoint before it with the rows since added, or the first checkpoint after it with the rows
between taken off. An investment account is worth its newest positions file on or before the day.
Two lines, bank accounts and cards and net worth, each starting on the first day all of its
accounts are known and saying which one starts last. Property is in net worth only. Not built:
shares held on a day times that day's closing price, which replaces one query fragment
(`NetWorthHistoryService.HOLDINGS_WORTH`) and lets the net worth line go back further.

**Built 2026-12-25: graphs that show something.** Net worth goes back to the first account known,
with a mark on each day another is first counted; the accounts, the cash ahead, the months, the year, the budget
and the tithe are drawn with three shared charts (`shared/time-chart`, `column-chart`,
`category-bars`; inline SVG, no library), each read by pointer or arrow keys and each with its figures
in a table. A category in a chart opens its transactions.

**Next:** a tax-year export (CSV) from the year review once the LLC's categories are settled;
inflow series named as paydays in the forecast.

## M6 — Insight layer
Forecasting, anomaly detection ("this bill is 40% higher than usual"), cashflow projection, and a
natural-language query surface over the ledger. This is the part that needed a decade of fintech
to become reasonable, and it's now the easy part — but only if M2 and M3 produced clean data.

---

**The order matters.** Every interesting thing in M6 depends on trustworthy categorized data from
M3, which depends on reliable ingestion in M2, which depends on a sound model from M1. Resist
building M6 early on synthetic data; it will teach you the wrong things.

## A notebook of ideas, his and the AI's (asked for 2026-12-23, built 2026-12-30 as 13g)

What was asked for and why is below, as it was written down first. What was built is under M13, item 7.

**What was asked for.** A place to keep notions about the market: "I think X is going to do
this." Two authors, kept apart and both first-class: the person, and the AI, which is to form its
own over time and say them. The two are meant to be argued over, each side able to answer the
other. And every one is tracked afterwards whether or not anyone acted on it, so that in a year
there is a record of what would have happened, and of whose intuitions were worth what.

**What an idea has to hold for that to work.** Most of the value is decided the day it is written:

* The claim in the author's own words, and who the author is. Never edited afterwards; a change
  of mind is a new entry that points at the old one.
* Something checkable: the symbol, a direction, and a horizon ("by June", "over two years"). An
  idea with no horizon can never be wrong, so it can never teach anything. A vaguer note can
  still be kept, marked as not scoreable.
* How sure, on a plain scale. Without it a hunch and a conviction are scored alike.
* The price on the day it was written, taken from the quotes the app already stores (M7).
* The replies: agreement, objection, new evidence, each with its author and date.
* Whether it was acted on, as a link to the order if one was drafted. Not acting is recorded
  too, with the reason when there is one.

**What tracking means.** At the horizon, and at fixed points on the way, the app records what the
price did and what a stated position would have returned, beside what simply holding the index
did over the same days. That last part is the same rule as backtests (D-19): never a return
without the buy-and-hold return next to it. Over time this gives each author a record: how often
right, how right when confident, and whether the ideas that were argued over did better than the
ones that were not.

**What it must not become.** An idea is not an order, and scoring is not advice. Nothing here
drafts, confirms or sends anything; acting on an idea goes through the order pipeline and its
gates like everything else. A price is not money (M7), so none of this touches the ledger or a
balance. And the AI's ideas are labelled as the AI's on every screen, with what it had read when
it formed them, so a confident sentence is never mistaken for knowledge.

**The three questions left open, as answered when it was built.** An idea about something other than one
share or fund is kept and is not scoreable for now. The AI writes an idea only when somebody asks it to,
through Claude Code; nothing prompts it on a timer. A hit rate is not shown under 10 finished ideas: the
counts are, with "too few to say".


## M13 — An adviser that notices (asked for 2026-12-30)

What was asked for: something that knows the whole picture, notices what the person is not asking
about, filters noise, helps build and test rules, and gets his attention without giving him work to
do during the day. Hold length does not matter to him. Alpaca stays the broker. Built in this order,
each slice with its tests, each one useful without the next.

**What it must not become.** It states facts with their figures and their source. It never says
"buy" or "sell", never predicts a price, and nothing here confirms or sends an order: a rule still
proposes a draft (D-19) and a person confirms it. A sentence from a headline is labelled as somebody's
claim, with who and where.

1. **The whole portfolio (13a, building).** `PortfolioService`: holdings combined across the
   household's accounts, what each is (a company or a fund, by being told or by the source's own
   name, never guessed), one company's share of the total as an item under Needs a look, cash not
   invested, taxable holdings below what was paid with the 30-day wash sale fact. An Investments
   screen. Later in this slice: a target mix the person sets and drift from it, fees a fund costs in
   a year (needs a source for expense ratios), and what a draft order would make a position's share.
2. **Briefs (13b, built 2026-12-30, D-20 addendum).** The digest (M8) becomes up to three a day at times the person sets: before the
   open, midday, after the close. Each says what changed since the last one for what is held and
   watched. Delivery is through `Notifier`, with the channel a setting; Slack by webhook is the
   likely one and waits for the owner's decision about family channels. Outside the briefs, at most
   a set number of interruptions a day, only for what needs a decision that day.
3. **Events from primary sources (13c, built 2026-12-30).** Company filings from SEC EDGAR for shares
   held or watched, kept in `company_filing` (V48), on the symbol's page and in the next brief once. The
   reader is off until `SEC_CONTACT_EMAIL` is set. An 8-K that reports bankruptcy, a material impairment or
   earlier statements that cannot be relied on is an item under Needs a look. A move is "unusual" when it
   is larger than 97.5% of the share's own over the last 500 sessions kept; it is said in the brief, on
   the symbol's page, and on its own during the session inside the day's cap. An ex-dividend date in the
   next 3 days is said once, for what is held.

   *Left out, on purpose.* Whether an insider bought or sold: it is in the Form 4 document and not in the
   list. Volume: no history of it is kept. Closing prices are not fetched for this, so a watched share
   whose page was never opened has too few to rank a move against. Headlines are on the symbol's page and
   in no brief. Upcoming earnings dates need a source; none is chosen yet.

   *Not checked against the live service.* Whether Alpaca lists a dividend before its ex-date when asked
   for processing dates up to 90 days ahead. Its documentation does not say. If it refuses the question it
   is asked up to today, as before, and no coming dividend is known.
4. **Event studies (13d, built 2026-12-30, D-19 addendum).** The first slow-quant tool. An event is who, what, which symbol and when;
   the study measures the 1, 5 and 20 trading day return after it against the market over the same
   days, and says the count beside every average. First data sets: a fund manager's published daily
   trades, insider purchases, results days. A study obeys D-19: no return without the market's
   beside it, held-out period, and "too few cases" said first. What a study found can then be quoted
   in a brief when the same kind of event happens to something held.

   *What was built.* Named sets of dated events (V49), entered one at a time or as a list, and results
   days read from the 8-K filings kept. A study at 1, 5 and 20 sessions against SPY, kept with its
   cautions and what it left out. The Event studies screen, beside Strategies. One line in a brief when a
   study of at least 30 events is about something that just happened to a share held or watched.

   *Added the same day.* Results days go back to 2016 (V53). A study leaves a request and the scheduled run
   reads the SEC's lists of older filings, two companies at a time, into `results_filing`, which only a
   study reads. The study also has its results days in two, by whether the share did better or worse than
   SPY from the close before the news to the close of day 0, with what followed each. That answers "was it
   good news or bad?" as far as the app can: it does not know what was announced.

   *Left out.* No data set comes with it: a fund's daily trades and a host's picks have to be entered or
   read by a later slice. Insider purchases need the Form 4 document, which is not read. The t statistic
   is not corrected for events that share days; the cautions say how many do.
   *Added 2026-12-31.* Events about the market itself, such as Federal Reserve statements: a set with only
   SPY in it, measured against SPY's average over every stretch as long between its first event and its last.
   Closing prices only, so the hours before a statement are not separated from the hours after it. No dates
   come with the app. Beside it, two portfolio studies that trade funds of their own (D-19):
   `volatility_managed`, less SPY when it has been swinging hard, judged against SPY alone (Moreira and
   Muir, 2017), and `trend_allocation`, five kinds of fund each held only above its ten month average,
   judged against all five held equally (Faber, 2007). Both are for a smaller drop more than a larger
   return, so the drop is said beside the return. Neither has a live strategy.
5. **The options watch (13e, built 2026-12-30).** Verified against the account on 2026-12-30: the free plan answers
   option snapshots (a day's volume, quotes, last trade; the indicative feed, trades delayed 15
   minutes), contracts carry open interest with its date, the real feed is refused ("OPRA agreement
   is not signed") and comes with the paid plan, and history begins February 2024. The watch is
   daily, not live: the move the options price in before a results day, volume against open
   interest, puts against calls. Each is a fact with its figures, never a tip.

   *What was built.* One reading a share a session (V50), once its official close is in, for what is watched
   and for held companies. The Options part of a symbol's page: the move the nearest three expirations price
   in, what traded against what was open, single contracts that traded five times what was open, and the
   sessions kept. In a brief, once, what is unusual by the share's own last 20 sessions or more. The MCP
   tool `options_watch`.

   *Left out.* Upcoming results days: the app has no source for them, so a priced-in move is said of an
   expiration and never of a results day. History from before a share was first read: the service has it
   from February 2024 and it is not fetched. Options that expire on the session's own day, which are gone
   by the time it is read. A split of the share is not allowed for, so for weeks after one its volume can
   read as unusual. Nothing is under Needs a look.

   *Known.* An official close comes in at 8:16 pm in New York, so a brief set for before that has the
   session in the next one, by its date.
6. **Options on paper (13f, built 2026-12-30, D-18 addendum).** The two covered kinds, a call sold on shares
   the paper account owns and a put sold against its cash, and buying back what was sold, through the same
   propose, restate, confirm gates.

   *What was built.* Option columns on `trade_order` (V51). The contract is picked from the broker's list,
   with an estimated bid and ask beside the limit. The broker is asked whether the paper account can stand
   behind it, before the draft is kept and again before it is sent. What it means is said in figures before
   Confirm. The Orders card lists what is sold and still open, and what became of what is gone. The MCP
   tools `option_contracts`, `propose_option_order` and `open_options`.

   *Left out, on purpose.* Buying a call or a put, spreads and anything with two legs, rolling one contract
   into another in one step, market orders, and live trading. A strategy still proposes shares only.
   Contracts changed by a merger or a split are refused. An assignment is said on the Orders card and is not
   under Needs a look.

   *Known.* The daily cap counts the strike times the shares, so with the cap at $1,000 no contract with a
   strike above $10 can be sent. The cap has to be raised on purpose.

   *Not checked against the live service.* None of it has sent an order to Alpaca. The shapes are from its
   documentation. What is assumed is in the D-18 addendum.
7. **The notebook and the journal (13g, built 2026-12-30, D-19 addendum).** The notebook of ideas above, plus
   one sentence of why at each purchase, scored later against holding the index.

   *What was built.* Ideas that cannot be edited, with replies, a link to the order that came of one, and
   what the share and SPY did after 1 month, 3 months, 1 year and at the horizon (V52). A record for each
   author. The Notebook page, linked from Strategies. Purchases of the last 90 days with no reason, answered
   with a sentence or "no particular reason", and one line about them in one brief a day. Six MCP tools; the
   in-app assistant has the four that read.

   *Left out.* Dividends and costs are not in the returns, on either side. Ideas about a coin, a sector or a
   rate cannot be scored. No sale is asked about. A purchase whose row names a fund only in words is not
   asked about, because nothing says which fund it is.

   *Known.* SPY is measured from its close on the day an idea starts, so for one written during the session
   the two begin a part of a day apart.
8. **A fenced account (13h).** A stated sum apart from the core, where a rule with a paper record
   may be allowed more. Not before 13d and 13g have a record to judge by.
9. **The Briefs page (13i, asked for and built 2026-12-31).** Three briefs in a day were missed because the
   only place to read one was a fold on the Security page, and no channel is set up yet.

   *What was built.* A page in the navigation with every brief, price alert and unusual move, newest first,
   each with what became of it (V54). Read and unread, with a count in the navigation, on the phone's menu
   too, and one line on the Dashboard. No channel is no longer recorded as an error. The Security page keeps
   the settings and leads to the page.

   With no channel set up an unusual move is kept there too, once a share a day (V55), and the System fold
   on the Security page says there is no channel without counting it as something to know about.

   *Left out.* A strategy's note about a draft is not in the feed: the draft is on the Markets page.

10. **The investments beside the index (13j, asked for and built 2026-12-31).** "How are we doing against the
    S&P 500?" answered in dollars: what the accounts are worth, and what the same money put into SPY on the
    same days would be worth.

    *What was built.* `PerformanceService`, a card on the Investments screen and the MCP tool
    `performance_beside_index`, which the in-app assistant has too. Since each account is known, this year, 1,
    3 and 5 years; each account; books held for someone else apart; a graph; and each holding whose purchases
    are all on record. A yearly rate that takes the timing of the money into account. SPY's dividends are kept
    in a table of their own (V56) and read with a price refresh, from the second source when the first one's
    list has a quarter missing.

    *Left out.* An index other than SPY, and a mix of stocks and bonds to hold a target-date fund beside.
    Options and crypto among the holdings. Taxes, on either side.

    *Known.* Which rows are money put in is read from the words in the history, because nothing else on
    record says it. An account is counted only as far as its history explains its files, so after a new
    positions file the history for the same days has to come in too. A deposit on the very day a positions
    file was downloaded can fall on the wrong side of it. When a dividend of SPY's is not listed yet, the
    comparison stops just before that quarter's day until it is.

    *Not checked against the live service.* How far back either source's list of SPY's dividends goes, and
    how soon after the day a new one is in it.

11. **Names beside tickers (13k, asked for and built 2027-01-01).** A brief, a price alert and an unusual move
    name a share in full the first time, as "XYZ (Example Bond ETF)", and the Briefs page says under an older one
    what its tickers are called (`SymbolNames`). What is watched or alerted on with no name on record is asked
    about with the price refreshes, a few at a time.

    *Known.* A name is as good as its source: one only a positions file has is in that file's capitals and
    abbreviations. The same words on the other screens that quote them, and a strategy's note, have the ticker
    alone.

12. **Insider purchases, seen as they are filed (13l, asked for and built 2027-01-01).** A study outside the app
    found that after one officer or director reports a purchase of $250,000 or more during the day, the share
    stays flat for about 15 seconds and then rises. What history cannot say is how soon such a filing can be seen,
    and what a buyer would have paid then.

    *What was built.* A record and nothing else (V57). While the market is open the SEC's list of new Form 4
    filings is read every two to three seconds. Each filing is kept once with the SEC's time and the time it was
    first seen. One that is a purchase worth recording gets the bid, ask and last trade when it was seen, 1 and 5
    minutes later, and the close, with SPY's. A fold on the Event studies page and the MCP tool
    `insider_purchases_seen` show it. No order, draft, alert or brief comes of it.

    *Left out.* Filings while the market is shut. Options, and purchases reported by more than one person. Who
    bought.

    *Not checked against the live service.* The shape of the SEC's list is from what others have published. So is
    the address of a whole filing. Others have measured about half a minute from the SEC's time to the list, which
    is longer than the 15 seconds the study found.

**Sources looked into on 2026-12-30, to be checked again when each is used.** SEC EDGAR needs no
key: `data.sec.gov/submissions/` lists a company's filings, insider and 13F filings are read from
their own documents or the quarterly data sets, at no more than 10 requests a second, with a
declared User-Agent that names a contact. ARK publishes today's holdings as a CSV per fund and no
history of trades; a day's trades are the difference between two days' files, and an unaffiliated
archive goes back to September 2020. The day results came out is the day of the 8-K that reports
them, which is exact for a study; a free calendar gives the expected day ahead of time and none
found says whether a date is confirmed. Fund fees are in the SEC's prospectus risk/return data
sets, by share class. Nothing was found that measures ARK's trades; published work on a television
host's picks, on copied 13F holdings and on insider purchases exists and is a check on a study's
answer, never a substitute for it.

**Open, for the owner.** Which Slack channels. The contact the SEC asks an automated reader to
name (`SEC_CONTACT_EMAIL`). Whether the paid data plan is worth it (only if
trading within the day or wanting the real options feed). A source for upcoming earnings dates.


## M12 — An assistant inside the app (D-27), built 2026-12-25

An **Ask** panel on every screen, answering from the finance tools through the owner's own Claude Code.
It reads and cannot change anything. "Ask about this" sits on what needs a look, a transaction, a
backtest, a recurring charge, a budget category and an import's notes. `services/assistant/README.md`
has the setup.

**Still to build:** letting it propose a change that a person confirms in the app, the way orders and
category suggestions already work.

## M2.5 — Conversational control (D-17), 2026-08-28

`services/mcp` exposes the API to Claude Code over MCP. Reads, writes, imports, deletes and undo —
see D-17 for the reasoning and `services/mcp/README.md` for setup.

### Three bugs that only running it could have found

The unit tests passed throughout. Each of these needed the thing actually wired up and called.

**The token authenticated nothing.** The filter guarded on
`SecurityContextHolder.getContext().getAuthentication() == null`, which reads as "nobody has
authenticated yet" and never is: `AnonymousAuthenticationFilter` populates the context with an
`AnonymousAuthenticationToken` for every unauthenticated request. The guard silently never passed
and every request came back 401. Fixed with an `AuthenticationTrustResolver`, which is what tells
"nobody" from "somebody" — and which also means a genuine session in flight is never overwritten.

**Every controller 4xx came back as 401.** Restoring an already-restored transaction answered 401
instead of 404. Spring re-dispatches errors through the filter chain, and `OncePerRequestFilter`
opts out of that pass by default, so the security context had been cleared and the authorization
filter saw an anonymous request to `/error`. The effect was that *any* refusal — unknown account,
bad date, missing row — told the caller their token was wrong, sending them to check the one thing
that was never the problem. Fixed by overriding `shouldNotFilterErrorDispatch()`.

**Docker made the loopback check unenforceable.** The token worked natively and 401'd in the
container. Docker NATs published traffic, so a request the host sent to `127.0.0.1:8080` arrives
with the bridge gateway as its source and the loopback check refuses a caller that genuinely is
local. Worth noting the first version of the compose comment asserted the opposite — reasoning
about NAT from memory rather than observing it. The check is off in Docker now, where the port
being published to `127.0.0.1` provides the same boundary, and left on natively where it works.
The filter logs this case specifically: the symptom is a 401 identical to a wrong token, and the
token is the first thing anyone re-checks.

A fourth, milder one from the same session: `list_transactions` returned Spring's `Page` envelope
while `list_deleted_transactions` returned a bare array. Iterating the first yields *field names*
rather than transactions, and nothing raises — the caller just quietly gets nonsense. Every listing
tool now returns the same shape with `has_more` stated rather than inferred.

### What made these findable

A single smoke script that called every tool against a real stack, in the order a person would:
create, record, categorize, transfer, report, delete, list, restore, then deliberately do each
thing wrong. The failures were all in the seams — filter ordering, error dispatch, container
networking, response envelopes — which is exactly where hermetic tests do not look.

It ran against the **scratch stack**, not the dev database. That is what the isolated e2e project
bought: real end-to-end verification against real fixtures, with Allen's data untouched throughout.
