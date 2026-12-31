# Decisions

Every decision below is **SETTLED**. D-01 through D-09 were pinned in the M0 scaffold; D-10 through
D-16 were open placeholders and were resolved on 2026-08-22. None should move without a reason —
and several now have downstream consequences recorded against them, so re-opening one means
re-checking what depends on it.

All versions verified current-stable as of **August 2026**.

---

## SETTLED — pinned in the M0 scaffold

### D-01 — Rebuild in place, archive the old code
The 2021 tree moved to `legacy/` on branch `modernize-2026`. Git history (121 commits) and the
GitHub URL are preserved. Tag `legacy-2021` marks the last commit of the old app.
*Why:* history is worth keeping, the domain model is worth reading, and nobody wants a second repo.

### D-02 — Java 25 (LTS)
Released September 2025, LTS through 2033. Spring Boot 4.1 supports Java 17–26; 25 is the newest
LTS inside that window. Java 26 exists but is a 6-month release with no long-term support.

### D-03 — Spring Boot 4.1.x
Current generation (4.1 released June 2026, OSS support through July 2027). Baseline Spring
Framework 7. This is a big jump from the legacy 2.4.8 — `javax.*` → `jakarta.*`, and the old Jersey
setup goes away in favor of Spring MVC.

### D-04 — PostgreSQL 18
Same database engine the project already used, several major versions on. The legacy schema and
stored procedures port cleanly.

### D-05 — Angular 22
Current stable (June 2026) and the active LTS through mid-2027. Modern Angular is a different
language than the Angular 12 in `legacy/`: standalone components, signals, the new control flow
(`@if` / `@for`), `inject()` over constructor injection. Do not copy legacy component patterns.

### D-06 — Three services, one database
`api` (Java) owns Postgres and all business rules. `ai` (Python) is stateless and does document
parsing and inference. `web` (Angular) talks only to `api`.
*Why not one Java monolith:* the ML/LLM ecosystem is Python, and the legacy repo already had a
Django "reader" app parsing Chase CSVs — that instinct was right.
*Why not microservices:* one person, one database, no distributed transactions. Two backends is
the ceiling.

### D-07 — Flyway for migrations, applied by the API service
Versioned SQL in `services/api/src/main/resources/db/migration/`, on the classpath so the app
carries its own schema. Forward-only — never edit an applied migration.

### D-08 — Money as `NUMERIC(19,4)` / `BigDecimal`
Widened from the legacy `NUMERIC(12,2)` to survive share quantities, FX, and interest math.

### D-09 — Statement import is milestone 1 of data ingestion
Before any aggregator contract, the system reads files the banks already give away: CSV, OFX/QFX,
and PDF. Zero cost, no vendor approval, works on day one, and doubles as the training/eval corpus
for categorization. Aggregators layer on top of the same normalized transaction model.

---

## SETTLED — resolved 2026-08-22 (previously OPEN)

D-10 through D-16 were open placeholders in the M0 scaffold. All seven were discussed and
decided in the session of 2026-08-22. The original option analysis is preserved in git history
(see the commit that closed them) — what follows is the decision and the reason it won.

### D-10 — Build tool: Maven
`services/api` stays on Maven, and `mvnw` is now generated and committed (Maven 3.9.16).

*Why:* one module, no custom build logic, no codegen, and a 4-second test cycle — none of the
conditions where Gradle's incremental builds pay off. Maven is the format Spring Boot's own
documentation assumes, which matters on a project that goes dormant. jOOQ's build-time codegen
was the one real argument for Gradle and D-11 removed it.

*Note:* the Makefile prefers `./mvnw` when present, so `make api` and `make test-api` are now
version-pinned rather than depending on whatever `mvn` is on `PATH`.

### D-11 — Persistence: JPA / Hibernate
Spring Data JPA for the domain. Reporting queries live in **SQL views created by Flyway
migrations**, read through Spring Data projections — not `@Query` strings scattered through
repository interfaces.

*Why:* JPA is the best-known option with the strongest tooling support, and Spring Data gives
CRUD for free across a ~12-table domain.

*Known cost, accepted:* M1 includes the balance-sheet reporting ported from
`legacy/db/budgetBalanceSheet.sql` and `acctBalScratch.sql`. Those are multi-table joins with
aggregation and date-range correlation; Hibernate will not generate them. Native SQL in M1 is
expected, not a surprise — putting it in migration-created views keeps it version-controlled and
reviewable alongside the schema.

*Guardrails, already set in `application.yml` and not to be changed:* `open-in-view: false` and
`ddl-auto: validate`. Flyway owns the schema; Hibernate never modifies it.

### D-12 — Auth: self-hosted, session cookies + passkeys
Spring Security 7 in the API service. **Server-side session cookies** (`Secure`, `HttpOnly`,
`SameSite`), **not** self-issued JWTs. WebAuthn passkeys as the second factor.

*Why not JWT:* JWTs buy stateless horizontal scale and cross-service auth. This is one API
process and one SPA on the same origin, so the benefit never arrives — but the cost does: a JWT
cannot be revoked, and a revocation blocklist just reinvents sessions badly. For a system holding
aggregator tokens, "kill every session now" is a requirement.

*Why not Keycloak or a hosted IdP:* Keycloak is a container, a datastore, and a permanent upgrade
obligation for 1–3 users. A hosted IdP puts a third party in the login path of your own money.

*Why self-hosted MFA is no longer the trap this file warned about:* Spring Security 7.1 ships
first-party `WebAuthnConfigurer`, `WebAuthnDsl`, `EnableMfaFiltersConfiguration`, and
`WhenWebAuthnRegisteredMfaConfiguration`. Passkeys are enabled, not assembled — and they are
phishing-resistant, unlike the TOTP this file assumed you would hand-roll.

*Follow-up, done in M1a:* the scaffold's `SecurityConfig` disabled CSRF, which was correct for a
bearer-token scaffold and wrong for cookies. It is on: `CookieCsrfTokenRepository` with the SPA
echoing `XSRF-TOKEN` as a header, exempting only local-token requests. `ApiFlowTest.csrfIsEnforced`
pins it, and sign-out re-primes the token (CLAUDE.md).

### D-13 — Frontend styling: Angular Material, alone
No Tailwind, no utility framework layered on top, no second styling system.

*Why:* a budgeting app is data tables, date pickers, and validated form fields — Material's
strongest surface, and accessible without hand-rolling ARIA on a data grid. It is version-locked
to Angular and updated by the same team, which matters on a repo that just came off a four-year
dormancy. M2/M3 bring thousands of transactions per view, needing CDK virtual scroll and sticky
headers — Material is built on the CDK, so that arrives in the same system.

*"Alone" is part of the decision.* The legacy app carried Material + Bootstrap 5 + jQuery + popper.
Material's look is retunable via its token-based theming since v17; CSS Grid and flexbox handle
layout without a utility framework.

### D-14 — Aggregator: no vendor yet, but an aggregator-ready schema now
No vendor commitment. `AccountConnector` is the name of the port — file import is its first
implementation, and the Java interface itself arrives with the second, at M5, when there is
something to abstract over. **What changed: this is no longer fully
deferred.** The M2 schema must absorb aggregator semantics up front, or M5 becomes a migration
instead of an adapter.

Required in the M2 `transaction` / `connection` design:

* **Pending-transaction linkage.** Aggregators return pending rows that later vanish and are
  replaced by a posted row with a different ID, a different post date, and sometimes a different
  amount (tips, fuel holds). The dedupe key `(account, date, amount, normalized description)` will
  happily double-count that transition. Plaid supplies `pending_transaction_id` — there must be a
  column to hold it. This is the same class of bug as the credit-card double-count in DOMAIN.md.
* **Provenance** — which connection or import batch produced each row, so M5 can reconcile
  aggregator data against previously imported statements.
* **ISO currency code** — do not hardcode USD.
* **Provider category hints** — a free tier-1 signal for M3.

*Vendor notes for when M5 arrives:* Plaid is strongest on US checking/savings; SnapTrade is
generally better on brokerage positions and trade data. Covering both banks and Fidelity may
require two connectors, which is a further argument for the port. Plaid production access needs an
application and has historically been unfriendly to individual developers — plan for file import
remaining the primary ingestion path indefinitely (D-09 already makes that case).

