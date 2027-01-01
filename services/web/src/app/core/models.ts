/**
 * Wire types for the Spring Boot API.
 *
 * <p>Money arrives as a JSON number and is kept as a `number` here, which is safe only because
 * nothing in the browser does arithmetic on it — every figure the UI shows is computed in SQL or
 * Java (`BigDecimal`/`NUMERIC(19,4)`) and formatted here. If a total ever needs to be summed
 * client-side, it must not be done with `+` on these values.
 */

import type { HeldTogether, StudyReport } from './study-models';

export type Direction = 'debit' | 'credit';
export type CategoryKind = 'expense' | 'income';
/** `held` is someone else's money: its own row everywhere, in no combined total. */
export type EntityKind = 'personal' | 'business' | 'held';

export interface Me {
  id: number;
  email: string;
  displayName: string;
}

export interface LedgerEntity {
  id: number;
  name: string;
  kind: EntityKind;
  active: boolean;
}

export interface Account {
  id: number;
  name: string;
  accountType: string;
  ledgerEntityId: number;
  currency: string;
  active: boolean;
  /** Signed: negative means owed. See the sign convention in V2__core_domain.sql. */
  balance: number;
  transactionCount: number;
  lastActivity: string | null;
  /** Last four digits, for recognising the account. Never the full number. */
  mask: string | null;
  /**
   * Where the balance came from. `holdings` means a brokerage snapshot's market value — correct
   * only as of `balanceAsOf`, which is why both are shown rather than hidden. `checkpoint` means a
   * statement's balance, or one a person stated, plus what moved after it. `transactions` means
   * the sum of the rows with no starting balance known, which is wrong for any account that had
   * money in it before its first import.
   */
  balanceSource: 'transactions' | 'holdings' | 'checkpoint';
  balanceAsOf: string | null;
  /** Null unless every position has a known basis; a partial basis is not a basis. */
  costBasis: number | null;
  /** Whose it is, as a label. Not a login. */
  owner: string | null;
  /** What a debt is secured by, when somebody has said so. */
  securedByAccountId: number | null;
  /** The day it opened, when somebody has said so. Before it the account is nothing, not unknown. */
  openedOn: string | null;
  /** The last fours it had before it was given a new number, in the order they were said. */
  formerMasks: FormerMask[];
}

/** A last four an account used to have, so that a file naming it is accepted. */
export interface FormerMask {
  mask: string;
  note: string | null;
  saidBy: 'person' | 'assistant';
  saidAt: string;
}

/** Days no history file covers for an account, and the sentence that names them. */
export interface HistoryGap {
  accountId: number;
  accountName: string;
  from: string;
  to: string;
  note: string;
}

/** A gap in which somebody said nothing happened. */
export interface QuietStretch {
  id: number;
  accountId: number;
  accountName: string;
  from: string;
  to: string;
  note: string | null;
  saidBy: 'person' | 'assistant';
  saidAt: string;
}

/** A name a brokerage history has for a security, and what somebody said it is. */
export interface SecurityNameMatch {
  id: number;
  accountId: number;
  /** `ticker` when `called` is an earlier ticker of `symbol`. */
  kind: 'name' | 'cusip' | 'ticker';
  called: string;
  symbol: string;
  /** Only a confirmed one is used in any figure. */
  status: 'waiting' | 'confirmed' | 'dropped';
  /** What it was checked against, or why it could not be, in sentences. */
  evidence: string;
  saidBy: 'person' | 'assistant';
  saidAt: string;
}

export interface SecurityNames {
  unmatched: { accountId: number; name: string | null; cusip: string | null; rows: number }[];
  matches: SecurityNameMatch[];
}

/** A balance on record for an account. `manual` is one a person stated. */
export interface AccountCheckpoint {
  id: number;
  asOf: string;
  balance: number;
  source: 'import' | 'manual';
  filename: string | null;
}

/** A file that touched an account. Both counts zero: it held nothing new. */
export interface AccountFile {
  importId: number;
  filename: string | null;
  at: string | null;
  transactions: number;
  holdings: number;
}

export interface AccountMonth {
  month: string;
  moneyIn: number;
  moneyOut: number;
  /** False for the month under way. */
  complete: boolean;
}

/** What is behind one account. Every list is newest first; `basis` is the server's sentence. */
export interface AccountHistory {
  basis: string;
  checkpoints: AccountCheckpoint[];
  files: AccountFile[];
  months: AccountMonth[];
  /** Purchases, sales and the like inside an investment account: in neither figure. */
  insideCount: number;
}

/** One position in an account's latest snapshot. Market value is a magnitude, never signed. */
export interface Holding {
  id: number;
  accountId: number;
  symbol: string;
  name: string | null;
  cash: boolean;
  securityType: string;
  asOf: string;
  quantity: number | null;
  lastPrice: number | null;
  marketValue: number;
  costBasis: number | null;
  totalGainLoss: number | null;
}

export interface Category {
  id: number;
  name: string;
  kind: CategoryKind;
  parentId: number | null;
  active: boolean;
}

export interface Target {
  id: number;
  categoryId: number;
  ledgerEntityId: number;
  amount: number;
  cadence: string;
  /** A yearly one whose unspent part is there the next year: a fund. */
  carriesForward: boolean;
  effectiveFrom: string;
  effectiveTo: string | null;
  note: string | null;
}

/** One yearly target that builds up, as it stands in `year`. Every figure is the server's. */
export interface Fund {
  categoryId: number;
  name: string;
  ledgerEntityId: number;
  books: string;
  perYear: number;
  /** The day it began, or is to begin. */
  since: string;
  /** False for one still to start, whose first year is `year`. */
  begun: boolean;
  year: number;
  /** Below zero when earlier years were overdrawn. */
  carriedIn: number;
  added: number;
  spent: number;
  /** Below zero when it is overdrawn. */
  left: number;
  sentence: string;
}

export interface Funds {
  on: string;
  funds: Fund[];
  /** What a fund is and is not, or that there is none. */
  sentence: string;
}

/** A stated amount of one transaction that belongs to another category. */
export interface TransactionSplit {
  id: number;
  categoryId: number;
  amount: number;
  note: string | null;
  /** The set of books this part counts in, when it is not the row's own. */
  ledgerEntityId?: number | null;
}

