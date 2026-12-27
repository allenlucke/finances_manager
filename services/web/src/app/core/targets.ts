import { SpendRow } from './models';
import { money } from './money';

/** The two a person chooses between on a row. The form knows the other two. */
export type ChosenCadence = 'monthly' | 'yearly';

const CADENCE: Record<string, string> = {
  weekly: 'a week',
  monthly: 'a month',
  quarterly: 'a quarter',
  yearly: 'a year',
};

export const CADENCES = Object.entries(CADENCE).map(([value, label]) => ({ value, label }));

/** "a year", after an amount. */
export function cadenceLabel(cadence: string): string {
  return CADENCE[cadence] ?? cadence;
}

/** What a yearly target is, wherever one can be chosen. */
export const YEARLY_MEANS =
  'For things bought now and then. It is measured over the calendar year, so one big month is not over budget.';

/**
 * "$1,115.00 of $4,800.00 this year, $3,685.00 left", or null where the target is not a yearly one.
 * The year is the row's own, up to the end of its month. The server worked it out.
 */
export function yearStanding(row: SpendRow): string | null {
  if (row.yearTarget === null || row.yearSpent === null) {
    return null;
  }
  // Income arrives as negative spending, and has nothing to be left of.
  const income = row.categoryKind === 'income';
  const year = row.month.slice(0, 4);
  const when = year === String(new Date().getFullYear()) ? 'this year' : `in ${year}`;
  const soFar = `${money(income ? -row.yearSpent : row.yearSpent)} of ${money(row.yearTarget)} ${when}`;
  if (row.yearRemaining === null) {
    return soFar;
  }
  return row.yearRemaining < 0
    ? `${soFar}, ${money(-row.yearRemaining)} over`
    : `${soFar}, ${money(row.yearRemaining)} left`;
}

/** The target as it is read on a row: a yearly one by the year, any other by the month. */
export function shownTarget(row: SpendRow | undefined): {
  amount: number | null;
  cadence: ChosenCadence;
} {
  return row && row.yearTarget !== null
    ? { amount: row.yearTarget, cadence: 'yearly' }
    : { amount: row?.targetAmount ?? null, cadence: 'monthly' };
}
