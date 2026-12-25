import { Component, computed, inject, input, output, signal } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { MatSelectModule } from '@angular/material/select';
import { ApiClient } from '../../core/api';
import { booksLabel } from '../../core/books';
import { LoadState } from '../../core/load-state';
import { money, monthLabel, sumMoney } from '../../core/money';
import { LedgerEntity, ProposedTarget, TargetProposal } from '../../core/models';
import { counted } from '../../core/words';

const AMOUNT = /^\d+(\.\d{1,2})?$/;
const CADENCE: Record<string, string> = {
  weekly: 'a week',
  monthly: 'a month',
  quarterly: 'a quarter',
  yearly: 'a year',
};

/**
 * A first budget from what was actually spent. The server works out an average per category; here it
 * is shown beside the months it came from, in a box that can be changed. Nothing is saved before the
 * button at the bottom, and then all of it is or none is.
 *
 * <p>A category that already has a target starts blank, so saving never replaces one by accident.
 */
@Component({
  selector: 'app-start-budget',
  imports: [
    MatButtonModule,
    MatCardModule,
    MatFormFieldModule,
    MatProgressBarModule,
    MatSelectModule,
  ],
  templateUrl: './start-budget.html',
  styleUrl: './start-budget.scss',
})
export class StartBudgetComponent {
  private readonly api = inject(ApiClient);

  readonly entities = input.required<LoadState<LedgerEntity[]>>();
  /** How many targets were saved. */
  readonly saved = output<number>();

  protected readonly proposal = new LoadState<TargetProposal>('Could not work out your averages.');
  protected readonly open = signal(false);
  protected readonly months = signal(3);
  protected readonly entityId = signal<number | null>(null);
  /** What is in each box, by category. Strings all the way: no amount is rounded here. */
  protected readonly amounts = signal<Record<number, string | undefined>>({});
  protected readonly saving = signal(false);
  protected readonly saveError = signal<string | null>(null);

  protected readonly spans = [3, 6, 12];
  protected readonly money = money;
  protected readonly counted = counted;
  protected readonly booksLabel = booksLabel;

  protected readonly spent = computed(() =>
    (this.proposal.value()?.categories ?? []).filter((c) => c.average !== null),
  );
  protected readonly unspent = computed(() =>
    (this.proposal.value()?.categories ?? []).filter((c) => c.average === null),
  );
  private readonly filled = computed(() =>
    (this.proposal.value()?.categories ?? [])
      .map((c) => ({ category: c, amount: (this.amounts()[c.categoryId] ?? '').trim() }))
      .filter((row) => row.amount !== ''),
  );
  protected readonly problem = computed(() => {
    const wrong = this.filled().find((row) => !AMOUNT.test(row.amount));
    return wrong
      ? `${wrong.category.name} needs an amount in dollars and cents, like 250 or 250.00.`
      : null;
  });
  protected readonly count = computed(() => this.filled().length);
  protected readonly total = computed(() =>
    sumMoney(this.filled().map((row) => Number(row.amount))),
  );

  protected begin(): void {
    this.open.set(true);
    this.load();
  }

  protected close(): void {
    this.open.set(false);
    this.proposal.clear();
    this.saveError.set(null);
  }

  protected setMonths(months: number): void {
    this.months.set(months);
    this.load();
  }

  protected setEntity(id: number): void {
    this.entityId.set(id);
    this.load();
  }

  protected setAmount(category: ProposedTarget, amount: string): void {
    this.amounts.update((amounts) => ({ ...amounts, [category.categoryId]: amount }));
  }

  /** "Oct $410.20", for each month there is a record of. */
  protected monthsOf(category: ProposedTarget): string[] {
    return (this.proposal.value()?.window ?? []).flatMap((m, i) =>
      m.onRecord ? [`${monthLabel(m.month).slice(0, 3)} ${money(category.amounts[i])}`] : [],
    );
  }

  protected current(category: ProposedTarget): string | null {
    return category.currentTarget === null
      ? null
      : `${money(category.currentTarget)} ${CADENCE[category.currentCadence ?? 'monthly']}`;
  }

  protected save(): void {
    const proposal = this.proposal.value();
    if (!proposal || this.problem() || this.count() === 0 || this.saving()) {
      return;
    }
    this.saving.set(true);
    this.saveError.set(null);
    this.api
      .setTargets(
        this.filled().map((row) => ({
          categoryId: row.category.categoryId,
          ledgerEntityId: proposal.ledgerEntityId,
          amount: row.amount,
        })),
      )
      .subscribe({
        next: (targets) => {
          this.saving.set(false);
          this.close();
          this.saved.emit(targets.length);
        },
        error: (error: { error?: { detail?: string | null } | null }) => {
          this.saving.set(false);
          const why = error?.error?.detail || 'Could not save the budget.';
          this.saveError.set(/nothing was saved/i.test(why) ? why : `${why} Nothing was saved.`);
        },
      });
  }

  private load(): void {
    this.saveError.set(null);
    this.amounts.set({});
    // Another span's figures must not sit under this one's name while it loads.
    this.proposal.value.set(null);
    this.proposal.run(this.api.targetProposal(this.months(), this.entityId()), (proposal) => {
      this.entityId.set(proposal.ledgerEntityId);
      this.amounts.set(
        Object.fromEntries(
          proposal.categories
            .filter((c) => c.proposed !== null && c.currentTarget === null)
            .map((c) => [c.categoryId, c.proposed!.toFixed(2)]),
        ),
      );
    });
  }
}
