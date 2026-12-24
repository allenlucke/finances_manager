import { Component, computed, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatCheckboxModule } from '@angular/material/checkbox';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatInputModule } from '@angular/material/input';
import { MatSelectModule } from '@angular/material/select';
import { MatTableModule } from '@angular/material/table';
import { RouterLink } from '@angular/router';
import { ApiClient } from '../../core/api';
import { LoadState } from '../../core/load-state';
import { money, monthLabel, shortDate } from '../../core/money';
import { Category, GivingReport } from '../../core/models';

/**
 * A giving plan (D-25): a share of chosen money in, month by month, against what was given. The
 * owner calls it tithing, so the screen says tithing and the code keeps the name giving.
 *
 * <p>The standing is one sentence the server wrote, shown first. The table under it is the same
 * arithmetic a month at a time, so the sentence can be checked by hand.
 */
@Component({
  selector: 'app-giving',
  imports: [
    RouterLink,
    FormsModule,
    MatCardModule,
    MatCheckboxModule,
    MatTableModule,
    MatFormFieldModule,
    MatInputModule,
    MatSelectModule,
    MatButtonModule,
  ],
  templateUrl: './giving.html',
  styleUrl: './giving.scss',
})
export class GivingComponent {
  private readonly api = inject(ApiClient);

  protected readonly report = new LoadState<GivingReport>('Could not load the tithing plan.');
  protected readonly categories = new LoadState<Category[]>('Could not load categories.');
  protected readonly money = money;
  protected readonly monthLabel = monthLabel;
  protected readonly shortDate = shortDate;
  /** The gain has a column only when the plan counts it: a column of zeros reads as a finding. */
  protected readonly columns = computed(() =>
    this.countsWithdrawals()
      ? ['month', 'income', 'gain', 'due', 'given']
      : ['month', 'income', 'due', 'given'],
  );
  protected readonly withdrawalColumns = ['date', 'account', 'amount', 'counted', 'how'];

  protected readonly percent = signal('10');
  protected readonly startsOn = signal('');
  protected readonly givingCategoryId = signal<number | null>(null);
  protected readonly incomeCategoryIds = signal<number[]>([]);
  protected readonly countWithdrawals = signal(false);
  protected readonly saving = signal(false);
  /** The server's own reason for refusing a plan, or a sentence when it gave none. */
  protected readonly saveError = signal<string | null>(null);

  protected readonly expenseCategories = computed(() =>
    (this.categories.value() ?? []).filter((c) => c.kind === 'expense'),
  );
  /** Newest month first: the one under way is the one being looked at. */
  protected readonly months = computed(() => [...(this.report.value()?.months ?? [])].reverse());
  /** What the saved plan does, not what the checkbox on the form says at the moment. */
  protected readonly countsWithdrawals = computed(
    () => this.report.value()?.plan?.countWithdrawals ?? false,
  );
  protected readonly withdrawals = computed(() =>
    [...(this.report.value()?.withdrawals ?? [])].reverse(),
  );
  protected readonly canSave = computed(
    () =>
      /^\d{1,3}(\.\d{1,2})?$/.test(this.percent().trim()) &&
      /^\d{4}-\d{2}-\d{2}$/.test(this.startsOn()) &&
      this.givingCategoryId() !== null &&
      this.incomeCategoryIds().length > 0 &&
      !this.saving(),
  );

  constructor() {
    this.categories.run(this.api.categories());
    this.report.run(this.api.giving(), (report) => this.fill(report));
  }

  protected save(): void {
    const givingCategoryId = this.givingCategoryId();
    if (!this.canSave() || givingCategoryId === null) {
      return;
    }
    this.saving.set(true);
    this.saveError.set(null);
    this.api
      .saveGivingPlan({
        percent: this.percent().trim(),
        startsOn: this.startsOn(),
        givingCategoryId,
        incomeCategoryIds: this.incomeCategoryIds(),
        countWithdrawals: this.countWithdrawals(),
      })
      .subscribe({
        next: (report) => {
          this.saving.set(false);
          this.report.value.set(report);
          this.fill(report);
        },
        error: (error: { error?: { detail?: string | null } | null }) => {
          this.saving.set(false);
          this.saveError.set(error?.error?.detail || 'Could not save the tithing plan.');
        },
      });
  }

  protected remove(): void {
    this.saving.set(true);
    this.saveError.set(null);
    this.api.removeGivingPlan().subscribe({
      next: () => {
        this.saving.set(false);
        this.report.run(this.api.giving());
      },
      error: () => {
        this.saving.set(false);
        this.saveError.set('Could not remove the tithing plan.');
      },
    });
  }

  private fill(report: GivingReport): void {
    const plan = report.plan;
    if (!plan) {
      return;
    }
    this.percent.set(String(plan.percent));
    this.startsOn.set(plan.startsOn);
    this.givingCategoryId.set(plan.givingCategory.id);
    this.incomeCategoryIds.set(plan.incomeCategories.map((c) => c.id));
    this.countWithdrawals.set(plan.countWithdrawals);
  }
}
