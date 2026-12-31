import { Timeframe } from '../../core/models';
import { toneClass } from '../../core/money';

type Figure = number | string | null | undefined;

const missing = (value: Figure): value is null | undefined | '' =>
  value === null || value === undefined || value === '' || Number.isNaN(Number(value));

/** Percent with its sign, so colour is never the only cue. */
export function pct(value: Figure): string {
  if (missing(value)) return '—';
  const n = Number(value);
  return `${n > 0 ? '+' : ''}${n.toFixed(2)}%`;
}

export function pctClass(value: Figure): string {
  return missing(value) ? '' : toneClass(Number(value));
}

/** A drawdown is shown as the loss it was. */
export function drawdown(value: Figure): string {
  return missing(value) ? '—' : pct(-Math.abs(Number(value)));
}

/** How far a rule fell beside holding, or null for a result with no drops in it. */
export function dropWords(rule: Figure, holding: Figure): string | null {
  if (missing(rule) || missing(holding)) return null;
  return `Its largest drop was ${Number(rule).toFixed(2)}%, against ${Number(holding).toFixed(2)}%.`;
}

const BAR_WORDS: Record<Timeframe, string> = {
  '1Min': '1-minute',
  '5Min': '5-minute',
  '15Min': '15-minute',
  '1Hour': 'hourly',
  '1Day': 'daily',
};

/** "daily bars", not "1Day bars". */
export function barsIn(timeframe: string): string {
  return `${BAR_WORDS[timeframe as Timeframe] ?? timeframe} bars`;
}
