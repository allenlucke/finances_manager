import { Category, Fund, Funds, SpendRow, Target } from '../../core/models';
import { sumMoney } from '../../core/money';
import { shownTarget, UpcomingTarget, upcomingTarget } from '../../core/targets';

export type GroupKey = 'monthly' | 'yearly' | 'funds' | 'income' | 'none' | 'unknown';

/** One category on the budget table. Every figure is the server's. */
export interface BudgetRow {
  key: string;
  /** Null for a fund in another set of books, which is read here and changed with its own books. */
  category: Category | null;
  name: string;
  /** The category it is under, or the books it is in when they are not the household's. */
  aside: string | null;
  target: ReturnType<typeof shownTarget>;
  /** One that has not begun. */
  upcoming: UpcomingTarget | null;
  /** The heading says its period and its start already, so the row does not. */
  quiet: boolean;
  /** This month's, or the year's so far for a yearly target. Null when no target judges it. */
  spent: number | null;
  /** Below zero when it is over. */
  left: number | null;
  carriedIn: number | null;
  /** The fund's own first day. */
  since: string | null;
}

export interface BudgetGroup {
  key: GroupKey;
  rows: BudgetRow[];
  /** The targets added up, with those that cannot be added left out and named in `notes`. */
  total: number;
  /** The period `total` is for. */
  per: 'monthly' | 'yearly';
  /** What is left of them. Null before any has begun, and for income. */
  left: number | null;
  notes: string[];
}

export interface BudgetTable {
  /** The first day of a plan of which nothing is in effect yet, or null once something is. */
  startsOn: string | null;
  /** Some of the plan starts after `startsOn`. */
  staggered: boolean;
  groups: BudgetGroup[];
}

const ORDER: GroupKey[] = ['monthly', 'yearly', 'funds', 'income', 'none'];

/**
 * The household's categories, by the kind of target each has. A category is in one group and none is
 * left out. The only sums are of figures on the rows.
 *
 * @param categories in the order they are to be read
 * @param month the household's rows of this month, by category
 */
export function budgetTable(
  categories: Category[],
  month: Map<number, SpendRow>,
  targets: Target[],
  funds: Funds | null,
  household: number,
  day: string,
): BudgetTable {
  const names = new Map(categories.map((c) => [c.id, c.name]));
  const mine = funds?.funds.filter((f) => f.ledgerEntityId === household) ?? [];
  const rows = categories.map((category): BudgetRow & { group: GroupKey } => {
    const spend = month.get(category.id);
    const target = shownTarget(spend);
    const upcoming = upcomingTarget(targets, category.id, household, day);
    const begun = target.amount !== null;
    const yearly = target.cadence === 'yearly';
    const income = category.kind === 'income';
    const spent = !spend || !begun ? null : yearly ? spend.yearSpent : spend.netAmount;
    return {
      key: `${category.id}`,
      category,
      name: category.name,
      aside: category.parentId === null ? null : (names.get(category.parentId) ?? null),
      target,
      upcoming,
      quiet: false,
      // Income arrives as negative spending.
      spent: income && spent !== null ? -spent : income && spend ? -spend.netAmount : spent,
      left: !spend || !begun || income ? null : yearly ? spend.yearRemaining : spend.remaining,
      carriedIn: spend?.yearCarriedIn ?? null,
      since: mine.find((f) => f.categoryId === category.id)?.since ?? null,
      group: groupOf(income, target, upcoming),
    };
  });

  const starts = rows.flatMap((r) => (r.upcoming ? [r.upcoming.from] : [])).sort();
  const startsOn = rows.some((r) => r.target.amount !== null) ? null : (starts[0] ?? null);
  const others = (funds?.funds ?? []).filter((f) => f.ledgerEntityId !== household).map(otherFund);

  return {
    startsOn,
    staggered: startsOn !== null && starts.some((from) => from !== startsOn),
    groups: ORDER.map((key) => {
      const its = rows.filter((r) => r.group === key);
      return key === 'funds'
        ? group(key, [...its, ...others], startsOn, funds)
        : group(key, its, startsOn, null);
    }).filter(({ rows }) => rows.length > 0),
  };
}

