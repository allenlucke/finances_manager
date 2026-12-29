import { NgTemplateOutlet } from '@angular/common';
import {
  afterNextRender,
  Component,
  computed,
  effect,
  ElementRef,
  inject,
  Injector,
  signal,
} from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import {
  FormBuilder,
  FormGroupDirective,
  ReactiveFormsModule,
  ValidatorFn,
  Validators,
} from '@angular/forms';
import { merge } from 'rxjs';
import { clearAfterSave } from '../../core/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatCheckboxModule } from '@angular/material/checkbox';
import { MatDatepickerModule } from '@angular/material/datepicker';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { MatSelectModule } from '@angular/material/select';
import { MatSnackBar } from '@angular/material/snack-bar';
import { MatTableModule } from '@angular/material/table';
import { MatTooltipModule } from '@angular/material/tooltip';
import { ApiClient } from '../../core/api';
import { booksLabel } from '../../core/books';
import { counted } from '../../core/words';
import { LoadState } from '../../core/load-state';
import { firstOfThisMonth, isoDate, money, shortDate, today, typedAmount } from '../../core/money';
import {
  BudgetPlan,
  Category,
  CategoryKind,
  Funds,
  LedgerEntity,
  SpendRow,
  Target,
} from '../../core/models';
import {
  asUpcoming,
  CADENCES,
  cadenceLabel,
  firstYearOf,
  FUND_ENDS,
  FUND_MEANS,
  UpcomingTarget,
  upcomingTarget,
  YEARLY_MEANS,
} from '../../core/targets';
import { BudgetCategoryComponent } from './budget-category';
import { BudgetMonthsComponent } from './budget-months';
import { BudgetPlanComponent } from './budget-plan';
import { BudgetTable, budgetTable, idleTable, noTargetByPlan, usedIn } from './budget-groups';
import { BudgetTableComponent, SavedOnRow } from './budget-table';
import { PlanDonutComponent } from './plan-donut';
import { StartBudgetComponent, StartedBudget } from './start-budget';
import { SavedTarget, TargetCellComponent } from './target-cell';

/** The form takes four decimals, for a weekly amount worked out from something else. */
const dollars: ValidatorFn = (control) =>
  !control.value || typedAmount(control.value, 4) !== null ? null : { amount: true };

/**
 * Categories and targets.
 *
 * <p>Targets are deliberately optional and the UI says so. Most categories are better served by a
 * baseline derived from history (M3/M6); a target exists to express intent that contradicts
 * history, like deciding to spend less than you have been.
 */
@Component({
  selector: 'app-budget',
  imports: [
    NgTemplateOutlet,
    ReactiveFormsModule,
    MatCardModule,
    MatCheckboxModule,
    MatTableModule,
    MatFormFieldModule,
    MatInputModule,
    MatSelectModule,
    MatDatepickerModule,
    MatButtonModule,
    MatIconModule,
    MatProgressBarModule,
    MatTooltipModule,
    StartBudgetComponent,
    BudgetPlanComponent,
    TargetCellComponent,
    BudgetTableComponent,
    BudgetMonthsComponent,
    BudgetCategoryComponent,
    PlanDonutComponent,
  ],
  templateUrl: './budget.html',
  styleUrl: './budget.scss',
})
export class BudgetComponent {
  private readonly api = inject(ApiClient);
  private readonly forms = inject(FormBuilder);
  private readonly snackBar = inject(MatSnackBar);
  private readonly element = inject<ElementRef<HTMLElement>>(ElementRef);
  private readonly injector = inject(Injector);

  protected readonly categories = new LoadState<Category[]>('Could not load categories.');
  protected readonly entities = new LoadState<LedgerEntity[]>(
    'Could not load the sets of books. A target needs one.',
  );
  protected readonly targets = new LoadState<Target[]>('Could not load targets.');
  protected readonly spend = new LoadState<SpendRow[]>('Could not load spending history.');
  protected readonly plan = new LoadState<BudgetPlan>('Could not add up the plan.');
  protected readonly funds = new LoadState<Funds>('Could not load the funds that build up.');
  /** The day whose targets the plan is asked for; null leaves it to the server. */
  protected readonly planDay = signal<string | null>(null);
  protected readonly saving = signal(false);

