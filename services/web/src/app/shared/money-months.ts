import { Component, computed, input } from '@angular/core';
import { MatTableModule } from '@angular/material/table';
import { money, monthLabel } from '../core/money';
import { MonthOverTime } from '../core/models';
import { ColumnChartComponent, ColumnMonth, ColumnSeries } from './column-chart';

/** The last row of the table: what it is, and its three figures. Null is a dash, never $0.00. */
export interface MonthsFoot {
  name: string;
  income: number | null;
  spending: number | null;
  kept: number | null;
}

/** Months of a table that is read beside its drawing. More than these are folded under it. */
const BESIDE = 13;

/**
 * What came in, went out and was kept, a month at a time: drawn, and the same figures in a table.
 *
 * <p>The month under way is fainter in both and says "so far": three weeks of a month is not a cheap
 * month. Green is what was kept, below the line in a month that spent more than came in.
 */
@Component({
  selector: 'app-money-months',
  imports: [ColumnChartComponent, MatTableModule],
  templateUrl: './money-months.html',
  styleUrl: './money-months.scss',
})
export class MoneyMonthsComponent {
  /** Oldest first, and only months on record: one before the first row is unknown, not $0.00. */
  readonly months = input.required<MonthOverTime[]>();
  readonly label = input.required<string>();
  readonly foot = input.required<MonthsFoot>();

  protected readonly money = money;
  protected readonly monthLabel = monthLabel;
  protected readonly columns = ['month', 'income', 'spending', 'kept'];
  protected readonly series: ColumnSeries[] = [
    { name: 'Came in', tone: 'in' },
    { name: 'Spent', tone: 'out' },
    { name: 'Kept', tone: 'kept' },
  ];

  /** Newest first: the month under way is the one being looked at. */
  protected readonly newestFirst = computed(() => [...this.months()].reverse());
  protected readonly few = computed(() => this.months().length <= BESIDE);
  /** A chart of nothing but zeros is an empty box. */
  protected readonly anyMoney = computed(() =>
    this.months().some((m) => m.income !== 0 || m.spending !== 0),
  );
  protected readonly bars = computed<ColumnMonth[]>(() =>
    this.months().map((m) => ({
      month: m.month,
      values: [m.income, m.spending, m.kept],
      partial: !m.complete,
    })),
  );
}
