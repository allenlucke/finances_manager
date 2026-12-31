import { NgTemplateOutlet } from '@angular/common';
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
import { MatMenuModule } from '@angular/material/menu';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { MatSelectModule } from '@angular/material/select';
import { MatSlideToggleModule } from '@angular/material/slide-toggle';
import { MatTableModule } from '@angular/material/table';
import { MatTooltipModule } from '@angular/material/tooltip';
import { ActivatedRoute, RouterLink } from '@angular/router';
import { ApiClient } from '../../core/api';
import { counted } from '../../core/words';
import { LoadState } from '../../core/load-state';
import { barTime, isoDate, shortDate, shortMoment, today } from '../../core/money';
import { heldAgainst, heldBy } from '../../core/study-models';
import { AskFirst } from '../../shared/ask-first';
import { StudiesCardComponent } from './studies-card';
import { BacktestResultComponent } from './backtest-result';
import { barsIn, dropWords, pct } from './figures';
import { ReturnBar, ReturnBarsComponent, rangeOf } from './return-bars';
import { LEADS_FROM, SymbolLeadsComponent, SymbolReturns, points } from './symbol-leads';
import { StudyComparisonComponent } from './study-comparison';
import { WORDS, Word, WordsComponent, leadWords, ruleInWords } from './strategy-words';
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
 * <p>It reads as answer, then evidence, then tools: whether anything beat holding, every question
 * asked with its results opening under its own line, and below that the forms, closed until wanted.
 * A backtest is a claim, so no return is here without the hold return beside it. A saved strategy that is switched on proposes <em>drafts</em> on a timer; the Orders card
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
    MatMenuModule,
    MatSlideToggleModule,
    NgTemplateOutlet,
    ReturnBarsComponent,
    SymbolLeadsComponent,
    StudiesCardComponent,
    StudyComparisonComponent,
    WordsComponent,
    BacktestResultComponent,
    AskAboutComponent,
  ],
  templateUrl: './strategies.html',
  styleUrl: './strategies.scss',
})
export class StrategiesComponent {
  private readonly api = inject(ApiClient);
  private readonly askFirst = inject(AskFirst);
  private readonly forms = inject(FormBuilder);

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
  /** The one run asked for: the one just run, one chosen, or the one the address names. */
  protected readonly result = new LoadState<BacktestRun>('Could not load that backtest.');
  protected readonly shown = this.result.value;
  private readonly openedKey = signal<string | null>(null);
  protected readonly running = signal(false);
  protected readonly busy = signal(false);
  /** Each refusal is said beside what was refused; one line at the top was a screen away. */
  protected readonly notice = signal<string | null>(null);
  protected readonly runNotice = signal<string | null>(null);
  protected readonly savedNotice = signal<string | null>(null);
  protected readonly testing = signal(false);
  protected readonly savedOpen = signal(false);
  protected readonly outcomes = signal<StrategyOutcome[] | null>(null);
  protected readonly removeNotice = signal<string | null>(null);
  private readonly tools = viewChild<ElementRef<HTMLDetailsElement>>('tools');
  private readonly evidence = viewChild<ElementRef<HTMLElement>>('evidence');
  protected readonly studiesCard = viewChild(StudiesCardComponent);

