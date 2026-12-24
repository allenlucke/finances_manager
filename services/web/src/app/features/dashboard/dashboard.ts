import { Component, computed, inject, signal } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatDividerModule } from '@angular/material/divider';
import { MatIconModule } from '@angular/material/icon';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { MatTableModule } from '@angular/material/table';
import { MatTooltipModule } from '@angular/material/tooltip';
import { RouterLink } from '@angular/router';
import { ApiClient } from '../../core/api';
import { LoadState, RELOAD } from '../../core/load-state';
import { counted } from '../../core/words';
import { NeedsALookComponent } from './needs-a-look';
import {
  amountClass,
  firstOfThisMonth,
  money,
  monthLabel,
  shortDate,
  today,
} from '../../core/money';
import { MatSnackBar } from '@angular/material/snack-bar';
import {
  Account,
  LedgerEntity,
  MonthlyTotalsRow,
  NetWorthPoint,
  NetWorthRow,
  ReconciliationRow,
  SpendRow,
} from '../../core/models';

/** Fewer days than this and there is no line. */
const WEEK = 7;

/** Whole days between two ISO dates. UTC, so a clock change is never a day short. */
function daysBetween(from: string, to: string): number {
  return Math.round((Date.parse(to) - Date.parse(from)) / 86_400_000);
}

/**
 * Net worth, account balances, this month's spending, and anything that fails to reconcile.
 *
 * <p>Every request has its own load state. The first version held bare arrays and rendered the
 * empty state when a request failed — "No accounts yet. Add one" on a 500 — and turned a missing
 * net worth into a confident `$0.00`. A failure and an empty ledger are different things and this
 * screen now says which it is looking at.
 */
@Component({
  selector: 'app-dashboard',
  imports: [
    NeedsALookComponent,
    MatCardModule,
    MatTableModule,
    MatIconModule,
    MatDividerModule,
    MatProgressBarModule,
    MatButtonModule,
    MatTooltipModule,
    RouterLink,
  ],
  templateUrl: './dashboard.html',
  styleUrl: './dashboard.scss',
})
export class DashboardComponent {
  private readonly api = inject(ApiClient);
  private readonly snackBar = inject(MatSnackBar);

  /**
   * The moment this dashboard last loaded. A `computed` over a bare `new Date()` evaluates once
   * and never again, so a tab left open across a month boundary kept the old month's label and
   * filter. Everything date-derived reads from this, and refresh() moves it.
   */
  protected readonly now = signal(new Date());

  protected readonly accounts = new LoadState<Account[]>('Could not load accounts.');
  protected readonly entities = new LoadState<LedgerEntity[]>('Could not load the sets of books.');
  protected readonly netWorth = new LoadState<NetWorthRow[]>('Could not load net worth.');
  protected readonly history = new LoadState<NetWorthPoint[]>(
    'Could not load the net worth history.',
  );
  /** The combined series as it was kept, oldest first, one point a day. */
  private readonly kept = computed(() =>
    (this.history.value() ?? []).filter((p) => p.ledgerEntityId === null),
  );
  /**
   * The days at the start when no account had a balance yet. Nothing marks such a row, so it is
   * known by its figures: exactly zero, with no holdings in it, before the first day that had
   * anything. Drawn, it was a line from nothing to everything on the day the accounts were loaded.
   */
  private readonly empties = computed(() => {
    const first = this.kept().findIndex((p) => p.netWorth !== 0 || p.snapshotAccounts > 0);
    return first === -1 ? this.kept().length : first;
  });
  protected readonly trend = computed(() => this.kept().slice(this.empties()));
  protected readonly leftOut = computed(() => {
    const n = this.empties();
    if (n === 0) return null;
    return n === 1
      ? '1 earlier day is left out, because no account had a balance yet.'
      : `${n} earlier days are left out, because no account had a balance yet.`;
  });
  /** Said instead of a line while there is less than a week of days: two points are not a trend. */
  protected readonly tooFew = computed(() => {
    const points = this.trend();
    if (points.length === 0) {
      return 'No history yet. Net worth is kept once a day, and a line appears here after a week.';
    }
    const first = shortDate(points[0].asOf);
    return points.length === 1
      ? `1 day of net worth is on record, ${first}. A line appears here after a week.`
      : `${points.length} days of net worth are on record, ${first} to ${shortDate(points[points.length - 1].asOf)}. A line appears here after a week.`;
  });
  protected readonly chart = computed(() => {
    const points = this.trend();
    if (points.length < WEEK) return null;
    const first = points[0];
    const last = points[points.length - 1];
    const values = points.map((p) => p.netWorth);
    const low = Math.min(...values);
    const high = Math.max(...values);
    const flat = high === low;
    // Placed by date, not by position: days the app was off are a gap, not a shorter month.
    const days = daysBetween(first.asOf, last.asOf);
    const at = (p: NetWorthPoint) => {
      const x = (daysBetween(first.asOf, p.asOf) / days) * 100;
      const y = flat ? 20 : 38 - ((p.netWorth - low) / (high - low)) * 36;
      return `${x.toFixed(2)},${y.toFixed(2)}`;
    };
    const change = last.netWorth - first.netWorth;
    const missing = days + 1 - points.length;
    return {
      points: points.map(at).join(' '),
      low,
      high,
      flat,
      from: first.asOf,
      to: last.asOf,
      span:
        `${shortDate(first.asOf)} to ${shortDate(last.asOf)}, one point a day` +
        (missing > 0 ? `, ${counted(missing, 'day')} not on record` : ''),
      change:
        change === 0
          ? 'No change from first to last.'
          : `${change > 0 ? 'Up' : 'Down'} ${money(Math.abs(change))} from first to last.`,
    };
  });
  protected readonly spend = new LoadState<SpendRow[]>('Could not load spending.');
  protected readonly totals = new LoadState<MonthlyTotalsRow[]>(
    "Could not load the month's totals.",
  );
  protected readonly reconciliation = new LoadState<ReconciliationRow[]>(
    'Could not check statements.',
  );