export interface Transaction {
  id: number;
  accountId: number;
  categoryId: number | null;
  transactionDate: string;
  amount: number;
  direction: Direction;
  /** Negative for a debit. The value to sum for a balance. */
  signedAmount: number;
  description: string;
  merchant: string | null;
  transfer: boolean;
  transferAccountId: number | null;
  /** Both legs of one transfer share this. */
  transferGroupId: string | null;
  source: string;
  /** The file's own word for the row — "Payment", "Return", "XFER". Null for a manual entry. */
  sourceType: string | null;
  /** On a review row: the open suggestion, if any (M3a). */
  suggestion?: Suggestion | null;
  /** The set of books the row counts in: its account's, unless it was moved. */
  ledgerEntityId?: number;
  /** What a person knows about the row that the bank did not say. */
  note?: string | null;
  /** Looked at and cannot be answered yet. Still uncategorized in every total. */
  setAside?: boolean;
  /** Parts of the row that belong to other categories. The row's own category keeps the rest. */
  splits?: TransactionSplit[];
  /** What the row's own category keeps once the parts are taken out. */
  remainder?: number;
}

/** What the categorizer proposed for a row, how sure it was, from which tier, and why. */
export interface Suggestion {
  /** Null when the rule named a category the person does not have yet; see suggestedName. */
  categoryId: number | null;
  categoryName: string | null;
  suggestedName: string | null;
  confidence: number;
  method: 'rule' | 'similarity' | 'model';
  rationale: string | null;
  /** The suggestion is "this is a transfer between your accounts", not a category. */
  transfer?: boolean;
}

export interface SuggestOutcome {
  considered: number;
  suggested: number;
  applied: number;
  notes: string[];
}

export interface CategorizationStats {
  open: number;
  applied: number;
  accepted: number;
  corrected: number;
  rejected: number;
  byRule: number;
  bySimilarity: number;
  /** (applied + accepted) / (applied + accepted + corrected); null until something was judged. */
  precisionPct: number | null;
}

/** Spring Data's page envelope, narrowed to the fields the UI uses. */
export interface Page<T> {
  content: T[];
  totalElements: number;
  totalPages: number;
  number: number;
  size: number;
  last?: boolean;
}

export interface NetWorthRow {
  /** Null on the combined row. */
  ledgerEntityId: number | null;
  netWorth: number;
  /**
   * How many of the accounts in this figure are valued from a holdings snapshot rather than the
   * ledger, and the date of the oldest such snapshot. A brokerage balance is its last positions
   * import; a deposit made since is not in the figure until the next one. Shown beside the number
   * because a net worth without that date can be quietly wrong by whatever moved after it.
   */
  snapshotAccounts: number;
  oldestSnapshot: string | null;
  /** On the combined row: what is in books held for someone else, and so not in `netWorth`. */
  heldForOthers: number;
}

export interface SpendRow {
  month: string;
  categoryId: number;
  categoryName: string;
  categoryKind: CategoryKind;
  ledgerEntityId: number;
  netAmount: number;
  /** By the month. Null when no target is set, which is the normal case, or when it is a yearly one. */
  targetAmount: number | null;
  remaining: number | null;
  transactionCount: number;
  /** As it was entered; null with no target. */
  targetCadence: string | null;
  /** A yearly target, and the calendar year against it to the end of `month`. Null for any other. */
  yearTarget: number | null;
  yearSpent: number | null;
  /** Below zero when the year is over it. Null for income. A fund's counts what it carried in. */
  yearRemaining: number | null;
  /** What earlier years of a target that builds up left, or below zero. Null for any other target. */
  yearCarriedIn: number | null;
}

/**
 * What moved in a month, categorized or not. Every SpendRow is categorized spend only, so a month
 * that is mostly still in the review queue looks cheap without this beside it. Transfers are
 * excluded; `moneyIn` includes refunds, which is why it is not called income.
 */
export interface MonthlyTotalsRow {
  month: string;
  /** Null on the combined row. */
  ledgerEntityId: number | null;
  moneyOut: number;
  moneyIn: number;
  uncategorizedOut: number;
  uncategorizedCount: number;
  transactionCount: number;
}

/** What went to one category in a range, refunds taken off. */
export interface CategorySpending {
  /** Null for money out that has no category yet. */
  categoryId: number | null;
  name: string | null;
  /** Zero or below when refunds came to as much as the spending. */
  amount: number;
  count: number;
  /** Its place among every category by all that was ever spent. Picks a colour, nothing else. */
  position: number | null;
}

export interface SpendingByCategory {
  from: string;
  to: string;
  accountId: number | null;
  /** Every amount, the ones below zero included. */
  total: number;
  /** Only the amounts above zero: the whole that a share is a share of. */
  charted: number;
  /** Spent in books held for someone else, and in neither figure above. */
  heldForOthers: number;
  /** Largest first. */
  categories: CategorySpending[];
}

/** A first budget from what was spent. Nothing in it is saved. */
export interface TargetProposal {
  months: number;
  ledgerEntityId: number;
  /** Oldest first. A month that is not on record is unknown, never $0.00. */
  window: { month: string; onRecord: boolean }[];
  countedMonths: number;
  categories: ProposedTarget[];
  uncategorizedOut: number;
  uncategorizedCount: number;
  summary: string;
}

export interface ProposedTarget {
  categoryId: number;
  name: string;
  parentName: string | null;
  /** One figure per month of the window, in order. */
  amounts: number[];
  /** Null when nothing was spent in any of the months. */
  average: number | null;
  /** Null when there is nothing to propose: no spending, or refunds came to as much. */
  proposed: number | null;
  /** The same money for a whole year. */
  proposedYearly: number | null;
  /** Yearly when it is bought only now and then, and then `cadenceReason` says why. */
  proposedCadence: 'monthly' | 'yearly';
  cadenceReason: string | null;
  currentTarget: number | null;
  currentCadence: string | null;
  currentBuildsUp: boolean;
  /** The day the current target starts, which may still be to come. */
  currentFrom: string | null;
}

/** Targets of one cadence: `amount` as entered, `perYear` the same money for a year. */
export interface PlanPart {
  cadence: string;
  count: number;
  amount: number;
  perYear: number;
}

/** One category's target for spending, as it was entered and for a year. */
export interface PlannedCategory {
  categoryId: number;
  name: string;
  cadence: string;
  amount: number;
  /** For a fund, what each year adds and never what was carried in. */
  perYear: number;
  carriesForward: boolean;
  /** Picks its colour, as in `CategorySpending`. Null when nothing was ever spent under it. */
  position: number | null;
}