  protected readonly money = money;
  protected readonly counted = counted;
  protected readonly shortDate = shortDate;
  protected readonly booksLabel = booksLabel;
  protected readonly cadences = CADENCES;
  protected readonly cadenceLabel = cadenceLabel;
  protected readonly yearlyMeans = YEARLY_MEANS;
  protected readonly asUpcoming = asUpcoming;

  protected readonly targetColumns = ['category', 'entity', 'amount', 'from', 'to'];
  /** One not begun: the day it starts is the heading over it. */
  protected readonly upcomingColumns = ['category', 'entity', 'amount', 'to'];

  /**
   * Whether starting from what was spent comes first, which is when nobody has set a target yet.
   * Settled when the targets first arrive, and again when a budget is saved from it. If it followed
   * every reload, one target typed on a row would move it and lose the amounts typed into it.
   */
  protected readonly startFirst = signal(false);
  private startPlaced = false;
  /** The categories with no target: folded, unless there is no target at all and they are the budget. */
  protected readonly noTargetOpen = signal(false);
  /** The categories these books do not use: open once one has been added, so it is not lost. */
  protected readonly idleOpen = signal(false);
  protected readonly monthsOpen = signal(false);
  /** The start of the 12 full months before this one, which is as far back as the screen asks. */
  private readonly since = isoDate(
    new Date(new Date().getFullYear() - 1, new Date().getMonth(), 1),
  )!;
  /** The row a target was just saved on, until the tables have been drawn again. */
  private readonly returnTo = signal<{ category: string; within: string } | null>(null);

  /**
   * Expenses first, then income — the order they are thought about — with each category's
   * children straight after it. Anything whose parent is not in the list, or is itself a child, is
   * still listed: a category the screen leaves out is one nobody can fix.
   */
  protected readonly sortedCategories = computed(() => {
    const all = [...(this.categories.value() ?? [])].sort(
      (a, b) => a.kind.localeCompare(b.kind) || a.name.localeCompare(b.name),
    );
    const ids = new Set(all.map((category) => category.id));
    const withChildren = (category: Category): Category[] => [
      category,
      ...all.filter((child) => child.parentId === category.id).flatMap(withChildren),
    ];
    return all
      .filter((category) => category.parentId === null || !ids.has(category.parentId))
      .flatMap(withChildren);
  });

  protected readonly categoryForm = this.forms.nonNullable.group({
    name: ['', [Validators.required, Validators.maxLength(160)]],
    kind: ['expense' as CategoryKind, Validators.required],
  });

  /**
   * The id controls start null, not 0. `Validators.required` treats a number as present — zero
   * included — so with nothing to choose from the form was valid, the button enabled, and the
   * server answered 400 to an id of 0. Null fails `required`, which is the whole point.
   */
  protected readonly targetForm = this.forms.nonNullable.group({
    categoryId: [null as number | null, Validators.required],
    ledgerEntityId: [null as number | null, Validators.required],
    amount: ['', [Validators.required, dollars]],
    cadence: ['monthly', Validators.required],
    /** Asked only of a yearly target for spending. It starts as the one it would take over from. */
    carriesForward: [false],
    // Defaults to today, and can be changed. It used to be hardcoded to the 1st of the month
    // and hidden, which meant a second target in the same month was refused with a message
    // about a date the person had never seen and could not change.
    effectiveFrom: [new Date() as Date | null, Validators.required],
  });

