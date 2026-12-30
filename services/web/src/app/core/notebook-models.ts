/** The notebook (M13g, D-19): ideas, what became of them beside SPY, and why each purchase was made. */

export type Author = 'person' | 'assistant';
export type Sureness = 'hunch' | 'fairly' | 'very';
export type ReplyKind = 'agreement' | 'objection' | 'evidence';

export interface IdeaReply {
  id: number;
  author: Author;
  kind: ReplyKind;
  text: string;
  writtenAt: string;
}

/** Written down once, on its day. There are returns, or `notMeasured` says why not. */
export interface IdeaMark {
  mark: 'month_1' | 'months_3' | 'year_1' | 'horizon';
  dueOn: string;
  measuredOn: string | null;
  shareReturn: number | null;
  indexReturn: number | null;
  right: boolean | null;
  /** Null for an idea about SPY itself. */
  beatIndex: boolean | null;
  fake: boolean;
  notMeasured: string | null;
}

export interface Idea {
  id: number;
  author: Author;
  claim: string;
  hadRead: string | null;
  symbol: string | null;
  direction: 'up' | 'down' | null;
  horizon: string | null;
  sureness: Sureness;
  writtenAt: string;
  /** The idea this one is a change of mind about, and the ones that changed this one. */
  revises: number | null;
  revisedBy: number[];
  state: 'open' | 'passed' | 'withdrawn';
  withdrawnAt: string | null;
  scoreable: boolean;
  notScoreable: string | null;
  startPrice: number | null;
  startOn: string | null;
  /** The starting price and what it is, in words. */
  start: string | null;
  soFar: {
    on: string;
    shareReturn: number;
    indexReturn: number;
    right: boolean;
    beatIndex: boolean | null;
    fake: boolean;
  } | null;
  outcome: IdeaMark | null;
  marks: IdeaMark[];
  /** Why there is no figure yet. */
  waiting: string | null;
  bought: string | null;
  acted: {
    what: 'order' | 'not';
    orderId: number | null;
    order: string | null;
    orderStatus: string | null;
    why: string | null;
    saidAt: string;
  } | null;
  objected: boolean;
  replies: IdeaReply[];
}

export interface NewIdea {
  author: Author;
  claim: string;
  symbol: string | null;
  direction: string | null;
  horizon: string | null;
  sureness: string;
  revises: number | null;
}

/** The rates are null under 10 finished ideas. */
export interface IdeaScore {
  finished: number;
  right: number;
  beat: number;
  beatOf: number;
  rightRate: number | null;
  beatRate: number | null;
}

export interface AuthorRecord {
  author: Author;
  tooFew: boolean;
  says: string;
  all: IdeaScore;
  bySureness: { sureness: Sureness; score: IdeaScore }[];
  objected: IdeaScore;
  notObjected: IdeaScore;
  notMeasured: number;
  /** The person's purchases marked as having no particular reason. Null for the assistant. */
  noReason: number | null;
}

export interface WaitingPurchase {
  key: string;
  symbol: string;
  boughtOn: string;
  quantity: number;
  price: number | null;
  account: string | null;
  paper: boolean;
}

export interface WaitingPurchases {
  purchases: WaitingPurchase[];
  older: string | null;
}