/** Whether a set of books' targets add up. The server works out every figure and every sentence. */
export interface BudgetPlan {
  ledgerEntityId: number;
  /** The day whose targets these are: today, or the first day any starts when none is in effect. */
  on: string;
  when: string;
  /** Targets in effect that day, income included. 0 means there is no plan at all. */
  targetCount: number;
  /** The last 12 full months, and how many of them there is a record of. */
  from: string;
  to: string;
  monthsOnRecord: number;
  spending: {
    count: number;
    perYear: number;
    parts: PlanPart[];
    sentence: string;
    /** The part of it in targets that build up from year to year. Null when none does. */
    setAside: { count: number; perYear: number; sentence: string } | null;
    /** Each of the targets, the largest first. They add up to `perYear`. */
    categories: PlannedCategory[];
  };
  income: {
    /** What the figure is: income targets, what came in, or neither. */
    basis: 'targets' | 'received' | 'none';
    perYear: number | null;
    parts: PlanPart[];
    received: number;
    /** With income targets, what came in under income categories that have none. */
    notCounted: number;
    sentence: string;
  };
  /** Income less planned spending for a year. Null when one of the two is missing. */
  difference: number | null;
  verdict: string;
  notPlanned: {
    total: number;
    categories: { categoryId: number; name: string; spent: number }[];
    uncategorizedOut: number;
    uncategorizedCount: number;
    sentence: string;
  };
  /** Targets that begin after `on`, and so are not in it. */
  later: { count: number; first: string; sentence: string } | null;
}

export interface ReconciliationRow {
  statementId: number;
  accountId: number;
  periodStart: string;
  periodEnd: string;
  closingBalance: number;
  computedBalance: number;
  /** Non-zero means the ledger and the statement disagree, in dollars. */
  difference: number;
  reconciled: boolean;
  /**
   * Set when the statements beside it cancel its difference to the cent: money dated either side of a
   * closing day, and nothing missing. It is its account's sentence, the same on each of them.
   */
  datedNote?: string | null;
  /**
   * `opening_balance`: computed from the statement's own starting figure, so a difference is a
   * real discrepancy. `full_history`: computed by summing everything ever, so a difference may
   * only mean the account's early history was never imported.
   */
  baseline: 'opening_balance' | 'previous_checkpoint' | 'full_history' | 'stated';
}

/** Watching the market (M7a). A price is not money: nothing here is summed into a balance. */
export interface MarketStatus {
  provider: string;
  available: boolean;
  detail: string | null;
  scheduled: boolean;
  refreshEvery: string;
  notifierConfigured: boolean;
  lastRefreshAt: string | null;
  lastRefreshOutcome: string | null;
  /** Who prices mutual funds, or null when nobody does. */
  fundSource: string | null;
  /** That in a sentence, naming the setting when there is none. */
  fundSourceDetail: string | null;
}

export interface WatchlistEntry {
  id: number;
  securityId: number;
  symbol: string;
  name: string | null;
  note: string | null;
  createdAt: string;
  crypto: boolean;
}

export interface QuoteRow {
  securityId: number;
  symbol: string;
  name: string | null;
  price: number | null;
  previousClose: number | null;
  /** When the previous close was, for a crypto pair. Null for what closes with the exchange. */
  previousCloseAt: string | null;
  /** Today's move against the previous close, in percent. Null when unknown. */
  changePct: number | null;
  asOf: string | null;
  /** The day this is the closing price of. Null for a trade, which is the only thing with a time. */
  closeDate: string | null;
  /** "alpaca", "tiingo", "fake". A fake quote is a stand-in and is labelled as such on screen. */
  source: string | null;
  /** Why there is no price, once every source has said it has none. */
  noPriceNote: string | null;
  watched: boolean;
  held: boolean;
  /** A pair such as BTC/USD. It trades every hour of every day, so it has no "today". */
  crypto: boolean;
}

export interface RefreshResult {
  provider: string;
  fetched: number;
  stored: number;
  warnings: string[];
  alertsFired: number;
}

export interface HoldingAtMarket {
  accountId: number;
  accountName: string;
  securityId: number;
  symbol: string;
  securityName: string | null;
  cash: boolean;
  snapshotAsOf: string;
  quantity: number | null;
  snapshotPrice: number | null;
  /** What the positions file said, on snapshotAsOf. The figure balances and net worth use. */
  snapshotValue: number;
  livePrice: number | null;
  quoteAsOf: string | null;
  /** The day the quote is the closing price of. Null for a trade. */
  quoteCloseDate: string | null;
  quoteSource: string | null;
  /** quantity × latest quote; a moment, never the balance. Null without a quote or a quantity. */
  liveValue: number | null;
  /** Why there is no quote, once every source has said it has none. */
  noPriceNote: string | null;
  crypto: boolean;
}

/** What a holding is. `equity` is a single company; `unknown` is never taken for one. */
export type HoldingKind = 'equity' | 'etf' | 'mutual_fund' | 'bond' | 'crypto' | 'cash' | 'unknown';

/** One security over every household account that has it, at its positions files' own values. */
export interface PortfolioHolding {
  securityId: number;
  symbol: string;
  name: string | null;
  cash: boolean;
  kind: HoldingKind;
  /** Whose word that is: the file's (cash), a person's, or the price source's name. Null when unknown. */
  kindFrom: 'file' | 'person' | 'source' | null;
  saidBy: 'person' | 'assistant' | null;
  saidAt: string | null;
  sourceName: string | null;
  value: number;
  /** Percent of the total, to one decimal. Null when the total is not above zero. */
  share: number | null;
  accounts: number;
  taxable: number;
  retirement: number;
}

export interface PortfolioPart {
  value: number;
  share: number | null;
}

/** A taxable holding worth less than was paid for it. `added` is the server's sentence, or null. */
export interface BelowCost {
  securityId: number;
  symbol: string;
  name: string | null;
  accountId: number;
  accountName: string;
  value: number;
  cost: number;
  difference: number;
  addedOn: string | null;
  added: string | null;
}

/** The household's investments as a whole. With no positions file `total` is null and `nothing` says so. */
export interface Portfolio {
  total: number | null;
  nothing: string | null;
  oldestFile: string | null;
  newestFile: string | null;
  /** "by the positions files of Dec 22, 2026" */
  by: string | null;
  heldForOthers: number;
  largestCompany: PortfolioHolding | null;
  companies: PortfolioPart | null;
  cash: PortfolioPart | null;
  taxable: PortfolioPart | null;
  retirement: PortfolioPart | null;
  holdings: PortfolioHolding[];
  notKnown: string | null;
  withoutFile: string | null;
  belowCost: BelowCost[];
  costUnknown: string | null;
}