  /**
   * The budget, by kind of target. Null while it is loading. When the targets are not known, or there
   * are no books to set one in, the categories are still listed and nothing is said about targets.
   */
  protected readonly table = computed<BudgetTable | null>(() => {
    const all = this.sortedCategories();
    const books = this.householdId();
    if (
      this.spend.error() ||
      (books === null && (this.entities.value() || this.entities.error()))
    ) {
      const none = budgetTable(all, new Map(), [], null, -1, today());
      // Spending before income, as everywhere.
      const rows = [...none.groups].reverse().flatMap((group) => group.rows);
      return {
        startsOn: null,
        staggered: false,
        groups: [{ key: 'unknown', rows, total: 0, per: 'monthly', left: null, notes: [] }],
      };
    }
    const loading = !this.spend.value() || !(this.targets.value() || this.targets.error());
    return books === null || loading
      ? null
      : budgetTable(
          this.listed(all, books),
          this.householdRows(),
          this.targets.value() ?? [],
          this.funds.value(),
          books,
          today(),
          { all },
        );
  });

  protected readonly noTarget = computed(() => noTargetByPlan(this.table(), this.plan.value()));

  /**
   * The categories the household's books do not use, which the budget leaves out and which can still be
   * renamed or given a target. Null when there are none, or when nobody can say which they are.
   */
  protected readonly idle = computed(() => {
    const books = this.householdId();
    if (books === null || this.table() === null || this.spend.error() || this.targets.error()) {
      return null;
    }
    const all = this.sortedCategories();
    const listed = new Set(this.listed(all, books));
    const rest = all.filter((category) => !listed.has(category));
    return rest.length
      ? { count: counted(rest.length, 'category', 'categories'), table: idleTable(rest, all) }
      : null;
  });

  /** Those in effect in other books, which the budget above does not show. */
  protected readonly otherTargets = computed(() =>
    this.currentTargets().filter((target) => target.ledgerEntityId !== this.householdId()),
  );

  /** Not ended yet: in effect, or still to start. */
  protected readonly activeTargets = computed(() =>
    (this.targets.value() ?? []).filter((target) => !this.ended(target)),
  );

  /** One that ends when a later one starts is still the one in effect until then. */
  protected readonly currentTargets = computed(() =>
    this.activeTargets().filter((target) => target.effectiveFrom <= today()),
  );

  /** Still to start, by the day they do, the soonest first. */
  protected readonly upcomingTargets = computed(() => {
    const later = this.activeTargets().filter((target) => target.effectiveFrom > today());
    return [...new Set(later.map((target) => target.effectiveFrom))].sort().map((from) => ({
      from,
      targets: later.filter((target) => target.effectiveFrom === from),
    }));
  });

  protected readonly pastTargets = computed(() =>
    (this.targets.value() ?? []).filter((target) => this.ended(target)),
  );

  /** The household's own books: the ones a category's row sets a target for. */
  protected readonly household = computed(() => {
    const entities = this.entities.value() ?? [];
    return entities.find((entity) => entity.kind === 'personal') ?? entities[0] ?? null;
  });

  protected readonly householdId = computed(() => this.household()?.id ?? null);

  /**
   * This month's row for each category in the household's books. The same rows as the tables below,
   * so the two can never show different figures.
   */
  private readonly householdRows = computed(() => {
    const books = this.household()?.id;
    const month = firstOfThisMonth();
    return new Map(
      (this.spend.value() ?? [])
        .filter((row) => row.month === month && row.ledgerEntityId === books)
        .map((row) => [row.categoryId, row]),
    );
  });

  // Rows are kept through a reload, so saving one figure does not close a box open on another.
  protected readonly byId = (_: number, row: { id: number }) => row.id;

  /** What to know before changing a target, for whichever books it is in. */
  protected readonly noteFor = (category: Category, books: number) =>
    books === this.householdId()
      ? this.categoryNote(category)
      : this.targetNote(category.id, books);
  protected readonly householdNote = (category: Category) => this.categoryNote(category);

