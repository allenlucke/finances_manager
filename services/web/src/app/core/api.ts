import { HttpClient, HttpParams } from '@angular/common/http';
import { Injectable, inject } from '@angular/core';
import { Observable } from 'rxjs';
import {
  Benefit,
  HoldingKind,
  Performance,
  Portfolio,
  BenefitReport,
  BudgetPlan,
  Funds,
  Account,
  AccountHistory,
  Category,
  CategoryKind,
  CreateTransaction,
  Holding,
  AlertEvent,
  AlertRule,
  BacktestQuestion,
  BacktestRun,
  CashflowReport,
  CategorizationStats,
  ConfirmOrder,
  DigestItem,
  DigestRun,
  BriefFeed,
  Unread,
  DigestSettings,
  HiddenItem,
  GivingReport,
  RefreshPlan,
  HoldingAtMarket,
  NetWorthPoint,
  NewReminder,
  Reminder,
  RunBacktest,
  SaveBenefit,
  SaveGivingPlan,
  SavedStrategy,
  SaveStrategy,
  StrategyInfo,
  StrategyOutcome,
  SuggestOutcome,
  SystemStatus,
  OpenOptions,
  OptionEstimate,
  OptionExpirations,
  OptionKind,
  OptionStrikes,
  OrderEvent,
  OverTime,
  PaidForBusiness,
  ProposeOption,
  ProposeOrder,
  TradeOrder,
  TradingStatus,
  ImportResult,
  MarketStatus,
  MonthlyTotalsRow,
  PriceAlert,
  QuoteRow,
  RefreshResult,
  WatchlistEntry,
  EntityKind,
  LedgerEntity,
  Me,
  NetWorthRow,
  Page,
  ReconciliationRow,
  SpendingByCategory,
  SpendRow,
  Target,
  TargetProposal,
  Transaction,
  QuietStretch,
  SecurityNames,
  WorkedHistory,
  WorkedLine,
  YearReview,
} from './models';
import { SymbolPrices } from './symbol-models';
import {
  EventSet,
  EventSetDetail,
  EventStudy,
  InsiderWatch,
  KeptEventStudy,
  NewEvent,
} from './event-models';
import { AuthorRecord, Idea, NewIdea, WaitingPurchases } from './notebook-models';
import {
  AskRequest,
  AssistantConversation,
  AssistantEvent,
  AssistantStatus,
  AssistantThread,
} from './assistant-models';
import { eventLines } from './event-lines';
import { StartStudy, StudyProgress, StudySummary, StudyUniverse } from './study-models';

/**
 * The single place this app talks to the backend.
 *
 * Everything goes through the Java API — the browser never calls the Python AI service directly.
 * See docs/ARCHITECTURE.md.
 */
/** What narrows the ledger, and the chart of it with it. */
export interface LedgerFilter {
  accountId?: number | null;
  q?: string;
  /** One category, or `none` for what has no category yet. */
  category?: number | 'none' | null;
}

function narrowed(params: HttpParams, filter: LedgerFilter): HttpParams {
  if (filter.accountId) params = params.set('accountId', filter.accountId);
  if (filter.q) params = params.set('q', filter.q);
  if (filter.category === 'none') params = params.set('uncategorized', true);
  else if (filter.category) params = params.set('categoryId', filter.category);
  return params;
}

@Injectable({ providedIn: 'root' })
export class ApiClient {
  private readonly http = inject(HttpClient);
  private readonly base = '/api/v1';

  // --- auth ---

  /**
   * Fetches a CSRF token, which also establishes the session cookie.
   * Must be called before the first mutating request, including login itself.
   */
  primeCsrf(): Observable<{ headerName: string; token: string }> {
    return this.http.get<{ headerName: string; token: string }>(`${this.base}/auth/csrf`);
  }

  setupRequired(): Observable<{ required: boolean }> {
    return this.http.get<{ required: boolean }>(`${this.base}/setup`);
  }

  createFirstUser(email: string, displayName: string, password: string): Observable<Me> {
    return this.http.post<Me>(`${this.base}/setup`, { email, displayName, password });
  }

  login(username: string, password: string): Observable<void> {
    return this.http.post<void>(`${this.base}/auth/login`, { username, password });
  }

  /** Signed in, proving the current passphrase. The only way it changes. */
  changePassword(currentPassword: string, newPassword: string): Observable<void> {
    return this.http.put<void>(`${this.base}/auth/password`, { currentPassword, newPassword });
  }

  logout(): Observable<void> {
    return this.http.post<void>(`${this.base}/auth/logout`, {});
  }

  me(): Observable<Me> {
    return this.http.get<Me>(`${this.base}/auth/me`);
  }

  // --- reference data ---

  entities(): Observable<LedgerEntity[]> {
    return this.http.get<LedgerEntity[]>(`${this.base}/entities`);
  }

  createEntity(body: { name: string; kind: EntityKind }): Observable<LedgerEntity> {
    return this.http.post<LedgerEntity>(`${this.base}/entities`, body);
  }

