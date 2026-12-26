import { Component, computed, inject, signal } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { MatButtonToggleModule } from '@angular/material/button-toggle';
import { MatCardModule } from '@angular/material/card';
import { MatIconModule } from '@angular/material/icon';
import { MatTableModule } from '@angular/material/table';
import { MatTooltipModule } from '@angular/material/tooltip';
import { ApiClient } from '../../core/api';
import { LoadState } from '../../core/load-state';
import { money, shortDate, toneClass } from '../../core/money';
import { CashflowReport, RecurringSeries } from '../../core/models';
import { HiddenLine, HiddenListComponent } from '../findings/hidden-list';
import { HideFindingComponent } from '../findings/hide-finding';
import { TimeChartComponent, TimeMarker, TimePoint } from '../../shared/time-chart';
import { EndingFormComponent } from './ending-form';
import { AskAboutComponent } from '../../shared/ask-about';
import { ScreenContext } from '../../core/screen-context';

/**
 * The ledger's rhythm (M9, D-21): recurring charges found in the history, with their evidence;
 * what is expected in the weeks ahead; and what looks wrong. It is a way of reading the ledger. What
 * a person adds is their word on it: not recurring, ending, or seen.
 */
@Component({
  selector: 'app-cashflow',
  imports: [
    MatCardModule,
    MatTableModule,
    MatButtonModule,
    MatButtonToggleModule,
    MatIconModule,
    MatTooltipModule,
    HiddenListComponent,
    HideFindingComponent,
    EndingFormComponent,
    TimeChartComponent,
    AskAboutComponent,
  ],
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
  protected readonly endedAsExpected = computed(() =>
    (this.report.value()?.series ?? []).filter((s) => s.status === 'ended as expected'),
  );
  protected readonly wrong = computed(() =>
    (this.report.value()?.anomalies ?? []).filter((a) => !a.hidden),
  );
  protected readonly hiddenWrong = computed<HiddenLine[]>(() =>
    (this.report.value()?.anomalies ?? []).flatMap((a) =>
      a.hidden ? [{ key: a.key, text: a.text, ...a.hidden }] : [],
    ),
  );
  /** The series whose "it is ending" form is open. */
  protected readonly endingFor = signal<string | null>(null);
  protected readonly isEndingFor = (_: number, s: RecurringSeries) => s.key === this.endingFor();
  /**
   * What needs a person first, what has stopped last. By next date alone, a charge that stopped
   * months ago stayed at the top for a year, above the one that went missing last week.
   */
  protected readonly series = computed(() => {
    // The table chooses its rows again only for a new list, so opening the form has to make one.
    this.endingFor();
    const rank = (s: RecurringSeries) =>
      s.status === 'missing' ? 0 : s.status.startsWith('ended') ? 2 : 1;
    return [...(this.report.value()?.series ?? [])].sort((a, b) => rank(a) - rank(b));
  });
  protected readonly net = computed(() => {
    const r = this.report.value();
    return r ? r.expectedIn - r.expectedOut : null;
  });

  protected readonly forecast = computed<TimePoint[]>(() =>
    (this.report.value()?.forecast ?? []).map((p) => ({ asOf: p.date, amount: p.amount })),
  );
  protected readonly low = computed<TimeMarker[]>(() => {
    const lowest = this.report.value()?.lowest;
    return lowest
      ? [{ asOf: lowest.date, label: `Lowest, ${money(lowest.amount)}`, weight: 1 }]
      : [];
  });
  /** What is expected on a day of the forecast, under its figure. */
  protected readonly expectedOn = computed(() => {
    const upcoming = this.report.value()?.upcoming ?? [];
    return (asOf: string): string[] =>
      upcoming
        .filter((u) => u.date === asOf)
        .map((u) => `${u.label} ${money(this.signed(u.amount, u.direction))}`);
  });

  constructor() {
    inject(ScreenContext).describe(() => ({ 'days ahead': this.days() }));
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

  protected endingSaved(): void {
    this.endingFor.set(null);
    this.reload();
  }

  protected clearEnding(s: RecurringSeries): void {
    this.api.setEnding(s.key, null).subscribe({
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
    return s.status === 'missing' || s.status.startsWith('ended');
  }

  protected statusWords(s: RecurringSeries): string {
    const said = s.status.startsWith('ended') ? '' : endingWords(s);
    return this.standing(s) + (said && `, ${said}`);
  }

  private standing(s: RecurringSeries): string {
    switch (s.status) {
      case 'ended as expected': {
        const e = s.ending;
        const short = e && e.expectMore !== null && e.seenSince < e.expectMore;
        return (
          `ended as expected: last seen ${shortDate(s.lastDate)}` +
          (short ? `, ${e.seenSince} of the ${e.expectMore} expected came` : '')
        );
      }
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

/** What the person said about its end, and how that stands. Nothing when nobody said anything. */
function endingWords(s: RecurringSeries): string {
  const e = s.ending;
  if (!e) return '';
  if (e.keptGoing) {
    return `you said it would end and it came again on ${shortDate(s.lastDate)}`;
  }
  return e.nothingAfter !== null
    ? `none expected after ${shortDate(e.nothingAfter)}`
    : `${e.left} more expected`;
}