### D-15 — Python service: FastAPI, local embeddings, hosted Claude for tier 3
**Framework: FastAPI**, unchanged. Django would drag in an ORM that must then be kept away from
Postgres, fighting the "only `services/api` touches the database" rule. A queue worker is premature.

**Tier 1 (rules)** — built and working.

*Done in M2:* the Chase `Type` column is consumed — `Payment` marks a transfer, `Return` and
`Adjustment` a refund (two flags, because a refund must stay categorizable) — and the categorizer's
source-hint tier ranks it above any description pattern. The dead `looks_like_non_expense()` is gone.

**Tier 2 (similarity) — local, on CPU.** Anthropic has no embeddings endpoint, so "hosted" here
would mean a second vendor anyway. A personal ledger has hundreds of distinct merchants, not
millions, and merchant strings are short — a small local sentence-transformer plus brute-force
nearest-neighbour is instant. **Do not add pgvector or a vector database:** it is unnecessary at
this scale and would violate the single-writer database rule.

**Tier 3 (fallback) — `claude-opus-5` via the Batch API.** Only for rows tiers 1 and 2 could not
resolve. Four choices keep this cheap:

1. **Batch API** — categorization runs after import and is not latency-sensitive. 50% off.
2. **Many transactions per request** (~100), not one per call. Most input tokens are the taxonomy
   and instructions; batching amortizes them across the whole request rather than paying per row.
3. **Prompt caching** on the taxonomy and correction examples — a stable prefix.
4. **Structured outputs** (`output_config.format`) constrained to the category enum, so responses
   are valid categories rather than free text to parse and retry.

*Costs, measured against these choices:* a one-time 5,000-transaction historical backfill lands
around **$1–2**; steady state is a few dozen novel merchants a month, which is noise. Naively
calling once per transaction would cost ~10x that — the batching is what makes it cheap.

*Build in from the start:* persist every suggestion with its method and confidence to the
`categorization` table (DOMAIN.md), since that is both the tier-2 training signal and the only way
M3 can measure accuracy rather than guess. Cap tier-3 calls per import batch so a malformed file
cannot become a surprise bill.

*Not building:* an Ollama implementation or a provider abstraction. Local inference was considered
and rejected on cost grounds — the bill is small enough that a weaker model is not worth a larger
human review queue. If that changes, it is a small module added later.

*Secrets:* `ANTHROPIC_API_KEY` lives in `.env` (gitignored, already stubbed in `.env.example`).
The AI service holds it; it has no database credentials. See SECURITY.md.

### D-14a — Feeling Froggy is an independent app; this one reacts to it
*Raised 2026-08-27. **Corrected the same day** — the first version of this entry was wrong.*

**Allen's decision:** Feeling Froggy is its own application. It does its own categorization and owns
its own books. This system consumes what FF has already decided; it does not re-derive it.

The entry originally recorded here argued the opposite — that because FF banks at the same credit
union, its raw export could simply be imported against the Feeling Froggy `ledger_entity` and no
integration was needed. That reasoning was sound on effort and wrong on architecture. Two systems
categorizing the same transactions independently will disagree, and then the interesting question
stops being "what did I spend" and becomes "which app is right". Cheapest is not the same as
correct when it creates a second source of truth.

What this means concretely:

* **FF sends categorized results**, not raw rows. The unit of exchange is a decision FF has already
  made, so there is nothing here to re-classify.
* **This system may confirm, reconcile and report** — comparing FF's figures against a bank export
  is legitimate and useful. Overriding them is not.
* **The two apps stay decoupled.** They agree on a payload shape, not a database, not a library.
  What this side owes FF is *example data* — a documented contract with realistic samples — so FF
  can build against it without depending on anything here.
* **The transport is an API or MCP surface at M5**, as D-14 always had it. This entry does not
  change that; it changes what travels over it and why.

Raw import against the FF entity still works and is a perfectly good stopgap while FF is being
built. It is a convenience, not the design.

### D-16 — Deployment: homelab box, Tailscale-only
An always-on machine Allen owns, reachable only over a Tailscale mesh VPN. **Never publicly
routable.** No managed cloud — at one user, autoscaling and multi-AZ are cost and complexity that
never activate.

*Why VPN-only is the load-bearing part:* this app has one user and no reason to have a public IP.
Removing public reachability eliminates credential stuffing, login-page attacks, and exposure to a
Spring Security CVE on a system holding bank tokens.

*Effect on M1:* SECURITY.md sets "MFA before this app ever faces the public internet with real data
in it" as a hard gate. Behind Tailscale that gate does not bind, so passkeys are built deliberately
as defense-in-depth rather than as a blocker on shipping M1. **This is contingent on staying
VPN-only** — exposing it publicly later re-arms the gate.

*Correction to this file's original framing:* D-16 was described as determining backup strategy.
It does not. The backup requirement is identical on every target — encrypted, off-site, automated,
and **restore-tested** — and `pg_dump` to encrypted object storage satisfies it anywhere. Backup
work therefore does not wait on hosting, and must precede the first real data. An untested backup
is not a backup, and years of categorization corrections cannot be reconstructed from a bank
statement.

*Accepted cost:* Allen owns uptime, power, and hardware failure. Acceptable for a tool checked a
few times a week; if it becomes daily-critical, a VPS with the same Tailscale-only architecture is
the drop-in alternative.

### D-17 — Conversational control via MCP and Claude Code, not an in-app chat box
*Decided 2026-08-28 with Allen. "Not an in-app chat box" was revised by D-27 on 2026-12-25; the rest stands.*

**Allen's decision:** he wants to type instructions to this system in natural language, and he wants
to use his Claude Max subscription rather than pay API fees. He chose **full control** — the
conversational layer may do anything the UI can, including deleting.

**What we built:** `services/mcp`, an MCP server over the existing REST API, registered in
`.mcp.json`. The chat interface is Claude Code itself.

*Why not an in-app chat box:* it would need `ANTHROPIC_API_KEY` and cost per message. More
importantly, a Max subscription covers Allen's own interactive use through Anthropic's clients — it
is not a backend credential, and wiring an application's inference through Claude Code to avoid API
fees is both outside what the subscription is for and mechanically fragile. Driving the app *from*
Claude Code is the same thing he wanted, is what the subscription is actually for, and costs
nothing. He already has Superwhisper pointed at that window, so it answers the voice request he
withdrew as well.

*This does not reopen D-15.* That decision covers **bulk categorization** — rules, then local
similarity, then a Claude batch fallback at roughly $1–2 for a full historical backfill. That work
is genuinely programmatic and still needs the API. The two are different problems: one is Allen
asking a question, the other is five thousand rows being classified with nobody watching.

*Why full control, and what makes it safe:* Allen was told the risk and chose it. Rather than
narrow the capability, the answer is recoverability — deletion here is soft, and M1 had no way to
undo one, so `POST /transactions/{id}/restore` and `GET /transactions/deleted` were added. Restoring
brings back every leg the same delete removed, or a transfer would come back half-formed.
`delete_transaction` returns the exact call that undoes it. A delete you cannot perform is not safer
than a delete you can undo.

*Authentication:* a bearer token (`LOCAL_API_TOKEN`) that authenticates as the sole account owner.
The design constraints, all tested:

* **Off unless set.** Blank disables the filter outright, so the bypass does not exist by default
  and an empty configured token cannot match an empty presented one.
* **Loopback only**, checked before the token is compared — so a remote caller cannot time it. It
  reads `getRemoteAddr()` and never `X-Forwarded-For`, which is caller-supplied.
* **Constant-time comparison**, so a wrong token leaks no prefix.
* **Minimum 32 characters**, enforced at startup. A guessable bypass is worse than none because it
  looks like protection.

*The concession, recorded rather than buried:* the token asserts the WebAuthn factor, so registering
a passkey no longer covers a caller holding it. Acceptable only while loopback-scoped and VPN-only
(D-16). Revoking it is one line in `.env` and a restart.

*Known limitation:* in Docker the API cannot enforce loopback itself — Docker rewrites the source
address of published traffic, so the check sees the bridge gateway and refuses a caller that really
is local. Compose disables the in-process check and relies on publishing the port to `127.0.0.1`
only, which is the same boundary the rest of the app already depends on. Running natively keeps the
real check, which is why it stays the default. The filter logs this specifically, because the
symptom is a 401 that looks exactly like a wrong token.

