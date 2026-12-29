import { addDays, daysBetween } from '../../shared/chart-scale';

export type Range = '1-month' | '3-months' | '6-months' | 'this-year' | '1-year' | 'all';

export const RANGES: { value: Range; name: string }[] = [
  { value: '1-month', name: '1 month' },
  { value: '3-months', name: '3 months' },
  { value: '6-months', name: '6 months' },
  { value: 'this-year', name: 'This year' },
  { value: '1-year', name: '1 year' },
  { value: 'all', name: 'All' },
];

/** With fewer days on record than the shortest of them, every choice would draw the same graph. */
export const SHORTEST = 30;

const DAYS: Partial<Record<Range, number>> = {
  '1-month': SHORTEST,
  '3-months': 91,
  '6-months': 182,
  '1-year': 365,
};

/** The first day a range asks for, or null for everything there is. */
export function rangeStart(range: Range, to: string): string | null {
  if (range === 'all') return null;
  return range === 'this-year' ? `${to.slice(0, 4)}-01-01` : addDays(to, -DAYS[range]!);
}

/**
 * Where to draw from: the figure nearest the day asked for. Older figures are month ends, so a year
 * that began on January 1 is drawn from December 31, and not from the end of January after an empty
 * month.
 */
export function nearestDay(asked: string, days: string[]): string {
  return days.reduce((best, day) =>
    Math.abs(daysBetween(day, asked)) < Math.abs(daysBetween(best, asked)) ? day : best,
  );
}
