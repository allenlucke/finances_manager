import { NgTemplateOutlet } from '@angular/common';
import {
  Component,
  ElementRef,
  Injector,
  computed,
  inject,
  signal,
  viewChild,
} from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { MatButtonToggleModule } from '@angular/material/button-toggle';
import { MatCardModule } from '@angular/material/card';
import { MatIconModule } from '@angular/material/icon';
import { MatMenuModule } from '@angular/material/menu';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { MatTableModule } from '@angular/material/table';
import { MatTooltipModule } from '@angular/material/tooltip';
import { ApiClient } from '../../core/api';
import { Assistant } from '../../core/assistant';
import { LoadState } from '../../core/load-state';
import { money, shortDate, sumMoney } from '../../core/money';
import { CashflowReport, RecurringSeries } from '../../core/models';
import { HiddenLine, HiddenListComponent } from '../findings/hidden-list';
import { HideFindingComponent } from '../findings/hide-finding';
import { CategoryBar, CategoryBarsComponent } from '../../shared/category-bars';
import { ColumnChartComponent, ColumnMonth, ColumnSeries } from '../../shared/column-chart';
import { TimeChartComponent, TimeMarker, TimePoint } from '../../shared/time-chart';
import { EndingFormComponent } from './ending-form';
import { AskAboutComponent } from '../../shared/ask-about';
import { focusOnce } from '../../shared/focus';
import { Observable } from 'rxjs';
import { ScreenContext } from '../../core/screen-context';
import { counted } from '../../core/words';
import { comingWeeks } from './coming-weeks';

/** Newer doubts than this many are listed; what is older folds under its count. */
const SHOWN = 4;

/** More charges than this and the smallest are drawn together. */
const BARS = 10;

/**
 * The ledger's rhythm (M9, D-21): recurring charges found in the history, with their evidence;
 * what is expected in the weeks ahead; and what looks wrong. It is a way of reading the ledger. What
 * a person adds is their word on it: not recurring, ending, or seen.
 *
 * <p>A series is listed once: under what looks wrong while it is missing, or in the fold with the rest.
 */
