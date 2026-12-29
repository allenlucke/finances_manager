import { BudgetPlan, Category, Fund, Funds, SpendRow, Target } from '../../core/models';
import { isoDate, money, monthLabel, sumMoney } from '../../core/money';
import { shownTarget, UpcomingTarget, upcomingTarget } from '../../core/targets';
import { counted } from '../../core/words';

export type GroupKey =
  | 'monthly'
  | 'yearly'
  | 'funds'
  | 'income'
  | 'none'
  | 'unknown'
  /** Listed apart, because nothing in these books uses them: spending, and income. */
  | 'idle'
  | 'idleIncome';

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
  /** What the month itself came to, whatever judges it. */
  moved: number;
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
 * The categories of one set of books, by the kind of target each has. Each one given is in one group
 * and none is left out. The only sums are of figures on the rows.
 *
 * @param categories in the order they are to be read
 * @param month the rows of one month in these books, by category
 * @param asItWas a month by what was in effect in it: a target still to start is on its row and puts
 *   it in no group
 * @param all every category, for the name of the one a listed one is under
 */
export function budgetTable(
  categories: Category[],
  month: Map<number, SpendRow>,
  targets: Target[],
  funds: Funds | null,
  household: number,
  day: string,
  { asItWas = false, all = categories }: { asItWas?: boolean; all?: Category[] } = {},
): BudgetTable {
  const names = new Map(all.map((c) => [c.id, c.name]));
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
      moved: (income ? -1 : 1) * (spend?.netAmount ?? 0) || 0,
      left: !spend || !begun || income ? null : yearly ? spend.yearRemaining : spend.remaining,
      carriedIn: spend?.yearCarriedIn ?? null,
      since: mine.find((f) => f.categoryId === category.id)?.since ?? null,
      group: groupOf(income, target, asItWas ? null : upcoming),
    };
  });

  const starts = rows.flatMap((r) => (r.upcoming ? [r.upcoming.from] : [])).sort();
  const startsOn =
    asItWas || rows.some((r) => r.target.amount !== null) ? null : (starts[0] ?? null);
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

/**
 * Which categories one set of books uses: those with a target in it that has not ended before `since`,
 * or money in it since then. A category belongs to no books, so the others are somebody else's, or
 * nobody's yet.
 */
export function usedIn(
  books: number,
  rows: SpendRow[],
  targets: Target[],
  since: string,
): Set<number> {
  return new Set([
    ...rows.filter((r) => r.ledgerEntityId === books && r.month >= since).map((r) => r.categoryId),
    ...targets
      .filter((t) => t.ledgerEntityId === books)
      .filter((t) => t.effectiveTo === null || t.effectiveTo > since)
      .map((t) => t.categoryId),
  ]);
}

/** The categories the books above do not use, as rows of their own. */
export function idleTable(categories: Category[], all: Category[]): BudgetTable {
  const { groups } = budgetTable(categories, new Map(), [], null, -1, '', { all });
  const bare = (key: GroupKey, from: GroupKey) =>
    groups.filter((g) => g.key === from).map((g) => ({ ...g, key }));
  return {
    startsOn: null,
    staggered: false,
    groups: [...bare('idle', 'none'), ...bare('idleIncome', 'income')],
  };
}

/** The categories with no target, in two lots, with what to say over each. */
export interface NoTarget {
  /** Those that came to something, the most first, and `spent` is what. */
  spent: BudgetRow[];
  rest: BudgetRow[];
  said: string;
  restSaid: string;
}

function noTarget(rows: BudgetRow[], came: Map<number, number>, span: string): NoTarget {
  const cameTo = (row: BudgetRow) => came.has(row.category!.id);
  const spent = rows
    .filter(cameTo)
    .map((row) => ({ ...row, spent: came.get(row.category!.id)! }))
    .sort((a, b) => b.spent - a.spent);
  const rest = rows.filter((row) => !cameTo(row));
  return {
    spent,
    rest,
    said: spent.length
      ? `${counted(spent.length, 'category', 'categories')}, ${money(sumMoney(spent.map((row) => row.spent)))} in ${span}`
      : counted(rows.length, 'category', 'categories'),
    restSaid: `${rest.length} more that came to nothing in the household's books in ${span}`,
  };
}

