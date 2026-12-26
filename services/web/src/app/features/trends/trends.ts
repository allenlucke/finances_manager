import { Component, computed, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { MatCardModule } from '@angular/material/card';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatSelectModule } from '@angular/material/select';
import { MatTableModule } from '@angular/material/table';
import { MatTooltipModule } from '@angular/material/tooltip';
import { RouterLink } from '@angular/router';
import { ApiClient } from '../../core/api';
import { allBooksLabel, booksLabel } from '../../core/books';
import { counted } from '../../core/words';
import { LoadState, RELOAD } from '../../core/load-state';
import { money, monthLabel } from '../../core/money';
import { LedgerEntity, OverTime } from '../../core/models';
import { ColumnChartComponent, ColumnMonth, ColumnSeries } from '../../shared/column-chart';
import { ScreenContext } from '../../core/screen-context';

/**
 * Money over time: what came in, what went out and what was kept, a month at a time.
 *
 * <p>The sentence at the top is the server's. The chart and the table under it show the same
 * figures; the table is the one to check by hand.
 * The month under way is drawn fainter and marked "so far": three weeks of a month is not a cheap
 * month. Opens on the household's own books, because a business's spending is not the family's.
 */
@Component({
  selector: 'app-trends',
  imports: [
    FormsModule,
    RouterLink,
    ColumnChartComponent,
    MatCardModule,
    MatTableModule,
    MatFormFieldModule,
    MatSelectModule,
    MatIconModule,
    MatTooltipModule,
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
  protected readonly monthLabel = monthLabel;
  protected readonly columns = ['month', 'income', 'spending', 'kept'];
  protected readonly categoryColumns = ['month', 'amount'];

  /**
   * The months there are records for, oldest first. A month before the first row is one nobody
   * knows about; drawn as $0.00 it read as a month nothing was earned or spent.
   */
  private readonly recorded = computed(() =>
    (this.report.value()?.months ?? []).filter((m) => m.onRecord),
  );
  /** Newest month first in the tables: the one under way is the one being looked at. */
  protected readonly months = computed(() => [...this.recorded()].reverse());
  /** What was left out and why, or null when the whole window is on record. */
  protected readonly unrecorded = computed(() => {
    const recorded = this.recorded();
    const missing = (this.report.value()?.months.length ?? 0) - recorded.length;
    if (missing === 0 || recorded.length === 0) return null;
    return `Nothing is on record before ${monthLabel(recorded[0].month)}, so ${missing === 1 ? 'the month' : `the ${missing} months`} before it ${missing === 1 ? 'is' : 'are'} not shown.`;
  });
  /** A chart of nothing but zeros is an empty box. */
  protected readonly anyMoney = computed(() =>
    this.recorded().some((m) => m.income !== 0 || m.spending !== 0),
  );

  /** Green is what was kept, below the line in a month that spent more than came in. */
  protected readonly series: ColumnSeries[] = [
    { name: 'Came in', tone: 'in' },
    { name: 'Went out', tone: 'out' },
    { name: 'Kept', tone: 'kept' },
  ];
  protected readonly bars = computed<ColumnMonth[]>(() =>
    this.recorded().map((m) => ({
      month: m.month,
      values: [m.income, m.spending, m.kept],
      partial: !m.complete,
    })),
  );

  protected readonly category = computed(
    () => this.report.value()?.categories.find((c) => c.categoryId === this.categoryId()) ?? null,
  );
  /** The chosen category month by month, newest first, with its average over full months. */
  protected readonly categoryRows = computed(() => {
    const months = this.report.value()?.months ?? [];
    const series = this.category();
    if (!series) return [];
    // The amounts line up with every month of the window, so they are paired before any is dropped.
    return months
      .map((m, i) => ({ ...m, amount: series.amounts[i] ?? 0 }))
      .filter((m) => m.onRecord)
      .reverse();
  });
  protected readonly categorySeries = computed<ColumnSeries[]>(() =>
    this.category()?.kind === 'income'
      ? [{ name: 'Received', tone: 'in' }]
      : [{ name: 'Spent', tone: 'out' }],
  );
  protected readonly categoryBars = computed<ColumnMonth[]>(() =>
    [...this.categoryRows()]
      .reverse()
      .map((m) => ({ month: m.month, values: [m.amount], partial: !m.complete })),
  );
  protected readonly categoryAverage = computed(() => {
    const full = this.categoryRows().filter((r) => r.complete);
    return full.length === 0 ? null : full.reduce((sum, r) => sum + r.amount, 0) / full.length;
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