  protected readonly pct = pct;
  protected readonly points = points;
  protected readonly leadsFrom = LEADS_FROM;
  protected readonly barsIn = barsIn;
  protected readonly counted = counted;
  protected readonly heldAgainst = heldAgainst;
  protected readonly barTime = barTime;
  protected readonly shortMoment = shortMoment;
  protected readonly shortDate = shortDate;
  protected readonly timeframes = TIMEFRAMES;
  protected readonly strategyColumns = ['name', 'rule', 'shares', 'active', 'last', 'actions'];
  protected readonly symbolColumns = ['symbol', 'return', 'lead', 'oos', 'trades', 'actions'];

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
  protected readonly kind = signal<string>('sma_cross');
  protected readonly current = computed(() =>
    (this.catalog.value() ?? []).find((c) => c.kind === this.kind()),
  );
  /** A study runs from its own card, in the background; the rest run here and now. */
  protected readonly quick = computed(() => (this.catalog.value() ?? []).filter((c) => !c.study));
  protected readonly studies = computed(() => (this.catalog.value() ?? []).filter((c) => c.study));
  protected readonly keptRuns = computed(() => (this.questions.value() ?? []).map((q) => q.runId));
  protected readonly anyTypical = computed(() =>
    (this.questions.value() ?? []).some((q) => q.symbols > 1),
  );
  protected readonly activeCount = computed(
    () => (this.strategies.value() ?? []).filter((s) => s.active).length,
  );
  /** The question whose results are open, as the newest answer has it. */
  protected readonly opened = computed(() => {
    const key = this.openedKey();
    return (this.questions.value() ?? []).find((q) => this.keyOf(q) === key) ?? null;
  });
  /**
   * One sentence over the table, once something was put to more than one symbol. A single symbol
   * says nothing about "most symbols", so it is left out of the sentence and stays in the table.
   */
  protected readonly scoreVerdict = computed(() => {
    const asked = this.questions.value() ?? [];
    const many = asked.filter((q) => q.symbols > 1);
    const together = asked.map((q) => this.portfolioVerdict(q)).filter((said) => said !== null);
    const judged = this.judged();
    if (!judged) return null;
    const { beat, of } = judged;
    return {
      lead: beat
        ? `${beat} of ${of} beat buying and holding over the same prices. ${leadWords(beat)}`
        : many.length
          ? 'Nothing tested so far beat buying and holding on most symbols.'
          : null,
      sameRule: this.sameRule(asked.filter((q) => this.judgeable(q) && this.beatHolding(q))),
      symbols: this.symbolVerdict(many),
      portfolios: together,
    };
  });

  /**
   * Tests that beat holding and are one rule on one list over the same days, tried with other
   * settings. They stand or fall together, so they are counted and said to be close to one finding.
   */
  private sameRule(good: BacktestQuestion[]): string[] {
    const groups = new Map<string, BacktestQuestion[]>();
    for (const q of good) {
      const key = [q.kind, q.start, q.end, q.provider, q.params['universe'] ?? ''].join('|');
      groups.set(key, [...(groups.get(key) ?? []), q]);
    }
    return [...groups.values()]
      .filter((group) => group.length > 1)
      .map((group) => {
        const [{ kind, start, end }] = group;
        const n = group.length;
        const long = Date.parse(end) - Date.parse(start) > 366 * 86_400_000;
        return (
          `${n === good.length ? `All ${n}` : n} of them are one rule, ${this.labelOf(kind)}, with ` +
          `different settings over the same ${long ? 'years' : 'days'}, which is closer to one ` +
          `finding than to ${n}.`
        );
      });
  }

  private judgeable(q: BacktestQuestion): boolean {
    return q.symbols > 1 || !!q.portfolio;
  }

  protected readonly leadWords = leadWords;

  /** How many of the tests that can be judged beat holding, by the same rule as the sentence. */
  protected readonly judged = computed(() => {
    const asked = (this.questions.value() ?? []).filter((q) => this.judgeable(q));
    return asked.length
      ? {
          beat: asked.filter((q) => this.beatHolding(q)).length,
          of: asked.length,
          counts: this.whatCounts(asked),
        }
      : null;
  });

  private whatCounts(asked: BacktestQuestion[]): string {
    const together = asked.filter((q) => q.portfolio).length;
    const many = 'its rule returned more than holding on at least half its symbols';
    const list = asked.some((q) => q.portfolio?.against)
      ? 'it returned more than what it is compared with, its whole list held equally or SPY alone'
      : 'it returned more than its whole list held equally';
    const fake = asked.filter((q) => q.provider === 'fake').length;
    return (
      (together === asked.length
        ? `of the tests run as one portfolio. One counts when ${list}, `
        : together
          ? `of the tests on more than one symbol or run as one portfolio. One counts when ${many}, ` +
            `or, for a portfolio, when ${list}, `
          : `of the tests on more than one symbol. One counts when ${many}, `) +
      'over the whole period and after costs' +
      (fake ? `. ${fake} of them used fake bars` : '')
    );
  }

  protected readonly columns: Word[] = [WORDS.tested, WORDS.beat, WORDS.rule, WORDS.holding];

  /** What a rule does, in a sentence. */
  protected does(kind: string): string {
    return ruleInWords(kind, this.infoOf(kind));
  }

  /** Each rule on the scoreboard once, with what it does. */
  protected readonly rulesTested = computed<Word[]>(() =>
    [...new Set((this.questions.value() ?? []).map((q) => q.kind))]
      .map((kind) => ({ term: this.labelOf(kind), means: this.does(kind) }))
      .filter((word) => word.means),
  );

