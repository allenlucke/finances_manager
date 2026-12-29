import { Component, computed, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { MatCardModule } from '@angular/material/card';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { MatSelectModule } from '@angular/material/select';
import { RouterLink } from '@angular/router';
import { ApiClient } from '../../core/api';
import { allBooksLabel, booksLabel } from '../../core/books';
import { counted } from '../../core/words';
import { LoadState, RELOAD } from '../../core/load-state';
import { money, monthLabel, sumMoney } from '../../core/money';
import { LedgerEntity, OverTime } from '../../core/models';
import { ColumnChartComponent, ColumnMonth, ColumnSeries } from '../../shared/column-chart';
import { MoneyMonthsComponent, MonthsFoot } from '../../shared/money-months';
import { ScreenContext } from '../../core/screen-context';

/**
 * Money over time: what came in, what went out and what was kept, a month at a time.
 *
 * <p>The averages at the top are the server's, over full months only. The chart and the table under it
 * show the same figures; the table is the one to check by hand. The month under way is drawn fainter
 * and marked "so far", and is in no average: three weeks of a month is not a cheap month. Opens on the household's own books, because a business's spending is not the family's.
 */
@Component({
  selector: 'app-trends',
  imports: [
    FormsModule,
    RouterLink,
    ColumnChartComponent,
    MatCardModule,
    MatProgressBarModule,
    MoneyMonthsComponent,
    MatFormFieldModule,
    MatSelectModule,
    MatIconModule,
  ],
  templateUrl: './trends.html',
  styleUrl: './trends.scss',
})
export class TrendsComponent {
  private readonly api = inject(ApiClient);

  protected readonly entities = new LoadState<LedgerEntity[]>('Could not load the sets of books.');
  protected readonly report = new LoadState<OverTime>('Could not load money over time.');
  protected readonly span = signal<number | 'all'>(12);
  protected readonly entityId = signal<number | null>(null);
  protected readonly categoryId = signal<number | null>(null);
  protected readonly spans: (number | 'all')[] = [6, 12, 24, 'all'];
  protected readonly money = money;
  protected readonly counted = counted;
  protected readonly booksLabel = booksLabel;
  protected readonly allBooksLabel = allBooksLabel;
  protected readonly oneOpen = signal(false);

  /**
   * The months there are records for, oldest first. A month before the first row is one nobody
   * knows about; drawn as $0.00 it read as a month nothing was earned or spent.
   */
  protected readonly months = computed(() =>
    (this.report.value()?.months ?? []).filter((m) => m.onRecord),
  );
  protected readonly fullMonths = computed(() => this.months().filter((m) => m.complete).length);
  /** What the averages are of, and what they leave out. */
  protected readonly averaged = computed(() => {
    const n = this.fullMonths();
    const last = this.months().at(-1);
    const left =
      last && !last.complete ? ` ${monthLabel(last.month)} is not over, so it is left out.` : '';
    return n === 1
      ? `Of the one full month on record.${left}`
      : `Averages of the ${n} full months shown.${left}`;
  });
  protected readonly foot = computed<MonthsFoot>(() => {
    // With no full month the server's averages are zeros that mean there is none.
    const r = this.fullMonths() ? this.report.value() : null;
    return {
      name: 'Average, full months',
      income: r?.averageIncome ?? null,
      spending: r?.averageSpending ?? null,
      kept: r?.averageKept ?? null,
    };
  });
  /** What was left out and why, or null when the whole window is on record. */
  protected readonly unrecorded = computed(() => {
    const recorded = this.months();
    const missing = (this.report.value()?.months.length ?? 0) - recorded.length;
    if (missing === 0 || recorded.length === 0) return null;
    return `Nothing is on record before ${monthLabel(recorded[0].month)}, so ${missing === 1 ? 'the month' : `the ${missing} months`} before it ${missing === 1 ? 'is' : 'are'} not shown.`;
  });
  protected readonly category = computed(
    () => this.report.value()?.categories.find((c) => c.categoryId === this.categoryId()) ?? null,
  );
  /** The chosen category month by month, with its average over full months. */
  protected readonly categoryRows = computed(() => {
    const months = this.report.value()?.months ?? [];
    const series = this.category();
    if (!series) return [];
    // The amounts line up with every month of the window, so they are paired before any is dropped.
    return months
      .map((m, i) => ({ ...m, amount: series.amounts[i] ?? 0 }))
      .filter((m) => m.onRecord);
  });
  protected readonly categorySeries = computed<ColumnSeries[]>(() =>
    this.category()?.kind === 'income'
      ? [{ name: 'Received', tone: 'in' }]
      : [{ name: 'Spent', tone: 'out' }],
  );
  protected readonly categoryBars = computed<ColumnMonth[]>(() =>
    this.categoryRows().map((m) => ({
      month: m.month,
      values: [m.amount],
      partial: !m.complete,
    })),
  );
  protected readonly categoryAverage = computed(() => {
    const full = this.categoryRows().filter((r) => r.complete);
    return full.length === 0 ? null : sumMoney(full.map((r) => r.amount)) / full.length;
  });

  constructor() {
    inject(ScreenContext).describe(() => ({
      months: this.span(),
      books:
        this.entityId() === null
          ? 'all books'
          : (this.entities.value() ?? []).find((e) => e.id === this.entityId())?.name,
    }));
    // The household's books first. If the list cannot be had, every set of books is still an
    // honest answer, so the report is asked for either way.
    this.api.entities().subscribe({
      next: (entities) => {
        this.entities.value.set(entities);
        const personal = entities.find((e) => e.kind === 'personal');
        this.entityId.set(personal ? personal.id : null);
        this.reload();
      },
      error: () => {
        this.entities.error.set(
          `Could not load the sets of books. Showing every set of books together. ${RELOAD}`,
        );
        this.reload();
      },
    });
  }

  protected setSpan(span: number | 'all'): void {
    this.span.set(span);
    this.reload();
  }

  protected setEntity(id: number | null): void {
    this.entityId.set(id);
    this.reload();
  }

  private reload(): void {
    this.report.run(this.api.overTime(this.span(), this.entityId()), (report) => {
      // A category that the new window or set of books does not have is no longer a choice.
      if (!report.categories.some((c) => c.categoryId === this.categoryId())) {
        this.categoryId.set(null);
      }
    });
  }
}