  /** The name only: what kind of books they are does not change. */
  renameEntity(id: number, name: string): Observable<LedgerEntity> {
    return this.http.put<LedgerEntity>(`${this.base}/entities/${id}`, { name });
  }

  accounts(): Observable<Account[]> {
    return this.http.get<Account[]>(`${this.base}/accounts`);
  }

  account(id: number): Observable<Account> {
    return this.http.get<Account>(`${this.base}/accounts/${id}`);
  }

  /** How its balance was reached, the balances and files on record for it, and its months. */
  accountHistory(id: number): Observable<AccountHistory> {
    return this.http.get<AccountHistory>(`${this.base}/accounts/${id}/history`);
  }

  /** What this one account was worth on past days, worked out as the net worth lines are. */
  accountWorkedHistory(id: number): Observable<WorkedLine> {
    return this.http.get<WorkedLine>(`${this.base}/accounts/${id}/worked-history`);
  }

  accountHoldings(id: number): Observable<Holding[]> {
    return this.http.get<Holding[]>(`${this.base}/holdings/account/${id}`);
  }

  createAccount(body: {
    name: string;
    accountType: string;
    ledgerEntityId: number;
    mask?: string | null;
    externalId?: string | null;
    owner?: string | null;
  }): Observable<Account> {
    return this.http.post<Account>(`${this.base}/accounts`, body);
  }

  /** Only the fields given change. */
  updateAccount(
    id: number,
    body: {
      name?: string;
      accountType?: string;
      ledgerEntityId?: number;
      mask?: string;
      owner?: string;
      active?: boolean;
      /** What a debt is secured by. Left out, it stays as it was. */
      securedByAccountId?: number;
      openedOn?: string;
      /** Takes the day it opened off again. */
      openedNotKnown?: true;
      /** A last four it used to have. */
      addFormerMask?: { mask: string; note: string | null };
      removeFormerMasks?: string[];
      /** That nothing secures it. */
      unsecured?: boolean;
    },
  ): Observable<Account> {
    return this.http.put<Account>(`${this.base}/accounts/${id}`, body);
  }

  /** Says nothing happened in an account between two days no history file covers. */
  confirmQuiet(
    accountId: number,
    from: string,
    to: string,
    note: string | null,
  ): Observable<QuietStretch> {
    return this.http.post<QuietStretch>(`${this.base}/quiet-stretches`, {
      accountId,
      from,
      to,
      note,
    });
  }

  /** What brokerage histories call their securities, in every account. */
  securityNames(): Observable<SecurityNames> {
    return this.http.get<SecurityNames>(`${this.base}/security-names`);
  }

  quietStretches(accountId: number): Observable<QuietStretch[]> {
    return this.http.get<QuietStretch[]>(`${this.base}/quiet-stretches`, {
      params: { accountId },
    });
  }

  undoQuiet(id: number): Observable<void> {
    return this.http.delete<void>(`${this.base}/quiet-stretches/${id}`);
  }

  /** What the account was worth at the end of a day. Signed: negative is owed. */
  stateBalance(id: number, balance: string, asOf: string): Observable<Account> {
    return this.http.post<Account>(`${this.base}/accounts/${id}/balance`, { balance, asOf });
  }

  categories(kind?: CategoryKind): Observable<Category[]> {
    const params = kind ? new HttpParams().set('kind', kind) : undefined;
    return this.http.get<Category[]>(`${this.base}/categories`, { params });
  }

  createCategory(body: { name: string; kind: CategoryKind; parentId?: number | null }) {
    return this.http.post<Category>(`${this.base}/categories`, body);
  }

  /**
   * Renames a category, or moves it. A field left out is left as it is, so taking a category out
   * from under its parent is said with `topLevel`, not with a null parent.
   */
  updateCategory(
    id: number,
    body: { name?: string; parentId?: number; topLevel?: true },
  ): Observable<Category> {
    return this.http.put<Category>(`${this.base}/categories/${id}`, body);
  }

  targets(): Observable<Target[]> {
    return this.http.get<Target[]>(`${this.base}/targets`);
  }

  /**
   * Setting a target closes the previous one, or replaces one that starts on the same day and has not
   * begun; the server handles both.
   */
  setTarget(body: {
    categoryId: number;
    ledgerEntityId: number;
    amount: string;
    /**
     * weekly, monthly, quarterly or yearly. The server compares a yearly one with the calendar year
     * and the others with the month.
     */
    cadence?: string;
    /** For a yearly one. Left out, it does what the target it takes over from does. */
    carriesForward?: boolean;
    effectiveFrom?: string;
    note?: string | null;
  }): Observable<Target> {
    return this.http.post<Target>(`${this.base}/targets`, body);
  }

  /** A target from the 1st of this month, whatever is already set. Monthly unless it says. */
  setTargetFromThisMonth(body: {
    categoryId: number;
    ledgerEntityId: number;
    amount: string;
    cadence?: string;
    carriesForward?: boolean;
  }): Observable<Target> {
    return this.http.put<Target>(`${this.base}/targets/this-month`, body);
  }

  /** No target from this month on. The months before keep theirs. */
  endTargetFromThisMonth(params: { categoryId: number; ledgerEntityId: number }): Observable<void> {
    return this.http.delete<void>(`${this.base}/targets/this-month`, { params });
  }

