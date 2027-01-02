/** Event studies (D-19): what shares did after dated events, against the market over the same days. */

/** Insider filings as they were seen (M13l). A record: nothing was bought. */
export interface InsiderWatch {
  on: boolean;
  standing: string;
  cautions: string[];
  since: string | null;
  seen: { filings: number; timed: number; tooFew: boolean; median: number | null; says: string };
  recorded: number;
  moves: { counted: number; tooFew: boolean; says: string };
  troubles: string[];
  /** The newest of `recorded`. */
  purchases: InsiderPurchase[];
}

export interface InsiderPurchase {
  id: number;
  symbol: string | null;
  name: string | null;
  relationship: string;
  dollars: number;
  lowestPrice: number;
  acceptedAt: string | null;
  firstSeenAt: string;
  seconds: number | null;
  /** Whether `seconds` says anything about the SEC's delay. */
  timed: boolean;
  quotes: InsiderQuote[];
  close: number | null;
  spyClose: number | null;
  closeNote: string | null;
  /** From the ask when it was seen to the close, in percent. */
  movePct: number | null;
  spyMovePct: number | null;
}

export interface InsiderQuote {
  moment: 'sight' | 'minute_1' | 'minute_5';
  outcome: string | null;
  /** Why there is no price, or whose quotes these are. */
  note: string;
  ask: number | null;
}

export interface EventSet {
  id: number;
  name: string;
  events: number;
  symbols: number;
  kinds: string[];
  firstDay: string | null;
  lastDay: string | null;
}

export type EventTiming = 'before' | 'during' | 'after';

export interface MarketEvent {
  id: number;
  symbol: string;
  day: string;
  /** Null when nobody knows, and then it is taken as after the close. */
  timing: EventTiming | null;
  kind: string;
  who: string | null;
  direction: 'up' | 'down' | null;
  link: string | null;
  note: string | null;
  saidBy: 'person' | 'assistant';
  enteredAt: string;
}

export interface EventSetDetail {
  set: EventSet;
  events: MarketEvent[];
}

/** As typed. The server reads every part, so that a wrong one is a refused line with its reason. */
export interface NewEvent {
  symbol: string;
  day: string;
  timing: string;
  kind: string;
  who: string;
  direction: string;
  link: string;
}

/** `row` is counted from 1, in the order they were sent. */
export interface RefusedEvent {
  row: number;
  symbol: string | null;
  reason: string;
}

/** Percents. `positive` is how many were above nothing. */
export interface EventStats {
  mean: number;
  median: number;
  positive: number;
  best: number;
  worst: number;
}

export interface EventMeasure {
  /** The share's return less SPY's, turned round for an event that said down. */
  excess: EventStats;
  share: EventStats;
  market: EventStats;
  t: number | null;
  chance: string;
  /** In a study of the market itself, how many stretches `market` is over. */
  stretches?: number | null;
}

export interface EventPart {
  counted: number;
  from: string;
  to: string;
  meanExcess: number;
  medianExcess: number;
}

export interface EventHorizon {
  sessions: number;
  counted: number;
  fromDay0: EventMeasure | null;
  fromBefore: EventMeasure | null;
  earlier: EventPart | null;
  later: EventPart | null;
}

/** Results days told apart at the close of day 0. `key` is a fact about the share, never about the news. */
export interface EventGroup {
  key: 'ahead' | 'behind';
  name: string;
  events: number;
  tooFew: string | null;
  says: string | null;
  after: { sessions: number; counted: number; fromDay0: EventMeasure | null }[];
}

export interface EventSplit {
  groups: EventGroup[];
  inNeither: number;
  says: string;
}

export interface EventStudy {
  id: number;
  setId: number | null;
  name: string;
  kind: string | null;
  symbols: string[] | null;
  ranAt: string;
  events: number;
  saidDown: number;
  says: string | null;
  cautions: string[];
  horizons: EventHorizon[];
  leftOut: {
    symbol: string;
    day: string;
    kind: string;
    who: string | null;
    sessions: number[];
    why: string;
    says: string;
  }[];
  waitingFor: string[];
  /** Companies whose older results days have been asked for and are not all in. */
  waitingForResults: string[];
  /** Null for a set of events, and in a study kept from before there was one. */
  split: EventSplit | null;
  /** Every event is about SPY itself, so `market` is SPY over every stretch in the same dates. */
  aboutMarket?: boolean;
}

/** One question by its newest run. */
export interface KeptEventStudy {
  id: number;
  setId: number | null;
  name: string;
  ranAt: string;
  runs: number;
  events: number;
  says: string | null;
  tooFew: boolean;
}
