/** Day studies (D-19): a rule over years of bars, one symbol at a time or the whole list at once. */

/** One stretch of days for one symbol, from the Python service. Decimals as strings. */
export interface StudySlice {
  label: string;
  days: number;
  trades: number;
  avg_gross_pct: string | null;
  avg_cost_pct: string | null;
  avg_net_pct: string | null;
  win_rate_pct: string | null;
  total_return_pct: string;
  benchmark_return_pct: string;
  /** The same trade every day with no signal. Null for a rule that has no such baseline. */
  every_day_trades: number | null;
  every_day_avg_gross_pct: string | null;
  every_day_avg_net_pct: string | null;
  every_day_return_pct: string | null;
  /** Results kept from before these were measured do not have them. */
  total_gross_return_pct?: string | null;
  exposure_pct?: string | null;
  max_drawdown_pct?: string | null;
  benchmark_max_drawdown_pct?: string | null;
  /** Only for a portfolio, whose benchmark is the whole list held equally. */
  spy_return_pct?: string | null;
  spy_max_drawdown_pct?: string | null;
}

export interface StudyReport {
  rule: string;
  slippage_bps: string;
  commission_per_order: string;
  whole: StudySlice;
  in_sample: StudySlice | null;
  out_of_sample: StudySlice | null;
  years: StudySlice[];
  readings: StudySlice[];
  days: { label: string; days: number }[];
  handling: string[];
  portfolio?:
    | (HeldTogether & {
        /** `parts` is each one's share of the money in percent, or null for equal parts. */
        picks: { bought_on: string; symbols: string[]; parts?: string[] | null }[];
      })
    | null;
  requests: number;
}

/**
 * How many a list has, and which list where it is not the default: "50", or "21 funds". The two lists
 * give different answers to the same rule, so a figure never appears without this.
 */
export const sizeOfList = (list: { size: number; holds?: string | null }): string =>
  list.holds ? `${list.size} ${list.holds}` : `${list.size}`;

/** What a portfolio rule held, and what it is compared with. */
export interface HeldTogether {
  size: number;
  top: number;
  holds?: string | null;
  /** What a rule with its own funds holds, as "SPY and BIL". Null for one that ranks a list. */
  held?: string | null;
  /** As "SPY alone". Null for all of the list, held equally. */
  against?: string | null;
}

/** "top 5 of 21 funds", or "SPY and BIL" for a rule with its own. */
export const heldBy = (p: HeldTogether): string => p.held ?? `top ${p.top} of ${sizeOfList(p)}`;

/** What it has to beat, after the word "holding". */
export const heldAgainst = (p: HeldTogether): string => p.against ?? `all ${sizeOfList(p)} equally`;

export const capital = (text: string): string => text.charAt(0).toUpperCase() + text.slice(1);

export interface StudyUniverse {
  key: string;
  name: string;
  chosen_on: string;
  how: string;
  caution: string;
  symbols: string[];
  /** What its members are called, or null for the default list. */
  holds?: string | null;
}

export interface StartStudy {
  kind: string;
  params: Record<string, string>;
  /** Null for a whole fixed list. */
  symbols: string[] | null;
  /** Which list, by its key. Null for the default, or when one symbol is asked. */
  universe: string | null;
  timeframe: '1Min' | '5Min' | '15Min' | '1Day';
  start: string;
  end: string;
  initialCash: string;
  slippageBps: string;
  commission: string;
  outOfSampleFraction: string;
}

export interface StudyProgress {
  state: 'running' | 'finished' | 'stopped' | 'cancelled';
  kind: string;
  params: Record<string, string>;
  timeframe: string;
  start: string;
  end: string;
  total: number;
  current: string | null;
  done: { symbol: string; runId: number; kept: boolean }[];
  failed: { symbol: string; reason: string }[];
  note: string | null;
  startedAt: string;
  finishedAt: string | null;
  /** The whole list is one request, so there is one thing to finish. */
  portfolio?: boolean;
}

/** The symbols of one study put together, each weighed by its trades. */
export interface StudyPooled {
  label: string;
  symbols: number;
  trades: number;
  avgGrossPct: number | null;
  avgCostPct: number | null;
  avgNetPct: number | null;
  everyDayAvgNetPct: number | null;
  madeMoney: number;
  beatHold: number;
  beatEveryDay: number | null;
  /** These four are null when a symbol was kept from before they were measured. */
  madeMoneyBeforeCosts?: number | null;
  /** The middle symbol's. */
  exposurePct?: number | null;
  maxDrawdownPct?: number | null;
  holdMaxDrawdownPct?: number | null;
}

export interface StudySummaryRow {
  symbol: string;
  runId: number;
  trades: number;
  avgGrossPct: number | null;
  avgCostPct: number | null;
  avgNetPct: number | null;
  everyDayAvgNetPct: number | null;
  heldOutAvgNetPct: number | null;
  totalReturnPct: number;
  benchmarkReturnPct: number;
  exposurePct?: number | null;
  maxDrawdownPct?: number | null;
  holdMaxDrawdownPct?: number | null;
}

/** One portfolio beside the whole list held equally, and beside SPY. Drops are positive. */
export interface StudyPortfolio extends HeldTogether {
  returnPct: number;
  returnBeforeCostsPct: number;
  wholeListReturnPct: number;
  /** Null, with its drop, when SPY alone is what the rule is compared with already. */
  marketReturnPct: number | null;
  maxDrawdownPct: number;
  wholeListMaxDrawdownPct: number;
  marketMaxDrawdownPct: number | null;
}

export interface StudySummary {
  kind: string;
  rule: string;
  provider: string;
  warnings: string[];
  whole: StudyPooled;
  inSample: StudyPooled | null;
  outOfSample: StudyPooled | null;
  years: StudyPooled[];
  readings: StudyPooled[];
  symbols: StudySummaryRow[];
  portfolio?: StudyPortfolio | null;
  /** The list it ran on, or null for the default one. */
  universe?: string | null;
}
