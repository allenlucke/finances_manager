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
import { counted } from '../../core/words';
import { LoadState } from '../../core/load-state';
import {
  firstOfThisMonth,
  isoDate,
  money,
  monthLabel,
  shortDate,
  sumMoney,
  today,
} from '../../core/money';
import { Category, GivingReport, OverTime } from '../../core/models';
import { AskFirst } from '../../shared/ask-first';
import { ColumnChartComponent, ColumnMonth, ColumnSeries } from '../../shared/column-chart';

/** The name offered when nothing in the list is where tithes go. */
const TITHING = 'Tithing';

/** A category the form leaves out on purpose. It keeps the name, so a missing list cannot blank it. */
interface FormException {
  categoryId: number;
  name: string;
  reason: string;
}

/** "Paycheck", "Paycheck and Bonus", "Paycheck, Bonus and Interest". */
function listed(names: string[]): string {
  return names.length < 2
    ? names.join('')
    : `${names.slice(0, -1).join(', ')} and ${names[names.length - 1]}`;
}

/**
 * A giving plan (D-25): a share of chosen money in, month by month, against what was given. The
 * owner calls it tithing, so the screen says tithing and the code keeps the name giving.
 *
 * <p>It opens on three figures to the end of last month, the first less the second being the third.
 * The server's own sentence is under them and counts the month under way too. The table is the same
 * arithmetic a month at a time, so either can be checked by hand.
 *
 * <p>The plan is three questions, each with an example: what share, which money coming in counts, and
 * where the payments are filed. Before anything is saved the answers are read back as one sentence.
 */
