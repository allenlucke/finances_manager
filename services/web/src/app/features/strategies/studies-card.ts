import {
  Component,
  DestroyRef,
  computed,
  effect,
  inject,
  input,
  output,
  signal,
} from '@angular/core';
import {
  FormBuilder,
  FormControl,
  FormRecord,
  ReactiveFormsModule,
  Validators,
} from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { MatSelectModule } from '@angular/material/select';
import { MatTooltipModule } from '@angular/material/tooltip';
import { ApiClient } from '../../core/api';
import { LoadState } from '../../core/load-state';
import { StrategyInfo } from '../../core/models';
import { shortDate, today } from '../../core/money';
import {
  StudyPooled,
  StudyProgress,
  StudySummary,
  StudyUniverse,
  sizeOfList,
} from '../../core/study-models';
import { counted } from '../../core/words';
import { Side, SidesTableComponent } from './sides-table';
import { SliceRow, SliceTableComponent, finePct } from './slice-table';
import { AskAboutComponent } from '../../shared/ask-about';

type Detail = { status?: number; error?: { detail?: string | null } | null };

const POLL_MS = 4000;

const pooledRow = (p: StudyPooled): SliceRow => ({
  label: p.label,
  trades: p.trades,
  gross: p.avgGrossPct,
  cost: p.avgCostPct,
  net: p.avgNetPct,
  everyDay: p.everyDayAvgNetPct,
  returns: null,
});

/**
 * Day studies (D-19): a rule over years of bars, for one symbol, the fixed list one at a time, or
 * the fixed list held as one portfolio.
 *
 * <p>A study takes minutes to hours, so starting one answers at once and this card asks how it is
 * going. Every finished symbol is an ordinary past backtest; the table here puts one study's
 * symbols side by side, with what to doubt above the numbers.
 */
@Component({
  selector: 'app-studies-card',
  imports: [
    ReactiveFormsModule,
    MatCardModule,
    MatFormFieldModule,
    MatInputModule,
    MatSelectModule,
    MatButtonModule,
    MatIconModule,
    MatProgressBarModule,
    MatTooltipModule,
    SidesTableComponent,
    SliceTableComponent,
    AskAboutComponent,
  ],
  templateUrl: './studies-card.html',
  styleUrl: './studies-card.scss',
})
export class StudiesCardComponent {
  private readonly api = inject(ApiClient);
  private readonly forms = inject(FormBuilder);

  /** The catalog's studies. */
  readonly rules = input.required<StrategyInfo[]>();
  readonly off = input(false);
  /** A run to compare across its symbols: the one on display, or the newest study kept. */
  readonly runId = input<number | null>(null);
  /** Open one symbol's result. */
  readonly opened = output<number>();
  /** A study ended, so the list of past backtests has grown. */
  readonly ended = output<void>();

  protected readonly progress = new LoadState<StudyProgress | null>('Could not check the study.');
  protected readonly summary = new LoadState<StudySummary>('Could not compare the symbols.');
  protected readonly universes = new LoadState<StudyUniverse[]>('Could not load the symbol lists.');
  protected readonly notice = signal<string | null>(null);
  protected readonly sending = signal(false);
  private timer: ReturnType<typeof setTimeout> | null = null;

  protected readonly form = this.forms.nonNullable.group({
    kind: ['', Validators.required],
    scope: ['all' as 'all' | 'one', Validators.required],
    /** The key of a fixed list. Empty until the lists are here, which means the default. */
    universe: [''],
    symbol: ['SPY', [Validators.required, Validators.pattern(/^[A-Za-z][A-Za-z0-9.\-]{0,15}$/)]],
    start: ['2016-01-04', Validators.required],
    end: [today(), Validators.required],
    initialCash: ['10000', [Validators.required, Validators.pattern(/^\d+(\.\d{1,2})?$/)]],
    slippageBps: ['5', [Validators.required, Validators.pattern(/^\d+(\.\d{1,2})?$/)]],
    commission: ['0', [Validators.required, Validators.pattern(/^\d+(\.\d{1,2})?$/)]],
    outOfSampleFraction: ['0.3', [Validators.required, Validators.pattern(/^0(\.\d{1,2})?$/)]],
  });
  protected readonly params = new FormRecord<FormControl<string>>({});
  protected readonly kind = signal('');
  protected readonly current = computed(() => this.rules().find((r) => r.kind === this.kind()));
  protected readonly running = computed(() => this.progress.value()?.state === 'running');

  protected readonly parts = computed(() => {
    const s = this.summary.value();
    return s ? [s.whole, s.inSample, s.outOfSample].filter((p) => p !== null).map(pooledRow) : [];
  });
  /** A portfolio's comparison: the whole list held equally is what it chose from, and SPY the market. */
  protected readonly sides = computed<Side[]>(() => {
    const p = this.summary.value()?.portfolio;
    if (!p) return [];
    const name = `Top ${p.top} of ${sizeOfList(p)}`;
    return [
      {
        label: `${name}, after costs`,
        returnPct: p.returnPct,
        dropPct: p.maxDrawdownPct,
        inPct: this.summary.value()?.whole.exposurePct ?? null,
      },
      {
        label: `${name}, before costs`,
        returnPct: p.returnBeforeCostsPct,
        dropPct: null,
        inPct: null,
      },
      {
        label: `All ${sizeOfList(p)} equally`,
        returnPct: p.wholeListReturnPct,
        dropPct: p.wholeListMaxDrawdownPct,
        inPct: 100,
      },
      { label: 'SPY', returnPct: p.marketReturnPct, dropPct: p.marketMaxDrawdownPct, inPct: 100 },
    ];
  });
  protected readonly years = computed(() => this.summary.value()?.years.map(pooledRow) ?? []);
  protected readonly readings = computed(() => this.summary.value()?.readings.map(pooledRow) ?? []);
  protected readonly finePct = finePct;
  protected readonly sizeOfList = sizeOfList;
  protected readonly shortDate = shortDate;
  protected readonly counted = counted;

