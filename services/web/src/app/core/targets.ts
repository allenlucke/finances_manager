import { SpendRow, Target } from './models';
import { money } from './money';

/** The two a person chooses between on a row. The form knows the other two. */
export type ChosenCadence = 'monthly' | 'yearly';

/** A target that has not begun, by the cadence it was entered in. */
export interface UpcomingTarget {
  id: number;
  amount: number;
  cadence: string;
  /** Whether it builds up from year to year. */
  carries: boolean;
  from: string;
}

const CADENCE: Record<string, string> = {
  weekly: 'a week',
  monthly: 'a month',
  quarterly: 'a quarter',
  yearly: 'a year',
};

export const CADENCES = Object.entries(CADENCE).map(([value, label]) => ({ value, label }));

/** "a year", after an amount, or "a year, building up". */
export function cadenceLabel(cadence: string, carries = false): string {
  return `${CADENCE[cadence] ?? cadence}${carries ? ', building up' : ''}`;
}

/** What a yearly target is, wherever one can be chosen. */
export const YEARLY_MEANS =
  'For things bought now and then. It is measured over the calendar year, so one big month is not over budget.';

/** What building up is, wherever it can be chosen. */
export const FUND_MEANS =
  "What is not spent in a year is still there the next, with the new year's amount on top. No money moves.";

/** What turning it off does, before it is saved. */
export const FUND_ENDS =
  'It stops building up from then on, and what has built up is not carried further.';

/** The year a fund starts with is a whole one, which is a surprise late in it. */
export function firstYearOf(from: string): string {
  const year = from.slice(0, 4);
  return `Its first year is ${year}: the whole amount, less everything spent since January 1, ${year}.`;
}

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
  if (row.yearCarriedIn !== null && row.yearRemaining !== null) {
    return fundStanding(row.yearTarget, row.yearCarriedIn, row.yearSpent, row.yearRemaining, year);
  }
  const soFar = `${money(income ? -row.yearSpent : row.yearSpent)} of ${money(row.yearTarget)} ${when}`;
  if (row.yearRemaining === null) {
    return soFar;
  }
  return row.yearRemaining < 0
    ? `${soFar}, ${money(-row.yearRemaining)} over`
    : `${soFar}, ${money(row.yearRemaining)} left`;
}

/** "$2,500.00 left in the fund: $5,000.00 for 2027, $3,500.00 carried in, $6,000.00 spent". */
function fundStanding(
  amount: number,
  carriedIn: number,
  spent: number,
  left: number,
  year: string,
): string {
  const now =
    left < 0
      ? `Fund overdrawn by ${money(-left)}`
      : left === 0
        ? 'Nothing left in the fund'
        : `${money(left)} left in the fund`;
  const before =
    carriedIn < 0
      ? `${money(-carriedIn)} overdrawn before`
      : carriedIn === 0
        ? 'nothing carried in'
        : `${money(carriedIn)} carried in`;
  return `${now}: ${money(amount)} for ${year}, ${before}, ${money(spent)} spent`;
}

/** The target as it is read on a row: a yearly one by the year, any other by the month. */
export function shownTarget(row: SpendRow | undefined): {
  amount: number | null;
  cadence: ChosenCadence;
  carries: boolean;
} {
  return row && row.yearTarget !== null
    ? { amount: row.yearTarget, cadence: 'yearly', carries: row.yearCarriedIn !== null }
    : { amount: row?.targetAmount ?? null, cadence: 'monthly', carries: false };
}

/**
 * The next target for a category in one set of books that starts in a month after `day`'s, or null.
 * One that starts later in the same month already governs it, and the server's row for the month has it.
 */
export function upcomingTarget(
  targets: Target[],
  categoryId: number,
  ledgerEntityId: number,
  day: string,
): UpcomingTarget | null {
  const next = targets
    .filter((t) => t.categoryId === categoryId && t.ledgerEntityId === ledgerEntityId)
    .filter((t) => t.effectiveFrom.slice(0, 7) > day.slice(0, 7))
    .sort((a, b) => a.effectiveFrom.localeCompare(b.effectiveFrom))[0];
  return next ? asUpcoming(next) : null;
}

/** A target known not to have begun, as its cell takes it. */
export function asUpcoming(target: Target): UpcomingTarget {
  const { id, amount, cadence, carriesForward, effectiveFrom } = target;
  return { id, amount, cadence, carries: carriesForward, from: effectiveFrom };
}
