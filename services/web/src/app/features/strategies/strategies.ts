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
import { MatTooltipModule } from '@angular/material/tooltip';
import { ActivatedRoute, RouterLink } from '@angular/router';
import { ApiClient } from '../../core/api';
import { counted } from '../../core/words';
import { LoadState, RELOAD } from '../../core/load-state';
import { barTime, isoDate, money, shortDate, shortMoment, today } from '../../core/money';
import { sizeOfList } from '../../core/study-models';
import { StudiesCardComponent } from './studies-card';
import { StudyReportComponent } from './study-report';
import {
  BacktestQuestion,
  BacktestRun,
  MarketStatus,
  SavedStrategy,
  StrategyInfo,
  StrategyOutcome,
  TIMEFRAMES,
  Timeframe,
} from '../../core/models';
import { AskAboutComponent } from '../../shared/ask-about';
import { ScreenContext } from '../../core/screen-context';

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
    RouterLink,
    ReactiveFormsModule,
    MatCardModule,
    MatTableModule,
    MatFormFieldModule,
    MatInputModule,
    MatSelectModule,
    MatButtonModule,
    MatIconModule,
    MatTooltipModule,
    MatProgressBarModule,
    MatSlideToggleModule,
    StudiesCardComponent,
    StudyReportComponent,
    AskAboutComponent,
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
  /** Every question ever tested, one row each. Never a page of runs: a row left off looks untested. */
  protected readonly questions = new LoadState<BacktestQuestion[]>(
    'Could not load past backtests.',
  );
  /** The symbols of the opened question. */
  protected readonly questionRuns = new LoadState<BacktestRun[]>(
    'Could not load the symbols of that backtest.',
  );
  private readonly openedKey = signal<string | null>(null);
  protected readonly running = signal(false);
  protected readonly busy = signal(false);
  protected readonly notice = signal<string | null>(null);
  /** The run on display: the one just run, or one chosen from the list. */
  protected readonly shown = signal<BacktestRun | null>(null);
  protected readonly outcomes = signal<StrategyOutcome[] | null>(null);
  protected readonly saving = signal(false);
  /** The study somebody asked to remove, with its symbols as the server counts them. */
  protected readonly removing = signal<{ asked: BacktestQuestion; symbols: number } | null>(null);
  protected readonly removeNotice = signal<string | null>(null);
  protected readonly removeBusy = signal(false);
  private readonly removePanel = viewChild<ElementRef<HTMLElement>>('removePanel');
  private readonly runsPanel = viewChild<ElementRef<HTMLElement>>('runsPanel');

  protected readonly money = money;
  protected readonly counted = counted;
  protected readonly sizeOfList = sizeOfList;
  protected readonly barTime = barTime;
  protected readonly shortMoment = shortMoment;
  protected readonly shortDate = shortDate;
  protected readonly timeframes = TIMEFRAMES;
  protected readonly strategyColumns = ['name', 'rule', 'shares', 'active', 'last', 'actions'];
  protected readonly runColumns = [
    'when',
    'what',
    'period',
    'result',
    'return',
    'trades',
    'actions',
  ];
  protected readonly symbolColumns = ['symbol', 'return', 'oos', 'trades', 'actions'];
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
  /** What the studies card compares: the study on display, or the newest one kept. */
  protected readonly comparedRun = computed(() => {
    const shown = this.shown();
    if (shown && this.isStudy(shown)) return shown.id;
    return (this.questions.value() ?? []).find((q) => this.isStudy(q))?.runId ?? null;
  });
  /** The question whose symbols are listed, as the newest answer has it. */
  protected readonly opened = computed(() => {
    const key = this.openedKey();
    return (this.questions.value() ?? []).find((q) => this.question(q) === key) ?? null;
  });
  /**
   * One sentence over the table, once something was put to more than one symbol. A single symbol
   * says nothing about "most symbols", so it is left out of the sentence and stays in the table.
   */
  protected readonly scoreVerdict = computed(() => {
    const asked = this.questions.value() ?? [];
    const many = asked.filter((q) => q.symbols > 1);
    const together = asked.map((q) => this.portfolioVerdict(q)).filter((said) => said !== null);
    return (
      [this.symbolVerdict(many), ...together].filter((said) => said !== null).join(' ') || null
    );
  });

  private symbolVerdict(many: BacktestQuestion[]): string | null {
    if (!many.length) return null;
    const good = many.filter((q) => q.beatHold * 2 >= q.symbols);
    if (!good.length) {
      return 'Nothing tested so far beat buying and holding on most symbols.';
    }
    const named = good.map(
      (q) =>
        `${this.describeRule(q.kind, q.params)} on ${q.beatHold} of ${q.symbols}, ` +
        `${shortDate(q.start)} to ${shortDate(q.end)}${q.provider === 'fake' ? ' (fake bars)' : ''}`,
    );
    return `Beat buying and holding on at least half the symbols: ${named.join('; ')}.`;
  }

  /** A portfolio is one result and not a count of symbols, so it is said with all three returns. */
  private portfolioVerdict(q: BacktestQuestion): string | null {
    if (!q.portfolio) return null;
    const did = q.beatHold ? 'beat' : 'did not beat';
    return (
      `${this.describeRule(q.kind, q.params)}${q.provider === 'fake' ? ' (fake bars)' : ''} ` +
      `${did} holding all ${sizeOfList(q.portfolio)} equally: ${this.pct(q.medianReturnPct)} against ` +
      `${this.pct(q.medianBenchmarkReturnPct)}, and ${this.pct(q.portfolio.marketReturnPct)} for SPY.`
    );
  }

  /** What a question was put to: a symbol, a number of them, or a few held out of the list. */
  protected whatOf(q: BacktestQuestion): string {
    if (q.portfolio) return `top ${q.portfolio.top} of ${sizeOfList(q.portfolio)}, held together`;
    return q.symbol ?? counted(q.symbols, 'symbol');
  }

  /** One line of the scoreboard in words, for a question about it. */
  protected askedAbout(q: BacktestQuestion): string {
    const when = `${shortDate(q.start)} to ${shortDate(q.end)}`;
    return `${this.describeRule(q.kind, q.params)}, ${this.whatOf(q)}, ${q.timeframe} bars, ${when}`;
  }

  protected sizeOf(run: BacktestRun): string | null {
    const held = run.result?.study?.portfolio;
    return held ? sizeOfList(held) : null;
  }

  /** The rule and what it held. A portfolio's symbol is only what its run is kept under. */
  protected titleOf(run: BacktestRun): string {
    const held = run.result?.study?.portfolio;
    const on = held ? `, top ${held.top} of ${sizeOfList(held)}` : ` on ${run.symbol}`;
    return this.labelOf(run.kind) + on;
  }
  protected readonly allowedTimeframes = computed(() =>
    this.current()?.intraday ? this.timeframes.filter((t) => t !== '1Day') : this.timeframes,
  );
  protected readonly off = computed(() => {
    const status = this.market.value();
    return status !== null && !status.available;
  });
  protected readonly fake = computed(() => this.market.value()?.provider === 'fake');

  constructor() {
    inject(ScreenContext).describe(() => ({ 'backtest shown': this.shown()?.id }));
    this.reload();
    // A symbol's page links to one result: /strategies?run=12.
    const run = Number(inject(ActivatedRoute).snapshot.queryParamMap.get('run'));
    if (run) this.show({ id: run });
    this.form.controls.kind.valueChanges.subscribe((kind) => this.chooseKind(kind));
    // The question opens above a list that can be long, so it is brought to the person.
    effect(() => this.removePanel()?.nativeElement.focus());
    effect(() => this.runsPanel()?.nativeElement.focus());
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

  protected isStudy(run: Pick<BacktestRun, 'kind'>): boolean {
    return this.studies().some((c) => c.kind === run.kind);
  }

  /** What a study asked. Runs with the same one are the same study, whatever their symbol. */
  private question(run: Omit<BacktestQuestion, 'runId'> | BacktestRun): string {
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
    this.questions.run(this.api.backtestQuestions(), () => {
      // An opened question may have gained or lost a symbol, or be gone.
      const opened = this.opened();
      if (opened && opened.symbols > 1) this.loadSymbols(opened);
      else this.closeSymbols();
    });
  }

  /** Lists a question's symbols under the table, or puts them away again. */
  protected toggleSymbols(asked: BacktestQuestion): void {
    if (this.opened() === asked) {
      this.closeSymbols();
      return;
    }
    this.closeSymbols();
    this.openedKey.set(this.question(asked));
    this.loadSymbols(asked);
  }

  protected closeSymbols(): void {
    this.openedKey.set(null);
    this.questionRuns.clear();
  }

  protected loadSymbols(asked: BacktestQuestion): void {
    this.questionRuns.run(this.api.backtestQuestionRuns(asked.runId));
  }

  protected deleteRun(id: number): void {
    this.api.deleteBacktest(id).subscribe({
      next: () => {
        if (this.shown()?.id === id) this.shown.set(null);
        this.reloadRuns();
      },
      error: () => this.notice.set('Could not remove that backtest.'),
    });
  }

  /**
   * Asks before removing a study. The number said back is the one the server will check it against,
   * counted when asked and not when this list was read.
   */
  protected askToRemoveStudy(asked: BacktestQuestion): void {
    this.removeNotice.set(null);
    this.removing.set(null);
    this.api.studySummary(asked.runId).subscribe({
      next: (summary) => this.removing.set({ asked, symbols: summary.symbols.length }),
      error: (error: Detail) =>
        this.removeNotice.set(error?.error?.detail || 'Could not look up that study.'),
    });
  }

  protected removeStudy(): void {
    const removing = this.removing();
    if (!removing || this.removeBusy()) return;
    const { asked, symbols } = removing;
    this.removeBusy.set(true);
    this.api.deleteStudy(asked.runId, asked.kind, symbols).subscribe({
      next: () => {
        this.removeBusy.set(false);
        this.removing.set(null);
        this.removeNotice.set(null);
        const shown = this.shown();
        if (shown && this.question(shown) === this.question(asked)) this.shown.set(null);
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

  protected infoOf(kind: string): StrategyInfo | undefined {
    return (this.catalog.value() ?? []).find((c) => c.kind === kind);
  }

  protected labelOf(kind: string): string {
    return this.infoOf(kind)?.label ?? kind;
  }

  protected describeRule(kind: string, params: Record<string, string>): string {
    const entries = Object.entries(params ?? {});
    return entries.length
      ? `${this.labelOf(kind)} (${entries.map(([k, v]) => this.describeParam(kind, k, v)).join(', ')})`
      : this.labelOf(kind);
  }

  /** "fast 5", or a choice in its own words: "1" says nothing. */
  private describeParam(kind: string, name: string, value: string): string {
    // Kept among the settings because it is part of the question. Absent for the default list.
    if (name === 'universe') return `list ${value}`;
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
    const size = this.sizeOf(run);
    const held = size ? `holding all ${size} equally` : 'buy and hold';
    if (run.totalReturnPct > run.benchmarkReturnPct) {
      return `beat ${held} on these bars`;
    }
    return `did not beat ${held} on these bars`;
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
