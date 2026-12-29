import { Component, computed, input, signal } from '@angular/core';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatSelectModule } from '@angular/material/select';
import { MatTableModule } from '@angular/material/table';
import { LoadState } from '../../core/load-state';
import { SpendRow, Target } from '../../core/models';
import { firstOfThisMonth, money, monthLabel, shortDate, sumMoney, today } from '../../core/money';
import { cadenceLabel, upcomingTarget } from '../../core/targets';
import { counted } from '../../core/words';
import { ColumnChartComponent, ColumnMonth, ColumnSeries } from '../../shared/column-chart';
import { categoryMonth, CategoryMonth, monthsOn } from './budget-groups';

/**
 * One category of the household's, a month at a time, against the target that was in effect in each.
 *
 * <p>A yearly target is never held against a month, so its months have a chart of their own: the year
 * so far against what there was for the year. The table under them has every figure drawn.
 */
@Component({
  selector: 'app-budget-category',
  imports: [ColumnChartComponent, MatFormFieldModule, MatSelectModule, MatTableModule],
  templateUrl: './budget-category.html',
  styleUrl: './budget-category.scss',
})
export class BudgetCategoryComponent {
  readonly spend = input.required<LoadState<SpendRow[]>>();
  readonly targets = input.required<Target[]>();
  readonly household = input.required<number | null>();

  protected readonly money = money;
  protected readonly monthLabel = monthLabel;
  protected readonly columns = ['month', 'spent', 'target', 'against', 'left'];
  private readonly thisMonth = firstOfThisMonth();

  private readonly rows = computed(() =>
    (this.spend().value() ?? []).filter(
      (row) => row.ledgerEntityId === this.household() && row.categoryKind === 'expense',
    ),
  );
  /** Those with money or a target in the months on record, by name. */
  protected readonly choices = computed(() =>
    [...new Map(this.rows().map((row) => [row.categoryId, row.categoryName]))]
      .map(([id, name]) => ({ id, name }))
      .sort((a, b) => a.name.localeCompare(b.name)),
  );
  protected readonly picked = signal<number | null>(null);
  protected readonly name = computed(
    () => this.choices().find((choice) => choice.id === this.picked())?.name ?? null,
  );

  /** Newest first, a month nothing happened in included. */
  protected readonly months = computed<CategoryMonth[]>(() => {
    const own = new Map(
      this.rows()
        .filter((row) => row.categoryId === this.picked())
        .map((row) => [row.month, row]),
    );
    return monthsOn(this.rows(), this.thisMonth).map((month) =>
      categoryMonth(own.get(month), month, this.thisMonth),
    );
  });

  protected readonly monthSeries: ColumnSeries[] = [{ name: 'Spent in the month', tone: 'out' }];
  protected readonly yearSeries: ColumnSeries[] = [
    { name: 'Spent in the year so far', tone: 'out' },
  ];

  /** The months no yearly target governs, oldest first. Empty when there is nothing in them. */
  protected readonly byMonth = computed<ColumnMonth[]>(() => {
    const its = this.months().filter((m) => !m.yearly);
    return its.some((m) => m.spent !== 0 || m.target !== null)
      ? [...its].reverse().map((m) => ({
          month: m.month,
          values: [m.spent],
          mark: m.target,
          hollow: m.target === null,
          partial: m.underWay,
        }))
      : [];
  });
  protected readonly byYear = computed<ColumnMonth[]>(() =>
    this.months()
      .filter((m) => m.yearly)
      .reverse()
      .map((m) => ({
        month: m.month,
        values: [m.against ?? 0],
        mark: m.had,
        partial: m.underWay,
      })),
  );
  protected readonly isFund = computed(() => this.months().some((m) => m.carriedIn !== null));

  /** What the finished months came to, and how many kept to a monthly target. */
  protected readonly said = computed(() => {
    const done = this.months().filter((m) => !m.underWay);
    if (!done.length) {
      return null;
    }
    const judged = done.filter((m) => m.target !== null && !m.yearly);
    const kept = judged.filter((m) => (m.left ?? 0) >= 0).length;
    const mean = sumMoney(done.map((m) => m.spent)) / done.length;
    return {
      kept: judged.length
        ? `Within its monthly target in ${kept} of ${counted(judged.length, 'finished month')}.`
        : null,
      average: `It came to ${money(mean)} in an average finished month.`,
    };
  });

  /** Which months have no target to compare with, and whether one is coming. */
  protected readonly since = computed(() => {
    const months = this.months();
    const first = months.filter((m) => m.target !== null).at(-1);
    if (first && months.every((m) => m.target !== null)) {
      return null;
    }
    if (first) {
      return `There is a target to compare with from ${monthLabel(first.month)}. A month without one is an outline.`;
    }
    const next = upcomingTarget(this.targets(), this.picked()!, this.household()!, today());
    return `It had no target in any of these months, so there is nothing to compare them with. ${
      next
        ? `Its target of ${money(next.amount)} ${cadenceLabel(next.cadence, next.carries)} starts on ${shortDate(next.from)}.`
        : 'Set one in the budget above and it is drawn here as a line.'
    }`;
  });
}
