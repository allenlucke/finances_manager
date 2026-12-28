import { NgTemplateOutlet } from '@angular/common';
import { Component, computed, inject, input, output, signal } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { MatSelectModule } from '@angular/material/select';
import { ApiClient } from '../../core/api';
import { booksLabel } from '../../core/books';
import { LoadState } from '../../core/load-state';
import {
  firstOfNextMonth,
  money,
  monthLabel,
  shortDate,
  sumMoney,
  today,
  typedAmount,
} from '../../core/money';
import { LedgerEntity, ProposedTarget, TargetProposal } from '../../core/models';
import { cadenceLabel, ChosenCadence, YEARLY_MEANS } from '../../core/targets';
import { counted } from '../../core/words';

/** What a save did. */
export interface StartedBudget {
  count: number;
  from: string;
}

/** After this day of the month, the budget starts with the next one unless somebody says otherwise. */
const LATE_IN_THE_MONTH = 20;

/**
 * A first budget from what was actually spent. The server works out an average per category; here it
 * is shown beside the months it came from, in a box that can be changed. Nothing is saved before the
 * button at the bottom, and then all of it is or none is.
 *
 * <p>Something bought now and then starts by the year. The two amounts are the same money and both
 * come from the server; switching a box nobody has typed in switches which of them it holds.
 *
 * <p>A category that already has a target starts blank, so saving never replaces one by accident.
 *
 * <p>It starts today or on the 1st of next month. A target that starts on that same day and has not
 * begun is replaced; one that starts later is in the way, and its row says so.
 */
@Component({
  selector: 'app-start-budget',
  imports: [
    NgTemplateOutlet,
    MatButtonModule,
    MatCardModule,
    MatFormFieldModule,
    MatIconModule,
    MatProgressBarModule,
    MatSelectModule,
  ],
  templateUrl: './start-budget.html',
  styleUrl: './start-budget.scss',
})
export class StartBudgetComponent {
  private readonly api = inject(ApiClient);

  readonly entities = input.required<LoadState<LedgerEntity[]>>();
  /** Closed until asked for, where there is a budget already. */
  readonly folded = input(false);
  readonly saved = output<StartedBudget>();

  protected readonly proposal = new LoadState<TargetProposal>('Could not work out your averages.');
  protected readonly open = signal(false);
  protected readonly months = signal(3);
  protected readonly entityId = signal<number | null>(null);
  /** The two days it can start on, read when it is opened. */
  protected readonly starts = signal({ now: today(), next: firstOfNextMonth() });
  protected readonly from = signal(today());
  /** What is in each box, by category. Strings all the way: no amount is rounded here. */
  protected readonly amounts = signal<Record<number, string | undefined>>({});
  /** What each box is an amount for, by category. */
  protected readonly cadences = signal<Record<number, ChosenCadence | undefined>>({});
  /** Whether the categories with nothing to say are unfolded. */
  protected readonly showRest = signal(false);
  protected readonly saving = signal(false);
  protected readonly saveError = signal<string | null>(null);

  protected readonly spans = [3, 6, 12];
  protected readonly money = money;
  protected readonly counted = counted;
  protected readonly booksLabel = booksLabel;
  protected readonly shortDate = shortDate;
  protected readonly monthLabel = monthLabel;
  protected readonly yearlyMeans = YEARLY_MEANS;

  /** Spent on in these books in those months, or with a target there already. */
  protected readonly listed = computed(() =>
    (this.proposal.value()?.categories ?? []).filter((c) => this.hasSomethingToSay(c)),
  );
  /** The rest: every other category, most of them only ever used in another set of books. */
  protected readonly rest = computed(() =>
    (this.proposal.value()?.categories ?? []).filter((c) => !this.hasSomethingToSay(c)),
  );
  protected readonly anyYearly = computed(() =>
    [...this.listed(), ...(this.showRest() ? this.rest() : [])].some(
      (c) => this.per(c) === 'yearly',
    ),
  );
  private readonly filled = computed(() =>
    (this.proposal.value()?.categories ?? [])
      .map((c) => ({ category: c, typed: (this.amounts()[c.categoryId] ?? '').trim() }))
      .filter((row) => row.typed !== '')
      .map((row) => ({ category: row.category, amount: typedAmount(row.typed) })),
  );
  protected readonly problem = computed(() => {
    const wrong = this.filled().find((row) => row.amount === null);
    return wrong
      ? `${wrong.category.name} needs an amount in dollars and cents, like 250 or 250.00.`
      : null;
  });
  protected readonly count = computed(() => this.filled().length);
  /** "2 monthly targets, $383.70 a month in all, and 1 yearly target, $4,800.00 a year". */
  protected readonly totals = computed(() =>
    (['monthly', 'yearly'] as const)
      .map((cadence) => ({
        cadence,
        rows: this.filled().filter((row) => this.per(row.category) === cadence),
      }))
      .filter(({ rows }) => rows.length > 0)
      .map(
        ({ cadence, rows }) =>
          `${counted(rows.length, `${cadence} target`)}, ` +
          `${money(sumMoney(rows.map((row) => Number(row.amount))))} ${cadenceLabel(cadence)} in all`,
      )
      .join(', and '),
  );