/** Something held, beside the same money put into SPY on the same days. */
export interface Beside {
  from: string;
  to: string;
  worth: number;
  /** What the same money in SPY would have been worth on `to`. */
  index: number;
  difference: number;
  /** "$120.00 ahead of SPY" */
  verdict: string;
  /** What else there is to know about it; usually null. */
  note: string | null;
  putIn: number;
  /** Percent with the timing of the money taken into account; a year's when `yearly`. */
  rate: number | null;
  indexRate: number | null;
  yearly: boolean;
}

export interface BesideAccount {
  accountId: number;
  name: string;
  comparison: Beside | null;
  /** Why there is no comparison. Only for books held for someone else. */
  why: string | null;
}

export type BesidePeriodKey = 'since' | 'year' | '1y' | '3y' | '5y';

export interface BesidePeriod {
  key: BesidePeriodKey;
  label: string;
  /** Every period this is, when more than one comes to the same thing; `same` says so. */
  keys: BesidePeriodKey[];
  same: string | null;
  sentence: string;
  household: Beside | null;
  accounts: BesideAccount[];
  /** Accounts in books held for someone else, in none of the household's figures. */
  others: BesideAccount[];
  leftOut: string[];
  /** Accounts with next to nothing in them, counted and not listed. */
  small: string | null;
  othersSmall: string | null;
  points: { asOf: string; worth: number; index: number; putIn: number }[];
}

export interface BesideHolding {
  securityId: number;
  symbol: string;
  name: string | null;
  comparison: Beside;
  /** Why it says little yet; null for one held longer than a month. */
  recent: string | null;
}

/** How the investments have done beside the index. With `waiting` there is no figure yet. */
export interface Performance {
  index: string;
  waiting: string | null;
  cautions: string[];
  notes: string[];
  periods: BesidePeriod[];
  holdings: {
    rows: BesideHolding[];
    cannot: string | null;
    notCompared: { symbol: string; why: string }[];
    leftOut: string | null;
  } | null;
}

export type AlertRule = 'above' | 'below' | 'pct_move';

export interface PriceAlert {
  id: number;
  securityId: number;
  symbol: string;
  name: string | null;
  rule: AlertRule;
  threshold: number;
  active: boolean;
  armed: boolean;
  lastFiredAt: string | null;
  note: string | null;
  crypto: boolean;
}

export interface AlertEvent {
  id: number;
  alertId: number;
  symbol: string;
  name: string | null;
  rule: AlertRule;
  threshold: number;
  price: number | null;
  firedAt: string;
  message: string;
  delivered: boolean;
  deliveryError: string | null;
  /** Past the day's cap: not sent on its own, and named in the next brief. Not a failure. */
  held: boolean;
  /** When a brief named it, or null when none has yet. */
  briefedAt: string | null;
  /** No channel was set up, so it is kept in the app. Not a failure. */
  noChannel: boolean;
}

export interface CreateTransaction {
  accountId: number;
  transactionDate: string;
  amount: string;
  direction: Direction;
  description: string;
  categoryId?: number | null;
  transfer?: boolean;
  transferAccountId?: number | null;
}

export interface ImportResult {
  id: number;
  accountId: number | null;
  filename: string | null;
  status: 'pending' | 'parsed' | 'applied' | 'failed';
  rowCount: number;
  /** Rows newly added. */
  appliedCount: number;
  /** Rows already present and skipped — a re-import is mostly these. */
  duplicateCount: number;
  /** Rows categorized without a person (M3a), and rows left with a suggestion to review. */
  autoCategorized: number;
  suggested: number;
  /** Rows recognised as moving between the person's own accounts, so not spending. */
  transfersMarked: number;
  error: string | null;
  startedAt: string;
  completedAt: string | null;
  /**
   * Accounts the file refers to that don't exist here yet, named by the institution. The UI offers
   * to create these — nobody should have to look up their own account digits to make an import work.
   */
  unlinkedAccounts: UnlinkedAccount[];
  /**
   * What the parser could not read or had to assume: a row with an unreadable date, a file that
   * was not UTF-8, a checkpoint it would not record. Each one is a sentence for the person who
   * uploaded the file. Empty is the normal case.
   */
  warnings: string[];
  /** Those of `warnings` that name days no history file covers. Empty for a past import. */
  gaps: HistoryGap[];
  /**
   * The file's shares and prices were kept and none of its money, as asked. `rowCount` is then its
   * movements. False for a past import, whose first note still says it.
   */
  sharesOnly: boolean;
}

export interface UnlinkedAccount {
  /** Opaque stable link derived from the account number. Never the number itself. */
  key: string;
  mask: string | null;
  name: string | null;
  transactionCount: number;
}

// --- orders (M7b, D-18) ---

export type OrderVenue = 'paper' | 'manual';
export type OrderSide = 'buy' | 'sell';
export type OrderType = 'market' | 'limit';
export type OrderStatus =
  | 'draft'
  | 'confirmed'
  | 'submitted'
  | 'accepted'
  | 'partially_filled'
  | 'filled'
  | 'placed_manually'
  | 'cancelled'
  | 'rejected'
  | 'expired'
  | 'failed';

/**
 * An order from proposal to fill. Nothing here is a ledger row: a fill changes what is owned, and
 * what is owned is learned from the next positions import.
 */
export interface TradeOrder {
  id: number;
  symbol: string;
  venue: OrderVenue;
  side: OrderSide;
  quantity: number;
  orderType: OrderType;
  limitPrice: number | null;
  timeInForce: 'day' | 'gtc';
  status: OrderStatus;
  proposedBy: 'person' | 'assistant';
  rationale: string | null;
  /** The quote the draft was sized against, when it was a market order. */
  referencePrice: number | null;
  /** quantity × (limit price or reference price): what the cap measures and the person confirms. */
  notionalEstimate: number;
  broker: string | null;
  brokerOrderId: string | null;
  brokerStatus: string | null;
  filledQuantity: number;
  filledAvgPrice: number | null;
  createdAt: string;
  confirmedAt: string | null;
  submittedAt: string | null;
  filledAt: string | null;
  closedAt: string | null;
  lastError: string | null;
  /** "buy 2 AAPL at market (paper)" — the sentence a confirmation restates. */
  description: string;
  /** What an option order is about. Null for shares. Its quantity is contracts, each of 100 shares. */
  option?: OrderOption | null;
}

// --- options on paper (M13f) ---

export type OptionIntent = 'covered_call' | 'cash_secured_put' | 'buy_to_close';
export type OptionKind = 'call' | 'put';

/** What the contract is, which is also what a confirmation restates. */
export interface OptionEcho {
  intent: OptionIntent;
  expiresOn: string;
  strike: number | string;
  kind: OptionKind;
}

