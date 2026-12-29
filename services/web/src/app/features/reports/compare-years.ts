import { MonthOverTime } from '../../core/models';
import { money, sumMoney } from '../../core/money';

/** How a year stands against the one before it, over the months both have in full. */
export interface YearsCompared {
  /** Beside each headline figure, or null where there is nothing to say. */
  income: string | null;
  spending: string | null;
  kept: string | null;
  /** Why it is less than a whole year against a whole year, or not at all. Null when it is whole. */
  note: string | null;
}

/**
 * Like with like: a full month of the year on show is held against the same month of the year before,
 * and a month under way against nothing. The figures are the server's months added up, so a year that
 * is not over is never compared as if it were.
 *
 * @param months every month of the report, oldest first, those before the first record included
 */
export function compareYears(months: MonthOverTime[], year: number): YearsCompared {
  const before = year - 1;
  const known = months.filter((m) => m.onRecord);
  const monthsOf = (y: number) => known.filter((m) => m.month.startsWith(`${y}-`));
  const mine = monthsOf(year);
  const theirs = monthsOf(before);
  const underWay = mine.some((m) => !m.complete);
  const pairs = mine
    .filter((m) => m.complete)
    .map((m) => ({ now: m, then: theirs.find((t) => t.month.slice(5) === m.month.slice(5)) }))
    .filter((p): p is { now: MonthOverTime; then: MonthOverTime } => p.then !== undefined);

  const nothing = { income: null, spending: null, kept: null };
  if (theirs.length === 0) {
    return { ...nothing, note: `Nothing from ${before} is on record to compare this with.` };
  }
  if (pairs.length === 0) {
    return {
      ...nothing,
      note: `No month of ${year} is finished that is also on record in ${before}, so there is nothing to compare yet.`,
    };
  }

  const span = [pairs[0], pairs[pairs.length - 1]].map((p) => monthName(p.now.month));
  const range = span[0] === span[1] ? span[0] : `${span[0]} to ${span[1]}`;
  const whole = pairs.length === 12;
  const say = (figure: 'income' | 'spending' | 'kept') => {
    const change = sumMoney(pairs.flatMap((p) => [p.now[figure], -p.then[figure]]));
    const words =
      change === 0
        ? `the same as in ${before}`
        : `${money(Math.abs(change))} ${change > 0 ? 'more' : 'less'} than in ${before}`;
    return whole ? words.replace(/^the/, 'The') : `${range}: ${words}`;
  };
  return {
    income: say('income'),
    spending: say('spending'),
    kept: say('kept'),
    note: whole
      ? null
      : underWay && span[0] === 'January'
        ? `${year} is not over, so only its finished months are compared, with the same months of ${before}.`
        : `Only the months both years have in full are compared.`,
  };
}

function monthName(iso: string): string {
  const [year, month] = iso.split('-').map(Number);
  return new Date(year, month - 1, 1).toLocaleDateString('en-US', { month: 'long' });
}
