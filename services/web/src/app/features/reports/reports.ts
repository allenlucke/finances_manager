import { BreakpointObserver } from '@angular/cdk/layout';
import { NgTemplateOutlet } from '@angular/common';
import { Component, computed, inject, signal } from '@angular/core';
import { toSignal } from '@angular/core/rxjs-interop';
import { FormsModule } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { MatSelectModule } from '@angular/material/select';
import { MatTableModule } from '@angular/material/table';
import { MatTooltipModule } from '@angular/material/tooltip';
import { Router, RouterLink } from '@angular/router';
import { map } from 'rxjs';
import { ApiClient } from '../../core/api';
import { allBooksLabel, booksLabel } from '../../core/books';
import { counted } from '../../core/words';
import { LoadState } from '../../core/load-state';
import { money, monthLabel, sumMoney } from '../../core/money';
import {
  CategoryYear,
  LedgerEntity,
  OverTime,
  PaidForBusiness,
  SpendingByCategory,
  YearReview,
} from '../../core/models';
import { CategoryBar, CategoryBarsComponent } from '../../shared/category-bars';
import { PickedCategory } from '../../shared/donut';
import { MoneyMonthsComponent, MonthsFoot } from '../../shared/money-months';
import { SpendingDonutComponent } from '../../shared/spending-donut';
import { ScreenContext } from '../../core/screen-context';
import { compareYears } from './compare-years';

/**
 * A year in review, per set of books or all of them: what came in, was spent and was kept, where it
 * went, and its months. What is still uncategorized is said before the totals: a year total that
 * quietly omits its review queue is the "cheap month" bug at annual scale.
 *
 * <p>The three figures are the year's own; the chart of where it went is the one every screen has, with
 * its own request; the months are those of Money over time, and the year before is read from them.
 */
@Component({
  selector: 'app-reports',
  imports: [
    NgTemplateOutlet,
    FormsModule,
    RouterLink,
    CategoryBarsComponent,
    MatCardModule,
    MatTableModule,
    MatFormFieldModule,
    MatSelectModule,
    MatButtonModule,
    MatIconModule,
    MatProgressBarModule,
    MoneyMonthsComponent,
    SpendingDonutComponent,
    MatTooltipModule,
  ],
  templateUrl: './reports.html',
  styleUrl: './reports.scss',
})
export class ReportsComponent {
  private readonly api = inject(ApiClient);
  private readonly router = inject(Router);

  protected readonly entities = new LoadState<LedgerEntity[]>('Could not load the sets of books.');
  protected readonly review = new LoadState<YearReview>('Could not load the year.');
  protected readonly spending = new LoadState<SpendingByCategory>(
    'Could not load spending by category.',
  );
  /** Every month on record for the chosen books: the year's own, and the year before to compare. */
  protected readonly months = new LoadState<OverTime>('Could not load the months.');
  protected readonly paidOpen = signal(false);
  protected readonly paid = new LoadState<PaidForBusiness[]>(
    'Could not work out what was paid for the business.',
  );
  protected readonly year = signal(new Date().getFullYear());
  protected readonly entityId = signal<number | null>(null);
  protected readonly money = money;
  protected readonly counted = counted;
  protected readonly booksLabel = booksLabel;
  protected readonly allBooksLabel = allBooksLabel;
  protected readonly columns = ['name', 'count', 'amount'];

  protected readonly wide = toSignal(
    inject(BreakpointObserver)
      .observe('(min-width: 961px)')
      .pipe(map((state) => state.matches)),
    { initialValue: false },
  );

  /** The years with records in the chosen books, newest first. Null until that is known. */
  private readonly recorded = computed(() => {
    const months = this.months.error() ? null : this.months.value()?.months;
    if (!months) return null;
    const years = months.filter((m) => m.onRecord).map((m) => Number(m.month.slice(0, 4)));
    return [...new Set(years)].sort((a, b) => b - a);
  });
  /** What can be picked: the year on show is always there, or its own picker would be blank. */
  protected readonly years = computed(() => {
    const now = new Date().getFullYear();
    const known = this.recorded() ?? [now, now - 1, now - 2, now - 3];
    return [...new Set([this.year(), ...known])].sort((a, b) => b - a);
  });
  protected readonly income = computed(() =>
    (this.review.value()?.categories ?? [])
      .filter((c) => c.kind === 'income')
      // The server's order puts the least first; the spending beside it has the most first.
      .sort((a, b) => b.amount - a.amount),
  );
  protected readonly expenses = computed(() =>
    (this.review.value()?.categories ?? []).filter((c) => c.kind === 'expense'),
  );