export interface OrderOption extends OptionEcho {
  contract: string;
  strike: number;
  meaning: {
    /** The limit times the shares. */
    premium: number;
    /** What it means, in the server's sentences. Every figure in them is worked out there. */
    says: string[];
  };
}

export interface ProposeOption {
  symbol: string;
  intent: OptionIntent;
  kind: OptionKind;
  expiresOn: string;
  strike: string;
  contracts: string;
  limitPrice: string;
  proposedBy: 'person';
  rationale: string | null;
}

/** `failure` is why the broker could not be asked, in its words. It is never "there are none". */
export interface OptionExpirations {
  symbol: string;
  expirations: string[];
  whole: boolean;
  failure: string | null;
}

export interface OptionStrikes {
  symbol: string;
  expiresOn: string;
  /** What the strikes are nearest to, in order; null when no price is known. */
  sharePrice: number | null;
  sharePriceAt: string | null;
  strikes: { strike: number; openInterest: number | null }[];
  whole: boolean;
  failure: string | null;
}

export interface OptionEstimate {
  bid: number | null;
  ask: number | null;
  asOf: string | null;
  failure: string | null;
}

/** An option the paper account has sold and not bought back. */
export interface OpenOption {
  contract: string;
  symbol: string;
  kind: OptionKind;
  strike: number;
  expiresOn: string;
  contracts: number;
  takenIn: number | null;
  /** How many this app sold and could still buy back. None for one sold elsewhere. */
  closable: number;
  description: string;
}

export interface OpenOptions {
  open: OpenOption[];
  /** What became of contracts sold here that the paper account no longer has. */
  outcomes: { id: number; noticedAt: string; note: string }[];
  failure: string | null;
}

export interface ProposeOrder {
  symbol: string;
  venue: OrderVenue;
  side: OrderSide;
  /** Strings all the way to the server, like every amount in this app. */
  quantity: string;
  orderType: OrderType;
  limitPrice: string | null;
  timeInForce: 'day' | 'gtc';
  proposedBy: 'person';
  rationale: string | null;
}

/** The echo that confirms a draft. It must be the draft's own symbol, side, quantity and limit. */
export interface ConfirmOrder {
  symbol: string;
  side: OrderSide;
  quantity: string;
  limitPrice: string | null;
  /** An option's contract, restated too. */
  option?: OptionEcho;
}

export interface OrderEvent {
  id: number;
  at: string;
  fromStatus: OrderStatus | null;
  toStatus: OrderStatus;
  actor: 'person' | 'assistant' | 'system' | 'broker';
  note: string | null;
}

export interface TradingStatus {
  /** The kill switch, TRADING_ENABLED. Off means a confirmed paper order is kept, not sent. */
  enabled: boolean;
  dailyNotionalCap: number;
  usedToday: number;
  remainingToday: number;
  broker: {
    broker: string;
    available: boolean;
    /** Always true from this release's brokers; shown as an alarm if it is ever false. */
    paper: boolean;
    marketOpen: boolean | null;
    buyingPower: number | null;
    portfolioValue: number | null;
    detail: string | null;
  };
}

// --- strategies and backtests (M7c, D-19) ---

export type Timeframe = '1Min' | '5Min' | '15Min' | '1Hour' | '1Day';
export const TIMEFRAMES: Timeframe[] = ['1Min', '5Min', '15Min', '1Hour', '1Day'];

export interface StrategyParamSpec {
  name: string;
  label: string;
  type: 'int' | 'decimal' | 'choice';
  description: string;
  /** Decimals as strings, as everywhere. */
  default: string;
  min: string | null;
  max: string | null;
  /** What a "choice" may be. */
  options?: { value: string; label: string }[];
}

export interface StrategyInfo {
  kind: string;
  label: string;
  description: string;
  /** Needs intraday bars; refuses a daily timeframe. */
  intraday: boolean;
  /** Runs as a background study, never as a plain backtest or live. */
  study?: boolean;
  /** The only bars a study reads, or null for a choice of short ones. */
  timeframe?: Timeframe | null;
  /** One run holds many symbols of the fixed list at once. */
  portfolio?: boolean;
  /** The few funds a portfolio rule always trades. It takes no list then. Empty for the rest. */
  funds?: string[];
  /** What to start with when nobody says. */
  initial_cash?: string;
  params: StrategyParamSpec[];
}

/** A saved rule. Active means it proposes drafts on a timer; it never trades by itself. */
export interface SavedStrategy {
  id: number;
  name: string;
  kind: string;
  params: Record<string, string>;
  symbol: string;
  timeframe: Timeframe;
  quantity: number;
  active: boolean;
  notes: string | null;
  lastEvaluatedAt: string | null;
  lastEvaluation: string | null;
  lastSignalAt: string | null;
  lastSignal: string | null;
  createdAt: string;
}

export interface SaveStrategy {
  name: string;
  kind: string;
  params: Record<string, string>;
  symbol: string;
  timeframe: Timeframe;
  quantity: string;
  notes: string | null;
}

/** The Python service's metrics, decimals as strings; sharpe is the one float. */
export interface BacktestMetrics {
  bars: number;
  trades: number;
  total_return_pct: string;
  benchmark_return_pct: string;
  max_drawdown_pct: string;
  win_rate_pct: string | null;
  profit_factor: string | null;
  avg_trade_pct: string | null;
  exposure_pct: string;
  sharpe: number | null;
  final_equity: string;
  day_trades: number;
}

export interface BacktestTradeRow {
  entered_at: string;
  exited_at: string | null;
  quantity: number;
  entry_price: string;
  exit_price: string | null;
  pnl: string | null;
  return_pct: string | null;
  reason_in: string;
  reason_out: string | null;
  same_day: boolean;
}

export interface BacktestResultBody {
  provider: string;
  strategy: string;
  params: Record<string, string>;
  symbol: string;
  timeframe: Timeframe;
  start: string;
  end: string;
  metrics: BacktestMetrics;
  in_sample: BacktestMetrics | null;
  out_of_sample: BacktestMetrics | null;
  equity_curve: { ts: string; equity: string }[];
  trades: BacktestTradeRow[];
  /** The honesty notes. Shown before any number. */
  warnings: string[];
  /** Only from a day study. */
  study?: StudyReport | null;
}

export interface BacktestRun {
  id: number;
  strategyId: number | null;
  kind: string;
  params: Record<string, string>;
  symbol: string;
  timeframe: Timeframe;
  start: string;
  end: string;
  initialCash: number;
  slippageBps: number;
  commission: number;
  outOfSampleFraction: number;
  provider: string;
  bars: number;
  trades: number;
  dayTrades: number;
  totalReturnPct: number;
  benchmarkReturnPct: number;
  maxDrawdownPct: number;
  sharpe: number | null;
  finalEquity: number;
  inSampleReturnPct: number | null;
  outOfSampleReturnPct: number | null;
  warnings: string[];
  createdAt: string;
  /** Only on a single run; the list carries null. */
  result: BacktestResultBody | null;
}