function groupOf(
  income: boolean,
  target: BudgetRow['target'],
  upcoming: UpcomingTarget | null,
): GroupKey {
  if (income) {
    return 'income';
  }
  const one =
    target.amount !== null
      ? target
      : upcoming && { cadence: upcoming.cadence, carries: upcoming.carries };
  if (!one) {
    return 'none';
  }
  return one.cadence !== 'yearly' ? 'monthly' : one.carries ? 'funds' : 'yearly';
}

function otherFund(fund: Fund): BudgetRow {
  const { perYear, begun, since } = fund;
  return {
    key: `${fund.categoryId}/${fund.ledgerEntityId}`,
    category: null,
    name: fund.name,
    aside: fund.books,
    target: { amount: begun ? perYear : null, cadence: 'yearly', carries: true },
    upcoming: begun
      ? null
      : { id: 0, amount: perYear, cadence: 'yearly', carries: true, from: since },
    quiet: false,
    spent: begun ? fund.spent : null,
    left: begun ? fund.left : null,
    carriedIn: begun ? fund.carriedIn : null,
    since,
  };
}

function group(
  key: GroupKey,
  rows: BudgetRow[],
  startsOn: string | null,
  funds: Funds | null,
): BudgetGroup {
  // A row's own figure is as it was entered until it begins, and by the month or the year after.
  const own = rows.flatMap((row) => {
    const one =
      row.target.amount !== null
        ? { amount: row.target.amount, cadence: row.target.cadence as string, from: null }
        : row.upcoming;
    return one ? [{ row, ...one }] : [];
  });
  const per =
    key === 'yearly' || key === 'funds' || (own.length > 0 && own.every(isYearly))
      ? 'yearly'
      : 'monthly';
  // Before anything begins the plan is the first day's; after that it is what is in effect.
  const now = own.filter((o) => o.from === null || o.from === startsOn);
  const counted = now.filter((o) => o.cadence === per);
  const quiet = new Set(counted.map((o) => o.row));
  const named = (list: typeof own) => list.map((o) => o.row.name).join(', ');
  const later = own.filter((o) => !now.includes(o));
  const otherwise = now.filter((o) => o.cadence !== per);

  const notes: string[] = [];
  if (later.length) {
    notes.push(`Not in the total, because it starts later: ${named(later)}.`);
  }
  if (otherwise.length) {
    notes.push(
      `Not in the total, because it is not set by the ${per === 'yearly' ? 'year' : 'month'}: ${named(otherwise)}.`,
    );
  }
  if (key === 'funds') {
    notes.push(...fundNotes(rows, funds));
  }
  const lefts = counted.flatMap(({ row }) => (row.left === null ? [] : [row.left]));
  return {
    key,
    rows: rows.map((row) => ({ ...row, quiet: quiet.has(row) })),
    total: sumMoney(counted.map((o) => o.amount)),
    per,
    left: startsOn !== null || key === 'income' || !lefts.length ? null : sumMoney(lefts),
    notes,
  };
}

const isYearly = (one: { cadence: string }) => one.cadence === 'yearly';

/** What a fund is and is not, said once under all of them. */
function fundNotes(rows: BudgetRow[], funds: Funds | null): string[] {
  const waiting = rows.filter((r) => r.target.amount === null && r.upcoming !== null);
  const starts = [...new Set(waiting.map((r) => r.upcoming!.from))].sort();
  const said = starts.map((from) => {
    const names = waiting.filter((r) => r.upcoming!.from === from).map((r) => r.name);
    const whose = names.length === rows.length ? '' : `${names.join(', ')}: `;
    const words =
      names.length === 1
        ? 'It has not begun. Its first year is'
        : 'They have not begun. Their first year is';
    return `${whose}${words} ${from.slice(0, 4)}, and nothing before that counts.`;
  });
  const means =
    "What a year does not use is still there the next, with the new year's amount on top.";
  return [...said, [means, ...(funds?.funds.length ? [funds.sentence] : [])].join(' ')];
}