  /** The months, once they are of the books the figures are of: the two answers come separately. */
  private readonly everyMonth = computed(() => {
    const months = this.months.value();
    const review = this.review.value();
    if (this.months.error() || !months || !review) return null;
    return months.ledgerEntityId === review.ledgerEntityId ? months.months : null;
  });
  protected readonly ofYear = computed(() =>
    (this.everyMonth() ?? []).filter(
      (m) => m.onRecord && m.month.startsWith(`${this.review.value()?.year}-`),
    ),
  );
  /** The months are in and none of them is of this year. Not known is not nothing. */
  protected readonly unknown = computed(
    () => this.everyMonth() !== null && this.ofYear().length === 0,
  );
  protected readonly yearWords = computed(() => {
    const year = this.review.value()?.year;
    return year === new Date().getFullYear() ? `${year} so far` : `${year}`;
  });
  protected readonly total = computed<MonthsFoot>(() => {
    const add = (figure: 'income' | 'spending' | 'kept') =>
      sumMoney(this.ofYear().map((m) => m[figure]));
    return {
      name: `All of ${this.yearWords()}`,
      income: add('income'),
      spending: add('spending'),
      kept: add('kept'),
    };
  });
  protected readonly compared = computed(() => {
    const months = this.everyMonth();
    const year = this.review.value()?.year;
    return months && year ? compareYears(months, year) : null;
  });
  /** What the figures leave unsaid: a year that starts late, and what it is compared with. */
  protected readonly notes = computed(() => {
    const year = this.review.value()?.year;
    if (this.months.error()) {
      return `The months did not load, so there is nothing to compare with ${(year ?? 0) - 1}.`;
    }
    const first = this.ofYear()[0];
    return [
      first && !first.month.endsWith('-01-01')
        ? `Records begin in ${monthLabel(first.month)}, so this is not a whole year.`
        : null,
      this.recorded()?.length === 1 && this.recorded()![0] === year
        ? `${year} is the only year on record, so there is nothing to compare it with.`
        : this.compared()?.note,
    ]
      .filter(Boolean)
      .join(' ');
  });

  protected readonly expenseBars = computed(() => this.bars(this.expenses()));
  protected readonly incomeBars = computed(() => this.bars(this.income()));

  constructor() {
    inject(ScreenContext).describe(() => ({
      year: this.year(),
      books:
        this.entityId() === null
          ? 'all books'
          : (this.entities.value() ?? []).find((e) => e.id === this.entityId())?.name,
    }));
    this.entities.run(this.api.entities());
    this.reload();
    this.loadMonths();
    this.paid.run(this.api.paidForBusiness());
  }

  /** Each leads to its transactions in the year, when the year on show is of every set of books. */
  private bars(categories: CategoryYear[]): CategoryBar[] {
    const year = this.review.value()?.year;
    const every = this.review.value()?.ledgerEntityId === null;
    return categories.map((c) => ({
      key: c.categoryId,
      name: c.name,
      amount: c.amount,
      ...(every
        ? {
            link: '/transactions',
            query: { categoryId: c.categoryId, from: `${year}-01-01`, to: `${year}-12-31` },
          }
        : {}),
    }));
  }

  protected reload(): void {
    const year = this.year();
    this.review.run(this.api.yearReview(year, this.entityId()));
    this.spending.run(
      this.api.spendingByCategory(`${year}-01-01`, `${year}-12-31`, {}, this.entityId()),
    );
  }

  private loadMonths(): void {
    this.months.run(this.api.overTime('all', this.entityId()));
  }

  /** A slice or its row: the year's transactions in that category. */
  protected openCategory({ category }: PickedCategory): void {
    const year = this.review.value()?.year;
    void this.router.navigate(['/transactions'], {
      queryParams: {
        ...(category === 'none' ? { uncategorized: true } : { categoryId: category }),
        from: `${year}-01-01`,
        to: `${year}-12-31`,
      },
    });
  }

  protected setYear(year: number): void {
    this.year.set(year);
    this.reload();
  }

  protected setEntity(id: number | null): void {
    this.entityId.set(id);
    this.reload();
    this.loadMonths();
  }

  protected csvHref(): string {
    return this.api.yearCsvHref(this.year(), this.entityId());
  }
}