/**
 * One question and how it came out: a rule, its settings, a period and its costs, over every symbol
 * it was put to. The counts, medians and trades are over the newest run of each symbol.
 */
export interface BacktestQuestion {
  /** The newest run of it. */
  runId: number;
  kind: string;
  params: Record<string, string>;
  timeframe: Timeframe;
  start: string;
  end: string;
  initialCash: number;
  slippageBps: number;
  commission: number;
  outOfSampleFraction: number;
  provider: string;
  symbols: number;
  /** Every run kept, the superseded ones too. */
  runs: number;
  madeMoney: number;
  beatHold: number;
  medianReturnPct: number;
  medianBenchmarkReturnPct: number;
  trades: number;
  createdAt: string;
  /** These three belong to one run, so they are null when there is more than one symbol. */
  symbol: string | null;
  outOfSampleReturnPct: number | null;
  warnings: string[] | null;
  /**
   * Only for one run that held many symbols at once. Then `symbol` is what it is kept under, and
   * holding means the whole list held equally, or what `against` says. Drops are positive.
   */
  portfolio?:
    | (HeldTogether & {
        /** SPY alone. Null when that is what it is compared with already. */
        marketReturnPct: number | null;
        maxDrawdownPct?: number | null;
        holdMaxDrawdownPct?: number | null;
      })
    | null;
}

export interface RunBacktest {
  kind: string;
  params: Record<string, string>;
  symbol: string;
  timeframe: Timeframe;
  start: string;
  end: string;
  initialCash: string;
  slippageBps: string;
  commission: string;
  outOfSampleFraction: string;
  strategyId: number | null;
}

export interface StrategyOutcome {
  strategyId: number;
  name: string;
  symbol: string;
  action: string | null;
  reason: string | null;
  orderId: number | null;
  note: string;
}

// --- the app speaks up (M8, D-20) ---

export interface DigestItem {
  kind:
    'reconciliation' | 'order' | 'reminder' | 'budget' | 'stale' | 'alerts' | 'strategy' | string;
  severity: 'high' | 'medium' | 'low';
  /** A sentence with the number in it. The push and the dashboard show the same one. */
  text: string;
  link: string;
  /** What it is about, without the figures: the handle to hide it by. */
  key: string;
}

/** A person's "seen, hide this", for as long as it is the same finding. */
export interface HiddenAnswer {
  note: string | null;
  hiddenBy: 'person' | 'assistant';
  hiddenAt: string;
}

export interface HiddenItem extends DigestItem, HiddenAnswer {}

export interface DigestRun {
  id: number;
  forDate: string;
  ranAt: string;
  manual: boolean;
  /** Which of the day's three, and the time it was set for then. Null when it was asked for. */
  slot: number | null;
  slotTime: string | null;
  items: number;
  sent: boolean;
  /** Why it was not sent, or which channel failed. */
  deliveryError: string | null;
  body: string;
  /** No channel was set up, so it is kept in the app. Not a failure. */
  noChannel: boolean;
  deliveredTo: string | null;
  unread: boolean;
}

/** What a ticker is called, for a text that has it alone. */
export interface SymbolName {
  symbol: string;
  name: string;
}

/** A brief, or a price alert or unusual move said on its own, on the Briefs page. */
export interface BriefEntry {
  /** "brief:12", "alert:5" or "move:7". */
  key: string;
  kind: 'brief' | 'alert' | 'move';
  at: string;
  /** Which of the day's three, and the time it was set for then. */
  slot: number | null;
  slotTime: string | null;
  manual: boolean;
  symbol: string | null;
  body: string;
  /** `nothing_new` is a brief kept quiet on purpose, and is never unread. */
  outcome: 'sent' | 'kept_here' | 'failed' | 'held' | 'nothing_new';
  deliveredTo: string | null;
  deliveryError: string | null;
  briefedAt: string | null;
  unread: boolean;
  /** The shares in `body` that it does not name itself, and that have a name on record. */
  names: SymbolName[];
}

/** A page of them. `total` and `unread` count all there are, never the page. */
export interface BriefFeed {
  entries: BriefEntry[];
  total: number;
  unread: number;
  newestBriefAt: string | null;
  more: boolean;
}

export interface Unread {
  count: number;
  newest: BriefEntry | null;
}

/** One of the day's three briefs. */
export interface BriefTime {
  slot: number;
  /** HH:mm in the app's zone. */
  at: string;
  on: boolean;
}

/** A way to be reached, by name. Its address is a secret and never leaves the server. */
export interface Channel {
  name: string;
  configured: boolean;
}

export interface DigestSettings {
  digestEnabled: boolean;
  briefs: BriefTime[];
  staleAfterDays: number;
  draftWaitHours: number;
  quietWhenEmpty: boolean;
  /** Price alerts sent on their own in a day. One past it waits for the next brief. */
  alertCap: number;
  /** Whether a push has anywhere to go. How the app was started, not a setting saved here. */
  notifierConfigured: boolean;
  channels: Channel[];
}

export type ReminderCadence = 'once' | 'weekly' | 'monthly' | 'quarterly' | 'yearly';

export interface Reminder {
  id: number;
  title: string;
  notes: string | null;
  dueOn: string;
  cadence: ReminderCadence;
  leadDays: number;
  amount: number | null;
  active: boolean;
  lastDoneOn: string | null;
  /** The day it comes back to the list, when it was put off. */
  snoozedUntil: string | null;
}

export interface NewReminder {
  title: string;
  notes: string | null;
  dueOn: string;
  cadence: ReminderCadence;
  leadDays: number;
  /** A string, like every amount; null when there is none. */
  amount: string | null;
}

// --- cash flow and net worth history (M9, D-21) ---

export interface NetWorthPoint {
  asOf: string;
  /** Null on the combined row. */
  ledgerEntityId: number | null;
  netWorth: number;
  snapshotAccounts: number;
}

/** One line of past net worth, worked out from the ledger. The sentences are the server's. */
export interface WorkedLine {
  /** Null when nothing in the line is on record; `startReason` then says so. */
  startsOn: string | null;
  startReason: string;
  /** From when to when, how the points are spaced and how the line moved. Null with no points. */
  span: string | null;
  points: { asOf: string; amount: number }[];
}

