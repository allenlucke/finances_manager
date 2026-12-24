import { Component, ElementRef, computed, effect, inject, signal, viewChild } from '@angular/core';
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
import { MatSlideToggleModule } from '@angular/material/slide-toggle';
import { MatSnackBar } from '@angular/material/snack-bar';
import { MatTableModule } from '@angular/material/table';
import { ApiClient } from '../../core/api';
import { counted } from '../../core/words';
import { LoadState, RELOAD } from '../../core/load-state';
import { barTime, isoDate, money, shortDate, shortMoment, today } from '../../core/money';
import { StudiesCardComponent } from './studies-card';
import { StudyReportComponent } from './study-report';
import {
  BacktestRun,
  MarketStatus,
  SavedStrategy,
  StrategyInfo,
  StrategyOutcome,
  TIMEFRAMES,
  Timeframe,
} from '../../core/models';

type Detail = { status?: number; error?: { detail?: string | null } | null };

/**
 * Strategies and backtests (M7c, D-19).
 *
 * <p>A backtest is a claim, and this screen shows it the way the service makes it: the warnings
 * first, buy-and-hold beside the strategy's return, the out-of-sample half beside the in-sample
 * one. A saved strategy that is switched on proposes <em>drafts</em> on a timer; the Orders card
 * on the Markets screen is where they wait for a person. Nothing here trades.
 */
@Component({
  selector: 'app-strategies',
  imports: [
    ReactiveFormsModule,
    MatCardModule,
    MatTableModule,
    MatFormFieldModule,
    MatInputModule,
    MatSelectModule,
    MatButtonModule,
    MatIconModule,
    MatProgressBarModule,
    MatSlideToggleModule,
    StudiesCardComponent,
    StudyReportComponent,
  ],
  templateUrl: './strategies.html',
  styleUrl: './strategies.scss',
})
export class StrategiesComponent {
  private readonly api = inject(ApiClient);
  private readonly forms = inject(FormBuilder);
  private readonly snackBar = inject(MatSnackBar);

  protected readonly market = new LoadState<MarketStatus>(
    'Could not check the market-data service.',
  );
  protected readonly catalog = new LoadState<StrategyInfo[]>('Could not load the strategy list.');
  protected readonly strategies = new LoadState<SavedStrategy[]>('Could not load strategies.');
  protected readonly runs = new LoadState<BacktestRun[]>('Could not load past backtests.');
  protected readonly running = signal(false);
  protected readonly busy = signal(false);
  protected readonly notice = signal<string | null>(null);
  /** The run on display: the one just run, or one chosen from the list. */
  protected readonly shown = signal<BacktestRun | null>(null);
  protected readonly outcomes = signal<StrategyOutcome[] | null>(null);
  protected readonly saving = signal(false);
  /** The study somebody asked to remove, with its symbols as the server counts them. */
  protected readonly removing = signal<{ run: BacktestRun; symbols: number } | null>(null);
  protected readonly removeNotice = signal<string | null>(null);
  protected readonly removeBusy = signal(false);
  private readonly removePanel = viewChild<ElementRef<HTMLElement>>('removePanel');

  protected readonly money = money;
  protected readonly counted = counted;
  protected readonly barTime = barTime;
  protected readonly shortMoment = shortMoment;
  protected readonly shortDate = shortDate;
  protected readonly timeframes = TIMEFRAMES;
  protected readonly strategyColumns = ['name', 'rule', 'shares', 'active', 'last', 'actions'];
  protected readonly runColumns = ['when', 'what', 'period', 'return', 'oos', 'trades', 'actions'];
  protected readonly tradeColumns = ['in', 'out', 'quantity', 'prices', 'pnl', 'why'];

  protected readonly form = this.forms.nonNullable.group({
    kind: ['sma_cross', Validators.required],
    symbol: ['', [Validators.required, Validators.pattern(/^[A-Za-z][A-Za-z0-9.\-]{0,15}$/)]],
    timeframe: ['1Day' as Timeframe, Validators.required],
    start: [isoDate(new Date(Date.now() - 365 * 24 * 3600 * 1000)) ?? '', Validators.required],
    end: [today(), Validators.required],
    initialCash: ['10000', [Validators.required, Validators.pattern(/^\d+(\.\d{1,2})?$/)]],
    slippageBps: ['5', [Validators.required, Validators.pattern(/^\d+(\.\d{1,2})?$/)]],
    commission: ['0', [Validators.required, Validators.pattern(/^\d+(\.\d{1,2})?$/)]],
    outOfSampleFraction: ['0.3', [Validators.required, Validators.pattern(/^0(\.\d{1,2})?$/)]],
  });
  /** One control per parameter of the chosen kind, rebuilt when the kind changes. */
  protected readonly params = new FormRecord<FormControl<string>>({});
  protected readonly saveForm = this.forms.nonNullable.group({
    name: ['', [Validators.required, Validators.maxLength(80)]],
    quantity: ['1', [Validators.required, Validators.pattern(/^(?!0+(\.0+)?$)\d+(\.\d{1,8})?$/)]],
    notes: [''],
  });