  constructor() {
    effect(() => {
      const row = this.returnTo();
      // The plan moves a row too, between the two lots with no target.
      const drawn = ![this.spend, this.targets, this.plan].some((load) => load.loading());
      if (row !== null && drawn) {
        this.returnTo.set(null);
        afterNextRender(() => this.focusRow(row), { injector: this.injector });
      }
    });
    const { categoryId, ledgerEntityId, effectiveFrom, carriesForward } = this.targetForm.controls;
    merge(categoryId.valueChanges, ledgerEntityId.valueChanges)
      .pipe(takeUntilDestroyed())
      .subscribe(() => this.showWhetherItCarries());
    // Another day is still the same category, so what somebody ticked for it stays ticked.
    effectiveFrom.valueChanges.pipe(takeUntilDestroyed()).subscribe(() => {
      if (!carriesForward.dirty) {
        this.showWhetherItCarries();
      }
    });
    this.entities.run(this.api.entities(), () => {
      const personal = this.household();
      if (personal) {
        this.targetForm.patchValue({ ledgerEntityId: personal.id });
      }
    });
    this.reload();
  }

  /** Whether the form can ask it: only a yearly target for spending builds up. */
  protected canBuild(): boolean {
    const { cadence, categoryId } = this.targetForm.getRawValue();
    return cadence === 'yearly' && categoryId !== null && !this.isIncome(categoryId);
  }

  /** What saving the form as it stands does to building up, in words. */
  protected buildingNote(): string {
    const { carriesForward, effectiveFrom } = this.targetForm.getRawValue();
    const already = this.takenOver()?.carriesForward ?? false;
    if (!carriesForward) {
      return already ? FUND_ENDS : '';
    }
    const from = isoDate(effectiveFrom);
    return already || from === null ? FUND_MEANS : `${FUND_MEANS} ${firstYearOf(from)}`;
  }

  /** The target the form would end or replace, by the server's own rule. */
  private takenOver(): Target | undefined {
    const { categoryId, ledgerEntityId, effectiveFrom } = this.targetForm.getRawValue();
    const from = isoDate(effectiveFrom);
    const mine = (this.targets.value() ?? []).filter(
      (t) => t.categoryId === categoryId && t.ledgerEntityId === ledgerEntityId,
    );
    return from === null
      ? undefined
      : (mine.find((t) => t.effectiveFrom === from && from > today()) ??
          mine.find((t) => t.effectiveTo === null && t.effectiveFrom < from));
  }

  /** So saving a new amount never ends a fund because a box was not looked at. */
  private showWhetherItCarries(): void {
    this.targetForm.controls.carriesForward.reset(this.takenOver()?.carriesForward ?? false);
  }

  protected categoryName(id: number): string {
    return this.categories.value()?.find((category) => category.id === id)?.name ?? '—';
  }

  protected entityName(id: number): string {
    return this.entities.value()?.find((entity) => entity.id === id)?.name ?? '—';
  }

  protected isIncome(categoryId: number): boolean {
    return this.categories.value()?.find((c) => c.id === categoryId)?.kind === 'income';
  }

  /** The one set to start in a later month, which is not a target for this one. */
  protected upcoming(categoryId: number, ledgerEntityId: number): UpcomingTarget | null {
    return upcomingTarget(this.targets.value() ?? [], categoryId, ledgerEntityId, today());
  }

  /** What to know before typing over a target: that the figure shown is not the one entered. */
  protected targetNote(categoryId: number, ledgerEntityId: number): string | null {
    const live = this.activeTargets().filter((target) => target.categoryId === categoryId);
    const mine = live
      .filter((target) => target.ledgerEntityId === ledgerEntityId)
      .find((target) => target.effectiveFrom <= today());
    return mine && (mine.cadence === 'weekly' || mine.cadence === 'quarterly')
      ? `It was set as ${money(mine.amount)} ${cadenceLabel(mine.cadence)}, and is shown by the month. A new amount here replaces it.`
      : null;
  }

