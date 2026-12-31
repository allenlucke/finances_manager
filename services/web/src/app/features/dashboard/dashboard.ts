import {
  Component,
  ElementRef,
  Injector,
  afterNextRender,
  computed,
  inject,
  signal,
} from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { MatSelectModule } from '@angular/material/select';
import { MatTableModule } from '@angular/material/table';
import { MatTooltipModule } from '@angular/material/tooltip';
import { ActivatedRoute, Router, RouterLink } from '@angular/router';
import { ApiClient } from '../../core/api';
import { LoadState } from '../../core/load-state';
import { UnreadBriefs } from '../../core/unread-briefs';
import { counted } from '../../core/words';
import { AskFirst } from '../../shared/ask-first';
import { PickedCategory } from '../../shared/donut';
import { SpendingDonutComponent } from '../../shared/spending-donut';
import { BudgetBarComponent } from '../budget/budget-bar';
import { monthTotals } from '../budget/budget-groups';
import { UnreadLineComponent } from '../briefs/unread-line';
import { BudgetWatchComponent } from './budget-watch';
import { LookState } from './look-state';
import { DashboardPart, NeedsALookComponent } from './needs-a-look';
import { NetWorthHistoryComponent } from './net-worth-history';
import { RemindersComponent } from './reminders';
import { PERIODS, Period, rememberPeriod, rememberedPeriod, stretchOf } from './spending-period';
import {
  amountClass,
  firstOfThisMonth,
  isoDate,
  money,
  monthLabel,
  shortDate,
  today,
} from '../../core/money';
import { MatSnackBar } from '@angular/material/snack-bar';
import {
  Account,
  LedgerEntity,
  NetWorthRow,
  ReconciliationRow,
  SpendRow,
  SpendingByCategory,
  WorkedHistory,
} from '../../core/models';

/**
 * Three figures, then net worth over time, then what needs doing beside where the money went, then the
 * rest folded away.
 *
 * <p>Every request has its own load state. The first version held bare arrays and rendered the
 * empty state when a request failed — "No accounts yet. Add one" on a 500 — and turned a missing
 * net worth into a confident `$0.00`. A failure and an empty ledger are different things and this
 * screen now says which it is looking at.
 */
@Component({
  selector: 'app-dashboard',
  imports: [
    BudgetBarComponent,
    BudgetWatchComponent,
    NeedsALookComponent,
    NetWorthHistoryComponent,
    RemindersComponent,
    SpendingDonutComponent,
    UnreadLineComponent,
    MatCardModule,
    MatTableModule,
    MatFormFieldModule,
    MatIconModule,
    MatSelectModule,
    MatProgressBarModule,
    MatButtonModule,
    MatTooltipModule,
    RouterLink,
  ],
  templateUrl: './dashboard.html',
  styleUrl: './dashboard.scss',
  providers: [LookState],
})
export class DashboardComponent {
  private readonly api = inject(ApiClient);
  private readonly snackBar = inject(MatSnackBar);
  private readonly askFirst = inject(AskFirst);
  private readonly router = inject(Router);
  private readonly injector = inject(Injector);
  private readonly host = inject<ElementRef<HTMLElement>>(ElementRef).nativeElement;
  protected readonly look = inject(LookState);
  private readonly unread = inject(UnreadBriefs);

  /**
   * The moment this dashboard last loaded. A `computed` over a bare `new Date()` evaluates once
   * and never again, so a tab left open across a month boundary kept the old month's label and
   * filter. Everything date-derived reads from this, and refresh() moves it.
   */
  protected readonly now = signal(new Date());

  protected readonly accounts = new LoadState<Account[]>('Could not load accounts.');
  protected readonly entities = new LoadState<LedgerEntity[]>('Could not load the sets of books.');
  protected readonly netWorth = new LoadState<NetWorthRow[]>('Could not load net worth.');
  protected readonly history = new LoadState<WorkedHistory>(
    'Could not load the net worth history.',
  );
  /** The month by category, against its targets. */
  protected readonly spend = new LoadState<SpendRow[]>('Could not load the budget.');
  /** Where the month's money went: the one source of every such chart. */
  protected readonly spending = new LoadState<SpendingByCategory>(
    'Could not load where the money went.',
  );
  protected readonly periods = PERIODS;
  protected readonly period = signal(rememberedPeriod());
  protected readonly stretch = computed(() => stretchOf(this.period(), this.now()));
  /** The period chosen, when it is not this month. A new one each time: never the last one's figures. */
  private readonly earlier = signal<LoadState<SpendingByCategory> | null>(null);
  /** This month's figures are the headline's own, and are asked for once. */
  protected readonly wentWhere = computed(() => this.earlier() ?? this.spending);
  protected readonly reconciliation = new LoadState<ReconciliationRow[]>(
    'Could not check statements.',
  );