  /** Takes away a target that has not begun. The server refuses one that has. */
  removeTarget(id: number): Observable<void> {
    return this.http.delete<void>(`${this.base}/targets/${id}`);
  }

  /** Several targets, all of them or none. */
  setTargets(
    targets: {
      categoryId: number;
      ledgerEntityId: number;
      amount: string;
      cadence?: string;
      effectiveFrom?: string;
    }[],
  ): Observable<Target[]> {
    return this.http.post<Target[]>(`${this.base}/targets/all`, { targets });
  }

  /** An amount per category from the last full months. Reads only. */
  targetProposal(months: number, ledgerEntityId: number | null): Observable<TargetProposal> {
    let params = new HttpParams().set('months', months);
    if (ledgerEntityId !== null) params = params.set('ledgerEntityId', ledgerEntityId);
    return this.http.get<TargetProposal>(`${this.base}/targets/proposal`, { params });
  }

  /** Whether the household's targets add up. Without a day, the server chooses it and says which. */
  budgetPlan(on: string | null): Observable<BudgetPlan> {
    const params = on === null ? undefined : new HttpParams().set('on', on);
    return this.http.get<BudgetPlan>(`${this.base}/targets/plan`, { params });
  }

  /** Yearly targets that build up from year to year, as they stand today. */
  funds(): Observable<Funds> {
    return this.http.get<Funds>(`${this.base}/targets/funds`);
  }

  // --- transactions ---

  transactions(
    from: string,
    to: string,
    page = 0,
    size = 50,
    filter: LedgerFilter = {},
  ): Observable<Page<Transaction>> {
    const params = narrowed(
      new HttpParams().set('from', from).set('to', to).set('page', page).set('size', size),
      filter,
    );
    return this.http.get<Page<Transaction>>(`${this.base}/transactions`, { params });
  }

  /** Where the money went, for the same dates and filter as `transactions`. */
  spendingByCategory(
    from: string,
    to: string,
    filter: LedgerFilter = {},
    /** One set of books. Without it, every one but those held for someone else. */
    ledgerEntityId: number | null = null,
  ): Observable<SpendingByCategory> {
    let params = narrowed(new HttpParams().set('from', from).set('to', to), filter);
    if (ledgerEntityId !== null) params = params.set('ledgerEntityId', ledgerEntityId);
    return this.http.get<SpendingByCategory>(`${this.base}/reports/spending-by-category`, {
      params,
    });
  }

  needsReview(page = 0, size = 50): Observable<Page<Transaction>> {
    const params = new HttpParams().set('page', page).set('size', size);
    return this.http.get<Page<Transaction>>(`${this.base}/transactions/review`, { params });
  }

  /** Returns every leg written: one for a normal entry, two for a transfer. */
  createTransaction(body: CreateTransaction): Observable<Transaction[]> {
    return this.http.post<Transaction[]>(`${this.base}/transactions`, body);
  }

  /** Ask for suggestions on everything in the review queue, now. Confident ones are applied. */
  suggestCategories(): Observable<SuggestOutcome> {
    return this.http.post<SuggestOutcome>(`${this.base}/transactions/suggest`, {});
  }

  categorizationStats(): Observable<CategorizationStats> {
    return this.http.get<CategorizationStats>(`${this.base}/transactions/categorization-stats`);
  }

  categorize(id: number, categoryId: number | null): Observable<Transaction> {
    return this.http.put<Transaction>(`${this.base}/transactions/${id}/category`, { categoryId });
  }

  /** Soft delete. Removes every leg of a transfer, not just this one. */
  deleteTransaction(id: number): Observable<void> {
    return this.http.delete<void>(`${this.base}/transactions/${id}`);
  }

  /** What has been deleted, newest deletion first — there is always something to restore from. */
  deletedTransactions(page = 0, size = 100): Observable<Transaction[]> {
    const params = new HttpParams().set('page', page).set('size', size);
    return this.http.get<Transaction[]>(`${this.base}/transactions/deleted`, { params });
  }

  /** Undo a delete. Brings back every leg the same delete removed. */
  restoreTransaction(id: number): Observable<Transaction[]> {
    return this.http.post<Transaction[]>(`${this.base}/transactions/${id}/restore`, {});
  }

  // --- holdings ---

  /** Every account's latest positions snapshot, largest position first. */
  holdings(): Observable<Holding[]> {
    return this.http.get<Holding[]>(`${this.base}/holdings`);
  }

  /** The household's investments as a whole, by the newest positions file of each account. */
  portfolio(): Observable<Portfolio> {
    return this.http.get<Portfolio>(`${this.base}/portfolio`);
  }

  /** The same money in SPY on the same days, for every period and every holding. */
  performance(): Observable<Performance> {
    return this.http.get<Performance>(`${this.base}/portfolio/performance`);
  }

  /** What a security is, by the person's word, or `unknown` to take it back. The whole answer again. */
  sayWhatItIs(securityId: number, kind: HoldingKind): Observable<Portfolio> {
    return this.http.put<Portfolio>(`${this.base}/portfolio/securities/${securityId}/kind`, {
      kind,
    });
  }