  /** From the empty screen to the form, with the keyboard on it. */
  protected firstTest(): void {
    this.testing.set(true);
    const tools = this.tools()?.nativeElement;
    if (!tools) return;
    tools.open = true;
    tools.scrollIntoView?.({ block: 'start' });
    tools.querySelector<HTMLElement>('mat-select')?.focus();
  }

  private beatHolding(q: BacktestQuestion): boolean {
    return q.portfolio ? q.beatHold > 0 : q.beatHold * 2 >= q.symbols;
  }

  /** One scale for every pair of bars. */
  protected readonly range = computed(() =>
    rangeOf(
      (this.questions.value() ?? [])
        .flatMap((q) => [q.medianReturnPct, q.medianBenchmarkReturnPct])
        .map(Number),
    ),
  );

  protected barsOf(q: BacktestQuestion): ReturnBar[] {
    return [
      { of: 'rule', value: Number(q.medianReturnPct) },
      { of: 'holding', value: Number(q.medianBenchmarkReturnPct) },
    ];
  }

  protected returnsOf(runs: BacktestRun[]): SymbolReturns[] {
    return runs.map((run) => ({
      symbol: run.symbol,
      rule: Number(run.totalReturnPct),
      holding: Number(run.benchmarkReturnPct),
    }));
  }