/**
 * The day an account is counted from, and what it was worth then. A debt is below zero. Something
 * owned and the debts secured by it are one: `name` has all of them and `amount` is their net.
 */
export interface JoinedAccount {
  accountId: number;
  name: string;
  asOf: string;
  amount: number;
  /** Each of them by itself. Empty for an account by itself. */
  together: { accountId: number; name: string; amount: number }[];
  /** The day it opened, when that is known. Before it the account is not missing from anything. */
  openedOn: string | null;
  /** Counted from the day it opened, as nothing until its first money, and not from a record. */
  opened: boolean;
  /** Only when `opened`: the day of the first money and what it was worth then. */
  firstMoney: { asOf: string; amount: number } | null;
}

/** A property or a debt tied to one, with what is known of its past. */
export interface ApartAccount {
  accountId: number;
  name: string;
  amount: number;
  /** The day of the stated figure; null when nobody stated one. */
  asOf: string | null;
  /** A value stated now and then, which holds until the next. A debt moves between. */
  property: boolean;
  startsOn: string;
  statedOn: string[];
  points: { asOf: string; amount: number }[];
}

export interface ApartGroup {
  name: string;
  net: number;
  accounts: ApartAccount[];
  /** The first day all of them are known. Null for one by itself. */
  netFrom: string | null;
  points: { asOf: string; amount: number }[];
}

/**
 * What the known line leaves out on purpose: property and the debts tied to it. A house has a value
 * on the few days somebody stated one, so in a line over time it could only be a wall.
 */
export interface KeptApart {
  /** All of it together. With the line's last point it is net worth, unless `neverIn` has a name. */
  net: number;
  /** What is apart, how much, from when and why, as a person reads it. */
  sentence: string;
  /** A property and every debt tied to it. */
  groups: ApartGroup[];
}

/** The days before the known line begins, when the only accounts on record are debts. */
export interface DebtOnly {
  from: string;
  /** The day before the line begins, or today when there is no line. */
  to: string;
  /** What is on record then, and why it is not the line. */
  sentence: string;
  accounts: JoinedAccount[];
  /** All of them together, below zero. Never net worth. */
  points: { asOf: string; amount: number }[];
}

/**
 * Every account known on each day, but for what is `apart`. One is left out before its first day,
 * never taken as zero. It begins when something owned is first in it.
 */
export interface KnownLine extends WorkedLine {
  /** In the order they came in; those of the first day are what the line starts with. */
  joined: JoinedAccount[];
  /** Who the earlier part leaves out, and until when. Null when it leaves out nobody. */
  leavesOut: string | null;
  /** Accounts with a balance that are in none of it; `notes` says why. Usually empty. */
  neverIn: string[];
  /** Null when there is no property. */
  apart: KeptApart | null;
  /** Null when something owned is in the line from the first record on. */
  debtOnly: DebtOnly | null;
}

export interface WorkedHistory {
  banks: WorkedLine;
  /** Every account, property too, and only from the day all of them are known. */
  netWorth: WorkedLine;
  known: KnownLine;
  /** The investment accounts known before their first positions file. Null with no such file. */
  investments: WorkedLine | null;
  /** That past closing prices are still to come, and for which accounts. */
  fillingIn: string | null;
  /** The accounts the investments line leaves out, or cannot take further back, and why. */
  investmentNotes: string[];
  /** Those of `investmentNotes` that can be answered by saying nothing happened then. */
  gaps: HistoryGap[];
  notes: string[];
}

export type RecurringStatus = 'upcoming' | 'on track' | 'missing' | 'ended' | 'ended as expected';

/** What was said about a series that will stop: so many more, or nothing after a day. */
export interface RecurringEnding {
  expectMore: number | null;
  nothingAfter: string | null;
  countedFrom: string;
  /** How many have come since it was said. */
  seenSince: number;
  /** How many are still expected; null when a day was given. */
  left: number | null;
  /** It came again after it should have stopped, so it is forecast as usual. */
  keptGoing: boolean;
  saidBy: 'person' | 'assistant';
  saidAt: string;
}

/** A recurring charge found in the ledger, with its evidence. */
export interface RecurringSeries {
  key: string;
  label: string;
  accountName: string;
  direction: Direction;
  cadence: 'weekly' | 'biweekly' | 'monthly' | 'quarterly' | 'yearly';
  typicalAmount: number;
  amountVaries: boolean;
  lastAmount: number;
  lastDate: string;
  nextExpected: string | null;
  occurrences: number;
  status: RecurringStatus;
  /** Null until somebody says it is ending. */
  ending: RecurringEnding | null;
  /** What to say of one that did not come when it should have; null for any other. */
  missing: { key: string; text: string; hidden: HiddenAnswer | null } | null;
  /** What it comes to in a month. Null for money in, and for one that is missing or has stopped. */
  perMonth: number | null;
}

export interface ExpectedCharge {
  date: string;
  label: string;
  accountName: string;
  direction: Direction;
  amount: number;
}

export interface CashflowAnomaly {
  kind: 'duplicate' | 'unusual_amount' | string;
  severity: 'high' | 'medium' | 'low';
  text: string;
  date: string;
  key: string;
  amount: number;
  /** Null unless it was seen and hidden. */
  hidden: HiddenAnswer | null;
}

export interface CashflowReport {
  series: RecurringSeries[];
  upcoming: ExpectedCharge[];
  anomalies: CashflowAnomaly[];
  expectedOut: number;
  expectedIn: number;
  days: number;
  /** What the found outflows add up to per month at their cadence; a rate, not a window. */
  monthlyRecurringOut: number;
  /** Positive balances of checking, savings and cash accounts. */
  liquidCash: number;
  /** Weeks that cash covers the monthly rate; null without both. */
  runwayWeeks: number | null;
  /** That cash on each day of the window as the expected charges come. Empty with no cash. */
  forecast: { date: string; amount: number }[];
  /** The first day it is at its lowest. */
  lowest: { date: string; amount: number } | null;
  /** When that is below zero, by how much and why, in the server's sentence. */
  shortfall: string | null;
  muted: { key: string; label: string | null }[];
}

// --- year in review ---

export interface CategoryYear {
  categoryId: number;
  name: string;
  kind: CategoryKind;
  /** Income as received; for an expense category, spend as a positive figure (refunds reduce it). */
  amount: number;
  count: number;
}

export interface YearReview {
  year: number;
  ledgerEntityId: number | null;
  entityName: string | null;
  income: number;
  expenses: number;
  net: number;
  /** Still in the review queue: a year total without these is wrong by this much. */
  uncategorizedOut: number;
  uncategorizedIn: number;
  uncategorizedCount: number;
  categories: CategoryYear[];
}