  /**
   * Marks a row as a transfer, or says it is not one after all. Un-marking is for a row the
   * importer or a rule called a transfer wrongly, and only a single-sided row can be un-marked.
   */
  setTransfer(id: number, transfer: boolean): Observable<Transaction> {
    return this.http.put<Transaction>(`${this.base}/transactions/${id}/transfer`, { transfer });
  }

  /**
   * A note on a row, and whether it is set aside to come back to. A field left out is left as
   * it is; a blank note clears it.
   */
  setNote(id: number, body: { note?: string; setAside?: boolean }): Observable<Transaction> {
    return this.http.put<Transaction>(`${this.base}/transactions/${id}/note`, body);
  }

  /**
   * Corrects a row entered by hand. A field left out is left as it is, and the amount stays a
   * string all the way. The server refuses an imported row and one side of a two-sided transfer.
   */
  updateTransaction(
    id: number,
    body: { transactionDate?: string; amount?: string; description?: string },
  ): Observable<Transaction> {
    return this.http.put<Transaction>(`${this.base}/transactions/${id}`, body);
  }

  /**
   * Splits one row across categories, replacing any split it had. The row keeps its category and
   * what the parts leave; an empty list undoes the split. Amounts stay strings all the way.
   */
  splitTransaction(
    id: number,
    parts: { categoryId: number; amount: string; ledgerEntityId?: number }[],
  ): Observable<Transaction> {
    return this.http.put<Transaction>(`${this.base}/transactions/${id}/split`, { parts });
  }

  /** Counts a row in another set of books: the personal card that paid for the business. */
  setBooks(id: number, ledgerEntityId: number | null): Observable<Transaction> {
    return this.http.put<Transaction>(`${this.base}/transactions/${id}/books`, { ledgerEntityId });
  }

  paidForBusiness(): Observable<PaidForBusiness[]> {
    return this.http.get<PaidForBusiness[]>(`${this.base}/reports/paid-for-business`);
  }

  // --- imports ---

  /**
   * Uploads a statement. Safe to repeat: rows already present come back as duplicates rather than
   * being added again.
   *
   * <p>Sent as multipart, so no Content-Type is set here — the browser must add its own boundary,
   * and setting the header by hand produces a request the server cannot parse.
   *
   * @param sharesOnly keep the shares and prices, and add no transactions: the money is here already
   */
  importStatement(
    accountId: number | null,
    file: File,
    sharesOnly = false,
  ): Observable<ImportResult> {
    const form = new FormData();
    // Optional: an export that names an account on every row needs none, and the first import
    // into an empty install has none to give. Sending 0 for "none" was a 400 the person could
    // not read.
    if (accountId !== null) {
      form.append('accountId', String(accountId));
    }
    if (sharesOnly) {
      form.append('sharesOnly', 'true');
    }
    form.append('file', file);
    return this.http.post<ImportResult>(`${this.base}/imports`, form);
  }

  /** Uploads a brokerage positions export — a holdings snapshot, not a transaction history. */
  importPositions(file: File): Observable<ImportResult> {
    const form = new FormData();
    form.append('file', file);
    return this.http.post<ImportResult>(`${this.base}/imports/positions`, form);
  }

  imports(): Observable<ImportResult[]> {
    return this.http.get<ImportResult[]>(`${this.base}/imports`);
  }

  // --- reports ---

  netWorth(): Observable<NetWorthRow[]> {
    return this.http.get<NetWorthRow[]>(`${this.base}/reports/net-worth`);
  }

  spendVsTarget(from?: string, to?: string): Observable<SpendRow[]> {
    let params = new HttpParams();
    if (from) params = params.set('from', from);
    if (to) params = params.set('to', to);
    return this.http.get<SpendRow[]>(`${this.base}/reports/spend-vs-target`, { params });
  }

  reconciliation(): Observable<ReconciliationRow[]> {
    return this.http.get<ReconciliationRow[]>(`${this.base}/reports/reconciliation`);
  }

  monthlyTotals(from?: string, to?: string): Observable<MonthlyTotalsRow[]> {
    let params = new HttpParams();
    if (from) params = params.set('from', from);
    if (to) params = params.set('to', to);
    return this.http.get<MonthlyTotalsRow[]>(`${this.base}/reports/monthly-totals`, { params });
  }

  /** Removes a reconciliation checkpoint. A real delete: it is metadata, not money. */
  deleteStatement(statementId: number): Observable<void> {
    return this.http.delete<void>(`${this.base}/statements/${statementId}`);
  }

  // --- market (M7a) ---

  marketStatus(): Observable<MarketStatus> {
    return this.http.get<MarketStatus>(`${this.base}/market/status`);
  }

  watchlist(): Observable<WatchlistEntry[]> {
    return this.http.get<WatchlistEntry[]>(`${this.base}/market/watchlist`);
  }

  watch(symbol: string, note: string | null): Observable<WatchlistEntry> {
    return this.http.post<WatchlistEntry>(`${this.base}/market/watchlist`, { symbol, note });
  }