@Component({
  selector: 'app-cashflow',
  imports: [
    NgTemplateOutlet,
    MatCardModule,
    MatTableModule,
    MatButtonModule,
    MatButtonToggleModule,
    MatIconModule,
    MatMenuModule,
    MatProgressBarModule,
    MatTooltipModule,
    CategoryBarsComponent,
    ColumnChartComponent,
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
  private readonly injector = inject(Injector);
  private readonly host = inject<ElementRef<HTMLElement>>(ElementRef).nativeElement;
  protected readonly assistant = inject(Assistant);
  private readonly fold = viewChild<ElementRef<HTMLElement>>('fold');

  protected readonly report = new LoadState<CashflowReport>(
    'Could not read the ledger for recurring charges.',
  );
  protected readonly days = signal(30);
  protected readonly money = money;
  protected readonly shortDate = shortDate;
  protected readonly shown = SHOWN;
  protected readonly listOpen = signal(false);
  /** An answer that was not taken. The figures are still right, so they stay. */
  protected readonly notice = signal<string | null>(null);

  protected readonly seriesColumns = [
    'what',
    'cadence',
    'typical',
    'last',
    'next',
    'status',
    'actions',
  ];

  /** What did not come and has not been hidden. The sentence is the server's. */
  protected readonly missing = computed(() =>
    (this.report.value()?.series ?? []).filter((s) => s.missing && !s.missing.hidden),
  );
  protected readonly hiddenMissing = computed(() =>
    (this.report.value()?.series ?? []).some((s) => s.missing?.hidden),
  );
  /** Newest first, as the server sends them. */
  protected readonly wrong = computed(() =>
    (this.report.value()?.anomalies ?? []).filter((a) => !a.hidden),
  );
  protected readonly wrongCount = computed(() => this.missing().length + this.wrong().length);
  protected readonly wrongParts = computed(() => {
    const of = (kind: string) => this.wrong().filter((a) => a.kind === kind).length;
    const [twice, odd] = [of('duplicate'), of('unusual_amount')];
    const other = this.wrong().length - twice - odd;
    return [
      this.missing().length && `${this.missing().length} missing`,
      twice && counted(twice, 'possible duplicate'),
      odd && counted(odd, 'unusual amount'),
      other && `${other} other`,
    ]
      .filter(Boolean)
      .join(', ');
  });
  protected readonly hiddenWrong = computed<HiddenLine[]>(() => {
    const r = this.report.value();
    return [...(r?.series ?? []).map((s) => s.missing), ...(r?.anomalies ?? [])].flatMap((f) =>
      f?.hidden ? [{ key: f.key, text: f.text, ...f.hidden }] : [],
    );
  });

  protected readonly weekSeries: ColumnSeries[] = [
    { name: 'Expected in', tone: 'in' },
    { name: 'Expected out', tone: 'out' },
  ];
  protected readonly weeks = computed(() => {
    const r = this.report.value();
    return r ? comingWeeks(r) : [];
  });
  protected readonly bars = computed<ColumnMonth[]>(() =>
    this.weeks().map((w) => ({
      month: w.from,
      name: w.name,
      tick: w.tick,
      values: [w.in, w.out],
      details: w.lines,
      partial: w.days < 7 && w.in + w.out > 0,
    })),
  );
  protected readonly shortWeek = computed(
    () => `only ${counted(this.weeks().at(-1)?.days ?? 0, 'day')}, not a whole week`,
  );
  /** The series whose "it is ending" form is open. */
  protected readonly endingFor = signal<string | null>(null);
  protected readonly isEndingFor = (_: number, s: RecurringSeries) => s.key === this.endingFor();
  protected readonly byKey = (_: number, s: RecurringSeries) => s.key;
  /**
   * By when each is next due, as the server sends them, and what has stopped last: by next date
   * alone, a charge that stopped months ago stayed at the top for a year. What is missing is under
   * Looks wrong instead, until it is hidden there.
   */
  protected readonly series = computed(() => {
    // The table chooses its rows again only for a new list, so opening the form has to make one.
    this.endingFor();
    const rank = (s: RecurringSeries) => (this.lapsed(s) ? 1 : 0);
    return (this.report.value()?.series ?? [])
      .filter((s) => !s.missing || s.missing.hidden)
      .sort((a, b) => rank(a) - rank(b));
  });

  /** What each recurring charge comes to in a month, the largest first. The figures are the server's. */
  protected readonly aMonth = computed<CategoryBar[]>(() => {
    const each = (this.report.value()?.series ?? [])
      .filter((s) => s.perMonth !== null)
      .sort((a, b) => b.perMonth! - a.perMonth!)
      .map((s) => ({ key: s.key, name: s.label, note: s.cadence, amount: s.perMonth! }));
    if (each.length <= BARS) return each;
    const rest = each.slice(BARS - 1);
    return [
      ...each.slice(0, BARS - 1),
      {
        key: 'rest',
        name: `${rest.length} smaller ones`,
        note: 'each is in the list below',
        amount: sumMoney(rest.map((r) => r.amount)),
      },
    ];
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

  protected count(status: RecurringSeries['status']): number {
    return (this.report.value()?.series ?? []).filter((s) => s.status === status).length;
  }

  protected setMuted(key: string, label: string | null, muted: boolean): void {
    // Its row is about to go, or to come back in another place, so the keyboard waits at the fold.
    this.change(this.api.muteRecurring(key, label, muted), () => this.fold()?.nativeElement);
  }

  protected openEnding(s: RecurringSeries): void {
    this.endingFor.set(s.key);
    focusOnce(this.injector, () => this.host.querySelector('app-ending-form input'));
  }

  protected closeEnding(s: RecurringSeries): void {
    this.endingFor.set(null);
    focusOnce(this.injector, () => this.menuOf(s));
  }

  protected endingSaved(s: RecurringSeries): void {
    this.closeEnding(s);
    this.reload();
  }

  protected clearEnding(s: RecurringSeries): void {
    this.change(this.api.setEnding(s.key, null), () => this.menuOf(s));
  }

  private change(asked: Observable<unknown>, then: () => HTMLElement | null | undefined): void {
    asked.subscribe({
      next: () => {
        this.notice.set(null);
        this.report.run(this.api.cashflow(this.days()), () => focusOnce(this.injector, then));
      },
      error: () => this.notice.set('Could not change that series.'),
    });
  }

  /** A series has one row on the screen, wherever that is. */
  private menuOf(s: RecurringSeries): HTMLElement | null {
    const row = [...this.host.querySelectorAll<HTMLElement>('[data-series]')].find(
      (r) => r.dataset['series'] === s.key,
    );
    return row?.querySelector<HTMLElement>('.more') ?? null;
  }

  protected netWords(r: CashflowReport): string {
    const net = sumMoney([r.expectedIn, -r.expectedOut]);
    const beside =
      net === 0
        ? 'The same as comes in.'
        : `${money(Math.abs(net))} ${net < 0 ? 'more' : 'less'} than comes in.`;
    return `${beside} One-off spending is not in it.`;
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

  protected readonly endingWords = endingWords;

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