*Not built:* account and category deletion. Neither the UI nor the API has ever had it, and adding
it only for the agent would put the most consequential operation in the least supervised place.
Say the word and it is a small piece of work.

### D-18 — Watching the market, and what "trading" may mean here
*Decided 2026-09-26 with Allen, who took the recommendations as given.*

**Fidelity has no API for placing orders.** That is the fact everything else follows from. Reading
Fidelity positions programmatically is possible through an aggregator (SnapTrade, D-14); placing
orders there is not, and no amount of architecture changes it.

**Market data: Alpaca, through the Python service.** A free Alpaca account gives the IEX feed and a
paper-trading account in one signup, which is the whole of what M7 needs to prove itself. The vendor
key lives in `services/ai` — the one outbound connection that container makes, next to the
inference key it will hold later — and the Java API asks it over the compose network, so the rule
that only the API writes to Postgres and the rule that the AI service holds no database credentials
both stand. `MARKET_DATA_PROVIDER=none` is the default: the screen says market data is off rather
than the service inventing anything. A `fake` provider exists for tests and a vendorless stack, and
says so on every quote it produces.

**A price is not money.** Quotes have no direction, never enter the ledger, and never change a
balance. A holding valued at the latest quote is shown *beside* the value its positions snapshot
gave it, labelled as a moment; `v_account_balance` and net worth keep using the snapshot, which is
what the broker asserted. Reversing that would turn net worth into a number that moves every five
minutes on a fraction of IEX volume.

**Egress.** The homelab box is Tailscale-only *inbound*. Outbound to the vendor and to the
notification channel is allowed and named in SECURITY.md; nothing else may open a connection out.

**Alerts: ntfy.** A plain HTTP push service with a phone app, self-hostable on the box and reached
over Tailscale, or the public server with a long random topic. One URL configures it. An alert fires
once when its condition becomes true and re-arms when it is false again — an edge detector, not a
threshold check — and a percent-move alert re-arms each trading day. Every firing is recorded
whether or not it was delivered, with the reason when it was not.

**Trading, when it comes (M7b): propose, confirm, execute, with a ceiling and an off switch.** The
assistant may draft an order. A person confirms it, echoing the quantity and price back, before
anything reaches a broker. A daily notional cap and `TRADING_ENABLED=false` by default bound the
damage a mistake can do. Paper trading first, on Alpaca; a funded account is a configuration change
that earns itself with a track record. Fidelity stays manual: the app prepares the ticket, Allen
clicks. Auto-execution within limits is not ruled out; it is not granted until the paper record says
it should be. Order execution is a different risk class from everything else in this system —
reading a balance wrong shows a bad number, sending an order wrong loses money irreversibly — and
that is why it has its own record here rather than inheriting the ledger's trust model.

**Built (M7b, 2026-09-26).** `trade_order` and `trade_order_event` (V11). The confirmation is an
echo of the draft — symbol, side, quantity and limit must match exactly, and in the browser the
person types the symbol back — and after it come the switch and the cap, each refusing with a
sentence. A refusal is an outcome, not a fault: the order's state after it (confirmed but not sent,
cancelled by the cap, failed at the broker) is kept, so `OrderService.confirm` does not roll back on
a domain refusal. The cap counts what reached the broker today, sized at the limit price or the
quote the draft was made against; a confirmed-but-unsent order may be confirmed again once the
switch is on. Our own `client_order_id` travels to the broker, so a retry cannot place an order
twice. The Python service knows `alpaca_paper` and refuses any base URL that is not the paper host;
`alpaca` and `alpaca_live` are not configuration values. The MCP `confirm_order` tool carries the
destructive hint so the client asks before calling it, and its description says the person confirms,
not the assistant, unless told to in so many words.

**Addendum: a second source for what the first does not carry (2026-12-24, chosen with the owner).**
Alpaca prices US stocks and ETFs and has no mutual funds, which are about half of what is held.
Tiingo's free plan has them through its end-of-day endpoint, so `TIINGO_API_TOKEN` adds it as a
fallback: the first source is asked for everything, and only what it has nothing for goes to the
second. It is not a replacement, because a fund has one price a day and a stock should not.

*A daily close is labelled as one.* `quote.close_date` is set for it and never for a trade, and the
screens, the alerts and the MCP tools say "close of Dec 23, 2026" and name the source. The figure is
the unadjusted close, a fund's net asset value: `adjClose` rewrites old prices for later dividends
and is a price nobody could have traded at.