  unwatch(id: number): Observable<void> {
    return this.http.delete<void>(`${this.base}/market/watchlist/${id}`);
  }

  quotes(): Observable<QuoteRow[]> {
    return this.http.get<QuoteRow[]>(`${this.base}/market/quotes`);
  }

  refreshQuotes(): Observable<RefreshResult> {
    return this.http.post<RefreshResult>(`${this.base}/market/quotes/refresh`, {});
  }

  holdingsAtMarket(): Observable<HoldingAtMarket[]> {
    return this.http.get<HoldingAtMarket[]>(`${this.base}/market/holdings`);
  }

  // One symbol (V33). A query parameter and never part of the path: a crypto pair has a slash in it.
  symbolPart<T>(
    part: 'prices' | 'owned' | 'tested' | 'about' | 'actions' | 'news' | 'filings' | 'options',
    symbol: string,
  ): Observable<T> {
    const params = new HttpParams().set('symbol', symbol);
    return this.http.get<T>(`${this.base}/market/symbols/${part}`, { params });
  }

  /** Asks for older closing prices. The price refreshes bring them in; nothing is fetched here. */
  askForCloses(symbol: string): Observable<SymbolPrices> {
    return this.http.post<SymbolPrices>(`${this.base}/market/symbols/closes`, { symbol });
  }

  priceAlerts(): Observable<PriceAlert[]> {
    return this.http.get<PriceAlert[]>(`${this.base}/market/alerts`);
  }

  /** The threshold travels as a string so it is never rounded by a JS number. */
  addPriceAlert(body: {
    symbol: string;
    rule: AlertRule;
    threshold: string;
    note: string | null;
  }): Observable<PriceAlert> {
    return this.http.post<PriceAlert>(`${this.base}/market/alerts`, body);
  }

  setAlertActive(id: number, active: boolean): Observable<PriceAlert> {
    return this.http.put<PriceAlert>(`${this.base}/market/alerts/${id}/active`, { active });
  }

  deletePriceAlert(id: number): Observable<void> {
    return this.http.delete<void>(`${this.base}/market/alerts/${id}`);
  }

  alertEvents(size = 50): Observable<AlertEvent[]> {
    const params = new HttpParams().set('size', size);
    return this.http.get<AlertEvent[]>(`${this.base}/market/alerts/events`, { params });
  }

  // --- orders (M7b, D-18) ---

  tradingStatus(): Observable<TradingStatus> {
    return this.http.get<TradingStatus>(`${this.base}/orders/status`);
  }

  recentOrders(size = 50): Observable<TradeOrder[]> {
    const params = new HttpParams().set('size', size);
    return this.http.get<TradeOrder[]>(`${this.base}/orders`, { params });
  }

  /** A draft. Nothing is sent. */
  proposeOrder(body: ProposeOrder): Observable<TradeOrder> {
    return this.http.post<TradeOrder>(`${this.base}/orders`, body);
  }

  /** A draft for an option, once the broker says the paper account can stand behind it. Not sent. */
  proposeOption(body: ProposeOption): Observable<TradeOrder> {
    return this.http.post<TradeOrder>(`${this.base}/orders/options`, body);
  }

  optionExpirations(symbol: string, kind: OptionKind): Observable<OptionExpirations> {
    const params = { symbol, kind };
    return this.http.get<OptionExpirations>(`${this.base}/orders/options/expirations`, { params });
  }

  optionStrikes(symbol: string, kind: OptionKind, expiresOn: string): Observable<OptionStrikes> {
    const params = { symbol, kind, expiresOn };
    return this.http.get<OptionStrikes>(`${this.base}/orders/options/strikes`, { params });
  }

  optionEstimate(
    symbol: string,
    kind: OptionKind,
    expiresOn: string,
    strike: string,
  ): Observable<OptionEstimate> {
    const params = { symbol, kind, expiresOn, strike };
    return this.http.get<OptionEstimate>(`${this.base}/orders/options/estimate`, { params });
  }

  openOptions(): Observable<OpenOptions> {
    return this.http.get<OpenOptions>(`${this.base}/orders/options/open`);
  }

  /** The gate: an echo of the draft, then the switch, then the cap, then the broker. */
  confirmOrder(id: number, echo: ConfirmOrder): Observable<TradeOrder> {
    return this.http.post<TradeOrder>(`${this.base}/orders/${id}/confirm`, {
      ...echo,
      actor: 'person',
    });
  }

  cancelOrder(id: number): Observable<TradeOrder> {
    return this.http.post<TradeOrder>(`${this.base}/orders/${id}/cancel`, { actor: 'person' });
  }

  markOrderPlaced(id: number, fillPrice: string | null): Observable<TradeOrder> {
    return this.http.post<TradeOrder>(`${this.base}/orders/${id}/placed`, {
      fillPrice,
      actor: 'person',
    });
  }

  syncOrders(): Observable<{ changed: number }> {
    return this.http.post<{ changed: number }>(`${this.base}/orders/sync`, {});
  }