  protected readonly money = money;
  protected readonly counted = counted;
  protected readonly shortDate = shortDate;
  protected readonly amountClass = amountClass;

  protected readonly monthStart = computed(() => firstOfThisMonth(this.now()));
  protected readonly currentMonthLabel = computed(() => monthLabel(this.monthStart()));
  protected readonly monthEnd = computed(() => {
    const now = this.now();
    return isoDate(new Date(now.getFullYear(), now.getMonth() + 1, 0))!;
  });
  /** "Day 28 of 31", so that most of a target gone can be read for what it is. */
  protected readonly dayOfMonth = computed(
    () => `Day ${this.now().getDate()} of ${Number(this.monthEnd().slice(8))}`,
  );

  /**
   * The combined figure is the row with no entity; see v_net_worth. Null, not
   * zero, when it has not arrived: `money(null)` renders a dash, and a dash is honest where
   * `$0.00` would be a claim.
   */
  protected readonly combined = computed(
    () => this.netWorth.value()?.find((row) => row.ledgerEntityId === null)?.netWorth ?? null,
  );

  /**
   * Beside the headline whenever any part of it is a holdings snapshot. The number is only honest
   * with its date: nothing in the ledger moves a brokerage balance between positions imports.
   */
  protected readonly snapshotNote = computed(() => {
    const row = this.netWorth.value()?.find((r) => r.ledgerEntityId === null);
    if (!row || row.snapshotAccounts === 0 || !row.oldestSnapshot) {
      return null;
    }
    const noun = row.snapshotAccounts === 1 ? 'brokerage account' : 'brokerage accounts';
    return `Includes ${row.snapshotAccounts} ${noun} valued as of ${shortDate(row.oldestSnapshot)}. Deposits since then count after the next positions import.`;
  });

  /** Money that is tracked here and is someone else's: named beside the figure it is not in. */
  protected readonly heldNote = computed(() => {
    const amount =
      this.netWorth.value()?.find((row) => row.ledgerEntityId === null)?.heldForOthers ?? 0;
    if (Number(amount) === 0) {
      return null;
    }
    // Only books that hold an account have a row; an empty set of books holds nothing for anyone.
    const withRows = new Set(this.netWorth.value()?.map((row) => row.ledgerEntityId));
    const names = (this.entities.value() ?? [])
      .filter((entity) => entity.kind === 'held' && withRows.has(entity.id))
      .map((entity) => entity.name);
    const where = names.length
      ? ` in ${new Intl.ListFormat('en-US', { type: 'conjunction' }).format(names)}`
      : '';
    return `Held for others: ${money(amount)}${where}, kept apart from the figure above.`;
  });

  /**
   * What the headline is made of, so held books are not among them: these add up to it. Nothing until
   * it is known which books are held, and nothing for one set of books, which is the headline.
   */
  protected readonly perEntity = computed(() => {
    const entities = this.entities.value();
    // A figure from before a failed refresh is not today's.
    if (entities === null || this.netWorth.error()) return [];
    const rows = (this.netWorth.value() ?? [])
      .map((row) => ({ row, entity: entities.find((e) => e.id === row.ledgerEntityId) }))
      .filter(({ entity }) => entity && entity.kind !== 'held')
      .map(({ row, entity }) => ({ name: entity!.name, netWorth: row.netWorth }));
    return rows.length > 1 ? rows : [];
  });

  protected readonly activeAccounts = computed(() =>
    (this.accounts.value() ?? []).filter((a) => a.active),
  );

  /** The household's monthly targets added up, as the Budget screen adds them. Null with none. */
  protected readonly planned = computed(() => {
    const rows = this.spend.value();
    const home = this.entities.value()?.find((entity) => entity.kind === 'personal');
    if (rows === null || !home || this.spend.error()) return null;
    const month = this.monthStart();
    const totals = monthTotals(
      rows.filter((row) => row.ledgerEntityId === home.id),
      month,
      month,
    );
    return totals.target === null ? null : { ...totals, target: totals.target };
  });

  /** "1 high, 8 medium, 6 low", leaving out what there is none of. */
  protected readonly lookParts = computed(() => {
    const items = this.look.items.value() ?? [];
    return ['high', 'medium', 'low']
      .map((severity) => ({ severity, n: items.filter((i) => i.severity === severity).length }))
      .filter(({ n }) => n > 0)
      .map(({ severity, n }) => `${n} ${severity}`)
      .join(', ');
  });
  protected readonly lookMatters = computed(() =>
    (this.look.items.value() ?? []).some((item) => item.severity !== 'low'),
  );

