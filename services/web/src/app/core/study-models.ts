/** Day studies (D-19): a rule over years of extended-hours bars, one symbol at a time. */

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
  requests: number;
}

export interface StudyUniverse {
  name: string;
  chosen_on: string;
  how: string;
  caution: string;
  symbols: string[];
}

export interface StartStudy {
  kind: string;
  params: Record<string, string>;
  /** Null for the whole fixed list. */
  symbols: string[] | null;
  timeframe: '1Min' | '5Min' | '15Min';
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
}