const untargeted = (table: BudgetTable | null) =>
  table?.groups.find((group) => group.key === 'none')?.rows ?? [];

/** What each came to by the plan's own months. */
export function noTargetByPlan(table: BudgetTable | null, plan: BudgetPlan | null): NoTarget {
  return noTarget(
    untargeted(table),
    new Map(plan?.notPlanned.categories.map((c) => [c.categoryId, c.spent])),
    plan?.monthsOnRecord === 12
      ? 'the last 12 full months'
      : `the ${counted(plan?.monthsOnRecord ?? 0, 'full month')} on record`,
  );
}

/** What each came to in the one month. */
export function noTargetInMonth(table: BudgetTable, month: string): NoTarget {
  const rows = untargeted(table);
  const came = new Map(rows.filter((r) => r.moved !== 0).map((r) => [r.category!.id, r.moved]));
  const said = noTarget(rows, came, monthLabel(month));
  return { ...said, restSaid: `${said.rest.length} more that came to nothing` };
}

/** One month of one set of books, added up. Every figure is a sum of the server's. */
export interface MonthTotals {
  month: string;
  /** Not over yet, so it is in no average. */
  underWay: boolean;
  /** Everything spent under a category, with a target or not. */
  spent: number;
  received: number;
  /** The targets by the month that were in effect, or null with none; and what they were held against. */
  target: number | null;
  against: number;
  left: number;
}

export function monthTotals(rows: SpendRow[], month: string, thisMonth: string): MonthTotals {
  const its = rows.filter((r) => r.month === month);
  const spending = its.filter((r) => r.categoryKind === 'expense');
  const judged = spending.filter((r) => r.targetAmount !== null);
  return {
    month,
    underWay: month >= thisMonth,
    spent: sumMoney(spending.map((r) => r.netAmount)),
    received: sumMoney(its.filter((r) => r.categoryKind === 'income').map((r) => -r.netAmount)),
    target: judged.length ? sumMoney(judged.map((r) => r.targetAmount!)) : null,
    against: sumMoney(judged.map((r) => r.netAmount)),
    left: sumMoney(judged.map((r) => r.remaining ?? 0)),
  };
}

/** Every month from the first with a row to this one, newest first, with none left out between. */
export function monthsOn(rows: SpendRow[], thisMonth: string): string[] {
  const first = rows.map((row) => row.month).sort()[0];
  const months: string[] = [];
  for (let month = thisMonth; first && month >= first; month = stepMonth(month, -1)) {
    months.push(month);
  }
  return months;
}

/** The 1st of the month so many away. */
export function stepMonth(month: string, by: number): string {
  const [year, number] = month.split('-').map(Number);
  return isoDate(new Date(year, number - 1 + by, 1))!;
}

/** One category for one month, with the target that was in effect in it. Every figure is the server's. */
export interface CategoryMonth {
  month: string;
  underWay: boolean;
  spent: number;
  /** By the month or by the year, as entered or as a monthly figure. Null with none in effect. */
  target: number | null;
  /** It is held against the calendar year up to this month, and never against the month. */
  yearly: boolean;
  /** What a fund brought from earlier years, or null for any other target. */
  carriedIn: number | null;
  /** What is held against the target: the month's spending, or the year's so far. */
  against: number | null;
  /** What there was to spend: the target, and for a fund what was carried in with it. */
  had: number | null;
  /** Below zero when it is over. */
  left: number | null;
}

export function categoryMonth(
  row: SpendRow | undefined,
  month: string,
  thisMonth: string,
): CategoryMonth {
  const yearly = (row?.yearTarget ?? null) !== null;
  const target = shownTarget(row).amount;
  const left = !row || target === null ? null : yearly ? row.yearRemaining : row.remaining;
  const against = !row || target === null ? null : yearly ? row.yearSpent : row.netAmount;
  const carriedIn = row?.yearCarriedIn ?? null;
  return {
    month,
    underWay: month >= thisMonth,
    spent: row?.netAmount ?? 0,
    target,
    yearly,
    carriedIn,
    against,
    had: target === null ? null : sumMoney([target, carriedIn ?? 0]),
    left,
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
    moved: 0,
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