  /** Only statements that disagree with the ledger are worth surfacing, one by one. */
  protected readonly unreconciled = computed(() =>
    (this.reconciliation.value() ?? []).filter(
      (row) => Number(row.difference) !== 0 && !row.datedNote,
    ),
  );
  /** The ones that differ only by dates, an account at a time under the sentence that says so. */
  protected readonly dated = computed(() => {
    const accounts = new Map<string, ReconciliationRow[]>();
    for (const row of this.reconciliation.value() ?? []) {
      if (row.datedNote) accounts.set(row.datedNote, [...(accounts.get(row.datedNote) ?? []), row]);
    }
    return [...accounts].map(([note, rows]) => ({ note, rows }));
  });

  protected readonly loading = computed(() =>
    [
      this.accounts,
      this.netWorth,
      this.spend,
      this.spending,
      this.wentWhere(),
      this.look.items,
    ].some((state) => state.loading()),
  );

  /** The parts that are folded away, and whether each is open. */
  protected readonly open = {
    statements: signal(false),
    accounts: signal(false),
    reminders: signal(false),
  };

  protected readonly accountColumns = ['name', 'type', 'balance'];

  constructor() {
    this.load();
    // "Open" in the dialog of what is due leads to the reminders here.
    inject(ActivatedRoute)
      .fragment.pipe(takeUntilDestroyed())
      .subscribe((fragment) => fragment === 'reminders' && this.show(fragment));
  }

  /** Unfolds a part and goes to it. */
  protected show(part: DashboardPart): void {
    this.open[part].set(true);
    afterNextRender(
      () => this.host.querySelector(`.${part}`)?.scrollIntoView?.({ block: 'start' }),
      { injector: this.injector },
    );
  }

  protected choosePeriod(period: Period): void {
    this.period.set(period);
    rememberPeriod(period);
    this.loadEarlier();
  }

  private loadEarlier(): void {
    if (this.period() === 'this-month') {
      this.earlier.set(null);
      return;
    }
    const { from, to } = this.stretch();
    const state = new LoadState<SpendingByCategory>('Could not load where the money went.');
    this.earlier.set(state);
    state.run(this.api.spendingByCategory(from, to));
  }

  /** A slice or its row: the transactions in that category over the days shown. */
  protected openCategory({ category }: PickedCategory): void {
    void this.router.navigate(['/transactions'], {
      queryParams: {
        ...(category === 'none' ? { uncategorized: true } : { categoryId: category }),
        from: this.stretch().from,
        to: this.stretch().to,
      },
    });
  }

  /** Reloads everything and moves the clock, so the month label and filter follow the calendar. */
  protected refresh(): void {
    this.now.set(new Date());
    this.look.load();
    this.unread.load();
    this.load();
  }

  private load(): void {
    // Fired together rather than chained: none of them depends on another's result, and the
    // dashboard should not take five round trips to appear.
    this.entities.run(this.api.entities());
    this.netWorth.run(this.api.netWorth());
    this.loadHistory();
    this.reconciliation.run(this.api.reconciliation());
    this.spend.run(this.api.spendVsTarget(this.monthStart(), today(this.now())));
    this.spending.run(this.api.spendingByCategory(this.monthStart(), this.monthEnd()));
    this.loadEarlier();
    this.accounts.run(this.api.accounts());
  }

  protected askToRemoveCheckpoint(row: ReconciliationRow): void {
    this.askFirst.ask(
      {
        title: 'Remove this checkpoint?',
        says: [
          `${this.accountName(row.accountId)}: the statement for ${shortDate(row.periodStart)} to ` +
            `${shortDate(row.periodEnd)} closed at ${money(row.closingBalance)}. The ledger comes to ` +
            `${money(row.computedBalance)}, a difference of ${money(row.difference)}.`,
          "The bank's figure for that day goes, and the account's balance is worked out without it. " +
            'It can only come back by importing that statement again.',
          'No transaction is touched.',
        ],
        verb: 'Remove the checkpoint',
      },
      () => this.removeCheckpoint(row),
    );
  }

  /**
   * Removes a checkpoint no file will ever replace. A re-import replaces one it disagrees with on
   * its own; this is for the figure that came from a file read the wrong way round and has no
   * corrected twin. Importing the statement again recreates it.
   */
  private removeCheckpoint(row: ReconciliationRow): void {
    this.api.deleteStatement(row.statementId).subscribe({
      next: () => {
        this.reconciliation.run(this.api.reconciliation());
        this.snackBar.open(
          'Checkpoint removed. Importing that statement again will record a fresh one.',
          undefined,
          { duration: 5000 },
        );
      },
      error: () =>
        this.snackBar.open('Could not remove that checkpoint.', undefined, { duration: 4000 }),
    });
  }

  protected accountName(id: number): string {
    return this.accounts.value()?.find((account) => account.id === id)?.name ?? 'an account';
  }

  protected loadHistory(): void {
    this.history.run(this.api.workedNetWorthHistory());
  }
}
