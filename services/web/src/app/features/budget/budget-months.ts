import {
  Component,
  computed,
  effect,
  ElementRef,
  inject,
  input,
  output,
  signal,
  untracked,
} from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { MatTableModule } from '@angular/material/table';
import { ApiClient } from '../../core/api';
import { booksLabel } from '../../core/books';
import { LoadState } from '../../core/load-state';
import { Category, LedgerEntity, SpendingByCategory, SpendRow, Target } from '../../core/models';
import {
  firstOfThisMonth,
  isoDate,
  money,
  monthLabel,
  shortDate,
  sumMoney,
  today,
} from '../../core/money';
import { counted } from '../../core/words';
import { ColumnChartComponent, ColumnMonth, ColumnSeries } from '../../shared/column-chart';
import { SpendingDonutComponent } from '../../shared/spending-donut';
import { BudgetBarComponent } from './budget-bar';
import {
  budgetTable,
  monthsOn,
  monthTotals,
  MonthTotals,
  noTargetInMonth,
  stepMonth,
} from './budget-groups';
import { BudgetTableComponent, SavedOnRow } from './budget-table';

/** How many months are on show before the earlier ones are asked for. */
const RECENT = 6;

/**
 * The months behind the budget: a line each for how it went, and the one that is chosen in the same
 * groups as the budget itself. A finished month is only read. The month under way is marked, and is in
 * no average.
 */
@Component({
  selector: 'app-budget-months',
  imports: [
    MatButtonModule,
    MatIconModule,
    MatTableModule,
    BudgetBarComponent,
    BudgetTableComponent,
    ColumnChartComponent,
    SpendingDonutComponent,
  ],
  templateUrl: './budget-months.html',
  styleUrl: './budget-months.scss',
})
export class BudgetMonthsComponent {
  private readonly api = inject(ApiClient);
  private readonly element = inject<ElementRef<HTMLElement>>(ElementRef);

  readonly spend = input.required<LoadState<SpendRow[]>>();
  readonly targets = input.required<Target[]>();
  /** Every category, in the order they are read. */
  readonly categories = input.required<Category[]>();
  readonly entities = input.required<LedgerEntity[]>();
  readonly household = input.required<number | null>();
  readonly note = input.required<(category: Category, books: number) => string | null>();
  /** Whether anybody is looking: what a month's chart needs is not asked for behind a closed fold. */
  readonly open = input(false);
  readonly saved = output<SavedOnRow>();
  readonly changed = output<void>();

  protected readonly money = money;
  protected readonly monthLabel = monthLabel;
  protected readonly counted = counted;
  protected readonly thisMonth = firstOfThisMonth();
  protected readonly byMonth = (_: number, row: MonthTotals) => row.month;

  private readonly rows = computed(() => this.spend().value() ?? []);
  protected readonly anySpending = computed(() =>
    this.rows().some((row) => row.categoryKind === 'expense'),
  );
  /** The books the lines are for. With the sets of books not known, whichever the rows are in. */
  private readonly mine = computed(() => this.household() ?? this.rows()[0]?.ledgerEntityId ?? -1);

  /** Newest first, with a month nothing happened in between two others a month like them. */
  protected readonly months = computed(() => {
    const own = this.rows().filter((row) => row.ledgerEntityId === this.mine());
    return monthsOn(this.rows(), this.thisMonth).map((month) =>
      monthTotals(own, month, this.thisMonth),
    );
  });

  private readonly chosen = signal<string | null>(null);
  /** The last finished month, until another is chosen: this one is the budget above. */
  protected readonly shown = computed(
    () => this.chosen() ?? (this.months()[1] ?? this.months()[0])?.month ?? null,
  );
  protected readonly isPast = computed(() => (this.shown() ?? '') < this.thisMonth);

  protected readonly all = signal(false);
  protected readonly listed = computed(() => {
    const months = this.months();
    const at = months.findIndex((m) => m.month === this.shown());
    return this.all() || at >= RECENT ? months : months.slice(0, RECENT);
  });
  /** With no monthly target in any of them there are no columns about targets, only what moved. */
  protected readonly columns = computed(() =>
    this.months().some((m) => m.target !== null)
      ? ['month', 'target', 'used', 'against', 'left', 'spent', 'received']
      : ['month', 'spent', 'received'],
  );
  protected readonly earlier = computed(() => this.months().length - this.listed().length);

  protected readonly series: ColumnSeries[] = [
    { name: 'Spent against monthly targets', tone: 'out' },
  ];
  /** The months of the table below it, oldest first, by the same figures. */
  protected readonly bars = computed<ColumnMonth[]>(() =>
    [...this.listed()].reverse().map((m) => ({
      month: m.month,
      values: [m.target === null ? m.spent : m.against],
      mark: m.target,
      hollow: m.target === null,
      partial: m.underWay,
    })),
  );
  /** A chart of nothing but zeros is an empty box. */
  protected readonly anyBar = computed(() =>
    this.bars().some((m) => m.values[0] !== 0 || (m.mark ?? null) !== null),
  );
  /** From when there is a plan to compare with, where that is not every month on show. */
  protected readonly planSince = computed(() => {
    const planned = this.listed().filter((m) => m.target !== null);
    if (planned.length === this.listed().length) {
      return null;
    }
    const all = 'A month without monthly targets shows all its spending, as an outline.';
    if (planned.length) {
      return `There is a monthly plan to compare with from ${monthLabel(planned.at(-1)!.month)}. ${all}`;
    }
    const first = this.targets()
      .filter((t) => t.ledgerEntityId === this.mine() && t.cadence !== 'yearly')
      .filter((t) => t.effectiveFrom > today() && this.isSpending(t.categoryId))
      .map((t) => t.effectiveFrom)
      .sort()[0];
    return `None of these months had a monthly target, so there is nothing to compare them with yet and each outline is all that was spent. ${
      first
        ? `The first monthly target starts on ${shortDate(first)}.`
        : 'Set one in the budget above and it is drawn here as a line.'
    }`;
  });