// --- giving (D-25) ---

export interface NamedCategory {
  id: number;
  name: string;
}

/** Money the plan leaves out on purpose, and why. */
export interface GivingPlanException {
  category: NamedCategory;
  reason: string;
}

export interface GivingPlan {
  percent: number;
  startsOn: string;
  /** Giving is booked here; its sub-categories count too. */
  givingCategory: NamedCategory;
  /** The share is taken from money in under these. */
  incomeCategories: NamedCategory[];
  /** Whether money taken out of investments joins the base. */
  countWithdrawals: boolean;
  exceptions: GivingPlanException[];
}

/** What came in under one exception since the plan started. In none of the plan's figures. */
export interface GivingLeftOut extends GivingPlanException {
  months: { month: string; cameIn: number }[];
  total: number;
  /** All of it as a person reads it, with the reason. */
  sentence: string;
}

export interface GivingMonth {
  month: string;
  /** Money in under the chosen categories only. */
  income: number;
  /** What counted of the money taken out of investments. */
  investmentGain: number;
  due: number;
  given: number;
}

/** Money that left an investment account while the plan counts it. */
export interface GivingWithdrawal {
  transactionId: number;
  date: string;
  accountName: string;
  description: string;
  amount: number;
  /** Null when the gain could not be worked out; `how` then says why. Never shown as zero. */
  counted: number | null;
  how: string;
}

export interface GivingReport {
  /** Null when no plan is set. */
  plan: GivingPlan | null;
  months: GivingMonth[];
  income: number;
  investmentGain: number;
  due: number;
  given: number;
  /** The share less what was given: positive is short, negative is ahead. */
  behind: number;
  /** The same to the end of last month, which is how the screen opens. Null before a month has finished. */
  closed: { through: string; due: number; behind: number } | null;
  /** Oldest first; empty when the plan does not count them. */
  withdrawals: GivingWithdrawal[];
  /** How many withdrawals are in none of the figures. */
  unresolved: number;
  exceptions: GivingLeftOut[];
  summary: string;
}

export interface SaveGivingPlan {
  percent: string;
  startsOn: string;
  givingCategoryId: number;
  incomeCategoryIds: number[];
  countWithdrawals: boolean;
  exceptions: { categoryId: number; reason: string }[];
}

// --- benefits and insurance (D-28) ---

export type BenefitKind =
  | 'medical'
  | 'dental'
  | 'vision'
  | 'hsa'
  | 'fsa'
  | 'life'
  | 'disability'
  | 'retirement'
  | 'equity'
  | 'pay'
  | 'other';

export type CostPer = 'paycheck' | 'month' | 'year';

/** One labelled figure: an amount, words, or both. */
export interface BenefitFigure {
  label: string;
  amount: number | null;
  text: string | null;
}

export interface Benefit {
  id: number;
  kind: BenefitKind;
  name: string;
  provider: string | null;
  covers: string | null;
  startsOn: string;
  /** The last day it is in effect. */
  endsOn: string | null;
  status: 'current' | 'upcoming' | 'ended';
  costAmount: number | null;
  costPer: CostPer | null;
  /** Null when no cost is on record, which is not the same as costing nothing. */
  yearlyCost: number | null;
  figures: BenefitFigure[];
  notes: string | null;
  createdAt: string;
  updatedAt: string;
}

export interface BenefitReport {
  on: string;
  paychecksPerYear: number;
  benefits: Benefit[];
  /** Of what is in effect only; null when none of it has a cost on record. */
  yearlyTotal: number | null;
  /** How many in effect are not in the total, having no cost on record. */
  withoutCost: number;
  upcoming: number;
  ended: number;
}

/** Saving replaces the whole record, its figures included. Amounts are text. */
export interface SaveBenefit {
  kind: BenefitKind;
  name: string;
  provider: string | null;
  covers: string | null;
  startsOn: string;
  endsOn: string | null;
  costAmount: string | null;
  costPer: CostPer | null;
  notes: string | null;
  figures: { label: string; amount: string | null; text: string | null }[];
}

// --- money over time ---

export interface MonthOverTime {
  month: string;
  income: number;
  spending: number;
  kept: number;
  uncategorizedOut: number;
  uncategorizedIn: number;
  uncategorizedCount: number;
  /** False for the month under way, which the averages leave out. */
  complete: boolean;
  /** False before the first row of these books: its zeros mean "nobody knows", never $0.00. */
  onRecord: boolean;
}

export interface CategorySeries {
  categoryId: number;
  name: string;
  kind: CategoryKind;
  /** One figure per month of the window, in order: received for income, spent for an expense. */
  amounts: number[];
}

export interface OverTime {
  ledgerEntityId: number | null;
  months: MonthOverTime[];
  categories: CategorySeries[];
  averageIncome: number;
  averageSpending: number;
  averageKept: number;
  uncategorizedOut: number;
  uncategorizedIn: number;
  uncategorizedCount: number;
  summary: string;
}

// --- the machinery's account of itself ---

export interface SystemStatus {
  now: string;
  zone: string;
  /** "ok", "unreachable", or whatever the service said. */
  aiService: string;
  marketData: { provider: string; available: boolean; detail: string | null };
  marketScheduled: boolean;
  marketRefreshEvery: string;
  lastMarketRefresh: string | null;
  lastMarketRefreshOutcome: string | null;
  broker: TradingStatus['broker'];
  tradingEnabled: boolean;
  tradingDailyCap: number;
  digestScheduled: boolean;
  lastDigest: DigestRun | null;
  lastSnapshot: string | null;
  /** Some account has a balance, so the daily job has something to take. */
  anyBalance: boolean;
  activeStrategies: number;
  strategyEvaluateEvery: string;
  notifierConfigured: boolean;
  channels: Channel[];
}

/** What the household has put into a business out of its own accounts. A record, not a debt. */
export interface PaidForBusiness {
  ledgerEntityId: number;
  name: string;
  count: number;
  total: number;
  years: { year: number; count: number; total: number }[];
}

/** One account's standing on the New files screen. */
export interface RefreshAccount {
  accountId: number;
  name: string;
  mask: string | null;
  accountType: string;
  /** The last day anything was brought in for it; null if never. */
  lastChecked: string | null;
  daysSince: number | null;
  everyDays: number;
  due: boolean;
  ask: string;
}

/** What to fetch next, and the request to paste. `prompt` is null when there are no accounts. */
export interface RefreshPlan {
  due: boolean;
  summary: string;
  accounts: RefreshAccount[];
  prompt: string | null;
}