  protected begin(): void {
    const now = new Date();
    this.starts.set({ now: today(now), next: firstOfNextMonth(now) });
    this.from.set(now.getDate() > LATE_IN_THE_MONTH ? this.starts().next : this.starts().now);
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

  protected per(category: ProposedTarget): ChosenCadence {
    return this.cadences()[category.categoryId] ?? category.proposedCadence;
  }

  protected setPer(category: ProposedTarget, value: string): void {
    const next: ChosenCadence = value === 'yearly' ? 'yearly' : 'monthly';
    // The same money either way, until somebody has typed an amount of their own.
    const untouched = proposedFor(category, this.per(category));
    if (untouched !== null && this.amounts()[category.categoryId] === untouched) {
      this.setAmount(category, proposedFor(category, next)!);
    }
    this.cadences.update((cadences) => ({ ...cadences, [category.categoryId]: next }));
  }

  /** The month and the year side by side, so it is plain that they are the same money. */
  protected averageOf(category: ProposedTarget): string {
    const average = `Average ${money(category.average)}`;
    return category.proposed === null
      ? `${average}.`
      : `${average} a month, which is ${money(category.proposedYearly)} a year.`;
  }

  /** "Oct $410.20", for each month there is a record of. */
  protected monthsOf(category: ProposedTarget): string[] {
    return (this.proposal.value()?.window ?? []).flatMap((m, i) =>
      m.onRecord ? [`${monthLabel(m.month).slice(0, 3)} ${money(category.amounts[i])}`] : [],
    );
  }

  /** The target it has, and what an amount here would do to it. */
  protected current(category: ProposedTarget): string | null {
    if (category.currentTarget === null || category.currentFrom === null) {
      return null;
    }
    const begins = category.currentFrom;
    const { now, next } = this.starts();
    const target = `${money(category.currentTarget)} ${cadenceLabel(category.currentCadence ?? 'monthly', category.currentBuildsUp)}`;
    const goesOn = !category.currentBuildsUp
      ? ''
      : this.per(category) === 'yearly'
        ? ' It goes on building up.'
        : ' By the month it stops building up.';
    if (begins <= now) {
      return `Its target is ${target} already. An amount here replaces it from ${shortDate(this.from())}.${goesOn}`;
    }
    const later = `Its target is ${target} from ${shortDate(begins)}.`;
    if (begins <= this.from()) {
      return `${later} An amount here replaces it.${goesOn}`;
    }
    return begins === next
      ? `${later} To change it here, start on that day.`
      : `${later} To change it, use its row in Categories.`;
  }

  protected save(): void {
    const proposal = this.proposal.value();
    if (!proposal || this.problem() || this.count() === 0 || this.saving()) {
      return;
    }
    const from = this.from();
    this.saving.set(true);
    this.saveError.set(null);
    this.api
      .setTargets(
        this.filled().map((row) => ({
          categoryId: row.category.categoryId,
          ledgerEntityId: proposal.ledgerEntityId,
          amount: row.amount!, // `problem` has refused the ones that are not amounts.
          cadence: this.per(row.category),
          effectiveFrom: from,
        })),
      )
      .subscribe({
        next: (targets) => {
          this.saving.set(false);
          this.close();
          this.saved.emit({ count: targets.length, from });
        },
        error: (error: { error?: { detail?: string | null } | null }) => {
          this.saving.set(false);
          const why = error?.error?.detail || 'Could not save the budget.';
          this.saveError.set(/nothing was saved/i.test(why) ? why : `${why} Nothing was saved.`);
        },
      });
  }

  private hasSomethingToSay(category: ProposedTarget): boolean {
    return category.average !== null || category.currentTarget !== null;
  }

  private load(): void {
    this.saveError.set(null);
    this.amounts.set({});
    this.cadences.set({});
    this.showRest.set(false);
    // Another span's figures must not sit under this one's name while it loads.
    this.proposal.value.set(null);
    this.proposal.run(this.api.targetProposal(this.months(), this.entityId()), (proposal) => {
      this.entityId.set(proposal.ledgerEntityId);
      this.amounts.set(
        Object.fromEntries(
          proposal.categories
            .filter((c) => c.proposed !== null && c.currentTarget === null)
            .map((c) => [c.categoryId, proposedFor(c, c.proposedCadence)!]),
        ),
      );
    });
  }
}

/** What the server proposes for a month or a year, as it goes in the box. */
function proposedFor(category: ProposedTarget, cadence: ChosenCadence): string | null {
  const amount = cadence === 'yearly' ? category.proposedYearly : category.proposed;
  return amount?.toFixed(2) ?? null;
}