  orderEvents(id: number): Observable<OrderEvent[]> {
    return this.http.get<OrderEvent[]>(`${this.base}/orders/${id}/events`);
  }

  // --- strategies and backtests (M7c, D-19) ---

  strategyCatalog(): Observable<StrategyInfo[]> {
    return this.http.get<StrategyInfo[]>(`${this.base}/strategies/catalog`);
  }

  strategies(): Observable<SavedStrategy[]> {
    return this.http.get<SavedStrategy[]>(`${this.base}/strategies`);
  }

  saveStrategy(body: SaveStrategy): Observable<SavedStrategy> {
    return this.http.post<SavedStrategy>(`${this.base}/strategies`, body);
  }

  setStrategyActive(id: number, active: boolean): Observable<SavedStrategy> {
    return this.http.put<SavedStrategy>(`${this.base}/strategies/${id}/active`, { active });
  }

  deleteStrategy(id: number): Observable<void> {
    return this.http.delete<void>(`${this.base}/strategies/${id}`);
  }

  /** Ask every active strategy now. A signal becomes a draft order, never an order. */
  evaluateStrategies(): Observable<StrategyOutcome[]> {
    return this.http.post<StrategyOutcome[]>(`${this.base}/strategies/evaluate`, {});
  }

  runBacktest(body: RunBacktest): Observable<BacktestRun> {
    return this.http.post<BacktestRun>(`${this.base}/backtests`, body);
  }

  /** Everything tested, one row per question asked. There is no page: a missing row reads as untested. */
  backtestQuestions(): Observable<BacktestQuestion[]> {
    return this.http.get<BacktestQuestion[]>(`${this.base}/backtests/questions`);
  }

  /** The newest run of each symbol for the question this run belongs to. */
  backtestQuestionRuns(runId: number): Observable<BacktestRun[]> {
    return this.http.get<BacktestRun[]>(`${this.base}/backtests/questions/${runId}/runs`);
  }

  backtest(id: number): Observable<BacktestRun> {
    return this.http.get<BacktestRun>(`${this.base}/backtests/${id}`);
  }

  deleteBacktest(id: number): Observable<void> {
    return this.http.delete<void>(`${this.base}/backtests/${id}`);
  }

  // --- day studies (D-19): started here, run in the background, kept as backtests ---

  /** The fixed lists. The first is the default. */
  studyUniverses(): Observable<StudyUniverse[]> {
    return this.http.get<StudyUniverse[]>(`${this.base}/studies/universes`);
  }

  startStudy(body: StartStudy): Observable<StudyProgress> {
    return this.http.post<StudyProgress>(`${this.base}/studies`, body);
  }

  /** Null when none has run since the app started. */
  studyProgress(): Observable<StudyProgress | null> {
    return this.http.get<StudyProgress | null>(`${this.base}/studies/current`);
  }

  stopStudy(): Observable<StudyProgress> {
    return this.http.delete<StudyProgress>(`${this.base}/studies/current`);
  }

  studySummary(backtestId: number): Observable<StudySummary> {
    return this.http.get<StudySummary>(`${this.base}/studies/summary/${backtestId}`);
  }

  /** Every run of the study this backtest belongs to. The rule and the count are what was confirmed. */
  deleteStudy(backtestId: number, kind: string, symbols: number): Observable<void> {
    const params = new HttpParams().set('kind', kind).set('symbols', symbols);
    return this.http.delete<void>(`${this.base}/studies/${backtestId}`, { params });
  }

  // --- event studies (M13d, D-19): what shares did after dated events ---

  eventSets(): Observable<EventSet[]> {
    return this.http.get<EventSet[]>(`${this.base}/event-studies/sets`);
  }

  eventSet(id: number): Observable<EventSetDetail> {
    return this.http.get<EventSetDetail>(`${this.base}/event-studies/sets/${id}`);
  }

  /** All of them or none. A refusal has each wrong row in `refused`. */
  addEvents(set: string, events: NewEvent[]): Observable<EventSet> {
    return this.http.post<EventSet>(`${this.base}/event-studies/events`, { set, events });
  }

  removeEvent(id: number): Observable<void> {
    return this.http.delete<void>(`${this.base}/event-studies/events/${id}`);
  }

  removeEventSet(id: number): Observable<void> {
    return this.http.delete<void>(`${this.base}/event-studies/sets/${id}`);
  }

  /** On a set, or on the results days of the companies named. The answer is kept. */
  runEventStudy(on: { setId: number } | { resultsOf: string[] }): Observable<EventStudy> {
    return this.http.post<EventStudy>(`${this.base}/event-studies`, on);
  }

  eventStudies(): Observable<KeptEventStudy[]> {
    return this.http.get<KeptEventStudy[]>(`${this.base}/event-studies`);
  }

  eventStudy(id: number): Observable<EventStudy> {
    return this.http.get<EventStudy>(`${this.base}/event-studies/${id}`);
  }

  /** Every run of the same question. The events stay. */
  removeEventStudy(id: number): Observable<void> {
    return this.http.delete<void>(`${this.base}/event-studies/${id}`);
  }

