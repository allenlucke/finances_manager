import { Component, computed, input } from '@angular/core';
import { MatCardModule } from '@angular/material/card';
import { LoadState } from '../../core/load-state';
import { BudgetPlan } from '../../core/models';
import { money } from '../../core/money';
import { cadenceLabel } from '../../core/targets';
import { counted } from '../../core/words';
import { categoryParts, DonutComponent, DonutPart } from '../../shared/donut';

/**
 * Where a year of the plan goes: a slice for each of the largest targets, the rest together, and what
 * is not planned in a quiet colour of its own. Every figure is the server's (`BudgetPlanService`), and
 * with no plan there is no chart.
 */
@Component({
  selector: 'app-plan-donut',
  imports: [DonutComponent, MatCardModule],
  template: `
    @if (plan().error()) {
      <mat-card>
        <mat-card-header>
          <mat-card-title><h2 class="card-title">Where the plan goes</h2></mat-card-title>
        </mat-card-header>
        <mat-card-content>
          <!-- The card above has the alert. -->
          <p class="state-error-inline">
            The plan could not be loaded, so there is no chart of it.
          </p>
        </mat-card-content>
      </mat-card>
    } @else if (shown(); as s) {
      <mat-card>
        <mat-card-header>
          <mat-card-title><h2 class="card-title">Where the plan goes</h2></mat-card-title>
          <mat-card-subtitle>{{ s.means }}</mat-card-subtitle>
        </mat-card-header>
        <mat-card-content>
          <app-donut
            [parts]="s.parts"
            [whole]="s.whole"
            label="Where a year of the plan goes"
            centre="A year"
            amounts="A year"
            [of]="s.of"
            [total]="s.total"
          >
            <p class="muted">
              @if (s.unplanned) {
                Not planned is what the targets leave over. Leaving some is a choice, not a problem.
              }
              @if (s.funds) {
                A fund counts what each year adds, not what it carried in.
              }
              @if (s.zero) {
                A target of $0.00 is not a slice: {{ s.zero }}.
              }
            </p>
          </app-donut>
        </mat-card-content>
      </mat-card>
    }
  `,
  styles: `
    :host {
      display: block;
    }

    p {
      margin: 12px 0 0;
      font: var(--mat-sys-body-small);
    }
  `,
})
export class PlanDonutComponent {
  readonly plan = input.required<LoadState<BudgetPlan>>();

  protected readonly shown = computed(() => {
    const plan = this.plan().value();
    if (!plan || plan.spending.perYear <= 0) {
      return null;
    }
    const { spending, income, difference } = plan;
    // More planned than comes in cannot be shares of what comes in.
    const ofIncome = difference !== null && difference >= 0 && income.perYear !== null;
    const parts = categoryParts(
      spending.categories
        .filter((c) => c.perYear > 0)
        .map((c) => ({
          categoryId: c.categoryId,
          name: c.name,
          amount: c.perYear,
          position: c.position,
          note: c.carriesForward
            ? 'a fund that builds up'
            : c.cadence === 'yearly'
              ? undefined
              : `${money(c.amount)} ${cadenceLabel(c.cadence)}`,
        })),
    );
    const unplanned: DonutPart[] =
      ofIncome && difference > 0
        ? [
            {
              key: 'unplanned',
              picks: null,
              name: 'Not planned',
              amount: difference,
              tone: 'unplanned',
            },
          ]
        : [];
    const received = income.basis === 'received';
    return {
      parts: [...parts, ...unplanned],
      whole: ofIncome ? income.perYear! : spending.perYear,
      of: !ofIncome ? 'planned spending' : received ? 'what came in' : 'expected income',
      total: !ofIncome ? 'Planned spending' : received ? 'What came in' : 'Expected income',
      means: this.means(plan, ofIncome),
      unplanned: unplanned.length > 0,
      funds: spending.categories.some((c) => c.carriesForward),
      zero: spending.categories
        .filter((c) => c.perYear <= 0)
        .map((c) => c.name)
        .join(', '),
    };
  });

  /** What the whole is, which decides what every share means. */
  private means({ spending, income, difference, monthsOnRecord }: BudgetPlan, ofIncome: boolean) {
    const planned = `the ${money(spending.perYear)} planned for a year`;
    if (!ofIncome) {
      return difference === null
        ? `Shares of ${planned}, because there is no income figure to hold it against.`
        : `Shares of ${planned}, which is ${money(-difference)} more than comes in.`;
    }
    const whole = money(income.perYear);
    if (income.basis === 'targets') {
      return `Shares of ${whole}, a year of the income your targets expect.`;
    }
    return monthsOnRecord === 12
      ? `Shares of ${whole}, which is what came in over the last 12 full months.`
      : `Shares of ${whole}, which is what came in over the ${counted(monthsOnRecord, 'full month')} on record, as a yearly rate.`;
  }
}