  private symbolVerdict(many: BacktestQuestion[]): string | null {
    const good = many.filter((q) => this.beatHolding(q));
    if (!good.length) {
      // With a portfolio that beat its list, the first sentence no longer says this.
      return many.length && this.judged()?.beat
        ? 'Nothing tested so far beat buying and holding on most symbols.'
        : null;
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
    const { held, marketReturnPct, maxDrawdownPct, holdMaxDrawdownPct } = q.portfolio;
    const market = marketReturnPct === null ? '' : `, and ${pct(marketReturnPct)} for SPY`;
    // A rule with its own funds is for falling less, so the return is only half of its answer.
    const drops = held ? dropWords(maxDrawdownPct, holdMaxDrawdownPct) : null;
    return (
      `${this.describeRule(q.kind, q.params)}${q.provider === 'fake' ? ' (fake bars)' : ''} ` +
      `${did} holding ${heldAgainst(q.portfolio)}: ${pct(q.medianReturnPct)} against ` +
      `${pct(q.medianBenchmarkReturnPct)}${market}.${drops ? ` ${drops}` : ''}`
    );
  }

  /** What a question was put to: a symbol, a number of them, or a few held out of the list. */
  protected whatOf(q: BacktestQuestion): string {
    if (q.portfolio) return `${heldBy(q.portfolio)}, held together`;
    return q.symbol ?? counted(q.symbols, 'symbol');
  }

  /** One line of the scoreboard in words, or one symbol of it, for a question about it. */
  protected askedAbout(q: BacktestQuestion, run?: BacktestRun | null): string {
    const when = `${shortDate(q.start)} to ${shortDate(q.end)}`;
    const on = run && !q.portfolio ? run.symbol : this.whatOf(q);
    return `${this.describeRule(q.kind, q.params)}, ${on}, ${barsIn(q.timeframe)}, ${when}`;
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
    if (run) this.showRun(run);
    this.form.controls.kind.valueChanges.subscribe((kind) => this.chooseKind(kind));
    // A result opens away from the form or the list that asked for it, so it is brought to the person.
    effect(() => {
      this.shown();
      const panel = this.evidence()?.nativeElement;
      panel?.focus({ preventScroll: true });
      panel?.scrollIntoView?.({ block: 'nearest' });
    });
  }

  protected reload(): void {
    this.market.run(this.api.marketStatus());
    this.catalog.run(this.api.strategyCatalog(), () =>
      this.chooseKind(this.form.controls.kind.value),
    );
    this.reloadStrategies();
    this.reloadRuns();
  }

  protected reloadStrategies(): void {
    this.strategies.run(this.api.strategies());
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
          this.runNotice.set(null);
          this.closeQuestion();
          this.openedKey.set(this.keyOf(run));
          this.shown.set(run);
          this.reloadRuns();
        },
        error: (error: Detail) => {
          this.running.set(false);
          this.runNotice.set(
            error?.error?.detail ||
              (error?.status === 503 ? 'Market data is off.' : 'The backtest could not be run.'),
          );
        },
      });
  }

  /** Only a study holds a portfolio, so that is known even when the list of rules is not. */
  protected isStudy(asked: Pick<BacktestQuestion, 'kind' | 'portfolio'>): boolean {
    return !!asked.portfolio || this.studies().some((c) => c.kind === asked.kind);
  }

  /** What a study asked. Runs with the same one are the same study, whatever their symbol. */
  protected keyOf(run: Omit<BacktestQuestion, 'runId'> | BacktestRun): string {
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

  /** A question with something to choose from before one result: its symbols, or a comparison. */
  protected hasList(q: BacktestQuestion): boolean {
    return q.symbols > 1 || !!q.portfolio;
  }

  /** Opens a question's results under its own line, or puts them away again. */
  protected toggleQuestion(asked: BacktestQuestion): void {
    const wasOpen = this.opened() === asked;
    this.closeQuestion();
    if (!wasOpen) this.openQuestion(asked);
  }

  private openQuestion(asked: BacktestQuestion): void {
    this.openedKey.set(this.keyOf(asked));
    if (this.hasList(asked)) this.loadList(asked);
    else this.showRun(asked.runId);
  }

  private closeQuestion(): void {
    this.openedKey.set(null);
    this.result.clear();
    this.questionRuns.clear();
    this.removeNotice.set(null);
    this.notice.set(null);
  }

  /** A study's comparison asks for itself. */
  private loadList(asked: BacktestQuestion): void {
    if (!this.isStudy(asked)) {
      this.questionRuns.run(this.api.backtestQuestionRuns(asked.runId));
    }
  }

  /** The results of a study that has just ended, by a run of it. */
  protected openStudy(runId: number): void {
    const asked = (this.questions.value() ?? []).find((q) => q.runId === runId);
    if (!asked) return;
    this.closeQuestion();
    this.openQuestion(asked);
  }

  /** One result, under the question it answers. */
  private showRun(id: number): void {
    this.result.clear();
    this.result.run(this.api.backtest(id), (run) => this.openedKey.set(this.keyOf(run)));
  }

  protected showSymbol(run: Pick<BacktestRun, 'id'>): void {
    this.notice.set(null);
    this.showRun(run.id);
  }

  protected backToList(): void {
    this.result.clear();
    const opened = this.opened();
    if (opened && !this.questionRuns.value()) this.loadList(opened);
  }

  protected reloadRuns(): void {
    this.questions.run(this.api.backtestQuestions(), () => {
      // An opened question may have gained or lost a symbol, or be gone.
      const opened = this.opened();
      if (!opened) {
        this.openedKey.set(null);
        this.questionRuns.clear();
      } else if (this.hasList(opened) && !this.shown()) {
        this.loadList(opened);
      }
    });
  }

  /** Asks before one result goes. Both returns are said, as everywhere a return is. */
  protected askToRemoveRun(
    of: BacktestQuestion,
    run: Pick<BacktestRun, 'id' | 'symbol' | 'totalReturnPct' | 'benchmarkReturnPct'>,
  ): void {
    this.askFirst.ask(
      {
        title: 'Remove this backtest?',
        says: [
          `${this.describeRule(of.kind, of.params)} on ${run.symbol}, ${barsIn(of.timeframe)}, ` +
            `${shortDate(of.start)} to ${shortDate(of.end)}. It returned ${pct(run.totalReturnPct)}, ` +
            `against ${pct(run.benchmarkReturnPct)} for buying and holding.`,
          'Its result, its trades and its warnings go, and this cannot be undone. Running the same test again would ask for the prices again.' +
            (of.runs > of.symbols
              ? ' If this test was run on it more than once, the run before takes its place.'
              : ''),
          'A strategy saved from it stays.',
        ],
        verb: 'Remove the backtest',
      },
      () => this.deleteRun(run.id),
    );
  }

  private deleteRun(id: number): void {
    this.api.deleteBacktest(id).subscribe({
      next: () => {
        if (this.shown()?.id === id) this.result.clear();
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
    this.api.studySummary(asked.runId).subscribe({
      next: (summary) => {
        const symbols = summary.symbols.length;
        const on = asked.portfolio
          ? `with ${asked.portfolio.held ? '' : 'the '}${this.whatOf(asked)}`
          : `on ${counted(symbols, 'symbol')}`;
        this.askFirst.ask(
          {
            title: `Remove the study of ${this.labelOf(asked.kind)}?`,
            says: [
              `${this.describeRule(asked.kind, asked.params)} ${on}, ${shortDate(asked.start)} to ` +
                `${shortDate(asked.end)}.`,
              'Every result kept for it goes, earlier runs included, and this cannot be undone. ' +
                'Running it again can take a long time.',
            ],
            verb: 'Remove the study',
          },
          () => this.removeStudy(asked, symbols),
        );
      },
      error: (error: Detail) =>
        this.removeNotice.set(error?.error?.detail || 'Could not look up that study.'),
    });
  }

  private removeStudy(asked: BacktestQuestion, symbols: number): void {
    this.api.deleteStudy(asked.runId, asked.kind, symbols).subscribe({
      next: () => {
        this.removeNotice.set(null);
        const shown = this.shown();
        if (shown && this.keyOf(shown) === this.keyOf(asked)) this.result.clear();
        this.reloadRuns();
      },
      error: (error: Detail) => {
        this.removeNotice.set(error?.error?.detail || 'Could not remove that study.');
      },
    });
  }

  protected toggle(strategy: SavedStrategy, active: boolean): void {
    this.api.setStrategyActive(strategy.id, active).subscribe({
      next: () => this.reloadStrategies(),
      error: () => {
        this.savedNotice.set('Could not change that strategy.');
        this.reloadStrategies();
      },
    });
  }

  protected askToRemove(s: SavedStrategy): void {
    this.askFirst.ask(
      {
        title: `Remove the strategy "${s.name}"?`,
        says: [
          `${this.describeRule(s.kind, s.params)} on ${s.symbol}, ${barsIn(s.timeframe)}, ` +
            `${counted(s.quantity, 'share')} a signal. It is ${s.active ? 'on, and stops proposing drafts' : 'off'}.`,
          `Its name, settings${s.notes ? ', notes' : ''} and last signal go, and this cannot be undone.`,
          'Its past backtests stay, and so do the orders it proposed.' +
            (s.active ? ' To stop it for a while, keep it and switch it off.' : ''),
        ],
        verb: 'Remove the strategy',
      },
      () => this.remove(s),
    );
  }

  private remove(strategy: SavedStrategy): void {
    this.api.deleteStrategy(strategy.id).subscribe({
      next: () => this.reloadStrategies(),
      error: () => this.savedNotice.set('Could not remove that strategy.'),
    });
  }

  protected evaluate(): void {
    if (this.busy()) return;
    this.busy.set(true);
    this.api.evaluateStrategies().subscribe({
      next: (outcomes) => {
        this.busy.set(false);
        this.savedNotice.set(null);
        this.outcomes.set(outcomes);
        this.reloadStrategies();
      },
      error: (error: Detail) => {
        this.busy.set(false);
        this.savedNotice.set(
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
    const settings = this.describeParams(kind, params);
    return settings ? `${this.labelOf(kind)} (${settings})` : this.labelOf(kind);
  }

  protected describeParams(kind: string, params: Record<string, string>): string {
    const said = Object.entries(params ?? {}).map(([name, value]) =>
      this.describeParam(kind, name, value),
    );
    // A choice is a phrase with commas of its own.
    return said.join(said.some((one) => one.includes(',')) ? '; ' : ', ');
  }

  /** "fast average 5", or a choice in its own words: "1" says nothing. */
  private describeParam(kind: string, name: string, value: string): string {
    // Kept among the settings because it is part of the question. Absent for the default list.
    if (name === 'universe') return `list: ${this.listName(value)}`;
    const spec = this.infoOf(kind)?.params.find((p) => p.name === name);
    const choice = spec?.options?.find((o) => o.value === value)?.label;
    if (choice) return choice;
    const label = spec?.label ?? name;
    // Mid-sentence, but "RSI days" stays as it is.
    const said = /^[A-Z][a-z]/.test(label) ? label[0].toLowerCase() + label.slice(1) : label;
    return `${said} ${value}`;
  }

  /** The list's own name, or its key until the names are here. */
  private listName(key: string): string {
    return (
      this.studiesCard()
        ?.universes.value()
        ?.find((u) => u.key === key)?.name ?? key
    );
  }

  protected listNameOf(q: BacktestQuestion): string | null {
    return q.params['universe'] ? this.listName(q.params['universe']) : null;
  }

  protected outcomeText(o: StrategyOutcome): string {
    if (o.orderId !== null && o.action) {
      return `${o.name}: proposed draft #${o.orderId}, ${o.action} ${o.symbol} (${o.reason}). Confirm it on the Markets screen.`;
    }
    return `${o.name}: ${o.note}${o.reason ? ` (${o.reason})` : ''}.`;
  }
}
