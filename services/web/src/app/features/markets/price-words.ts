import { AlertRule, PriceAlert } from '../../core/models';
import { money, shortDate, shortMoment } from '../../core/money';

/** How a price, a move and an alert are worded, the same on Markets and on a symbol's own page. */

export const ALERT_RULES: { value: AlertRule; label: string; unit: string }[] = [
  { value: 'above', label: 'rises above', unit: 'price' },
  { value: 'below', label: 'falls below', unit: 'price' },
  { value: 'pct_move', label: 'moves more than', unit: '% today' },
];

export function describeAlert(alert: PriceAlert): string {
  const rule = ALERT_RULES.find((r) => r.value === alert.rule);
  const threshold = alert.rule === 'pct_move' ? `${alert.threshold}%` : money(alert.threshold);
  return `${rule?.label ?? alert.rule} ${threshold}`;
}

export function alertState(alert: PriceAlert): string {
  if (!alert.active) return 'paused';
  return alert.armed ? 'armed' : 'fired, and re-arms when the condition clears';
}

/**
 * When a price is for, and who said so. A day's closing price is never given a time: "close of
 * Dec 23, 2026" cannot be read as what it is trading at now.
 */
export function quoted(asOf: string, closeDate: string | null, source: string | null): string {
  const when = closeDate ? `close of ${shortDate(closeDate)}` : shortMoment(asOf);
  return source ? `${when} · ${sourceName(source)}` : when;
}

export function sourceName(source: string): string {
  return { alpaca: 'Alpaca', tiingo: 'Tiingo' }[source] ?? source;
}

/** What a move is measured from, said only where it is not this trading day. */
export function since(move: {
  changePct: number | null;
  closeDate: string | null;
  crypto: boolean;
  previousCloseAt: string | null;
}): string | null {
  if (move.changePct === null) return null;
  if (move.closeDate) return 'that day';
  if (!move.crypto) return null;
  // A coin has no closing bell. Its day ends at an hour its source gives.
  return move.previousCloseAt
    ? `since ${shortMoment(move.previousCloseAt)}`
    : 'since its last daily close';
}

/** Percent with its sign, so colour is never the only cue. */
export function pct(value: number | null | undefined): string {
  if (value === null || value === undefined) return '—';
  const sign = value > 0 ? '+' : '';
  return `${sign}${value.toFixed(2)}%`;
}

const SMALL = new Intl.NumberFormat('en-US', {
  style: 'currency',
  currency: 'USD',
  minimumFractionDigits: 2,
  maximumSignificantDigits: 4,
});

/** A price of one share or coin. Under a dollar, cents alone would turn many of them into $0.00. */
export function priceOf(value: number | null | undefined): string {
  return value && Math.abs(value) < 1 ? SMALL.format(value) : money(value);
}
