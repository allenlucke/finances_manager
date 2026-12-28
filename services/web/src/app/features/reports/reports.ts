import { BreakpointObserver } from '@angular/cdk/layout';
import { NgTemplateOutlet } from '@angular/common';
import { Component, computed, inject, signal } from '@angular/core';
import { toSignal } from '@angular/core/rxjs-interop';
import { FormsModule } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatSelectModule } from '@angular/material/select';
import { MatTableModule } from '@angular/material/table';
import { MatTooltipModule } from '@angular/material/tooltip';
import { RouterLink } from '@angular/router';
import { map } from 'rxjs';
import { ApiClient } from '../../core/api';
import { allBooksLabel, booksLabel } from '../../core/books';
import { counted } from '../../core/words';
import { LoadState } from '../../core/load-state';
import { money, toneClass } from '../../core/money';
import { CategoryYear, LedgerEntity, PaidForBusiness, YearReview } from '../../core/models';
import { CategoryBar, CategoryBarsComponent } from '../../shared/category-bars';
import { ScreenContext } from '../../core/screen-context';

/**
 * A year in review, per set of books or all of them: what came in and went out by category,
 * transfers excluded, and what is still uncategorized said before the totals — a year total that
 * quietly omits its review queue is the "cheap month" bug at annual scale.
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
    MatTooltipModule,
  ],
  templateUrl: './reports.html',
  styleUrl: './reports.scss',
})
export class ReportsComponent {
  private readonly api = inject(ApiClient);

  protected readonly entities = new LoadState<LedgerEntity[]>('Could not load the sets of books.');
  protected readonly review = new LoadState<YearReview>('Could not load the year.');
  protected readonly paid = new LoadState<PaidForBusiness[]>(
    'Could not work out what was paid for the business.',
  );
  protected readonly year = signal(new Date().getFullYear());
  protected readonly entityId = signal<number | null>(null);
  protected readonly money = money;
  protected readonly counted = counted;
  protected readonly toneClass = toneClass;
  protected readonly booksLabel = booksLabel;
  protected readonly allBooksLabel = allBooksLabel;
  protected readonly columns = ['name', 'count', 'amount'];

  protected readonly wide = toSignal(
    inject(BreakpointObserver)
      .observe('(min-width: 961px)')
      .pipe(map((state) => state.matches)),
    { initialValue: false },
  );

  protected readonly years = computed(() => {
    const now = new Date().getFullYear();
    return [now, now - 1, now - 2, now - 3];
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
    this.review.run(this.api.yearReview(this.year(), this.entityId()));
  }

  protected setYear(year: number): void {
    this.year.set(year);
    this.reload();
  }

  protected setEntity(id: number | null): void {
    this.entityId.set(id);
    this.reload();
  }

  protected csvHref(): string {
    return this.api.yearCsvHref(this.year(), this.entityId());
  }

  protected scope(): string {
    const r = this.review.value();
    const held = (this.entities.value() ?? []).some((entity) => entity.kind === 'held');
    return r?.entityName ?? (held ? 'all but held for others' : 'all sets of books');
  }
}