@Component({
  selector: 'app-giving',
  imports: [
    RouterLink,
    ColumnChartComponent,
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
  private readonly askFirst = inject(AskFirst);

  protected readonly report = new LoadState<GivingReport>('Could not load the tithing plan.');
  protected readonly categories = new LoadState<Category[]>('Could not load categories.');
  /** Only so each category can be recognised by what came in under it. The plan works without it. */
  protected readonly past = new LoadState<OverTime>(
    'Could not load what came in under each category.',
  );
  protected readonly money = money;
  protected readonly counted = counted;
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
  /** The first of next month, until it is changed: a tithe is worked out a month at a time. */
  protected readonly startsOn = signal(firstOfNextMonth());
  protected readonly givingCategoryId = signal<number | null>(null);
  protected readonly incomeCategoryIds = signal<number[]>([]);
  protected readonly countWithdrawals = signal(false);
  protected readonly exceptions = signal<FormException[]>([]);
  /** The exception being typed. It is in the plan only once it is added. */
  protected readonly newExceptionId = signal<number | null>(null);
  protected readonly newReason = signal('');
  protected readonly saving = signal(false);
  /** The server's own reason for refusing a plan, or a sentence when it gave none. */
  protected readonly saveError = signal<string | null>(null);

  protected readonly expenseCategories = computed(() =>
    (this.categories.value() ?? []).filter((c) => c.kind === 'expense'),
  );
  protected readonly incomeCategories = computed(() =>
    (this.categories.value() ?? []).filter((c) => c.kind === 'income'),
  );
  /** An expense category in the saved plan has to be in sight, or the plan would look like less. */
  protected readonly otherChosen = computed(() =>
    this.expenseCategories().some((c) =>
      this.report.value()?.plan?.incomeCategories.some((chosen) => chosen.id === c.id),
    ),
  );
  /** What can still be left out: not what counts, nor where the tithe is filed, nor one twice. */
  protected readonly canLeaveOut = computed(() => {
    const tithing = this.givingCategoryId();
    const taken = [...this.incomeCategoryIds(), ...this.exceptions().map((e) => e.categoryId)];
    return (this.categories.value() ?? []).filter(
      (c) =>
        !taken.includes(c.id) && (tithing === null || (c.id !== tithing && c.parentId !== tithing)),
    );
  });
  protected readonly canAddException = computed(
    () =>
      this.canLeaveOut().some((c) => c.id === this.newExceptionId()) &&
      this.newReason().trim() !== '',
  );
  protected readonly hasTithing = computed(() =>
    this.expenseCategories().some((c) => c.name.trim().toLowerCase() === TITHING.toLowerCase()),
  );
  protected readonly confirmingCategory = signal(false);
  protected readonly categoryError = signal<string | null>(null);

  private readonly validPercent = computed(() => {
    const text = this.percent().trim();
    return /^\d{1,3}(\.\d{1,2})?$/.test(text) && Number(text) > 0 && Number(text) <= 100;
  });
  /** "10% means $10 of every $100." with the share as typed. */
  protected readonly percentExample = computed(() => {
    const share = this.validPercent() ? this.percent().trim() : '10';
    const of = money(Number(share)).replace(/\.00$/, '');
    return `${Number(share)}% means ${of} of every $100 that counts.`;
  });

  /** What came in under each category over the last full months, and how many months that was. */
  private readonly cameIn = computed(() => {
    const months = this.past.value()?.months ?? [];
    const full = months.flatMap((m, i) => (m.complete && m.onRecord ? [i] : []));
    const totals = new Map<number, number>();
    for (const c of this.past.value()?.categories ?? []) {
      const total = sumMoney(full.map((i) => c.amounts[i] ?? 0));
      // An expense category counts what was spent, so money that came in under it is below zero.
      totals.set(c.categoryId, c.kind === 'income' ? total : -total);
    }
    return { months: full.length, totals };
  });

  /** What is still to be answered, or null when the plan can be read back. */
  protected readonly missing = computed(() => {
    const steps = [
      this.validPercent() ? '' : 'a percentage above 0 and at most 100 in step 1',
      /^\d{4}-\d{2}-\d{2}$/.test(this.startsOn()) ? '' : 'a start date in step 1',
      this.incomeCategoryIds().length ? '' : 'at least one kind of money coming in in step 2',
      // Typed and never added, it would be lost on saving without a word.
      this.newExceptionId() !== null || this.newReason().trim()
        ? 'the money you are leaving out in step 2, to be added or cleared'
        : '',
      this.givingCategoryId() === null ? 'a category for the payments in step 3' : '',
    ].filter(Boolean);
    return steps.length ? `Still needed: ${listed(steps)}.` : null;
  });

  /** The plan as it will be saved, in a sentence. */
  protected readonly readBack = computed(() => {
    if (this.missing()) return null;
    const names = this.incomeCategoryIds().map((id) => this.categoryName(id));
    const out = this.exceptions().length;
    const leftOut = out
      ? `; ${out} ${out === 1 ? 'category is' : 'categories are'} left out on purpose`
      : '';
    return (
      `From ${shortDate(this.startsOn())}: ${Number(this.percent().trim())}% of ${listed(names)}${leftOut}. ` +
      `Payments filed under ${this.categoryName(this.givingCategoryId())} count as tithed.` +
      (this.countWithdrawals() ? ' Growth taken out of investments counts too.' : '')
    );
  });

  protected readonly series: ColumnSeries[] = [
    { name: 'Tithe', tone: 'due' },
    { name: 'Tithed', tone: 'out' },
  ];
  protected readonly bars = computed<ColumnMonth[]>(() =>
    (this.report.value()?.months ?? []).map((m) => ({
      month: m.month,
      values: [m.due, m.given],
      partial: m.month === firstOfThisMonth(),
    })),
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
  /** The month the report ends in, which is still under way. */
  protected readonly underWay = computed(() =>
    monthLabel(this.report.value()?.months.at(-1)?.month ?? '').replace(/ \d+$/, ''),
  );
  /** "Short", "Ahead" or neither, to the end of last month. The amount has no sign: the word is it. */
  protected readonly standing = computed(() => {
    const closed = this.report.value()?.closed;
    if (!closed) return null;
    const behind = closed.behind;
    return {
      through: monthLabel(closed.through),
      due: closed.due,
      word: behind > 0 ? 'Short' : behind < 0 ? 'Ahead' : 'Exactly on it',
      by: Math.abs(behind),
      tint: behind > 0 ? 'warn' : behind < 0 ? 'kept' : 'looks',
    };
  });
  protected readonly planOpen = signal(false);
  protected readonly countedOpen = signal(false);
  protected readonly canSave = computed(() => this.missing() === null && !this.saving());

  constructor() {
    this.categories.run(this.api.categories());
    this.report.run(this.api.giving(), (report) => this.fill(report));
    this.past.run(this.api.overTime(12, null));
  }

  protected categoryName(id: number | null): string {
    return this.categories.value()?.find((c) => c.id === id)?.name ?? '';
  }

  protected counts(id: number): boolean {
    return this.incomeCategoryIds().includes(id);
  }

  protected setCounts(id: number, counts: boolean): void {
    this.incomeCategoryIds.update((ids) =>
      counts ? [...ids.filter((other) => other !== id), id] : ids.filter((other) => other !== id),
    );
  }

  protected addException(): void {
    const id = this.newExceptionId();
    if (id === null || !this.canAddException()) {
      return;
    }
    const added = { categoryId: id, name: this.categoryName(id), reason: this.newReason().trim() };
    this.exceptions.update((all) => [...all, added]);
    this.clearNewException();
  }

  protected clearNewException(): void {
    this.newExceptionId.set(null);
    this.newReason.set('');
  }

  protected removeException(id: number): void {
    this.exceptions.update((all) => all.filter((e) => e.categoryId !== id));
  }

  /** "$48,000.00 in the last 12 full months", or null while nobody knows. */
  protected cameInUnder(id: number): string | null {
    const { months, totals } = this.cameIn();
    if (months === 0) return null;
    const total = totals.get(id) ?? 0;
    return `${total > 0 ? money(total) : 'nothing'} in ${fullMonths(months)}`;
  }

  /** What was already filed under the chosen category, so the right one can be recognised. */
  protected readonly alreadyFiled = computed(() => {
    const { months, totals } = this.cameIn();
    const id = this.givingCategoryId();
    if (months === 0 || id === null) return null;
    const paid = -(totals.get(id) ?? 0);
    return `${paid > 0 ? money(paid) : 'Nothing'} was filed under ${this.categoryName(id)} in ${fullMonths(months)}.`;
  });

  /** Adds the category and picks it. Only ever from the second button, after being asked. */
  protected createTithing(): void {
    if (this.saving()) {
      return;
    }
    this.saving.set(true);
    this.categoryError.set(null);
    this.api.createCategory({ name: TITHING, kind: 'expense' }).subscribe({
      next: (created) => {
        this.saving.set(false);
        this.confirmingCategory.set(false);
        this.categories.value.update((all) => [...(all ?? []), created]);
        this.givingCategoryId.set(created.id);
      },
      error: (error: { error?: { detail?: string | null } | null }) => {
        this.saving.set(false);
        this.categoryError.set(error?.error?.detail || 'Could not create the category.');
      },
    });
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
        exceptions: this.exceptions().map(({ categoryId, reason }) => ({ categoryId, reason })),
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

  /** The plan as it is saved, not as the form stands. */
  protected askToRemove(): void {
    const plan = this.report.value()?.plan;
    if (!plan || this.saving()) return;
    const counts = plan.incomeCategories.map((c) => c.name);
    if (plan.countWithdrawals) counts.push('money taken out of investments');
    const out = plan.exceptions.length;
    const since = plan.startsOn > today() ? 'from' : 'since';
    this.askFirst.ask(
      {
        title: 'Remove the tithing plan?',
        says: [
          `It is ${Number(plan.percent)}% of ${listed(counts)}, ${since} ${shortDate(plan.startsOn)}.`,
          out
            ? `The plan goes, and with it the ${counted(out, 'category', 'categories')} left out on purpose and ` +
              `why. This cannot be undone: to have it back you would answer the three steps again.`
            : 'This cannot be undone: to have it back you would answer the three steps again.',
          `Every payment filed under ${plan.givingCategory.name} stays in the ledger, and so do your categories.`,
        ],
        verb: 'Remove the plan',
        keep: 'Keep the plan',
      },
      () => this.remove(),
    );
  }

  private remove(): void {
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
    this.exceptions.set(
      plan.exceptions.map((e) => ({
        categoryId: e.category.id,
        name: e.category.name,
        reason: e.reason,
      })),
    );
  }
}

function fullMonths(n: number): string {
  if (n === 12) return 'the last 12 full months';
  return n === 1 ? 'the one full month on record' : `the ${n} full months on record`;
}

function firstOfNextMonth(now = new Date()): string {
  return isoDate(new Date(now.getFullYear(), now.getMonth() + 1, 1))!;
}