  constructor() {
    this.form.controls.kind.valueChanges.subscribe((kind) => this.choose(kind));
    effect(() => {
      const first = this.rules()[0];
      if (first && !this.form.controls.kind.value) this.form.controls.kind.setValue(first.kind);
    });
    effect(() => {
      const id = this.runId();
      if (id !== null) this.summary.run(this.api.studySummary(id));
      else this.summary.clear();
    });
    this.universes.run(this.api.studyUniverses(), (lists) =>
      this.form.controls.universe.setValue(lists?.[0]?.key ?? ''),
    );
    this.check();
    inject(DestroyRef).onDestroy(() => this.timer !== null && clearTimeout(this.timer));
  }

  private choose(kind: string): void {
    this.kind.set(kind);
    for (const name of Object.keys(this.params.controls)) this.params.removeControl(name);
    // Whole shares of fifty names need more to start with than one does. An amount somebody typed
    // for a rule is theirs only for that rule.
    this.form.controls.initialCash.setValue(this.current()?.initial_cash ?? '10000');
    for (const p of this.current()?.params ?? []) {
      this.params.addControl(
        p.name,
        new FormControl(p.default, {
          nonNullable: true,
          validators: [Validators.required, Validators.pattern(/^\d+(\.\d{1,6})?$/)],
        }),
      );
    }
  }

  /** Asks how the study is going, and again in a few seconds for as long as it is running. */
  protected check(): void {
    const before = this.progress.value()?.state;
    this.progress.run(this.api.studyProgress(), (now) => this.settle(now, before === 'running'));
  }

  private settle(now: StudyProgress | null, wasRunning: boolean): void {
    if (now?.state === 'running') {
      this.timer = setTimeout(() => this.check(), POLL_MS);
    } else if (now && wasRunning) {
      const last = now.done.at(-1);
      if (last) this.summary.run(this.api.studySummary(last.runId));
      this.ended.emit();
    }
  }

  /** One symbol by name. A portfolio chooses from the whole list, so it has no such choice. */
  protected one(): boolean {
    return this.form.controls.scope.value === 'one' && !this.current()?.portfolio;
  }

  /** The list the form names. */
  protected list(): StudyUniverse | undefined {
    return this.universes.value()?.find((u) => u.key === this.form.controls.universe.value);
  }

  protected blocked(): boolean {
    const one = this.one();
    const controls = Object.entries(this.form.controls);
    return (
      this.off() ||
      this.sending() ||
      this.running() ||
      this.params.invalid ||
      controls.some(([name, control]) => control.invalid && (one || name !== 'symbol'))
    );
  }

  protected start(): void {
    if (this.blocked()) return;
    const v = this.form.getRawValue();
    const params = Object.fromEntries(
      Object.entries(this.params.controls).map(([name, control]) => [name, control.value]),
    );
    this.sending.set(true);
    this.api
      .startStudy({
        kind: v.kind,
        params,
        symbols: this.one() ? [v.symbol.toUpperCase()] : null,
        universe: this.one() ? null : v.universe || null,
        // A rule that reads the inside of a day reads it on quarter hours, so shorter bars than
        // 15Min add nothing. The rest say which bars they read.
        timeframe: (this.current()?.timeframe as '1Day' | null | undefined) ?? '15Min',
        start: v.start,
        end: v.end,
        initialCash: v.initialCash,
        slippageBps: v.slippageBps,
        commission: v.commission,
        outOfSampleFraction: v.outOfSampleFraction,
      })
      .subscribe({
        next: (now) => {
          this.sending.set(false);
          this.notice.set(null);
          this.progress.value.set(now);
          this.settle(now, true);
        },
        error: (error: Detail) => {
          this.sending.set(false);
          this.notice.set(error?.error?.detail || 'The study could not be started.');
        },
      });
  }

  protected stop(): void {
    this.api.stopStudy().subscribe({
      next: (now) => this.progress.value.set(now),
      error: (error: Detail) =>
        this.notice.set(error?.error?.detail || 'The study could not be stopped.'),
    });
  }

  /** A drop is shown as the loss it was. */
  protected drop(value: number | null | undefined): string {
    return value == null ? '—' : `${(-value).toFixed(1)}%`;
  }

  protected finishedCount(p: StudyProgress): number {
    return p.done.length + p.failed.length;
  }

  protected progressText(p: StudyProgress): string {
    if (p.portfolio) {
      if (p.state === 'running')
        return 'Reading the whole list. It is ranked once all of it is in.';
      return p.done.length ? 'The whole list was read and ranked.' : 'It was not finished.';
    }
    const done = `${p.done.length} of ${counted(p.total, 'symbol')} done`;
    if (p.state === 'running') return p.current ? `${done}. Reading ${p.current}.` : `${done}.`;
    const kept = p.done.filter((d) => d.kept).length;
    return kept ? `${done}, ${kept} of them from before.` : `${done}.`;
  }
}