  /** Where the chosen month went, by the one rule every such chart has. */
  protected readonly spending = new LoadState<SpendingByCategory>(
    'Could not load where the money went.',
  );
  protected readonly anyUnsorted = computed(() =>
    (this.spending.value()?.categories ?? []).some((c) => c.categoryId === null),
  );
  private asked = '';

  constructor() {
    effect(() => {
      const month = this.shown();
      const books = this.household();
      // The rows are read so that a category renamed here is renamed there.
      if (!this.open() || month === null || books === null || this.spend().value() === null) {
        return;
      }
      untracked(() => {
        // Another month's figures must not sit there as this one's while it loads.
        if (this.asked !== month) {
          this.spending.clear();
        }
        this.asked = month;
        const end = isoDate(new Date(Date.parse(`${stepMonth(month, 1)}T00:00:00`) - 1))!;
        this.spending.run(this.api.spendingByCategory(month, end, {}, books));
      });
    });
  }

  /** The finished months added up and shared out, and how many of them kept to their targets. */
  protected readonly finished = computed(() => {
    const done = this.months().filter((m) => !m.underWay);
    if (done.length === 0) {
      return null;
    }
    const judged = done.filter((m) => m.target !== null);
    const mean = (of: (m: MonthTotals) => number) => sumMoney(done.map(of)) / done.length;
    return {
      count: done.length,
      judged: judged.length,
      kept: judged.filter((m) => m.left >= 0).length,
      spent: mean((m) => m.spent),
      received: mean((m) => m.received),
    };
  });

  /** The chosen month in the household's books, and then in any others with something in it. */
  protected readonly detail = computed(() => {
    const month = this.shown();
    if (month === null) {
      return null;
    }
    const its = this.rows().filter((row) => row.month === month);
    const others = [...new Set(its.map((row) => row.ledgerEntityId))].filter(
      (books) => books !== this.mine(),
    );
    return {
      month,
      mine: this.inBooks(its, this.mine(), month),
      others: others.map((books) => this.inBooks(its, books, month)),
      noSpending: !its.some((row) => row.categoryKind === 'expense'),
    };
  });

  protected pick(month: string): void {
    this.chosen.set(month);
    // On a phone the month is below the list, and a press there changed nothing in sight.
    if (globalThis.matchMedia?.('(max-width: 700px)').matches) {
      requestAnimationFrame(() =>
        this.element.nativeElement.querySelector('.shown-month')?.scrollIntoView?.(),
      );
    }
  }

  /** The month so many away from the one on show, or null when there is none on record. */
  protected beside(by: number): string | null {
    const month = stepMonth(this.shown()!, by);
    return this.months().some((m) => m.month === month) ? month : null;
  }

  private isSpending(categoryId: number): boolean {
    return this.categories().find((c) => c.id === categoryId)?.kind === 'expense';
  }

  protected noteIn(books: number): (category: Category) => string | null {
    return this.notes().get(books) ?? (() => null);
  }

  private readonly notes = computed(
    () =>
      new Map(
        [this.mine(), ...this.entities().map((entity) => entity.id)].map((books) => [
          books,
          (category: Category) => this.note()(category, books),
        ]),
      ),
  );

  private inBooks(rows: SpendRow[], books: number, month: string) {
    const own = new Map(
      rows.filter((row) => row.ledgerEntityId === books).map((row) => [row.categoryId, row]),
    );
    const known = this.categories().filter((category) => own.has(category.id));
    // A row says enough of its category to be read without the list of them.
    const strays = [...own.values()]
      .filter((row) => !known.some((category) => category.id === row.categoryId))
      .map((row) => ({
        id: row.categoryId,
        name: row.categoryName,
        kind: row.categoryKind,
        parentId: null,
        active: true,
      }));
    const targets = month < this.thisMonth ? [] : this.targets();
    const table = budgetTable([...known, ...strays], own, targets, null, books, month, {
      asItWas: true,
      all: this.categories(),
    });
    const entity = this.entities().find((candidate) => candidate.id === books);
    const { spent, received } = monthTotals([...own.values()], month, this.thisMonth);
    return {
      books,
      name: entity ? booksLabel(entity) : 'Other books',
      said: `${money(spent)} spent, ${money(received)} received`,
      // What building up means is said over the funds themselves, in the budget.
      table: {
        ...table,
        groups: table.groups.map((g) => (g.key === 'funds' ? { ...g, notes: [] } : g)),
      },
      noTarget: noTargetInMonth(table, month),
      // With no target at all in the month, what was spent without one is the month.
      noTargetOpen: table.groups.every((g) => g.key === 'none' || g.key === 'income'),
    };
  }
}
