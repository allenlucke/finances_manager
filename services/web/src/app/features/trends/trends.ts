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
import { ScreenContext } from '../../core/screen-context';

/** One month's pair of bars: where they sit and how tall they are, in the chart's own units. */
interface Bars {
  month: string;
  label: string;
  x: number;
  income: string;
  spending: string;
  incomeTitle: string;
  spendingTitle: string;
  complete: boolean;
}

const SLOT = 44;
const BAR = 16;
const GAP = 2;
// Room for the line at the top and no more: its figure sits outside the drawing, which scrolls.
const TOP = 2;
const BASE = 122;

/**
 * Money over time: what came in, what went out and what was kept, a month at a time.
 *
 * <p>The sentence at the top is the server's. The chart and the table under it show the same
 * figures; the table is the one to check by hand, and it is why the chart carries no numbers.
 * The month under way is drawn fainter and marked "so far": three weeks of a month is not a cheap
 * month. Opens on the household's own books, because a business's spending is not the family's.
 */
@Component({
  selector: 'app-trends',
  imports: [
    FormsModule,
    RouterLink,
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
  protected readonly chartHeight = BASE + 20;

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
  protected readonly chartWidth = computed(() => this.recorded().length * SLOT);
  protected readonly peak = computed(() =>
    Math.max(0, ...this.recorded().flatMap((m) => [m.income, m.spending])),
  );

  protected readonly bars = computed<Bars[]>(() => {
    const months = this.recorded();
    const peak = this.peak();
    // Past a year or so, names for every month collide and say nothing about which year. Then it is
    // one name a quarter, with the year in place of January, and the newest month.
    const long = months.length > 13;
    return months.map((m, i) => {
      const x = i * SLOT + (SLOT - 2 * BAR - GAP) / 2;
      const name = monthLabel(m.month);
      const soFar = m.complete ? '' : ' so far';
      return {
        month: m.month,
        label: long ? sparseLabel(m.month, name, i === months.length - 1) : name.slice(0, 3),
        x: i * SLOT + SLOT / 2,
        income: bar(x, m.income, peak),
        spending: bar(x + BAR + GAP, m.spending, peak),
        incomeTitle: `${name}: ${money(m.income)} came in${soFar}`,
        spendingTitle: `${name}: ${money(m.spending)} went out${soFar}`,
        complete: m.complete,
      };
    });
  });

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

  protected axisLabel(): string {
    return money(this.peak()).replace(/\.\d\d$/, '');
  }

  protected readonly top = TOP;
  protected readonly base = BASE;

  private reload(): void {
    this.report.run(this.api.overTime(this.span(), this.entityId()), (report) => {
      // A category that the new window or set of books does not have is no longer a choice.
      if (!report.categories.some((c) => c.categoryId === this.categoryId())) {
        this.categoryId.set(null);
      }
    });
  }
}

function sparseLabel(iso: string, name: string, newest: boolean): string {
  const month = Number(iso.slice(5, 7));
  if (month === 1) return iso.slice(0, 4);
  return newest || month % 3 === 1 ? name.slice(0, 3) : '';
}

/** A bar growing from the baseline: square at the bottom, 4px rounded at the top. */
function bar(x: number, value: number, peak: number): string {
  const height = peak <= 0 || value <= 0 ? 0 : Math.max(1, ((BASE - TOP) * value) / peak);
  if (height === 0) return '';
  const r = Math.min(4, height);
  const y = BASE - height;
  const right = x + BAR;
  return `M${x},${BASE}V${y + r}Q${x},${y} ${x + r},${y}H${right - r}Q${right},${y} ${right},${y + r}V${BASE}Z`;
}