  /** The same, on a category's own row, which has to say which books it means when there are more. */
  protected categoryNote(category: Category): string | null {
    const mine = this.household();
    if (!mine) {
      return null;
    }
    const others = [
      ...new Set(
        this.activeTargets()
          .filter((t) => t.categoryId === category.id && t.ledgerEntityId !== mine.id)
          .map((t) => this.entityName(t.ledgerEntityId)),
      ),
    ];
    const whose = others.length
      ? `This one is for ${mine.name}. ${others.join(' and ')} ${others.length === 1 ? 'has its' : 'have their'} own, which this does not change.`
      : null;
    const since = this.currentTargets().find(
      (t) => t.categoryId === category.id && t.ledgerEntityId === mine.id,
    )?.effectiveFrom;
    const from = since ? `In effect since ${shortDate(since)}.` : null;
    return [whose, this.targetNote(category.id, mine.id), from].filter(Boolean).join(' ') || null;
  }

  /** After a figure is typed on a row: every table asks again, and a later target is not forgotten. */
  protected targetSaved(row: SavedOnRow['row'], set: SavedTarget, within = '.categories'): void {
    this.returnTo.set({ category: `${row.categoryId}`, within });
    if (set.from !== null) {
      this.laterTargetSaved(row, set, set.from);
      return;
    }
    const later = this.upcoming(row.categoryId, row.ledgerEntityId)?.from;
    const what = row.income ? 'expected amount' : 'target';
    const said =
      set.amount === null
        ? `${row.name} has no ${what} from this month on. ${row.income ? 'What comes in' : 'Spending'} is still tracked.`
        : `${row.name}: ${money(Number(set.amount))} ${cadenceLabel(set.cadence, set.carries)}, from this month on.`;
    this.reload();
    this.snackBar.open(
      later ? `${said} The one set to start ${shortDate(later)} still does.` : said,
      undefined,
      { duration: later ? 6000 : 3500 },
    );
  }

  /** The same for one that has not begun, which was replaced or removed on its own day. */
  private laterTargetSaved(row: SavedOnRow['row'], set: SavedTarget, from: string): void {
    // The server gives the one before it back the time it was cut short by.
    const before = (this.targets.value() ?? []).find(
      (t) =>
        t.categoryId === row.categoryId &&
        t.ledgerEntityId === row.ledgerEntityId &&
        t.effectiveTo === from,
    );
    const carriesOn = before
      ? ` The one before it, ${money(before.amount)} ${cadenceLabel(before.cadence, before.carriesForward)}, carries on.`
      : '';
    const said =
      set.amount === null
        ? `${row.name}: the ${row.income ? 'expected amount' : 'target'} from ${shortDate(from)} is removed.${carriesOn}`
        : `${row.name}: ${money(Number(set.amount))} ${cadenceLabel(set.cadence, set.carries)} from ${shortDate(from)}.`;
    this.reload();
    this.snackBar.open(said, undefined, { duration: carriesOn ? 6000 : 3500 });
  }

  /**
   * A target can move its row to another group, which is another table, and the button that had the
   * keyboard goes with the old one. Only then: somebody who has gone on to something else is left alone.
   */
  private focusRow({ category, within }: { category: string; within: string }): void {
    const active = document.activeElement;
    if (active !== null && active !== document.body) {
      return;
    }
    const page = this.element.nativeElement;
    const find = (place: string) =>
      page.querySelector<HTMLElement>(`${place} tr[data-category="${category}"]`);
    const row = find(within) ?? find('.not-listed');
    const folded = row?.closest<HTMLElement>('details:not([open])');
    (folded
      ? folded.querySelector<HTMLElement>('summary')
      : row?.querySelector<HTMLElement>('button.figure')
    )?.focus();
  }

  /** Those with a target or money in these books. All of them when some targets are not known. */
  private listed(all: Category[], books: number): Category[] {
    if (this.targets.error()) {
      return all;
    }
    const used = usedIn(books, this.spend.value() ?? [], this.targets.value() ?? [], this.since);
    return all.filter((category) => used.has(category.id));
  }

  private ended(target: Target): boolean {
    return target.effectiveTo !== null && target.effectiveTo <= today();
  }

