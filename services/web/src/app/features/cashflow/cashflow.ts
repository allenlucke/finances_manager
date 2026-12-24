import { Component, computed, inject, signal } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { MatButtonToggleModule } from '@angular/material/button-toggle';
import { MatCardModule } from '@angular/material/card';
import { MatIconModule } from '@angular/material/icon';
import { MatTableModule } from '@angular/material/table';
import { ApiClient } from '../../core/api';
import { LoadState } from '../../core/load-state';
import { money, shortDate, toneClass } from '../../core/money';
import { CashflowReport, RecurringSeries } from '../../core/models';

/**
 * The ledger's rhythm (M9, D-21): recurring charges found in the history, with their evidence;
 * what is expected in the weeks ahead; and what looks wrong. Nothing here is declared by hand and
 * nothing is stored; it is a way of reading the ledger.
 */
@Component({
  selector: 'app-cashflow',
  imports: [MatCardModule, MatTableModule, MatButtonModule, MatButtonToggleModule, MatIconModule],
  templateUrl: './cashflow.html',
  styleUrl: './cashflow.scss',
})
export class CashflowComponent {
  private readonly api = inject(ApiClient);

  protected readonly report = new LoadState<CashflowReport>(
    'Could not read the ledger for recurring charges.',
  );
  protected readonly days = signal(30);
  protected readonly money = money;
  protected readonly shortDate = shortDate;
  protected readonly toneClass = toneClass;

  protected readonly upcomingColumns = ['date', 'what', 'account', 'amount'];
  protected readonly seriesColumns = [
    'what',
    'cadence',
    'typical',
    'last',
    'next',
    'status',
    'actions',
  ];

  protected readonly missing = computed(() =>
    (this.report.value()?.series ?? []).filter((s) => s.status === 'missing'),
  );
  protected readonly ended = computed(() =>
    (this.report.value()?.series ?? []).filter((s) => s.status === 'ended'),
  );
  /**
   * What needs a person first, what has stopped last. By next date alone, a charge that stopped
   * months ago stayed at the top for a year, above the one that went missing last week.
   */
  protected readonly series = computed(() => {
    const rank = (s: RecurringSeries) =>
      s.status === 'missing' ? 0 : s.status === 'ended' ? 2 : 1;
    return [...(this.report.value()?.series ?? [])].sort((a, b) => rank(a) - rank(b));
  });
  protected readonly net = computed(() => {
    const r = this.report.value();
    return r ? r.expectedIn - r.expectedOut : null;
  });

  constructor() {
    this.reload();
  }

  protected reload(): void {
    this.report.run(this.api.cashflow(this.days()));
  }

  protected setDays(days: number): void {
    this.days.set(days);
    this.reload();
  }

  protected setMuted(key: string, label: string | null, muted: boolean): void {
    this.api.muteRecurring(key, label, muted).subscribe({
      next: () => this.reload(),
      error: () => this.report.error.set('Could not change that series.'),
    });
  }

  protected runwayText(r: CashflowReport): string {
    if (r.runwayWeeks === null) {
      return r.monthlyRecurringOut > 0
        ? 'No cash on hand in checking, savings or cash accounts to measure against.'
        : 'Nothing recurring found yet to measure against.';
    }
    return `${money(r.liquidCash)} on hand covers about ${r.runwayWeeks} weeks of recurring charges at ${money(r.monthlyRecurringOut)} a month.`;
  }

  protected signed(amount: number, direction: string): number {
    return direction === 'debit' ? -amount : amount;
  }

  /** A date that has gone by is not the next one; the status says when it was expected. */
  protected lapsed(s: RecurringSeries): boolean {
    return s.status === 'missing' || s.status === 'ended';
  }

  protected statusWords(s: RecurringSeries): string {
    switch (s.status) {
      case 'missing':
        return `missing: expected around ${shortDate(s.nextExpected)}, not seen since ${shortDate(s.lastDate)}`;
      case 'ended':
        return `stopped: last seen ${shortDate(s.lastDate)}`;
      case 'upcoming':
        return 'due soon';
      default:
        return 'on track';
    }
  }
}