*Who was asked is remembered here, not in the AI service,* which stays stateless (`price_lookup`,
V25). A fund is asked for again after six hours, so six funds are 24 requests a day against the free
plan's 1,000 and at most 6 in an hour against its 50. A cap of 40 an hour holds however many are
held. What neither source has (a plan's own trust fund, private shares) is left alone for a day,
then a week, then a month at a time. Its holding shows the value from the last positions file and
says that no source carries it. That is a fact about the holding and is not in "needs a look". A
source that could not be asked is a warning, never a no.

*One bad symbol no longer costs the rest.* Alpaca refuses a whole snapshot request when one symbol
is invalid to it, and names the symbol. A plan's fund code with digits in it meant no quote was
stored at all. The named symbol is dropped, the rest are asked for again, and what was dropped goes
the same way as anything else the first source lacks. With no second source, its no is the answer
until one is added.

*Crypto has an address of its own* (`/v1beta3/crypto/us/snapshots`), so a held pair is asked for
apart from the shares and shown at the moment it last traded. Trouble there is a warning and costs
the shares nothing. The second source has no crypto, so a pair never spends one of its requests, and
only a clean no from Alpaca is a no. Like every quote it is not money: balances and net worth keep
the figure from the positions file.

*Daily closes for a range* (`GET /market/closes` in the AI service) are there for a later release to
price past holdings with. (Used since the same day: see the addendum to D-21.)

**Addendum: a page for one symbol, and what a free plan says about it (2026-12-25).** Every symbol
leads to `/markets/{symbol}`: its price over time, what is owned of it, its alerts, what was tested on
it, its details, its dividends and splits, and headlines. Each part has a request and a failure of its
own.

*The page never fetches a price history.* It draws the closes already kept, and leaves a note
(`close_request`, V33) that ten years are wanted. The price refreshes fill it in under the same hourly
allowance as everything else, after what an account's own history needs.

*What the free plan gives was read in Alpaca's documentation, not tried.* Details (`/v2/assets`),
corporate actions and news each have an address, and no page says which plan covers the last two. So a
403 is an answer of its own, `not_in_plan`, and is worded as the plan's limit. There is no address for
fundamentals, earnings or ratings, and the page says so in a sentence instead of leaving a gap. Funds
come from Tiingo: a name, a description, and the dividends in its price rows.

*Answers are kept* (`symbol_profile`): details for 30 days, the rest for less. A failure keeps the
earlier answer, with its date and the reason, and is tried again in an hour.

*Closes are drawn in today's shares,* divided by every split since, or a 10 for 1 split reads as a loss
of nine tenths. Trades are listed with the shares and prices of their day.

**Addendum: a share's official close (V45, 2026-12-29).** After the bell each share showed the time of its
own last trade on IEX, at a price that could be a few cents from the close everybody quotes, beside funds
that say "close of" a day.

*Where it comes from.* `GET /market/official-closes` in the AI service reads Alpaca's daily bars on the
consolidated `sip` feed, for every share in one request and once more for splits. The closes kept for past
holdings (`daily_close`) would have cost nothing and are not it: they are IEX's last trade of the day. The
free plan gives the consolidated feed for everything but the last 15 minutes, and Alpaca does not document
when a daily bar is final, so a day is asked for once its evening is over, at 8:16 pm in New York, as a
study's is. Between the bell and then the last trade stays, labelled as it was.

*Kept apart* (`official_close`). Alerts and orders read the newest row of `quote`, and a close arriving in
the evening is not a trade that crossed a line. So an alert can stand unfired beside a close that is past
it. The view that says what is shown picks the close until something trades in a later day's regular
session. A close that could not be asked for says nothing about the share, and is asked for again in an
hour.

**Addendum: options on paper (V51, 2026-12-30).** The owner asked for options to be opened up for trading.
It starts with the two kinds that have something behind them: a call sold on shares the account owns, and a
put sold with the cash to buy set aside. The most that can be lost on either is known before it is sent.
Buying calls and puts, spreads and rolling are not here.

*The same order, with more to restate.* Columns on `trade_order` and not a table beside it, so there is one
life, one trail of events and one set of gates, and nothing can be sent by a second road. A share order's
row is unchanged. A CHECK keeps the columns all empty or all filled, and refuses one with a strategy on it.

*The cap counts the promise.* A premium of $620 can come with a promise of $70,000, so an option that is
sold counts at its strike times its shares. The cap is $1,000 unless somebody raises it, which stops nearly
every contract. That is the cap working. One bought back counts at what it can cost, so a day that is used
up stops that too.

*Only the paper account stands behind it.* The owner's own shares are at another broker, which would not
deliver them. The form says so and a test pins it.

*Asked twice.* A draft can wait for days. If the call was assigned meanwhile, the draft to buy it back
would open a new position, so everything is checked again after the switch and the cap and before anything
is sent. A no cancels the order. "Could not ask" leaves it confirmed.

*Shares are never counted twice.* It is assumed that the broker's `qty_available` may already leave out what
is behind open calls and working orders. So those are taken off the shares held, and the smaller of that
and `qty_available` is what is free. For cash there is no such second figure: drafts and working puts are
all taken off the options buying power, and if the broker had already held cash back for a working one,
that one is counted twice and the app refuses too early, never too late.

*What became of it is read, not worked out.* When a contract sold here is no longer among the broker's
positions, that is written down once with the shares now held. Expired and assigned look alike there, so
both are said with their figures.

*Assumed, and not tried.* That a refusal for lack of shares or cash can be a 403 with a message as well as a
422, so only a 403 with no reason of its own is read as a bad key. That a sale and a later buy of the same
contract need no `position_intent`. That Alpaca names a class of shares BRK.B and its contracts BRKB.

### D-19 — Strategies and backtests: a backtest is a claim, and a strategy proposes
*Decided 2026-09-26 with Allen ("go to town on all your ideas"), building on D-18.*

**Why build this at all.** Allen may want to day trade, and it will not be at Fidelity (D-18).
Before any money follows a rule, the rule should have to earn it in front of a system built to
disbelieve it. That is what this milestone is: an honest backtester, and a way to run a rule live
that can only *propose*.

**A backtest is a claim.** The backtester is built to be hard on itself, and every choice below is
a choice against flattering the strategy. A signal decided on one bar fills at the *next* bar's
open, never the close it saw. Every fill pays slippage and commission; zero slippage is allowed
and named as a lie. Positions are whole shares, all-in. Buy and hold over the same bars, with the
same costs, is computed every time and shown beside the strategy's return; a result screen or an
MCP answer that shows one without the other is wrong. The last part of the period is held out and
scored separately, so a rule tuned to the first part shows itself. Same-session round trips are
counted and the FINRA pattern day trader rule is named when there are any. Fewer than thirty
closed trades is called noise. Fake bars say so in the first line. All of this arrives as a list
of warnings the person is meant to read before the numbers, and the screen puts it there.

*Amended 2026-12-29: the day trader rule named above has been replaced.* FINRA's Regulatory Notice
26-10, published April 20, 2026 and in effect June 4, 2026, took the pattern day trader designation,
the count of day trades and the $25,000 minimum out of Rule 4210 and put intraday margin standards in
their place. A firm may phase them in until October 20, 2027. The warning now says so: an intraday rule in
a margin account uses intraday margin, Alpaca has been on the new rule since June 4, 2026 (its own notice
and docs, read 2026-12-29), another broker may still be on the old rule, so ask it, and in a cash
account the limit is settled money. It is still a warning read first. A run kept from before keeps its
sentence, and the screen says after it that the rule changed.

**A strategy is a pure function over bars,** in the Python service, with indicators computed once
per series. The same code runs in the backtester and against the newest bars live, so what was
tested is what runs. Four to start: buy and hold (the baseline), a moving-average crossover, RSI
mean reversion, and an opening-range breakout that is flat by every close — the day trader's
classic, and the one that exercises the intraday path. Money and indicators are Decimal; the
Sharpe ratio is the one float, a dimensionless statistic.

**Live, a strategy proposes.** An active strategy is asked for its opinion on a timer (one minute
by default, behind the market scheduler's switch). A new signal becomes a **draft** order through
the M7b pipeline — proposed by the assistant, the strategy's reason as the rationale, sized by the
bar the signal came from — and the person is told through ntfy. Confirming it is the person's
act, with the same echo, switch and cap as any other order. One draft at a time per strategy;
while one is pending the strategy waits, and a signal from a bar already proposed on is not
proposed again. The strategy learns it is long from its own filled orders, not from a guess. Auto-
execution within limits remains what D-18 said it was: not granted until the paper record says it
should be, and when it is, it will be a bounded change to this one step.

A strategy proposes shares and never an option, also since options can be ordered on paper (D-18
addendum, 2026-12-30).

**What it is not.** Not tick data (the free feed is IEX volume), not a portfolio optimiser, not a
promise. Its most valuable output is expected to be "this does not work", said with numbers.

**Addendum: two studies of the whole day (2026-12-24).** *Close and overnight agree* is the owner's
own rule: up into the close and up after hours, buy the 9:30 open, sell at 9:45, never short. *Buy
the dip* is a rule from a public post, moved to 3:45 pm because nobody can trade the close on the
close. Both are judged as every backtest is, and three things are added.

*The same trade with no signal.* The overnight rule is shown beside buying every morning. It is the
average trade after costs that is compared, because a rule that trades less also pays less, and
would win on the total without knowing anything.

*The move beside its cost, to a thousandth of a percent.* An edge this size is invisible at two
decimals, and whether it is bigger than its cost is the whole question.

*A list written down first.* Fifty symbols, dated, chosen before either rule was run. Dropping one
after seeing how it did would be choosing the result.

They cannot be switched on live: the live feed has almost no trading outside regular hours.

**Addendum: what a backtest reads, and what it says when it cannot run (2026-12-24).** Ten years of
daily bars came back as six, because an ordinary backtest read the live feed (IEX), whose history is
short. *Every backtest now reads the consolidated history the studies read*, whatever `ALPACA_FEED`
says. A day is asked for once its evening is over, so the 15 minutes the free plan refuses never are.
Live quotes and live strategies stay on the configured feed, and the result says that their signals
can differ. Prices that begin late or end early are named in the warnings.

*Dividends are on both sides.* The bars were adjusted for splits only, so neither the rule nor buy
and hold was paid a dividend. Now both are, and the warnings say so. Results kept from before are not
changed, so the two are not comparable.

*Only the regular session is used.* The consolidated feed has a lot of thin trading before and after
hours. An ordinary rule was never meant for it, and the yearly figures assume a regular day.

*A refusal is always a sentence.* The service's own request checks answered with a list, and a crash
with no reason at all, and both reached the person as "refused the request". The first is worded now.
The second is called a failure of the service, because it is not the person's doing. A bar with a
zero for a price was one such crash: it is left out and counted.

*A study can be removed whole.* The caller says back the rule and the number of symbols, and a
mismatch removes nothing.

**Addendum: what has been tested is counted, never paged (2026-12-24).** Three questions put to about
fifty symbols each were 151 kept runs. Every way of reading them was a list of runs with a limit (50
unless asked, 200 at most), so the newest question could fill it and nothing said the rest was
missing. "What have we tried, and did any of it work?" had no answer on the screen.

*One line per question, read by a view over every run* (`v_backtest_question`, V28). A question is the
rule, its settings, the bars, the period, the cash, the costs, the share held out and the source of the
prices, which is what removing a study already meant by one. A symbol asked twice counts once, by its
newest run. Each line says on how many symbols the rule made money and on how many it beat holding,
with the middle symbol's return beside the middle hold return.

*A sentence above the table says whether anything worked.* "Nothing tested so far beat buying and
holding on most symbols" is said only when every question put to more than one symbol beat holding on
fewer than half of them. Otherwise what did is named. One symbol is no evidence about most symbols, so
it is in the table and not in the sentence.

**Addendum: six more rules to test, one of them a portfolio (2026-12-25).** Nothing tested had beaten
holding, and the owner asked for more to try. Added as studies: the dip only above its 200-day average,
the two-day RSI pullback, holding overnight only, the turn of the month, holding above the 200-day
average, and momentum rotation. All but the first read daily bars.

*A rule may trade at a close only when it did not need that close to decide.* Overnight buys every close,
and the turn of the month goes by the exchange's calendar. A person sends an order for the close before
it. Every rule that reads a close still fills at the next open.

*Each part and each year starts fresh.* A holding that lasts years is cut at the line: valued at the last
close on one side and bought again, with its cost, on the other. Otherwise a year spent holding from the
year before would be scored as a year in cash. Buy and hold is bought at the same moment.

*The averages warm up before anything is scored,* and buy and hold starts when the rule could. A symbol
with too little history is refused.

*Every study now says what its return leaves out:* the share of days it held shares, and the largest drop
of each side. A rule in cash half the time was not carrying what buy and hold carried. The return before
costs is beside the one after, because the overnight gain is mostly the difference.

*A portfolio is judged against the whole list held equally, not against SPY.* That is the same shares
without the choosing. SPY is shown too. Its one run is kept under SPY, because a run needs a symbol, and
what it held is in the result, so there was no migration. It takes no list of symbols: choosing the list
would be choosing the result. Its first warning is that the list was written in 2026, so the names that
fell out of the top are missing, and that flatters it.

*More rules tried is more chances for one to look good by luck.* Eight questions of the same ten years are
not eight pieces of evidence. A winner here is a reason to look at the held out part and then at paper
trading, never a reason to trade.

**Addendum: a second list, with little hindsight (2026-12-25).** Momentum rotation beat holding all fifty
names, but the fifty were picked in 2026 from what trades most now, so the names that became huge were
on the list before the test began. `funds_2016` is 21 broad funds fixed by a rule about 2015, written in
`market/universe.py`: the nine original sector funds and one heavily traded fund for each broad market,
all begun by 2007.

*A list is asked for by name and never written out,* so choosing the list is still not choosing the result.
Its benchmark is all of that list held equally, with SPY beside it. Holding more than half of a list is
refused, because that is hardly a choice.

*The two lists are two questions.* The name of a list is kept in the run's settings, except for the
default, so results from before there were two still match their question and there was no migration.

*Each list says its own hindsight.* The fund list's is small and not zero: the rule was written in 2026,
funds that closed are missing, and a fund dilutes the big winners inside it.

**Addendum: event studies (2026-12-30).** The owner asked whether news moves prices the way people say. An
event study takes dated events and measures each share against SPY over the same sessions.

*What it claims.* That after these events, these shares moved this much more or less than the market on
average, over this many cases, from a close somebody who heard it could have bought at. A t statistic says
whether an average like that could easily be chance.

*What it does not claim.* That the event caused the move, that the next one will do the same, or that a
trade on it would have paid: costs and dividends are not in it. The t statistic takes the events as separate
cases, and events in the same weeks or on the same shares are not. It is never worded as a probability
that the idea is right.

*It is kept beside the backtests and never counted among them.* "N of M beat buying and holding" counts
rules that were compared with holding. An event study has no rule, no trades and no holding, so adding it
to M would change what the sentence means.

*The answer outlives its events.* Removing a set keeps its studies, or a set that disappointed could be tried
again as if for the first time. A study is removed on its own, with every run of it.

**Addendum: the notebook of ideas (2026-12-30, asked for by the owner 2026-12-23).** An idea is a claim too,
the person's or the AI's, and it is judged the way a rule is: beside holding SPY over the same days, with
the count said first. Three things keep the record honest. *Nothing is edited*, so nobody's memory of what
they said improves. *Everything is scored*, the withdrawn and the changed minds with the rest, because an
author who can take back the bad ones has a good record. *No rate under 10 finished ideas.* "Right" is
whether the share went the way that was said, and "beat SPY" is apart from it, because in a rising market
most ideas that say "up" are right. The two authors are never added together. A purchase with a sentence of
why is an idea like any other, from what was paid. None of this drafts an order.

### D-20 — The app speaks up: one list, said once a day
*Decided 2026-09-26 with Allen, who asked whether there were reminders. There were not.*

**Until now the app only spoke when a price crossed a line.** Everything else it knew — a
statement the ledger disagreed with, an account nobody had imported for a month, a category over
its target, an order waiting on a decision — it knew silently, on a screen someone had to open.
"Complete financial awareness" cannot mean that.

**One list.** `DigestService.compose` produces the list of what needs a look, worst first, as
sentences with the number in them and a screen to go to. The dashboard card, the MCP tool and the
daily push all read that one list, so they cannot disagree, and a new kind of item is added in one
place. Items come only from what the system already knows; nothing is inferred, and nothing here
writes a ledger row.

**Said once a day.** The push goes through the same ntfy channel as price alerts, at a time the
person sets (07:30 in the app's zone by default), and only once per day unless asked. A quiet day
sends nothing by default. Every run is recorded with what it said and whether it got through,
like an alert firing, so "did it run" and "what did it say" have answers.

**Reminders are the person's half.** A dated thing they asked to be told about, once or on a
cadence, with a lead time; done on a recurring one moves it to its next occurrence, done early
included. Amounts are optional and, as everywhere, never floats.

**Thresholds are preferences, not constants.** How long before an account counts as stale, how
long a draft may wait — these are the person's patience, kept in `notice_preference`.

**Addendum: an item can be answered (2026-12-25, asked for by the owner).** "Seen, hide this" takes an
item off the one list, so it leaves the card, the MCP tool and the push together. It lasts while the
finding is the same one. Each kind has a key and says in `DigestService` what changes it: a statement's
difference by any amount, a budget by a further quarter of its target, a stale account only once
something has been brought in and it has gone quiet again. Rising severity always brings an item back.
Hidden items are counted, listed with who, when and why, and can be brought back (V29).

**Addendum: up to three briefs a day (2026-12-30, asked for by the owner).** "Said once a day" above is
amended. A brief goes out at up to three times the person sets, 08:30, 12:00 and 16:30 unless they say
otherwise, and somebody's one time stayed as their first (V47). It starts with what changed since the
brief before it, the moves and the price alerts, and then has the same one list, new items first and the
rest counted. One with nothing new is recorded and not sent. An app that was off sends the latest one due
and not the ones it missed. Between briefs at most a set number of price alerts are sent a day, 3 unless
changed, and the ones after wait for the next brief. *The channel is a setting:* ntfy, Slack by webhook,
both or neither, because the owner has not decided on one and nothing may wait for that. The app itself is
where every brief is kept and read, on the Briefs page (V54, 2026-12-31), so having no channel is not a
failure and is not recorded as one.

### D-21 — The ledger's rhythm: recurring charges found, not declared; net worth kept by day
*Decided 2026-09-26 with Allen, as the next step of "complete financial awareness".*

**Recurring charges are arithmetic over the ledger, and live in the API.** Rows are grouped by a
normalized merchant and direction; three or more at a steady interval make a series, with a
cadence read from the median gap and a typical amount from the median. Every series carries its
evidence — how many times, last seen, typical, whether the amount varies — and a status a person
can act on: upcoming, on track, or missing. This is statistics anyone can check against the
transactions, so it belongs beside the reporting views in `services/api`, not in the AI service;
that boundary is for parsing and for models. If a model ever improves on it, it will replace the
grouping step and nothing else.

**Nothing is declared and nothing is stored.** The report is computed on request from the last
four hundred days. A declared list of subscriptions goes stale the week it is written; a found
list is as current as the last import. The cost is that a merchant whose description changes
looks like a new series for a while, and that is shown rather than hidden.

**Anomalies are the same reading.** A second charge for the same amount at the same merchant
within two days is a possible duplicate (an exact same-day duplicate never reaches the ledger — the
dedupe rule refuses it first). A last amount half again the typical one is flagged. Both feed the
needs-a-look list (D-20) with the numbers in them.

**Net worth is kept by day.** `v_net_worth` is always "now"; `net_worth_snapshot` is what it said
on each date, taken once a day by the housekeeping tick and on request, combined and per set of
books. History, never a balance: the ledger remains the source, and the snapshot table is never
read for a current figure.

**Addendum: a series that will stop (2026-12-25, asked for by the owner).** Series are still found and
not declared, and a person can add that one is ending: so many more, or nothing after a day (V29). The
forecast has only what is still expected. When it runs out it is "ended as expected", also when the
last one never came: the person said it was nearly over, and the screen says how many came. A miss with
another still to come is still called missing.

**Addendum: investments before their first positions file (2026-12-24, asked for by the owner).** The
worked-out history began, for an investment account, at its first positions file: a value was never
carried backwards and never at a quote. That left the net worth line days long beside two years of
bank history. If the shares held on a day are known and so is that day's price, so is the value. This
amends that rule for the days before the first file and for nothing else. On and after a file the
file's own values stand, and today's figure is still the headline.

*The shares are walked back from the first file* through the account's trade history
(`security_movement`, V26), and multiplied by the unadjusted close of each day (`daily_close`). Cash is
walked back the same way, with a money market share as a dollar. Trade dates are used for both: the
ledger's posted date is the settlement, and mixing the two would count a trade twice in between.

*The history had to be kept first.* The importer read a brokerage history for its cash alone and
dropped the symbols, the share counts and every split. It now reports them as movements, beside the
ledger and never in it. Working shares out as dollars over the close was refused: trades do not fill
at the close, and a split nobody saw would draw a wrong line that looks right. Importing the same
files again adds the movements and changes no transaction.

*The walk stops at the first thing it cannot account for,* and what was held before that is unknown,
as it always was. Walking back and forward again lands on the file whatever is missing, so it proves
nothing. What tests a history: no holding below zero on the way back; cash not below zero for more
than a week; the price source's splits and the history's being the same splits; the file's own price
agreeing with the close; every row readable, and its shares times its price near its cash. A gap
between two history files that breaks none of these cannot be seen, so the files have to be a whole
run.

*Prices.* Alpaca first and Tiingo for the days it lacks. Alpaca states no splits on its bars, so they
are read from where its raw and split-adjusted prices part. A missing day is told from a closed market
by the exchange's own holiday rules, and is never filled from its neighbour. The closes are fetched
five symbols at a time with a quote refresh, and leave ten of the shared forty requests an hour for
today's quotes. The graph's request never fetches, and says when prices are still on their way.

*A line of its own.* One account with no history holds the whole net worth line back, so the
investment accounts that do go back have a panel too. It leaves out the rest by name, with the reason.

**Addendum: names in a history, and crypto (2026-12-24).** On real files the walk stopped within days,
because a history does not always say which security a row is about. A plan shortens its funds' names
and gives no symbol, a fund sold years ago is in no positions file, and a share that left through a
merger is listed by its CUSIP.

*A match is said and never guessed.* "In this account's history, this name (or this CUSIP) is this
symbol", with who said it and when, and it can be taken back. A likely looking name is not offered as
a suggestion: a wrong fund would draw a smooth line that is simply false.

*It is checked before it is used.* Each row says what it paid for a share, which has to lie between
that day's close and the one before it, give or take three percent, for nine rows in ten. A plan's
contribution moves shares and no cash, so the dollar figure beside them is kept for this
(`security_movement.stated_value`) and is in no total. An exchange has no price at all: there the
shares that left have to be exactly the shares that were held, with the symbol's whole history then
adding up. What disagrees is refused with the figures. What cannot be settled yet waits and moves
nothing. Two share classes of one fund are closer together than any fair allowance, so the check
cannot tell them apart; it states the typical difference, which is about zero for the right one.

*A fund that changes its ticker is the same question (2026-12-28).* The history has the old ticker up to a
day and the new one after it, and no row that says so. A person says that the one is an earlier ticker of
the other (`security_name_match.kind` `ticker`, V43), it is checked with the same prices, and the walk then
takes both as one holding. The rows keep the ticker they came with, so taking it back undoes it. It goes one
step only. A security has one ticker at a time, so when rows that move shares of the old one go on for more
than seven days after the first of the new one, they were two holdings and it is refused. Seven and not none,
because a reinvested dividend can carry the new ticker a few days before the last contribution under the old.

*Crypto comes from Alpaca's own endpoint for it.* It trades every day, so every calendar day is one
that should have a price. The hour its day ends at is not documented, so it is read from each bar,
kept, and said under the graph.

*A file that lists contributions and no shares* can never be walked, and the account says that instead
of "no trade history". A second file that does list the shares can be added beside it: see the addendum
on a history of shares, below.

**Addendum: a debt joins with what it is secured by (2026-12-25).** The line of what is known took each
account from its own first day. A mortgage known three weeks before its house drew a fall and a rise the
size of the two, and nobody had suffered either. A person can now say what a debt is secured by
(`account.secured_by_account_id`, V37), and the two join that line together, on the later of their days,
with their net.

*Said, never guessed.* Nothing reads the names. It is one asset for a debt, in the same set of books,
and an asset can have several debts. They all join at once, on the day the last of them is known,
because a house with one of its two loans is the same mistake. The cost is that a second loan taken out
years later keeps the house out of this line until then, unless it is left untied.

*If one of them has nothing on record,* the others stay out of that line altogether. It is the one case
where its last point is not the headline net worth, and a note says which account and by how much.

*Only that line.* Net worth, balances, the day an account is known from, and an account's own graph do
not know of the tie.

**Addendum: property is beside the line, not in it (2026-12-26).** On real data the line of what is known
ran for four years and then ended in a wall: a house, its mortgage and one more account all began in the
last five days, under the words "3 accounts join". A house has one stated figure and no past, so a wall is
all it can ever draw there. Every account of type `property`, and every debt tied to one, is now left out of
that line and returned beside it (`known.apart`) with today's balances, the days they were stated and a
sentence. The line's last point plus their net is the headline. The addendum above still holds for a debt
tied to something else, such as a brokerage account. For property the two are apart together, and if one of
them has nothing on record the other is apart by itself.

*Net worth itself is unchanged,* in the headline and in the line that starts once every account is known.

*"Joined" was the wrong word.* It read as something the account did on that day. The day is only where the
account's oldest record begins, so the graph now says "counted from here", and says over the list that it is
not when the account was opened and that an older file can move it back.

**Addendum: the day an account opened, quiet stretches, and a debt's own past (2026-12-28).** The line said
it left out brokerage accounts until their first deposit, when the broker showed they did not exist before
it. A person can now say when an account opened (`account.opened_on`). Before that day nothing is missing.
From it to the first record the account is nothing, but only when its records walked back come to nothing.
Money that was there before the first record contradicts it, and then those days stay unknown, with a note.

*A gap can be answered as well as filled.* The broker's own search showed that three weeks with no history
file had been quiet, and the note could not be told so. `quiet_stretch` (V40) keeps that, with who and when.

*Property is still beside the line.* A mortgage with years of stated balances has a past even when its house
has one value, so each of them is drawn from the day it is known, in a chart under the line, with their net
from the day both are. "No past to draw" is said only of an account with one stated figure and no rows.

**Addendum: a debt alone is not net worth, and a replaced card is one account (2026-12-28).** Once a card's
statements went back years before any other account, the line of what is known opened below zero and stayed
there until something owned was on record. Every figure was right, and it read as years of negative net worth,
which nobody can know. The line now begins on the first day something owned is in it. The days before are
returned apart (`known.debtOnly`) and drawn as what was owed.

*It goes with an opening day.* An account that says when it opened is there from that day with nothing in it,
because somebody has said so. So it counts as something owned from then, and still never begins a line before
anything is on record.

*A card replaced as lost kept its history under its old number,* and the import refused those files, as it
should have with nothing to say they were for the same account. `account_former_mask` (V41) is where a person
says it. The refusal names that way out. Nothing suggests it, because other digits usually mean another account.

**Addendum: a history of shares beside the money, and a fund nobody prices (2026-12-28).** A plan's own
download can list contributions in dollars and no shares, so its account began at its first positions file.
A second file with the fund, shares and price of every row can now be added as shares only. It writes
`security_movement` and no transactions, because the money is already in the ledger under other words.

*The dollars are still compared.* Month by month, what the file says went in is held against the ledger. A
history may date a contribution by its pay date or its trade date, and a ledger may leave out dividends and
fees, so the comparison uses the way that fits best and says what it left out. A month that differs is a
warning with both figures. Refusing the file would lose good shares over a few dollars.

*A plan's own fund may be in no market.* Its history is then the only record of what a share cost. Those
prices are used only when every source has said it does not carry the fund. Between two of them the last one
holds, with no limit, and a note names the fund and says so. That is an exception to "a missing day is never
filled from its neighbour". It is made because the choice there is this or nothing, and it is never made for
a security a source does carry. (One day a source skipped is another matter, below.) The prices stay on the movement (`security_movement.price`, V42) and out of
`daily_close`, so nobody can take one for a market close.

*A fee paid by a sale* is often two rows: the fee, and the sale that raised the money. The fee is cash out
and the sale is shares out and cash in, so together they cost the account once. A fee row that lists shares
with no other fee row near it is shares leaving and no cash.

*A source can skip a day.* One fund had eight months of closes and three market days with none, and each
stopped the walk. When the account traded the fund that day, its own price is used. Otherwise a single day
with the same source's close on the market days either side is held at the close before, as a closed market
is. Two days running still stop it, and so does a day near a split. A note names the days.

*A row can move less than its file can show.* Shares given to three decimals turn a cent reinvested into 0
shares. Such a row was read, so it is no hole: when its dollars are no more than that rounding hides, it is
left out, and the import counts them in one sentence. Kept rows from before go when the file is imported again.

*A stated balance checks the walk.* A quarter's statement can be stated as a balance. When what the account
held that day is more than a dollar away, a note says both figures. The line stays what was held.

### D-22 — Categorization, wired: history first, rules second, every decision kept
*Decided 2026-09-26 with Allen. D-15 named the tiers; this is how the first two run.*

**The person's own history is the first tier, and it lives in the API.** Earlier rows from the
same merchant (the recurring detector's key, D-21) that were categorized, and how consistently,
are the best evidence there is, and they are this database's, not the AI service's. Two agreeing
rows are the minimum; the confidence climbs with the count and falls with disagreement. The rules
tier in the Python service answers by category *name*; the API maps the name to the person's
categories. The higher confidence wins.

**Ninety percent applies; less waits with its reason.** A suggestion at or above 0.90 naming a
category the person has is applied without waiting, and recorded as `applied` — a fourth
resolution, distinct from a person's `accepted`, because the accuracy figure must be able to tell
them apart. Anything lower waits in the review queue with its confidence, tier and rationale. A
rule naming a category the person does not have waits by name, and the screen offers to create
it; nothing is invented behind the person's back.

**Every decision resolves its suggestion.** Choosing the suggested category accepts it; choosing
another corrects it, with the target kept; choosing none rejects it. That record is the training
set for the third tier and the denominator of the only accuracy figure this system reports:
(applied + accepted) over everything judged. Reported with its count, never alone.

**Two rules kept from the groundwork.** A suggestion of nothing (`method="none"`) is never a
row. A suggestion that says "transfer" is ignored here: only the file's own word marks a transfer.

**Not yet.** The third tier (a model, local or hosted) and the measured baseline on a synthetic
twin of the real month; the roadmap's "done when" still stands.

### D-23 — A family's totals: anchored balances, and transfers that are believed
*Decided 2026-12-22 with Allen, after a six-month made-up family with known answers came out wrong
while every suite was green. Amends D-22.*

**A balance starts from what the bank said.** `v_account_balance` summed imported rows from zero, so
any account not imported from its first day was off by its starting balance — and reconciliation,
which did use the opening balance, reported no difference. Now the newest checkpoint is the starting
point and only rows after it (by posted date) are added. A checkpoint is a statement's closing
balance or one a person states (`POST /accounts/{id}/balance`), which is also how a house, a car, a
401(k) at an unsupported custodian, or a card whose file carries no balance gets a value. A bank's own
figure replaces a stated one for the same day; a stated one is never reported as a mismatch. An account
with rows and no checkpoint says "no starting balance" on screen.

**Transfers follow the same 0.90 bar as categories.** D-22 ignored a rule that said "transfer", so a
card payment or an investment seen from checking counted as spending on top of what it paid for.
Wording that can only mean the person's own accounts is graded 0.90 and applied; looser wording waits
in the queue with a yes/no. `TransferMatcher` links the two halves when both are known, and only
*suggests* when one half is known and an equal, opposite amount sits in another account that week. A
person's "not a transfer" is final.

**Two identical charges on one day are two charges.** Rows alike on every field are numbered within
their file, and the number is part of the second one's identity. A re-import counts the same way.

**The account a person picks is the link** when neither it nor the file is linked elsewhere.

**Owner is a label, not a login.** Two adults and "Joint" need telling apart; the one login stays (V6).

### D-24 — What Feeling Froggy sends, as agreed
*Settled 2026-12-22 between Allen and the two sessions. Refines D-14a. Neither side is built yet.*

This app pulls, read-only, from `/api/integrations/finance/v1/{accounts,categories,transactions,balances}`
on the Feeling Froggy side. Exact decimals as strings; a stable UUID per record; a correction is a new
version of the same id; voids stay in the feed; payments and sales only, not unpaid bills; the
counterparty of a sale is the channel, never the buyer. `balances` also carries a monthly tithing
figure (10% of sales, shipping included, sales tax left out).

**Allen's decisions — do not reopen.** Business costs the household paid arrive as `kind: expense`,
`account_id: null`, `paid_by: "household"`, `tax_claimed` true or false, with nothing owed to anyone.
There is no LLC formation date, no before/after flag and no tax-category mapping, on either side.

**This app still tracks it.** What the household put into the business is a record here
(`/reports/paid-for-business`, by year) and is never worded as a debt. Later, perhaps, what that money
might have become over time. When the feed is built, one purchase must not count twice: once from the
personal card imported here, once from Feeling Froggy's household expense.

### D-25 — A giving plan: a share of chosen money in, against what was given
*Settled 2026-12-23 with Allen. Built the same day (V18).*

One plan per person: a percentage, the day it starts, the category giving is booked to, and the
categories whose money in is the base. `GivingService` is the only place the arithmetic is done; the
Tithing screen, the MCP `giving` tool and the needs-a-look list all read it.

* **The base is chosen, not "all income".** Take-home pay counts. A reimbursement is not pay, so its
  category is simply not chosen. What a business pays its owners counts, and it lives in that
  business's books under an expense category as a credit — so the base is "money in under these
  categories, net, in every set of books", not "categories of kind income".
* **Invested money is not counted while it stays invested.** Moving money to or from a brokerage is
  a transfer, and transfers are never in the base. What a withdrawal should count as (the gain, or
  the whole of it) is still open; until it is settled nothing from a brokerage is counted.
* **Given is the giving category and its sub-categories, net of refunds.**
* **Each month's share is rounded to the cent, and the total is the months added up**, so the table
  can be checked by hand (D-23).
* **Behind is measured to the end of last month.** A month under way is unfinished, not short; the
  needs-a-look sentence appears only when what was due through last month exceeds everything given
  so far by a dollar or more.

**2026-12-23: the word is tithing.** The owner calls it tithing, so the app's words say tithing while
the code keeps the name giving. The screen is at `/tithing`; `/giving` still leads there.

**2026-12-23: money taken out of investments.** *Settled with Allen; closes what the second point
left open. Applies when the plan says to count it (`count_withdrawals`, V23), which is off unless
chosen.*

* **(a) From an ordinary investment account, only the gain counts.** What was put in was already
  counted when it was earned.
* **(b) Where the money goes makes no difference.** A wire to the business counts the same as a move
  to checking. Cash changing form inside the account (a purchase, a reinvestment, a fee) and a move
  to another investment account are not withdrawals.
* **(c) From a retirement account the whole amount counts**, as recorded in the file, which is after
  any tax withheld, because that money was never counted.
* **(d) Accounts in books held for someone else are never counted.** It is not the household's money.
* **A wire nobody paired is listed, not skipped.** The importer marks a wire or funds transfer as a
  transfer and names the other account only when it finds exactly one match. Left unpaired it has
  the same shape as a purchase, so it would vanish from the list without a word. A transfer with no
  other account whose description reads as a wire or an electronic funds transfer is listed as
  undecided and counted in nothing until someone says which account received it
  (`PUT /transactions/{id}/transfer` takes `transferAccountId`) or that it is not a transfer.
* **Money put back in changes nothing.** *(Allen, 2026-12-23.)* A deposit or wire into an investment
  account carries no share of its own, and it does not cancel what was counted on an earlier
  withdrawal. Few of these are expected.

**The gain is worked out by proportion.** From the positions nearest the day (the last on or before
it, otherwise the first after): what the account was worth, less what was put in, over what it was
worth. Put in is the cost basis of the holdings, with cash at its face. That share of the withdrawal
counts, to the cent. An account at a loss counts nothing. With no positions, or a holding whose cost
basis is missing, the gain is *not worked out*: it is listed, counted apart and named in the summary,
never taken as zero.

*Why:* the exact gain on the shares sold is not in the brokerage's history file, and the year-end tax
form that has it would count swaps, where one holding was sold to buy another and the money never
left. The proportion needs only the positions already imported, and anyone can check it by hand.

**2026-12-28: money left out on purpose is an exception, with its reason (V39).** *Settled with
Allen.* What a business pays back to the household is not tithed by the household when the business
tithes its own sales: that would be tithing twice. A category that is only not chosen says nothing, and
a year later nobody can tell a decision from an oversight. So a plan can name exceptions
(`giving_plan_exception`), each with a reason a person typed, up to 200 characters. What came in under
one since the start is worked out by the same query as the base, by month and in total, and is in no
figure of the plan. The Tithing screen lists them under "Left out on purpose", with nothing come in too.
A category cannot be both counted and an exception, and where the tithe is filed cannot be one. Like a
counted category, an exception is that category only and not its sub-categories. Saving replaces the
plan, exceptions included. This narrows the first point above: what a business pays its owners counts
only when the person chooses it.

**The setup is three questions in plain words.** *(2026-12-25.)* The screen asked for a base, a
category and a date in the app's own terms, and Allen could not tell what it wanted. It now asks what
share and from when, which money coming in counts, and where the tithe is filed when it is paid, and
reads the answers back in a sentence before anything is saved. The figure beside each kind of money
is the last 12 full months on record. The rules above did not change.

### D-26 — PDF statements: read by `pypdf`, proved by their own balances
*Settled 2026-12-25. Allen approved adding a PDF library; the choice of which is recorded here.*

Older history for some accounts exists only as PDF statements.

**The library is `pypdf` (BSD, pure Python, no dependencies), pinned by the lock and capped below 8.**
Its layout mode writes a page as fixed-width text, and in trials with proportional type and
right-aligned figures a column's right edge came out at the same character down the page, give or take
a few where a long description pushed it. `pdfplumber` gives true coordinates but brings `pdfminer.six`,
Pillow and `pypdfium2`, a compiled PDF engine, into the service that opens files from outside.
*Why not that:* nothing tried needed it. If a real statement's columns cannot be told apart, this is the
decision to revisit.

**One generic reader, not one per bank.** A row is a line that begins with a date and has an amount.
The direction comes from the column, the section heading, a mark on the figure or the running balance,
in that order. A position is an estimate, so where the running balance moved by exactly the row's amount
the other way, the balance is believed and a warning says so. When nothing decides, the row is left out
and named. *Why:* a missing row shows as a difference in dollars, and a guessed one shows as nothing.

**The proof is the statement's own.** Opening balance plus rows equals closing balance, or the import
says by how much it does not. The rows are kept either way, and so are the bank's stated balances: the
balance is right even when a row is missing, and reconciliation shows the gap.

**Refused, each with a sentence:** a scan (no OCR), a password, AES encryption even without a password
(reading it needs the `cryptography` package, which nobody has approved), more than 100 pages, rows with
no year and no period to take one from, and a PDF with several opening and closing balances that fit no
reading of its rows, because that is usually two accounts in one file.

**A PDF does not match the same month from a CSV or OFX file.** The wording differs, so the identity
does (`TransactionService.dedupeKey`). Matching on date and amount alone would drop real second
purchases, so the import adds the rows, counts the ones that look alike and says to check them.

### D-27 — An assistant inside the app, through the owner's own Claude Code
*Settled 2026-12-25. Revises D-17's "not an in-app chat box".*

**Allen's decision:** he wants something in the app that helps with all of it, on the screen where the
question comes up, and he does not want to pay for an API key when his plan already covers Claude Code.

**What we built:** an **Ask** panel in the web app. The API passes the question to a small program on
the Mac (`services/assistant`), which runs `claude --print` once with the finance MCP server (D-17) and
passes the answer back as it is written.

**What changed since D-17.** D-17 said that running the app's inference through Claude Code was outside
what a subscription is for. Anthropic's documentation has since been read for exactly this case:

* It does not "prevent an end user from signing in to the unmodified Claude Code binary with their own
  Claude subscription", and `claude -p` runs "draw from your subscription limits".
* What it does not allow is a product: offering Claude login to other people, or sending their questions
  through one person's plan. That needs an API key.

One person, on their own computer, signed in as themselves, running the program as it was shipped, is
the first case. Sources, read on 2026-12-25:
[legal and compliance](https://code.claude.com/docs/en/legal-and-compliance),
[headless mode](https://code.claude.com/docs/en/headless.md),
[authentication](https://code.claude.com/docs/en/authentication.md),
[the Agent SDK with a Claude plan](https://support.claude.com/en/articles/15036540-use-the-claude-agent-sdk-with-your-claude-plan).

**It must move to an API key before either of these, not after:**

* **a second user**, including somebody in the same household;
* **hosting anywhere but his own machine**, which includes the homelab in D-16.

If the terms change, that is a third. Nothing here may be offered to anyone else as it stands.

**The rules it runs under:**

* **It reads and does not change anything.** Every finance tool is named as one that reads or one that
  writes, and a test fails when a new one is not. It is given only the first kind. Asked for a change, it
  says what the change would be and which screen makes it. Order tools are never given.
* **It has nothing else.** No files, no shell, no web, and none of the owner's own Claude Code settings,
  hooks, memory or connectors.
* **It is a host program, not a container.** The sign-in is in the macOS keychain, where a container
  cannot reach it. It listens on 127.0.0.1, refuses any other address, and asks for a shared secret.
* **An API key in its surroundings is never passed on.** Claude Code always prefers a key when it finds
  one, so the bill would arrive with no sign of why. The program says so when it starts and finds one.
* **An hour has a limit** (30 questions by default), so a mistake in the app cannot use up the plan.
* **Conversations are kept in the app's database**, failures with their reasons, and can be deleted there.

*Accepted cost:* it works only while `make assistant` is running on the Mac, it shares the plan's limits
with everything else he uses Claude for, and it depends on a command line that changes between versions.
When Claude Code is missing, signed out or out of allowance, the panel says which.

*This does not reopen D-15.* Bulk categorization is thousands of rows with nobody watching, and that is
still rules, then the API if it is ever needed.

### D-28 — Benefits and insurance: a record of what a person was told
*Settled 2026-12-28.*

**Allen's decision:** the facts of his benefits (plans, deductibles, what each costs, a match, a vesting
date) are worth storing, so that "what is our deductible?" has an answer and a budget target built on one
has a source.

**What it is:** `benefit` and `benefit_figure` (V38), read at `/benefits`, by the Ask panel and by the MCP
`benefits` tool. A person types the facts, or has them typed. One that ends is kept as history, and one
that starts later is shown as starting later.

**What it is not:**

* **Not a calculation.** The one piece of arithmetic is what a cost comes to in a year. Nothing works out
  a match, what is left of a deductible or what a grant is worth.
* **Not money.** Nothing here is in the ledger, a balance, net worth, a budget or a forecast.
* **Not a place for identifiers.** There is no column for a member, policy or account number, and any text
  with nine or more digits in a row is refused. A shorter number, or one broken up by dashes or spaces, is
  not caught: the words beside the notes box are what asks for those to be left out.

**Paychecks a year is one column on `app_user`**, 24 until somebody changes it, and the screen says the
number it is counting with. *Why not a settings table:* it is one number about one person.

**A cost nobody knows is not zero.** It is left out of the yearly total and counted beside it.
