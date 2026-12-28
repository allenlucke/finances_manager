import { Component, computed, input, output, signal } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatIconModule } from '@angular/material/icon';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { LoadState } from '../../core/load-state';
import { BudgetPlan } from '../../core/models';
import { money, shortDate } from '../../core/money';
import { counted } from '../../core/words';

/**
 * Whether the household's targets add up: a year of them against a year's income, and what was spent
 * with no target at all. Every figure and sentence is the server's (`BudgetPlanService`).
 */
@Component({
  selector: 'app-budget-plan',
  imports: [MatButtonModule, MatCardModule, MatIconModule, MatProgressBarModule],
  templateUrl: './budget-plan.html',
  styleUrl: './budget-plan.scss',
})
export class BudgetPlanComponent {
  readonly plan = input.required<LoadState<BudgetPlan>>();
  /** The day somebody asked for, or null for the one the server chooses. */
  readonly day = input<string | null>(null);
  readonly dayChange = output<string | null>();

  /** Whether the categories with no target are unfolded. */
  protected readonly showRest = signal(false);
  protected readonly money = money;
  protected readonly counted = counted;
  protected readonly shortDate = shortDate;

  /** What the income figure is, so what came in is never read as what somebody expects. */
  protected readonly incomeLabel = computed(() => {
    const plan = this.plan().value();
    if (plan?.income.basis !== 'received') {
      return 'Expected income';
    }
    return plan.monthsOnRecord === 12 ? 'What came in' : 'What came in, as a yearly rate';
  });
}
