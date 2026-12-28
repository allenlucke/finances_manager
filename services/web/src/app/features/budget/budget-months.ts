import { Component, computed, ElementRef, inject, input, output, signal } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { MatTableModule } from '@angular/material/table';
import { booksLabel } from '../../core/books';
import { LoadState } from '../../core/load-state';
import { Category, LedgerEntity, SpendRow, Target } from '../../core/models';
import { firstOfThisMonth, isoDate, money, monthLabel, sumMoney } from '../../core/money';
import { counted } from '../../core/words';
import { BudgetBarComponent } from './budget-bar';
import { budgetTable, monthTotals, MonthTotals, noTargetInMonth } from './budget-groups';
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
  ],
  templateUrl: './budget-months.html',
  styleUrl: './budget-months.scss',
})
export class BudgetMonthsComponent {
  private readonly element = inject<ElementRef<HTMLElement>>(ElementRef);

  readonly spend = input.required<LoadState<SpendRow[]>>();
  readonly targets = input.required<Target[]>();
  /** Every category, in the order they are read. */
  readonly categories = input.required<Category[]>();
  readonly entities = input.required<LedgerEntity[]>();
  readonly household = input.required<number | null>();
  readonly note = input.required<(category: Category, books: number) => string | null>();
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
    const first = this.rows()
      .map((row) => row.month)
      .sort()[0];
    const own = this.rows().filter((row) => row.ledgerEntityId === this.mine());
    const months: MonthTotals[] = [];
    for (let month = this.thisMonth; first && month >= first; month = step(month, -1)) {
      months.push(monthTotals(own, month, this.thisMonth));
    }
    return months;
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
    const month = step(this.shown()!, by);
    return this.months().some((m) => m.month === month) ? month : null;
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

function step(month: string, by: number): string {
  const [year, number] = month.split('-').map(Number);
  return isoDate(new Date(year, number - 1 + by, 1))!;
}
