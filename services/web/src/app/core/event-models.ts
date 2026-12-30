/** Event studies (D-19): what shares did after dated events, against the market over the same days. */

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