  protected readonly kind = signal<string>('sma_cross');
  protected readonly current = computed(() =>
    (this.catalog.value() ?? []).find((c) => c.kind === this.kind()),
  );
  /** A study runs from its own card, in the background; the rest run here and now. */
  protected readonly quick = computed(() => (this.catalog.value() ?? []).filter((c) => !c.study));
  protected readonly studies = computed(() => (this.catalog.value() ?? []).filter((c) => c.study));
  /**
   * Past runs, with a study as one line: it is fifty runs that asked one question, and fifty lines
   * would bury everything else. The card above lists its symbols.
   */
  protected readonly past = computed(() => {
    const seen = new Map<string, { run: BacktestRun; symbols: Set<string> }>();
    const lines: { run: BacktestRun; symbols: Set<string> }[] = [];
    for (const run of this.runs.value() ?? []) {
      const question = this.isStudy(run) ? this.question(run) : `run ${run.id}`;
      const line = seen.get(question);
      if (line) {
        line.symbols.add(run.symbol);
      } else {
        const fresh = { run, symbols: new Set([run.symbol]) };
        seen.set(question, fresh);
        lines.push(fresh);
      }
    }
    return lines.map(({ run, symbols }) => ({ ...run, others: symbols.size - 1 }));
  });
  /** What the studies card compares: the study on display, or the newest one kept. */
  protected readonly comparedRun = computed(() => {
    const shown = this.shown();
    if (shown && this.isStudy(shown)) return shown.id;
    return (this.runs.value() ?? []).find((r) => this.isStudy(r))?.id ?? null;
  });
  protected readonly allowedTimeframes = computed(() =>
    this.current()?.intraday ? this.timeframes.filter((t) => t !== '1Day') : this.timeframes,
  );
  protected readonly off = computed(() => {
    const status = this.market.value();
    return status !== null && !status.available;
  });
  protected readonly fake = computed(() => this.market.value()?.provider === 'fake');

  constructor() {
    this.reload();
    this.form.controls.kind.valueChanges.subscribe((kind) => this.chooseKind(kind));
    // The question opens above a list that can be long, so it is brought to the person.
    effect(() => this.removePanel()?.nativeElement.focus());
  }

  protected reload(): void {
    this.market.run(this.api.marketStatus());
    this.catalog.run(this.api.strategyCatalog(), () =>
      this.chooseKind(this.form.controls.kind.value),
    );
    this.strategies.run(this.api.strategies());
    this.reloadRuns();
  }

  protected chooseKind(kind: string): void {
    this.kind.set(kind);
    for (const name of Object.keys(this.params.controls)) {
      this.params.removeControl(name);
    }
    const info = this.current();
    for (const p of info?.params ?? []) {
      this.params.addControl(
        p.name,
        new FormControl(p.default, {
          nonNullable: true,
          validators: [Validators.required, Validators.pattern(/^-?\d+(\.\d{1,6})?$/)],
        }),
      );
    }
    if (info?.intraday && this.form.controls.timeframe.value === '1Day') {
      this.form.controls.timeframe.setValue('15Min');
    }
  }

  protected paramValues(): Record<string, string> {
    const out: Record<string, string> = {};
    for (const [name, control] of Object.entries(this.params.controls)) {
      out[name] = control.value;
    }
    return out;
  }