  /** Insider filings as they were seen (M13l). It can only be read. */
  insiderWatch(): Observable<InsiderWatch> {
    return this.http.get<InsiderWatch>(`${this.base}/insider-watch`);
  }

  // --- the notebook (M13g, D-19): ideas, and why each purchase was made ---

  ideas(): Observable<Idea[]> {
    return this.http.get<Idea[]>(`${this.base}/notebook/ideas`);
  }

  addIdea(idea: NewIdea): Observable<Idea> {
    return this.http.post<Idea>(`${this.base}/notebook/ideas`, idea);
  }

  replyToIdea(id: number, kind: string, text: string): Observable<Idea> {
    const body = { author: 'person', kind, text };
    return this.http.post<Idea>(`${this.base}/notebook/ideas/${id}/replies`, body);
  }

  /** It stays, marked, and is still scored. */
  withdrawIdea(id: number): Observable<Idea> {
    return this.http.post<Idea>(`${this.base}/notebook/ideas/${id}/withdraw`, {});
  }

  /** An order that is already there, or that nothing was done and why. */
  ideaActedOn(id: number, acted: { orderId: number } | { why: string }): Observable<Idea> {
    return this.http.put<Idea>(`${this.base}/notebook/ideas/${id}/acted`, acted);
  }

  ideaRecord(): Observable<AuthorRecord[]> {
    return this.http.get<AuthorRecord[]>(`${this.base}/notebook/record`);
  }

  purchasesWaiting(): Observable<WaitingPurchases> {
    return this.http.get<WaitingPurchases>(`${this.base}/notebook/purchases`);
  }

  /** The sentence becomes an idea. With no horizon it is one year from the purchase. */
  reasonForPurchase(
    key: string,
    body: { why: string; horizon: string | null; sureness: string },
  ): Observable<Idea> {
    return this.http.post<Idea>(`${this.base}/notebook/purchases/${key}/reason`, body);
  }

  noReasonForPurchase(key: string): Observable<void> {
    return this.http.post<void>(`${this.base}/notebook/purchases/${key}/no-reason`, {});
  }

  askAgainAboutPurchase(key: string): Observable<void> {
    return this.http.delete<void>(`${this.base}/notebook/purchases/${key}/no-reason`);
  }

  // --- the app speaks up (M8, D-20) ---

  digestPreview(): Observable<DigestItem[]> {
    return this.http.get<DigestItem[]>(`${this.base}/digest/preview`);
  }

  /** What was found, seen and hidden, and is still the same finding. */
  hiddenItems(): Observable<HiddenItem[]> {
    return this.http.get<HiddenItem[]>(`${this.base}/digest/hidden`);
  }

  /** "Seen, hide this", or bring it back. */
  setHidden(key: string, hidden: boolean, note: string | null): Observable<HiddenItem[]> {
    return this.http.put<HiddenItem[]>(`${this.base}/digest/hidden`, { key, hidden, note });
  }

  sendDigest(): Observable<DigestRun> {
    return this.http.post<DigestRun>(`${this.base}/digest/send`, {});
  }

  /** Every brief and notification, newest first; `before` is the key of the last one already shown. */
  briefs(before?: string): Observable<BriefFeed> {
    const params = before ? new HttpParams().set('before', before) : undefined;
    return this.http.get<BriefFeed>(`${this.base}/briefs`, { params });
  }

  unreadBriefs(): Observable<Unread> {
    return this.http.get<Unread>(`${this.base}/briefs/unread`);
  }

  readBrief(key: string): Observable<Unread> {
    return this.http.put<Unread>(`${this.base}/briefs/${encodeURIComponent(key)}/read`, {});
  }

  /** All of them up to this one, which is the newest that was on the screen. */
  readBriefsThrough(key: string): Observable<Unread> {
    return this.http.post<Unread>(`${this.base}/briefs/read-through`, { key });
  }

  digestSettings(): Observable<DigestSettings> {
    return this.http.get<DigestSettings>(`${this.base}/digest/settings`);
  }

  saveDigestSettings(body: Partial<DigestSettings>): Observable<DigestSettings> {
    return this.http.put<DigestSettings>(`${this.base}/digest/settings`, body);
  }

  reminders(): Observable<Reminder[]> {
    return this.http.get<Reminder[]>(`${this.base}/reminders`);
  }

  addReminder(body: NewReminder): Observable<Reminder> {
    return this.http.post<Reminder>(`${this.base}/reminders`, body);
  }

  completeReminder(id: number): Observable<Reminder> {
    return this.http.post<Reminder>(`${this.base}/reminders/${id}/done`, {});
  }

  /** Not again until tomorrow. The day it is due does not move. */
  snoozeReminder(id: number): Observable<Reminder> {
    return this.http.post<Reminder>(`${this.base}/reminders/${id}/snooze`, {});
  }

  deleteReminder(id: number): Observable<void> {
    return this.http.delete<void>(`${this.base}/reminders/${id}`);
  }

  // --- cash flow and net worth history (M9, D-21) ---

  cashflow(days = 30): Observable<CashflowReport> {
    const params = new HttpParams().set('days', days);
    return this.http.get<CashflowReport>(`${this.base}/cashflow`, { params });
  }

