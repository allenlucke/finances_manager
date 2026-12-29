import { isoDate, monthLabel } from '../../core/money';

export type Period = 'this-month' | 'last-month' | 'three-months' | 'this-year' | 'last-year';

export const PERIODS: { value: Period; name: string }[] = [
  { value: 'this-month', name: 'This month so far' },
  { value: 'last-month', name: 'Last month' },
  { value: 'three-months', name: 'Last 3 full months' },
  { value: 'this-year', name: 'This year so far' },
  { value: 'last-year', name: 'Last year' },
];

export interface Stretch {
  from: string;
  to: string;
  /** "December 2026 so far", "September to November 2026", "2025". */
  words: string;
  /** Said when no spending is on record in it. */
  empty: string;
}

/**
 * The days a period covers. One still under way runs to the end of the month, so that a row dated
 * later in it is in the year as it is in the month.
 */
export function stretchOf(period: Period, now: Date): Stretch {
  const year = now.getFullYear();
  const month = now.getMonth();
  const day = (y: number, m: number, d: number) => isoDate(new Date(y, m, d))!;
  const label = (m: number) => monthLabel(day(year, m, 1));
  // Never "nothing was spent" of a time past: the records may begin after it.
  const none = (when: string) => `No spending is on record for ${when}.`;
  switch (period) {
    case 'this-month':
      return {
        from: day(year, month, 1),
        to: day(year, month + 1, 0),
        words: `${label(month)} so far`,
        empty: 'Nothing has been spent this month yet.',
      };
    case 'last-month':
      return {
        from: day(year, month - 1, 1),
        to: day(year, month, 0),
        words: label(month - 1),
        empty: none(label(month - 1)),
      };
    case 'three-months': {
      const [first, last] = [label(month - 3), label(month - 1)];
      // "September to November 2026", and both years when there are two.
      const from = first.slice(-4) === last.slice(-4) ? first.slice(0, -5) : first;
      const words = `${from} to ${last}`;
      return {
        from: day(year, month - 3, 1),
        to: day(year, month, 0),
        words,
        empty: none(words),
      };
    }
    case 'this-year':
      return {
        from: day(year, 0, 1),
        to: day(year, month + 1, 0),
        words: `${year} so far`,
        empty: `Nothing has been spent in ${year} yet.`,
      };
    case 'last-year':
      return {
        from: day(year - 1, 0, 1),
        to: day(year - 1, 11, 31),
        words: `${year - 1}`,
        empty: none(`${year - 1}`),
      };
  }
}

const KEY = 'dashboard.spending-period';

/** The period last looked at in this tab. A browser that keeps nothing starts on this month. */
export function rememberedPeriod(): Period {
  try {
    const kept = sessionStorage.getItem(KEY);
    return PERIODS.find((p) => p.value === kept)?.value ?? 'this-month';
  } catch {
    return 'this-month';
  }
}

export function rememberPeriod(period: Period): void {
  try {
    sessionStorage.setItem(KEY, period);
  } catch {
    // Only a convenience: the choice still holds while the screen is open.
  }
}