  protected run(): void {
    if (this.form.invalid || this.params.invalid || this.running() || this.off()) return;
    const v = this.form.getRawValue();
    this.running.set(true);
    this.api
      .runBacktest({
        kind: v.kind,
        params: this.paramValues(),
        symbol: v.symbol.toUpperCase(),
        timeframe: v.timeframe,
        start: v.start,
        end: v.end,
        initialCash: v.initialCash,
        slippageBps: v.slippageBps,
        commission: v.commission,
        outOfSampleFraction: v.outOfSampleFraction,
        strategyId: null,
      })
      .subscribe({
        next: (run) => {
          this.running.set(false);
          this.notice.set(null);
          this.shown.set(run);
          this.saveForm.patchValue({ name: `${this.current()?.label ?? v.kind} on ${run.symbol}` });
          this.reloadRuns();
        },
        error: (error: Detail) => {
          this.running.set(false);
          this.notice.set(
            error?.error?.detail ||
              (error?.status === 503 ? 'Market data is off.' : 'The backtest could not be run.'),
          );
        },
      });
  }

  protected isStudy(run: BacktestRun): boolean {
    return this.studies().some((c) => c.kind === run.kind);
  }

  /** What a study asked. Runs with the same one are the same study, whatever their symbol. */
  private question(run: BacktestRun): string {
    return JSON.stringify([
      run.provider,
      run.kind,
      Object.entries(run.params).sort(),
      run.timeframe,
      run.start,
      run.end,
      run.initialCash,
      run.slippageBps,
      run.commission,
      run.outOfSampleFraction,
    ]);
  }

  protected show(run: Pick<BacktestRun, 'id'>): void {
    this.api.backtest(run.id).subscribe({
      next: (full) => {
        this.shown.set(full);
        this.saveForm.patchValue({ name: `${this.labelOf(full.kind)} on ${full.symbol}` });
      },
      error: () => this.notice.set(`Could not load that backtest. ${RELOAD}`),
    });
  }

  protected reloadRuns(): void {
    // Enough for a few studies of fifty symbols and the backtests between them.
    this.runs.run(this.api.backtests(200));
  }

  protected deleteRun(run: BacktestRun): void {
    this.api.deleteBacktest(run.id).subscribe({
      next: () => {
        if (this.shown()?.id === run.id) this.shown.set(null);
        this.reloadRuns();
      },
      error: () => this.notice.set('Could not remove that backtest.'),
    });
  }

  /**
   * Asks before removing a study. The list here holds only the newest runs, so the number of
   * symbols comes from the server.
   */
  protected askToRemoveStudy(run: BacktestRun): void {
    this.removeNotice.set(null);
    this.removing.set(null);
    this.api.studySummary(run.id).subscribe({
      next: (summary) => this.removing.set({ run, symbols: summary.symbols.length }),
      error: (error: Detail) =>
        this.removeNotice.set(error?.error?.detail || 'Could not look up that study.'),
    });
  }

  protected removeStudy(): void {
    const asked = this.removing();
    if (!asked || this.removeBusy()) return;
    this.removeBusy.set(true);
    this.api.deleteStudy(asked.run.id, asked.run.kind, asked.symbols).subscribe({
      next: () => {
        this.removeBusy.set(false);
        this.removing.set(null);
        this.removeNotice.set(null);
        const shown = this.shown();
        if (shown && this.question(shown) === this.question(asked.run)) this.shown.set(null);
        this.reloadRuns();
      },
      error: (error: Detail) => {
        this.removeBusy.set(false);
        this.removing.set(null);
        this.removeNotice.set(error?.error?.detail || 'Could not remove that study.');
      },
    });
  }

  /** Saves the shown run's rule as a strategy, with the person's size for live proposals. */
  protected saveShown(): void {
    const run = this.shown();
    if (!run || this.saveForm.invalid || this.saving()) return;
    const v = this.saveForm.getRawValue();
    this.saving.set(true);
    this.api
      .saveStrategy({
        name: v.name,
        kind: run.kind,
        params: run.params,
        symbol: run.symbol,
        timeframe: run.timeframe,
        quantity: v.quantity,
        notes: v.notes || null,
      })
      .subscribe({
        next: (saved) => {
          this.saving.set(false);
          this.notice.set(null);
          this.strategies.run(this.api.strategies());
          this.snackBar.open(
            `Saved "${saved.name}". It is off until you switch it on; on, it proposes drafts, never orders.`,
            undefined,
            { duration: 7000 },
          );
        },
        error: (error: Detail) => {
          this.saving.set(false);
          this.notice.set(error?.error?.detail || 'Could not save the strategy.');
        },
      });
  }