  /** "This is not a recurring charge", or it is after all. Returns the refreshed report. */
  muteRecurring(key: string, label: string | null, muted: boolean): Observable<CashflowReport> {
    return this.http.put<CashflowReport>(`${this.base}/cashflow/mute`, { key, label, muted });
  }

  /** "This one is ending", or null to take that back. Returns the refreshed report. */
  setEnding(
    key: string,
    said: { expectMore: number } | { nothingAfter: string } | null,
  ): Observable<CashflowReport> {
    return this.http.put<CashflowReport>(`${this.base}/cashflow/ending`, {
      key,
      ending: said !== null,
      ...said,
    });
  }

  workedNetWorthHistory(): Observable<WorkedHistory> {
    return this.http.get<WorkedHistory>(`${this.base}/reports/net-worth/worked-history`);
  }

  snapshotNetWorth(): Observable<NetWorthPoint[]> {
    return this.http.post<NetWorthPoint[]>(`${this.base}/reports/net-worth/snapshot`, {});
  }

  systemStatus(): Observable<SystemStatus> {
    return this.http.get<SystemStatus>(`${this.base}/system/status`);
  }

  /** The year as a file, for a spreadsheet or an accountant. A link, not a fetch: the browser saves it. */
  yearCsvHref(year: number, ledgerEntityId: number | null): string {
    const entity = ledgerEntityId === null ? '' : `&ledgerEntityId=${ledgerEntityId}`;
    return `${this.base}/reports/year.csv?year=${year}${entity}`;
  }

  yearReview(year: number, ledgerEntityId: number | null): Observable<YearReview> {
    let params = new HttpParams().set('year', year);
    if (ledgerEntityId !== null) params = params.set('ledgerEntityId', ledgerEntityId);
    return this.http.get<YearReview>(`${this.base}/reports/year`, { params });
  }

  /**
   * The last `months` full months and the one under way, or every month on record, for one set of
   * books or all.
   */
  overTime(months: number | 'all', ledgerEntityId: number | null): Observable<OverTime> {
    let params =
      months === 'all' ? new HttpParams().set('all', true) : new HttpParams().set('months', months);
    if (ledgerEntityId !== null) params = params.set('ledgerEntityId', ledgerEntityId);
    return this.http.get<OverTime>(`${this.base}/reports/over-time`, { params });
  }

  /** Which accounts are due for new files, and the request to paste into a browser assistant. */
  refreshPlan(): Observable<RefreshPlan> {
    return this.http.get<RefreshPlan>(`${this.base}/refresh`);
  }

  // --- the assistant (D-27) ---

  assistantStatus(): Observable<AssistantStatus> {
    return this.http.get<AssistantStatus>(`${this.base}/assistant/status`);
  }

  /** Each event as it happens. Unsubscribing hangs up, which is what stops the answer. */
  askAssistant(body: AskRequest): Observable<AssistantEvent> {
    return eventLines<AssistantEvent>(
      this.http.post(`${this.base}/assistant/ask`, body, {
        observe: 'events',
        reportProgress: true,
        responseType: 'text',
      }),
    );
  }

  assistantConversations(): Observable<AssistantConversation[]> {
    return this.http.get<AssistantConversation[]>(`${this.base}/assistant/conversations`);
  }

  assistantConversation(id: number): Observable<AssistantThread> {
    return this.http.get<AssistantThread>(`${this.base}/assistant/conversations/${id}`);
  }

  deleteAssistantConversation(id: number): Observable<void> {
    return this.http.delete<void>(`${this.base}/assistant/conversations/${id}`);
  }

  // --- giving (D-25) ---

  giving(): Observable<GivingReport> {
    return this.http.get<GivingReport>(`${this.base}/giving`);
  }

  /** Sets the plan, replacing any earlier one, and answers with how it stands. */
  saveGivingPlan(body: SaveGivingPlan): Observable<GivingReport> {
    return this.http.put<GivingReport>(`${this.base}/giving`, body);
  }

  removeGivingPlan(): Observable<void> {
    return this.http.delete<void>(`${this.base}/giving`);
  }

  // --- benefits and insurance (D-28) ---

  /** Everything on record: what is in effect today, what starts later and what has ended. */
  benefits(): Observable<BenefitReport> {
    return this.http.get<BenefitReport>(`${this.base}/benefits`, { params: { all: true } });
  }

  addBenefit(body: SaveBenefit): Observable<Benefit> {
    return this.http.post<Benefit>(`${this.base}/benefits`, body);
  }

  /** Replaces the whole record, its figures included. */
  saveBenefit(id: number, body: SaveBenefit): Observable<Benefit> {
    return this.http.put<Benefit>(`${this.base}/benefits/${id}`, body);
  }

  removeBenefit(id: number): Observable<void> {
    return this.http.delete<void>(`${this.base}/benefits/${id}`);
  }

  setPaychecksPerYear(paychecksPerYear: number): Observable<void> {
    return this.http.put<void>(`${this.base}/benefits/paychecks-per-year`, { paychecksPerYear });
  }
}