  protected addCategory(directive?: FormGroupDirective): void {
    if (this.categoryForm.invalid || this.saving()) {
      return;
    }
    this.saving.set(true);
    const value = this.categoryForm.getRawValue();

    this.api.createCategory({ name: value.name, kind: value.kind }).subscribe({
      next: () => {
        this.saving.set(false);
        clearAfterSave(this.categoryForm, directive, { name: '', kind: value.kind });
        this.idleOpen.set(true);
        this.reload();
        this.snackBar.open('Category added', undefined, { duration: 2500 });
      },
      error: (error: { status?: number }) => {
        this.saving.set(false);
        this.snackBar.open(
          error?.status === 409 ? 'That category already exists.' : 'Could not add the category.',
          undefined,
          { duration: 4000 },
        );
      },
    });
  }

  protected setTarget(directive?: FormGroupDirective): void {
    if (this.targetForm.invalid || this.saving()) {
      return;
    }
    const value = this.targetForm.getRawValue();
    const from = isoDate(value.effectiveFrom);
    if (from === null) {
      this.snackBar.open('Choose a real start date.', undefined, { duration: 3500 });
      return;
    }
    if (value.categoryId === null || value.ledgerEntityId === null) {
      return; // `required` already refuses this; the check narrows the type.
    }
    this.saving.set(true);
    // One on that day that has not begun is replaced, and has no history to keep.
    const replaces =
      from > today() &&
      (this.targets.value() ?? []).some(
        (t) =>
          t.categoryId === value.categoryId &&
          t.ledgerEntityId === value.ledgerEntityId &&
          t.effectiveFrom === from,
      );

    this.api
      .setTarget({
        categoryId: value.categoryId,
        ledgerEntityId: value.ledgerEntityId,
        amount: typedAmount(value.amount, 4)!, // The form's own check has read it.
        cadence: value.cadence,
        ...(this.canBuild() ? { carriesForward: value.carriesForward } : {}),
        effectiveFrom: from,
      })
      .subscribe({
        next: () => {
          this.saving.set(false);
          clearAfterSave(this.targetForm, directive, {
            categoryId: value.categoryId,
            ledgerEntityId: value.ledgerEntityId,
            amount: '',
            cadence: value.cadence,
            carriesForward: false,
            effectiveFrom: new Date(),
          });
          this.reload();
          // Says what actually happened: the old row was closed, or was still to start.
          this.snackBar.open(
            replaces
              ? `Target set. It replaces the one that was to start ${shortDate(from)}.`
              : 'Target set. The previous one was kept as history.',
            undefined,
            { duration: 3500 },
          );
        },
        error: (error: { error?: { detail?: string | null } | null }) => {
          this.saving.set(false);
          this.snackBar.open(error?.error?.detail || 'Could not set the target.', undefined, {
            duration: 6000,
          });
        },
      });
  }

  protected started({ count, from }: StartedBudget): void {
    this.startFirst.set(false);
    this.reload();
    this.snackBar.open(`${counted(count, 'target')} set from ${shortDate(from)}.`, undefined, {
      duration: 3500,
    });
  }

  protected showPlan(day: string | null): void {
    this.planDay.set(day);
    // Another day's figures must not sit there as this one's while it loads.
    this.plan.clear();
    this.loadPlan();
  }

  private loadPlan(): void {
    this.plan.run(this.api.budgetPlan(this.planDay()));
  }

  protected reload(): void {
    this.categories.run(this.api.categories(), (categories) => {
      const expense = categories.find((category) => category.kind === 'expense');
      if (expense && !this.targetForm.controls.categoryId.value) {
        this.targetForm.patchValue({ categoryId: expense.id });
      }
    });
    this.targets.run(this.api.targets(), (targets) => {
      if (!this.targetForm.controls.carriesForward.dirty) {
        this.showWhetherItCarries();
      }
      if (!this.startPlaced) {
        this.startPlaced = true;
        this.startFirst.set(targets.length === 0);
        this.noTargetOpen.set(targets.length === 0);
      }
    });
    this.spend.run(this.api.spendVsTarget(this.since));
    this.funds.run(this.api.funds());
    this.loadPlan();
  }
}
