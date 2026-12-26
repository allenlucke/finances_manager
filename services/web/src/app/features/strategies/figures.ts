import { Timeframe } from '../../core/models';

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
  if (missing(value) || Number(value) === 0) return '';
  return Number(value) > 0 ? 'amount--positive' : 'amount--negative';
}

/** A drawdown is shown as the loss it was. */
export function drawdown(value: Figure): string {
  return missing(value) ? '—' : pct(-Math.abs(Number(value)));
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