  protected toggle(strategy: SavedStrategy, active: boolean): void {
    this.api.setStrategyActive(strategy.id, active).subscribe({
      next: () => this.strategies.run(this.api.strategies()),
      error: () => {
        this.notice.set('Could not change that strategy.');
        this.strategies.run(this.api.strategies());
      },
    });
  }

  protected remove(strategy: SavedStrategy): void {
    this.api.deleteStrategy(strategy.id).subscribe({
      next: () => this.strategies.run(this.api.strategies()),
      error: () => this.notice.set('Could not remove that strategy.'),
    });
  }

  protected evaluate(): void {
    if (this.busy()) return;
    this.busy.set(true);
    this.api.evaluateStrategies().subscribe({
      next: (outcomes) => {
        this.busy.set(false);
        this.notice.set(null);
        this.outcomes.set(outcomes);
        this.strategies.run(this.api.strategies());
      },
      error: (error: Detail) => {
        this.busy.set(false);
        this.notice.set(
          error?.error?.detail ||
            (error?.status === 503 ? 'Market data is off.' : 'Could not evaluate strategies.'),
        );
      },
    });
  }

  protected labelOf(kind: string): string {
    return (this.catalog.value() ?? []).find((c) => c.kind === kind)?.label ?? kind;
  }

  protected describeRule(kind: string, params: Record<string, string>): string {
    const entries = Object.entries(params ?? {});
    return entries.length
      ? `${this.labelOf(kind)} (${entries.map(([k, v]) => this.describeParam(kind, k, v)).join(', ')})`
      : this.labelOf(kind);
  }

  /** "fast 5", or a choice in its own words: "1" says nothing. */
  private describeParam(kind: string, name: string, value: string): string {
    const spec = (this.catalog.value() ?? [])
      .find((c) => c.kind === kind)
      ?.params.find((p) => p.name === name);
    return spec?.options?.find((o) => o.value === value)?.label ?? `${name} ${value}`;
  }

  protected outcomeText(o: StrategyOutcome): string {
    if (o.orderId !== null && o.action) {
      return `${o.name}: proposed draft #${o.orderId}, ${o.action} ${o.symbol} (${o.reason}). Confirm it on the Markets screen.`;
    }
    return `${o.name}: ${o.note}${o.reason ? ` (${o.reason})` : ''}.`;
  }

  /** Percent with its sign, so colour is never the only cue. */
  protected pct(value: number | string | null | undefined): string {
    if (value === null || value === undefined || value === '') return '—';
    const n = Number(value);
    if (Number.isNaN(n)) return '—';
    return `${n > 0 ? '+' : ''}${n.toFixed(2)}%`;
  }

  protected pctClass(value: number | string | null | undefined): string {
    const n = Number(value);
    if (value === null || value === undefined || Number.isNaN(n) || n === 0) return '';
    return n > 0 ? 'amount--positive' : 'amount--negative';
  }

  /** A drawdown is shown as the loss it was. */
  protected drawdown(value: number | string | null | undefined): string {
    if (value === null || value === undefined || value === '') return '—';
    return this.pct(-Math.abs(Number(value)));
  }

  /** Decimals arrive from the service as strings; money() wants a number. */
  protected dollars(value: string | number | null | undefined): string {
    if (value === null || value === undefined || value === '') return '—';
    return money(Number(value));
  }

  protected inSampleShare(run: BacktestRun): string {
    return `${Math.round((1 - run.outOfSampleFraction) * 100)}%`;
  }

  protected heldOutShare(run: BacktestRun): string {
    return `${Math.round(run.outOfSampleFraction * 100)}%`;
  }

  /** Beats or trails: the sentence beside the two returns. */
  protected verdict(run: BacktestRun): string {
    if (run.totalReturnPct > run.benchmarkReturnPct) {
      return 'beat buy and hold on these bars';
    }
    return 'did not beat buy and hold on these bars';
  }

  /** An SVG polyline of the equity curve, scaled to a 100×40 box. */
  protected curvePoints(run: BacktestRun): string {
    const curve = run.result?.equity_curve ?? [];
    if (curve.length < 2) return '';
    const values = curve.map((p) => Number(p.equity));
    const min = Math.min(...values);
    const max = Math.max(...values);
    const span = max - min || 1;
    return values
      .map((v, i) => {
        const x = (i / (values.length - 1)) * 100;
        const y = 40 - ((v - min) / span) * 36 - 2;
        return `${x.toFixed(2)},${y.toFixed(2)}`;
      })
      .join(' ');
  }
}