  protected readonly money = money;
  protected readonly counted = counted;
  protected readonly reload = RELOAD;
  protected readonly shortDate = shortDate;
  protected readonly amountClass = amountClass;

  protected readonly monthStart = computed(() => firstOfThisMonth(this.now()));
  protected readonly currentMonthLabel = computed(() => monthLabel(this.monthStart()));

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

  /** What the headline is made of, so held books are not among them: these add up to it. */
  protected readonly perEntity = computed(() =>
    (this.netWorth.value() ?? [])
      .filter((row) => row.ledgerEntityId !== null && !this.isHeld(row.ledgerEntityId))
      .map((row) => ({
        name: this.entities.value()?.find((e) => e.id === row.ledgerEntityId)?.name ?? 'Unknown',
        netWorth: row.netWorth,
      })),
  );

  protected readonly activeAccounts = computed(() =>
    (this.accounts.value() ?? []).filter((a) => a.active),
  );

  protected readonly thisMonth = computed(() => {
    const month = this.monthStart();
    return (this.spend.value() ?? [])
      .filter((row) => row.month === month && row.categoryKind === 'expense')
      .sort((a, b) => b.netAmount - a.netAmount);
  });

  /**
   * The month's denominator: everything that moved, not only what has a category. The spending
   * card below lists categorized rows, so a month that is mostly still in the review queue looked
   * cheap here with nothing to say so. The combined row (no entity) is the one to show.
   */
  protected readonly thisMonthTotals = computed(
    () =>
      this.totals
        .value()
        ?.find((row) => row.ledgerEntityId === null && row.month === this.monthStart()) ?? null,
  );

  /** Only statements that disagree with the ledger are worth surfacing. */
  protected readonly unreconciled = computed(() =>
    (this.reconciliation.value() ?? []).filter((row) => Number(row.difference) !== 0),
  );

  protected readonly anyError = computed(() =>
    [this.accounts, this.entities, this.netWorth, this.spend, this.totals, this.reconciliation]
      .map((state) => state.error())
      .filter((message): message is string => message !== null)
      // Said once under the list, not at the end of every line of it.
      .map((message) => message.replace(` ${RELOAD}`, '')),
  );

  protected readonly loading = computed(
    () => this.accounts.loading() || this.netWorth.loading() || this.spend.loading(),
  );

  protected readonly accountColumns = ['name', 'type', 'balance'];

  constructor() {
    this.load();
  }

  /** Reloads everything and moves the clock, so the month label and filter follow the calendar. */
  protected refresh(): void {
    this.now.set(new Date());
    this.load();
  }

  private load(): void {
    // Fired together rather than chained: none of them depends on another's result, and the
    // dashboard should not take five round trips to appear.
    this.entities.run(this.api.entities());
    this.netWorth.run(this.api.netWorth());
    this.history.run(this.api.netWorthHistory(90));
    this.reconciliation.run(this.api.reconciliation());
    this.spend.run(this.api.spendVsTarget(this.monthStart(), today(this.now())));
    this.totals.run(this.api.monthlyTotals(this.monthStart(), today(this.now())));
    this.accounts.run(this.api.accounts());
  }

  /**
   * Removes a checkpoint no file will ever replace. A re-import replaces one it disagrees with on
   * its own; this is for the figure that came from a file read the wrong way round and has no
   * corrected twin. Importing the statement again recreates it.
   */
  protected removeCheckpoint(row: ReconciliationRow): void {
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

  private isHeld(id: number): boolean {
    return this.entities.value()?.find((entity) => entity.id === id)?.kind === 'held';
  }

  protected accountName(id: number): string {
    return this.accounts.value()?.find((account) => account.id === id)?.name ?? 'an account';
  }

  /** Percentage of a target consumed, capped for the bar's sake but not for the number shown. */
  protected progress(row: SpendRow): number {
    if (!row.targetAmount || Number(row.targetAmount) === 0) {
      return 0;
    }
    return Math.min(100, (Number(row.netAmount) / Number(row.targetAmount)) * 100);
  }

  protected overBudget(row: SpendRow): boolean {
    return row.remaining !== null && Number(row.remaining) < 0;
  }
}
