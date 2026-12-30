/** What a symbol's own page is told (V33). Prices here are prices: nothing in this file is money. */

export interface PricePoint {
  date: string;
  /** What a share closed at, in today's shares: divided by every split since. */
  close: number;
}

export interface PriceRange {
  key: '1m' | '6m' | '1y' | '5y' | 'all';
  label: string;
  /** The two closes the change is between. Null when there is none in the stretch. */
  from: PricePoint | null;
  to: PricePoint | null;
  changePct: number | null;
  /** False when the closes kept do not reach the stretch's beginning. */
  whole: boolean;
}

/** The newest quote: a moment, and never one of the closes. */
export interface LatestPrice {
  price: number;
  previousClose: number | null;
  previousCloseAt: string | null;
  changePct: number | null;
  asOf: string;
  /** The day it is the closing price of. Null for a trade. */
  closeDate: string | null;
  source: string;
  /** How far behind it can be, in a sentence. */
  behind: string;
}

export interface SymbolPrices {
  symbol: string;
  /** Whether anything here has named it: a watchlist, a holding, an alert, a test. */
  known: boolean;
  name: string | null;
  crypto: boolean;
  cash: boolean;
  latest: LatestPrice | null;
  /** Why there is no quote, once every source has said it has none. */
  noQuote: string | null;
  points: PricePoint[];
  sources: string[];
  ranges: PriceRange[];
  /** The last year's highest and lowest close. */
  high: PricePoint | null;
  low: PricePoint | null;
  yearIsWhole: boolean;
  /** How far back the closes go, and what is still to come. */
  history: string;
  notes: string[];
  /** Whether more could be asked for and has not been. */
  wantsMore: boolean;
  /** The latest move against its own past ones. Null when nothing here has the symbol. */
  move: SymbolMove | null;
}

export interface SymbolMove {
  outcome: 'unusual' | 'usual' | 'not_enough_history' | 'split' | 'not_applicable';
  /** That in words, or why it cannot be said. Null when there is nothing to say. */
  says: string | null;
}

export interface OwnedPosition {
  accountId: number;
  accountName: string;
  snapshotAsOf: string;
  quantity: number | null;
  /** What the positions file said. The figure balances and net worth use. */
  snapshotValue: number;
  /** What the file says was paid. Null when it does not say. */
  costBasis: number | null;
  livePrice: number | null;
  /** The same shares at the latest quote. A moment, never the balance. */
  liveValue: number | null;
  quoteAsOf: string | null;
  quoteCloseDate: string | null;
  quoteSource: string | null;
  /** What the history's purchases cost and its sales brought in. Null without a history. */
  paid: number | null;
  received: number | null;
  historyFrom: string | null;
  historyShares: number | null;
  /** Whether the history accounts for every share it holds, so `paid` is all of it. */
  historyIsWhole: boolean;
}

export interface OwnedTrade {
  date: string;
  accountId: number;
  accountName: string;
  kind: 'buy' | 'sell' | 'in' | 'out' | 'split';
  quantity: number;
  cash: number;
  /** What each share went for that day. Null when no cash moved. */
  price: number | null;
  heldForOthers: boolean;
  /** The earlier ticker its file has it under. Null when that is this symbol. */
  listedAs: string | null;
}

export interface SymbolOwned {
  positions: OwnedPosition[];
  /** Someone else's money, tracked here and in no total. */
  heldForOthers: OwnedPosition[];
  total: { quantity: number | null; snapshotValue: number; liveValue: number | null } | null;
  /** Newest first. */
  trades: OwnedTrade[];
  unreadable: number;
}

export interface SymbolTest {
  runId: number;
  kind: string;
  params: Record<string, string>;
  timeframe: string;
  start: string;
  end: string;
  provider: string;
  trades: number;
  returnPct: number;
  /** Buying and holding over the same days. Never shown without it. */
  holdReturnPct: number;
  outOfSampleReturnPct: number | null;
  createdAt: string;
}

export type ToldOutcome =
  | 'found'
  | 'nothing_in_range'
  | 'not_carried'
  | 'nothing_listed'
  | 'not_in_plan'
  | 'could_not_ask'
  | 'off'
  | 'not_applicable'
  | 'not_asked';

/** One part of what a source says about a symbol, and what kind of answer it is. */
export interface Told<T> {
  symbol: string;
  outcome: ToldOutcome;
  /** That in a sentence, or that an earlier answer is on show and why. */
  says: string | null;
  answeredAt: string | null;
  answer: T | null;
  /** What the free plan has no address for. On the `about` part only, whatever the outcome. */
  notProvided: string | null;
}

/** Null is what the source did not say, never a no. */
export interface SymbolAbout {
  source: string | null;
  name: string | null;
  exchange: string | null;
  assetClass: string | null;
  status: string | null;
  tradable: boolean | null;
  fractionable: boolean | null;
  description: string | null;
  pricedFrom: string | null;
  pricedTo: string | null;
}

export interface SymbolActions {
  source: string | null;
  since: string;
  /** Dollars for each share as it was that day. */
  dividends: { exDate: string; amount: number; payableDate: string | null; special: boolean }[];
  splits: { exDate: string; oldShares: number; newShares: number }[];
}

export interface SymbolNews {
  source: string | null;
  since: string;
  articles: { headline: string; source: string | null; at: string; url: string | null }[];
}

export interface SymbolFiling {
  accessionNumber: string;
  /** The SEC's own name for it, such as 8-K. */
  form: string;
  filedOn: string;
  kind:
    | 'results'
    | 'event'
    | 'quarterly_report'
    | 'annual_report'
    | 'insider'
    | 'large_holder'
    | 'other';
  /** What it is, in plain words. Empty when only its form is known. */
  words: string[];
  /** The document at the SEC. Null when no link could be made of what was kept. */
  url: string | null;
}

export interface FilingGroup {
  count: number;
  /** Newest first, and not always all of them. */
  newest: SymbolFiling[];
}

/** What a company filed with the SEC, as it is kept. Opening the page asks nobody. */
export interface SymbolFilings {
  symbol: string;
  outcome: ToldOutcome;
  says: string | null;
  answeredAt: string | null;
  /** The first day asked about. */
  since: string | null;
  reports: FilingGroup;
  insider: FilingGroup;
  other: FilingGroup;
}

/** What a share's options did in one session, as it is kept. */
export interface OptionSession {
  day: string;
  volume: number;
  /** Null when no call traded. */
  putCallRatio: number | null;
  /** The move the nearest expiration priced in, in percent. Null when none could say. */
  movePct: number | null;
  moveExpiresOn: string | null;
  /** False when only a part of its contracts was read. */
  whole: boolean;
}

/** The options watch of one share. Every figure is an estimate, and every sentence is the server's. */
export interface OptionWatch {
  symbol: string;
  outcome: ToldOutcome;
  says: string | null;
  /** The session the sentences are about. */
  day: string | null;
  readAt: string | null;
  source: string | null;
  pricedIn: string[];
  /** Only when it is more than usual for this share. */
  unusual: string[];
  /** Why nothing can be called unusual yet. */
  history: string | null;
  large: string[];
  figures: string[];
  notes: string[];
  caution: string | null;
  /** Oldest first. */
  sessions: OptionSession[];
}
