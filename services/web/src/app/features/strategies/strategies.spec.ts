import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { ActivatedRoute, convertToParamMap, provideRouter } from '@angular/router';
import { StrategiesComponent } from './strategies';
import { answerAsked, asked as question } from '../../shared/ask-first.testing';

/**
 * A backtest is a claim: the screen must show its doubts before its numbers and buy-and-hold
 * beside the strategy, and a strategy must read as something that proposes, never trades.
 */
describe('StrategiesComponent', () => {
  let backend: HttpTestingController;
  let fixture: ReturnType<typeof TestBed.createComponent<StrategiesComponent>>;
  let component: Record<string, any>;

  const element = () => fixture.nativeElement as HTMLElement;
  const text = () => (element().textContent ?? '').replace(/\s+/g, ' ');
  const labelOf = (b: HTMLButtonElement) =>
    [...b.childNodes]
      .filter((n) => (n as Element).tagName !== 'MAT-ICON')
      .map((n) => n.textContent ?? '')
      .join('')
      .replace(/\s+/g, ' ')
      .trim();
  /** The innermost thing shown only sometimes that this is in, or null when it is on the screen. */
  const hiddenAround = (found: Element | null | undefined) =>
    found?.closest('details:not([open])') ?? null;
  const open = (name: string) => {
    element()
      .querySelector<HTMLButtonElement>(`[aria-label^="Show the results of ${name}"]`)!
      .click();
    fixture.detectChanges();
  };
  /** Opens or closes the part with this heading, as a click on its summary does. */
  const fold = (name: string) =>
    [...element().querySelectorAll('details')].find(
      (d) => d.querySelector('summary h2')?.textContent?.trim() === name,
    );
  /** What a row's menu offers, by its words. The menu is drawn outside the screen's own element. */
  const pick = (menu: string, label: string) => {
    element().querySelector<HTMLButtonElement>(`[aria-label="${menu}"]`)!.click();
    fixture.detectChanges();
    [...document.querySelectorAll<HTMLButtonElement>('.mat-mdc-menu-panel button')]
      .find((b) => b.textContent?.includes(label))!
      .click();
  };
  const tiles = () =>
    [...element().querySelectorAll('.page > .strip > div')].map((t) =>
      [...t.querySelectorAll('dt, dd:not([aria-hidden])')]
        .map((c) => c.textContent?.replace(/\s+/g, ' ').trim())
        .join('|'),
    );
  const button = (label: string) =>
    [...element().querySelectorAll('button')].find((b) => labelOf(b).startsWith(label));

  const fakeStatus = {
    provider: 'fake',
    available: true,
    detail: null,
    scheduled: false,
    refreshEvery: 'PT5M',
    notifierConfigured: false,
    lastRefreshAt: null,
    lastRefreshOutcome: null,
  };
  const catalog = [
    {
      kind: 'sma_cross',
      label: 'Moving-average crossover',
      description: 'Long while the fast average is above the slow one.',
      intraday: false,
      params: [
        {
          name: 'fast',
          label: 'Fast average',
          type: 'int',
          description: 'Bars',
          default: '10',
          min: '2',
          max: '500',
        },
        {
          name: 'slow',
          label: 'Slow average',
          type: 'int',
          description: 'Bars',
          default: '30',
          min: '3',
          max: '1000',
        },
      ],
    },
    {
      kind: 'opening_range_breakout',
      label: 'Opening-range breakout',
      description: 'Intraday.',
      intraday: true,
      params: [
        {
          name: 'range_minutes',
          label: 'Opening range',
          type: 'int',
          description: 'Minutes',
          default: '30',
          min: '5',
          max: '120',
        },
      ],
    },
  ];
  const run = {
    id: 3,
    strategyId: null,
    kind: 'sma_cross',
    params: { fast: '10', slow: '30' },
    symbol: 'AAPL',
    timeframe: '1Day',
    start: '2025-09-26',
    end: '2026-09-26',
    initialCash: 10000,
    slippageBps: 5,
    commission: 0,
    outOfSampleFraction: 0.3,
    provider: 'fake',
    bars: 250,
    trades: 7,
    dayTrades: 0,
    totalReturnPct: 3.1,
    benchmarkReturnPct: 8.25,
    maxDrawdownPct: 6.4,
    sharpe: 0.61,
    finalEquity: 10310,
    inSampleReturnPct: 5,
    outOfSampleReturnPct: -1.8,
    warnings: [
      'These bars are fake: a deterministic random walk from the fake provider. The result says nothing about any market.',
      'Buy and hold returned 8.25% over the same bars; the strategy returned 3.10%.',
    ],
    createdAt: '2026-09-26T15:00:00Z',
    result: {
      provider: 'fake',
      strategy: 'sma_cross',
      params: { fast: '10', slow: '30' },
      symbol: 'AAPL',
      timeframe: '1Day',
      start: '2025-09-26',
      end: '2026-09-26',
      metrics: {
        bars: 250,
        trades: 7,
        total_return_pct: '3.10',
        benchmark_return_pct: '8.25',
        max_drawdown_pct: '6.40',
        win_rate_pct: '42.86',
        profit_factor: '1.21',
        avg_trade_pct: '0.44',
        exposure_pct: '51.06',
        sharpe: 0.61,
        final_equity: '10310.00',
        day_trades: 0,
      },
      in_sample: {
        bars: 175,
        trades: 5,
        total_return_pct: '5.00',
        benchmark_return_pct: '6.00',
        max_drawdown_pct: '4.00',
        win_rate_pct: null,
        profit_factor: null,
        avg_trade_pct: null,
        exposure_pct: '50.00',
        sharpe: null,
        final_equity: '10500.00',
        day_trades: 0,
      },
      out_of_sample: {
        bars: 75,
        trades: 2,
        total_return_pct: '-1.80',
        benchmark_return_pct: '2.10',
        max_drawdown_pct: '3.00',
        win_rate_pct: null,
        profit_factor: null,
        avg_trade_pct: null,
        exposure_pct: '53.00',
        sharpe: null,
        final_equity: '9820.00',
        day_trades: 0,
      },
      equity_curve: [
        { ts: '2025-09-26T20:00:00Z', equity: '10000.00' },
        { ts: '2026-09-26T20:00:00Z', equity: '10310.00' },
      ],
      trades: [
        {
          entered_at: '2026-02-02T14:30:00Z',
          exited_at: '2026-02-20T14:30:00Z',
          quantity: 52,
          entry_price: '190.1000',
          exit_price: '193.0000',
          pnl: '150.80',
          return_pct: '1.53',
          reason_in: 'SMA10 crossed above SMA30',
          reason_out: 'SMA10 crossed below SMA30',
          same_day: false,
        },
      ],
      warnings: [],
    },
  };
  const saved = {
    id: 4,
    name: 'Fast cross',
    kind: 'sma_cross',
    params: { fast: '5', slow: '20' },
    symbol: 'AAPL',
    timeframe: '1Day',
    quantity: 3,
    active: false,
    notes: 'on paper first',
    lastEvaluatedAt: null,
    lastEvaluation: null,
    lastSignalAt: '2026-09-25T20:00:00Z',
    lastSignal: 'buy: SMA5 crossed above SMA20',
    createdAt: '2026-09-26T15:00:00Z',
  };

  /** One line of the scoreboard: by default the one-symbol question `run` answers. */
  const asked = {
    runId: 3,
    kind: 'sma_cross',
    params: { fast: '10', slow: '30' },
    timeframe: '1Day',
    start: '2025-09-26',
    end: '2026-09-26',
    initialCash: 10000,
    slippageBps: 5,
    commission: 0,
    outOfSampleFraction: 0.3,
    provider: 'fake',
    symbols: 1,
    runs: 1,
    madeMoney: 1,
    beatHold: 0,
    medianReturnPct: 3.1,
    medianBenchmarkReturnPct: 8.25,
    trades: 7,
    createdAt: '2026-09-26T15:00:00Z',
    symbol: 'AAPL' as string | null,
    outOfSampleReturnPct: -1.8 as number | null,
    warnings: ['One.', 'Two.'] as string[] | null,
  };
  /** The same rule put to fifty symbols, one of them twice. */
  const onFifty = {
    ...asked,
    runId: 70,
    params: { fast: '20', slow: '50' },
    provider: 'alpaca',
    symbols: 50,
    runs: 51,
    madeMoney: 41,
    beatHold: 6,
    medianReturnPct: 60.5,
    medianBenchmarkReturnPct: 210.25,
    trades: 900,
    symbol: null,
    outOfSampleReturnPct: null,
    warnings: null,
  };

  type Answer = { body: unknown; status?: number };
  function answerAll(overrides: Partial<Record<string, Answer>> = {}) {
    const answers: Record<string, Answer> = {
      '/api/v1/market/status': { body: fakeStatus },
      '/api/v1/strategies/catalog': { body: catalog },
      '/api/v1/strategies': { body: [] },
      '/api/v1/backtests/questions': { body: [] },
      ...overrides,
    };
    for (const [path, answer] of Object.entries(answers)) {
      const pending = backend.match((r) => r.url === path);
      expect(pending.length, path).toBeGreaterThan(0);
      const status = answer.status ?? 200;
      for (const request of pending) {
        request.flush(answer.body as never, {
          status,
          statusText: status === 200 ? 'OK' : 'Error',
        });
      }
    }
  }

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        provideZonelessChangeDetection(),
        provideHttpClient(),
        provideHttpClientTesting(),
        provideRouter([]),
      ],
    });
    fixture = TestBed.createComponent(StrategiesComponent);
    component = fixture.componentInstance as unknown as Record<string, any>;
    backend = TestBed.inject(HttpTestingController);
  });

  afterEach(() => backend.verify());

  describe('reads as answer, then evidence, then tools', () => {
    const heading = (words: string) =>
      [...element().querySelectorAll('h1, h2, h3')].find((h) => h.textContent?.trim() === words);
    const before = (a: Element, b: Element) =>
      !!(a.compareDocumentPosition(b) & Node.DOCUMENT_POSITION_FOLLOWING);

    it('puts the verdict and the scoreboard above the forms', () => {
      answerAll({
        '/api/v1/backtests/questions': { body: [onFifty] },
        '/api/v1/strategies': { body: [saved] },
      });
      fixture.detectChanges();

      const verdict = element().querySelector('[aria-label="Verdict"]')!;
      expect(verdict.textContent).toContain(
        'Nothing tested so far beat buying and holding on most symbols.',
      );
      expect(element().querySelector('mat-card')!.contains(verdict)).toBe(true);
      expect(hiddenAround(verdict)).toBeNull();
      const table = element().querySelector('table.score')!;
      const form = element().querySelector('form')!;
      expect(before(verdict, table)).toBe(true);
      expect(before(table, form)).toBe(true);
      expect([...element().querySelectorAll('h2')].map((h) => h.textContent?.trim())).toEqual([
        'What has been tested',
        'Test something new',
        'Saved strategies',
      ]);
    });

    it('opens on what was kept, how much of it beat holding, and what is saved', () => {
      answerAll({
        '/api/v1/backtests/questions': { body: [onFifty, asked] },
        '/api/v1/strategies': { body: [saved] },
      });
      fixture.detectChanges();
      expect(tiles()).toEqual([
        'Tests kept|2|each a rule and its settings over one stretch of days',
        `Beat buying and holding|${onFifty.beatHold * 2 >= onFifty.symbols ? 1 : 0} of 1|` +
          'of the tests on more than one symbol. One counts when its rule returned more than holding ' +
          'on at least half its symbols, over the whole period and after costs',
        'Saved strategies|1|0 on, proposing drafts',
      ]);
    });

    it('says what is counted when a portfolio or fake bars are among them, and that it is no promise', () => {
      const claim = 'A rule that beat holding here is a claim about past prices, not a promise.';
      const portfolio = { top: 5, held: 5, of: 50, marketReturnPct: 1 };
      answerAll({
        '/api/v1/backtests/questions': {
          body: [
            { ...onFifty, provider: 'fake' },
            { ...onFifty, runId: 72, symbols: 1, beatHold: 1, portfolio },
            asked,
          ],
        },
      });
      fixture.detectChanges();
      expect(tiles()[1]).toContain(
        'of 2|of the tests on more than one symbol or run as one portfolio.',
      );
      expect(tiles()[1]).toContain(
        'or, for a portfolio, when it returned more than its whole list',
      );
      expect(tiles()[1]).toContain('1 of them used fake bars');
      expect(text()).toContain(claim);
      expect(text()).toContain(
        'some beat holding by chance. How many would is not worked out here',
      );

      fixture = TestBed.createComponent(StrategiesComponent);
      fixture.detectChanges();
      answerAll({ '/api/v1/backtests/questions': { body: [asked] } });
      fixture.detectChanges();
      // With nothing counted there is no claim to doubt.
      expect(text()).not.toContain(claim);
    });

    it('explains the rules tested and every column, by keyboard, by pointer and in a fold', () => {
      answerAll({ '/api/v1/backtests/questions': { body: [onFifty, asked] } });
      fixture.detectChanges();
      const headings = [...element().querySelectorAll('.score > thead th[tabindex="0"]')];
      expect(headings.map((h) => h.textContent?.trim())).toEqual([
        'Tested on',
        'Did it beat holding?',
        'Rule returned',
        'Holding returned',
      ]);
      const words = element().querySelector('app-words')!;
      expect(words.querySelector('summary')!.textContent).toBe(
        'What the rules and the columns mean',
      );
      const terms = [...words.querySelectorAll('dt')].map((d) => d.textContent);
      // The rule once, though it was asked about twice.
      expect(terms).toEqual([
        'Moving-average crossover',
        ...headings.map((h) => h.textContent?.trim()),
      ]);
      expect(words.textContent).toContain(
        'Holds while the average price of the last few days is above the average of a longer stretch',
      );
      expect(words.textContent).not.toContain('Buys at every close');
    });

    it('the empty screen says what to do first and what it will show, and takes you there', () => {
      answerAll();
      fixture.detectChanges();
      expect(text()).toContain('Start with one rule on one symbol you know, such as SPY');
      expect(text()).toContain('The first result shows what the rule made beside what buying and');
      const form = element().querySelector<HTMLDetailsElement>('.tool details')!;
      expect(form.open).toBe(false);
      button('Set up a first test')!.click();
      fixture.detectChanges();
      expect(form.open).toBe(true);
      expect(form.querySelector('app-words')!.textContent).toContain('100 bps is 1%');
      expect(form.contains(document.activeElement)).toBe(true);

      fixture = TestBed.createComponent(StrategiesComponent);
      fixture.detectChanges();
      answerAll({ '/api/v1/backtests/questions': { body: [asked] } });
      fixture.detectChanges();
      expect(text()).not.toContain('Start with one rule on one symbol');
      expect(button('Set up a first test')).toBeUndefined();
    });

    it('a part that could not be asked has no figure at the top, and one symbol is no verdict', () => {
      answerAll({
        '/api/v1/backtests/questions': { body: [asked] },
        '/api/v1/strategies': { body: null, status: 500 },
      });
      fixture.detectChanges();
      expect(tiles()).toEqual([
        'Tests kept|1|each a rule and its settings over one stretch of days',
      ]);
    });

    it('draws both returns of a test from one zero, the rule over holding', () => {
      answerAll({
        '/api/v1/backtests/questions': {
          body: [
            { ...asked, medianReturnPct: -10, medianBenchmarkReturnPct: 30 },
            {
              ...asked,
              runId: 4,
              start: '2024-01-02',
              medianReturnPct: 10,
              medianBenchmarkReturnPct: 0,
            },
          ],
        },
      });
      fixture.detectChanges();
      const bars = [...element().querySelectorAll('.drawn')].map((cell) =>
        [...cell.querySelectorAll<HTMLElement>('i')].map((i) => [
          i.className,
          i.style.left,
          i.style.width,
        ]),
      );
      // From -10 to +30 is the whole width, so zero is a quarter of the way along.
      expect(bars).toEqual([
        [
          ['rule', '0%', '25%'],
          ['holding', '25%', '75%'],
        ],
        [
          ['rule', '25%', '25%'],
          ['holding', '25%', '0%'],
        ],
      ]);
      expect(text()).toContain('Holding, over the same prices');
    });

    it('keeps the forms closed until wanted, and what was typed when closed again', () => {
      answerAll();
      fixture.detectChanges();
      expect(heading('Run a backtest')).toBeDefined();
      expect(hiddenAround(heading('Run a backtest'))).not.toBeNull();

      const forms = fold('Test something new')!;
      forms.open = true;
      forms.dispatchEvent(new Event('toggle'));
      fixture.detectChanges();
      expect(hiddenAround(heading('Run a backtest'))).toBeNull();
      component['form'].patchValue({ symbol: 'AAPL' });

      forms.open = false;
      forms.dispatchEvent(new Event('toggle'));
      fixture.detectChanges();
      expect(hiddenAround(heading('Run a backtest'))).not.toBeNull();
      expect(component['form'].controls.symbol.value).toBe('AAPL');
    });

    it('says in one sentence that nothing is saved and what saving is, with no card for it', () => {
      const none = 'No saved strategies. A saved strategy is a rule kept from a backtest';
      fixture.detectChanges();
      expect(text()).toContain('Loading saved strategies');
      expect(text()).not.toContain(none);
      answerAll();
      fixture.detectChanges();
      expect(text()).toContain(none);
      expect(text()).not.toContain('Loading saved strategies');
      expect(heading('Saved strategies')).toBeUndefined();
      expect(button('Evaluate now')).toBeUndefined();
    });

    it('a failed request for saved strategies is not "none saved"', () => {
      answerAll({ '/api/v1/strategies': { body: null, status: 500 } });
      fixture.detectChanges();
      expect(text()).toContain('Could not load strategies.');
      expect(text()).not.toContain('No saved strategies');
    });

    it('a list of rules that failed is said where the rules are named', () => {
      answerAll({
        '/api/v1/strategies/catalog': { body: null, status: 500 },
        '/api/v1/backtests/questions': { body: [onFifty] },
      });
      fixture.detectChanges();
      const said = [...element().querySelectorAll('[role="alert"]')].filter(
        (a) => !hiddenAround(a),
      );
      expect(said.map((a) => a.textContent)).toEqual([
        'Could not load the strategy list. Reload the page to try again.',
      ]);
    });
  });

  it('says market data is off, in text, and will not run', () => {
    answerAll({
      '/api/v1/strategies': { body: [saved] },
      '/api/v1/market/status': {
        body: {
          ...fakeStatus,
          provider: 'none',
          available: false,
          detail: "MARKET_DATA_PROVIDER is 'none'.",
        },
      },
    });
    fixture.detectChanges();

    expect(text()).toContain('Market data is off');
    expect(text()).toContain('MARKET_DATA_PROVIDER');
    expect(button('Run backtest')?.disabled).toBe(true);
    expect(button('Evaluate now')?.disabled).toBe(true);
  });

  it("shows the chosen strategy's parameters with their defaults, and keeps intraday rules off daily bars", () => {
    answerAll();
    fixture.detectChanges();

    expect(text()).toContain('These are fake bars');
    expect(text()).toContain('Fast average');
    expect(component['params'].controls['fast'].value).toBe('10');
    expect(component['params'].controls['slow'].value).toBe('30');

    component['form'].controls.kind.setValue('opening_range_breakout');
    fixture.detectChanges();

    expect(component['params'].controls['range_minutes'].value).toBe('30');
    expect(component['params'].controls['fast']).toBeUndefined();
    expect(component['allowedTimeframes']()).not.toContain('1Day');
    expect(component['form'].controls.timeframe.value).toBe('15Min');
  });

  it('runs with strings, then shows the doubts before the numbers and buy-and-hold beside the return', () => {
    answerAll();
    fixture.detectChanges();
    component['form'].patchValue({ symbol: 'aapl', start: '2025-09-26', end: '2026-09-26' });
    component['params'].controls['fast'].setValue('5');
    fixture.detectChanges();

    button('Run backtest')!.click();

    const request = backend.expectOne('/api/v1/backtests');
    expect(request.request.method).toBe('POST');
    expect(request.request.body).toEqual({
      kind: 'sma_cross',
      params: { fast: '5', slow: '30' },
      symbol: 'AAPL',
      timeframe: '1Day',
      start: '2025-09-26',
      end: '2026-09-26',
      initialCash: '10000',
      slippageBps: '5',
      commission: '0',
      outOfSampleFraction: '0.3',
      strategyId: null,
    });
    request.flush(run);
    backend.expectOne('/api/v1/backtests/questions').flush([asked]);
    fixture.detectChanges();

    const body = (element().querySelector('app-backtest-result')!.textContent ?? '').replace(
      /\s+/g,
      ' ',
    );
    expect(body).toContain('Read these before the numbers');
    expect(body).toContain('These bars are fake');
    expect(body.indexOf('Read these before the numbers')).toBeLessThan(body.indexOf('+3.10%'));
    expect(body).toContain('+3.10%');
    expect(body).toContain('+8.25%');
    expect(body).toContain('did not beat buy and hold');
    expect(body).toContain('-6.40%');
    expect(body).toContain('Last 30%, held out');
    expect(body).toContain('-1.80%');
    expect(body).toContain('SMA10 crossed above SMA30');
    // The account drawn on a dollar axis, with its figures, and holding's return in the same breath.
    expect(element().querySelector('app-time-chart polyline')).not.toBeNull();
    expect(body).toContain('Sep 26, 2025$10,000.00');
    expect(body).toContain('only where it ended: +8.25% over the same bars.');
    const name = element().querySelector<HTMLInputElement>('input[formcontrolname="name"]')!;
    expect(name.value).toBe('Moving-average crossover on AAPL');
    // It opened under its own line of the scoreboard, and only there.
    expect(element().querySelectorAll('app-backtest-result')).toHaveLength(1);
    expect(element().querySelector('tr.asked.open + tr.evidence app-backtest-result')).not.toBe(
      null,
    );
  });

  it('a refused backtest says why, and nothing is said once one runs', () => {
    answerAll();
    fixture.detectChanges();
    component['form'].patchValue({ symbol: 't' });
    fixture.detectChanges();
    const why = 'Only 12 bars for T at 1Day; Moving-average crossover needs at least 33.';
    expect(text()).not.toContain(why);

    button('Run backtest')!.click();
    backend
      .expectOne('/api/v1/backtests')
      .flush({ detail: why }, { status: 422, statusText: 'Unprocessable' });
    fixture.detectChanges();
    expect(text()).toContain(why);

    button('Run backtest')!.click();
    backend.expectOne((r) => r.url === '/api/v1/backtests' && r.method === 'POST').flush(run);
    backend.expectOne('/api/v1/backtests/questions').flush([asked]);
    fixture.detectChanges();
    expect(text()).not.toContain(why);
  });

  it('a saved strategy reads as off or proposing, with its last word; switching it on is a PUT', () => {
    answerAll({ '/api/v1/strategies': { body: [saved] } });
    fixture.detectChanges();

    expect(text()).toContain('Fast cross');
    expect(text()).toContain('Moving-average crossover (fast average 5, slow average 20)');
    expect(text()).toContain('off');
    expect(text()).toContain('never asked');
    expect(text()).toContain('last signal buy: SMA5 crossed above SMA20');

    component['toggle'](saved, true);
    const request = backend.expectOne('/api/v1/strategies/4/active');
    expect(request.request.method).toBe('PUT');
    expect(request.request.body).toEqual({ active: true });
    request.flush({ ...saved, active: true });
    backend.expectOne('/api/v1/strategies').flush([{ ...saved, active: true }]);
    fixture.detectChanges();

    expect(text()).toContain('proposing drafts');
  });

  it('a saved strategy is removed from its menu, and a refusal opens the part and says so', () => {
    answerAll({ '/api/v1/strategies': { body: [saved] } });
    fixture.detectChanges();
    expect(fold('Saved strategies')!.open).toBe(false);
    pick('More for Fast cross', 'Remove this strategy');
    expect(question()).toContain(
      'Remove the strategy "Fast cross"? Moving-average crossover (fast average 5, slow average 20) ' +
        'on AAPL, daily bars, 3 shares a signal. It is off.',
    );
    expect(question()).toContain('Its past backtests stay, and so do the orders it proposed.');
    answerAsked('keep');
    backend.expectNone('/api/v1/strategies/4');
    expect(question()).toBeNull();

    pick('More for Fast cross', 'Remove this strategy');
    answerAsked('yes');
    const gone = backend.expectOne('/api/v1/strategies/4');
    expect(gone.request.method).toBe('DELETE');
    gone.flush(null, { status: 500, statusText: 'down' });
    fixture.detectChanges();
    expect(fold('Saved strategies')!.open).toBe(true);
    expect(text()).toContain('Could not remove that strategy.');
  });

  it('evaluate now says what each strategy did, and points at the draft', () => {
    answerAll({ '/api/v1/strategies': { body: [saved] } });
    fixture.detectChanges();

    button('Evaluate now')!.click();
    backend.expectOne('/api/v1/strategies/evaluate').flush([
      {
        strategyId: 4,
        name: 'Fast cross',
        symbol: 'AAPL',
        action: 'buy',
        reason: 'SMA5 crossed above SMA20',
        orderId: 7,
        note: 'draft proposed',
      },
    ]);
    backend.expectOne('/api/v1/strategies').flush([saved]);
    fixture.detectChanges();

    expect(text()).toContain(
      'Fast cross: proposed draft #7, buy AAPL (SMA5 crossed above SMA20). Confirm it on the Markets screen.',
    );
  });

  it('opens the one result its address names, and none when it names none', () => {
    answerAll();
    fixture.detectChanges();
    expect(text()).not.toContain('Buy and hold returned 8.25%');

    TestBed.resetTestingModule();
    TestBed.configureTestingModule({
      providers: [
        provideZonelessChangeDetection(),
        provideHttpClient(),
        provideHttpClientTesting(),
        provideRouter([]),
        {
          provide: ActivatedRoute,
          useValue: { snapshot: { queryParamMap: convertToParamMap({ run: '3' }) } },
        },
      ],
    });
    fixture = TestBed.createComponent(StrategiesComponent);
    backend = TestBed.inject(HttpTestingController);
    backend.expectOne('/api/v1/backtests/3').flush(run);
    answerAll();
    fixture.detectChanges();
    expect(text()).toContain('Buy and hold returned 8.25%');
  });

  it('a failed backtests request is a sentence, not "No backtests yet"', () => {
    answerAll({ '/api/v1/backtests/questions': { body: null, status: 500 } });
    fixture.detectChanges();

    expect(text()).toContain('Could not load past backtests');
    expect(text()).not.toContain('No backtests yet');
    expect(text()).not.toContain('Loading past backtests');
    expect(element().querySelector('mat-card [role="alert"]')?.textContent).toContain(
      'Could not load past backtests',
    );
    expect(element().querySelector('table.score')).toBeNull();
    expect(element().querySelector('[aria-label="Verdict"]')).toBeNull();
  });

  describe('what has been tested', () => {
    const nothing = 'Nothing tested so far beat buying and holding on most symbols.';
    const rows = () =>
      [...element().querySelectorAll('tr.asked')].map((r) =>
        (r.textContent ?? '').replace(/\s+/g, ' '),
      );
    const symbolRows = () =>
      [...element().querySelectorAll('tr.mat-mdc-row')].map((r) =>
        (r.textContent ?? '').replace(/\s+/g, ' '),
      );
    const showing = (...questions: object[]) => {
      answerAll({ '/api/v1/backtests/questions': { body: questions } });
      fixture.detectChanges();
    };
    const runsOf = (id: number) => `/api/v1/backtests/questions/${id}/runs`;

    it('says it is loading, and only then that there is nothing', () => {
      fixture.detectChanges();
      expect(text()).toContain('Loading past backtests');
      expect(text()).not.toContain('No backtests yet');

      showing();
      expect(text()).toContain('No backtests yet');
      expect(text()).not.toContain('Loading past backtests');
      expect(text()).not.toContain(nothing);
    });

    it('has one line per question, with the hold return beside every return', () => {
      showing(onFifty, asked);

      expect(rows()).toHaveLength(2);
      expect(rows()[0]).toContain('Moving-average crossover');
      expect(rows()[0]).toContain('fast average 20, slow average 50');
      expect(rows()[0]).toContain('Sep 26, 2025 to Sep 26, 2026 · daily bars');
      expect(rows()[0]).toContain('50 symbols');
      expect(rows()[0]).toContain('6 of 50');
      expect(rows()[0]).toMatch(/\+60\.50%\s*typical\s*\+210\.25%\s*typical/);
      expect(rows()[0]).not.toContain('fake bars');
      // One symbol keeps its own run's figures, and nothing about "of 1".
      expect(rows()[1]).toContain('AAPL');
      expect(rows()[1]).toMatch(/no\s*\+3\.10%\s*\+8\.25%/);
      expect(rows()[1]).toContain('fake bars');
      expect(rows()[1]).toContain('2 things to doubt');
      expect(rows()[1]).not.toContain('of 1');
      expect(rows()[1]).not.toContain('typical');
      // Only the line about one symbol leads to a symbol's page.
      const links = [...element().querySelectorAll('a[href^="/markets/"]')];
      expect(links.map((a) => a.getAttribute('href'))).toEqual(['/markets/AAPL']);
    });

    it('says nothing beat holding only when that is so of every one put to many symbols', () => {
      showing(onFifty, { ...onFifty, runId: 71, params: { fast: '5', slow: '9' }, beatHold: 24 });
      expect(text()).toContain(nothing);
    });

    it('names what did beat holding, and does not say that nothing did', () => {
      showing(onFifty, { ...onFifty, runId: 71, params: { fast: '5', slow: '9' }, beatHold: 25 });
      expect(text()).not.toContain(nothing);
      expect(text()).toContain(
        'Beat buying and holding on at least half the symbols: Moving-average crossover ' +
          '(fast average 5, slow average 9) on 25 of 50, Sep 26, 2025 to Sep 26, 2026.',
      );
    });

    const lead = () => element().querySelector('[aria-label="Verdict"] .lead')?.textContent?.trim();
    const verdict = () =>
      element().querySelector('[aria-label="Verdict"]')!.textContent!.replace(/\s+/g, ' ');

    it('opens on how many beat holding, and calls each a lead and not a result', () => {
      const other = { ...onFifty, runId: 73, kind: 'rsi_reversion', beatHold: 30 };
      showing(onFifty, { ...onFifty, runId: 71, params: { fast: '5' }, beatHold: 25 }, other);
      expect(lead()).toBe(
        '2 of 3 beat buying and holding over the same prices. ' +
          'Each is a lead worth testing further, not a result.',
      );
      expect(tiles()[1]).toContain('2 of 3|');
      expect(tiles()[1]).toContain('|Each is a lead worth testing further, not a result.');
      // Two different rules are two findings.
      expect(text()).not.toContain('closer to one finding');
    });

    it('says one lead in the singular, and none at all when nothing beat holding', () => {
      showing(onFifty, { ...onFifty, runId: 71, params: { fast: '5' }, beatHold: 25 });
      expect(lead()).toBe(
        '1 of 2 beat buying and holding over the same prices. ' +
          'It is a lead worth testing further, not a result.',
      );

      fixture = TestBed.createComponent(StrategiesComponent);
      fixture.detectChanges();
      showing(onFifty);
      expect(lead()).toBe(nothing);
      expect(text()).not.toContain('a lead worth testing further');
    });

    it('says how many of the leads are one rule with other settings over the same years', () => {
      const years = { start: '2016-01-04', end: '2025-12-30', beatHold: 40 };
      const one = (runId: number, more: object) => ({ ...onFifty, ...years, runId, ...more });
      showing(
        one(81, { params: { fast: '5' } }),
        one(82, { params: { fast: '10' } }),
        one(83, { params: { fast: '15' } }),
        // The same rule, but it did not beat holding, was over other days, or was on another list.
        one(84, { params: { fast: '20' }, beatHold: 3 }),
        one(85, { params: { fast: '20' }, start: '2020-01-02' }),
        one(86, { params: { fast: '20', universe: 'funds_2016' } }),
        one(87, { kind: 'rsi_reversion' }),
      );
      expect(lead()).toContain('6 of 7 beat');
      expect(verdict()).toContain(
        '3 of them are one rule, Moving-average crossover, with different settings over the same ' +
          'years, which is closer to one finding than to 3.',
      );
      expect(verdict().match(/closer to one finding/g)).toHaveLength(1);
    });

    it('draws the rule less holding for each symbol, sorted, with the same figures folded', () => {
      showing({ ...onFifty, symbols: 3, beatHold: 1 });
      open('Moving-average crossover');
      const on = (symbol: string, rule: number, hold: number) => ({
        ...run,
        id: symbol.charCodeAt(0),
        symbol,
        totalReturnPct: rule,
        benchmarkReturnPct: hold,
      });
      backend.expectOne(runsOf(70)).flush([on('AAA', 2, 12), on('BBB', 9, 4.5), on('CCC', 1, 3)]);
      fixture.detectChanges();
      const chart = element().querySelector('app-symbol-leads')!;
      const bars = [...chart.querySelectorAll('path')].map((b) => b.getAttribute('class'));
      expect(bars).toEqual(['bar ahead', 'bar behind', 'bar behind']);
      expect([...chart.querySelectorAll('text.name')].map((t) => t.textContent)).toEqual([
        'BBB',
        'CCC',
        'AAA',
      ]);
      chart.querySelector('svg')!.dispatchEvent(new KeyboardEvent('keydown', { key: 'End' }));
      fixture.detectChanges();
      expect(chart.querySelector('[aria-live]')!.textContent!.replace(/\s+/g, ' ')).toContain(
        'AAA: -10.0 points. Rule +2.00%, holding +12.00%.',
      );
      const fold = [...element().querySelectorAll('tr.evidence details')].find((d) =>
        d.querySelector('summary')!.textContent!.includes("Every symbol's figures"),
      )!;
      expect(fold.querySelectorAll('tr.mat-mdc-row')).toHaveLength(3);
      expect(fold.textContent).toContain('+4.5 points');
      expect(text()).toContain('Do not pick one from this table.');
    });

    it('draws no graph of two symbols, whose table says it at a glance', () => {
      showing(onFifty);
      open('Moving-average crossover');
      backend.expectOne(runsOf(70)).flush([run, { ...run, id: 71, symbol: 'SPY' }]);
      fixture.detectChanges();
      expect(element().querySelector('app-symbol-leads')).toBeNull();
      expect(symbolRows()).toHaveLength(2);
    });

    it('calls a single result that beat holding a lead, and one that did not nothing of the kind', () => {
      showing(asked);
      open('Moving-average crossover');
      backend.expectOne('/api/v1/backtests/3').flush({ ...run, totalReturnPct: 9 });
      fixture.detectChanges();
      const panel = () => element().querySelector('app-backtest-result')!;
      expect(panel().textContent).toContain(
        'beat buy and hold on these bars. It is a lead worth testing further, not a result.',
      );
      // A return is never green: ahead of nothing is not ahead of holding.
      expect(panel().querySelector('table.plain .amount--positive')).toBeNull();
    });

    it('draws no verdict from one symbol', () => {
      showing(asked);
      expect(rows()).toHaveLength(1);
      expect(text()).not.toContain(nothing);
      expect(text()).not.toContain('Beat buying and holding');
      expect(element().querySelector('[aria-label="Verdict"]')).toBeNull();
      expect(text()).toContain('Every test here was on one symbol, which is too few to say');
    });

    it('a portfolio is one line with the whole list and SPY beside it, and not a symbol', () => {
      const rotation = {
        ...asked,
        runId: 90,
        kind: 'momentum_rotation',
        params: { top: '5', lookback: '12' },
        provider: 'alpaca',
        medianReturnPct: 310.5,
        medianBenchmarkReturnPct: 280,
        beatHold: 1,
        symbol: 'SPY',
        portfolio: { size: 50, top: 5, marketReturnPct: 240.75 },
      };
      showing(rotation, onFifty);
      expect(rows()[0]).toContain('top 5 of 50, held together');
      expect(rows()[0]).toContain('+310.50%');
      expect(rows()[0]).toMatch(/\+280\.00%\s*all 50 equally/);
      expect(rows()[0]).toContain('SPY +240.75%');
      // It is not a count of symbols, so it changes nothing said about them.
      expect(text()).toContain(nothing);
      expect(text()).toContain(
        'beat holding all 50 equally: +310.50% against +280.00%, and +240.75% for SPY.',
      );

      open('momentum_rotation');
      const side = {
        ...rotation.portfolio,
        returnPct: 310.5,
        returnBeforeCostsPct: 320,
        wholeListReturnPct: 280,
        maxDrawdownPct: 30,
        wholeListMaxDrawdownPct: 28,
        marketMaxDrawdownPct: 33,
      };
      const whole = { madeMoney: 1, beatHold: 1, beatEveryDay: null, symbols: 1 };
      backend.expectOne('/api/v1/studies/summary/90').flush({
        rule: 'Hold the top 5.',
        warnings: [],
        whole,
        years: [],
        readings: [],
        symbols: [{ symbol: 'SPY', runId: 90 }],
        portfolio: side,
      });
      fixture.detectChanges();
      button('Show what it held')!.click();
      const study = {
        rule: 'Hold the top 5.',
        slippage_bps: '5',
        commission_per_order: '0',
        whole: {
          label: 'Whole period',
          trades: 9,
          total_return_pct: '310.50',
          benchmark_return_pct: '280.00',
          every_day_trades: null,
          every_day_avg_net_pct: null,
        },
        in_sample: null,
        out_of_sample: null,
        years: [],
        readings: [],
        days: [],
        handling: [],
        portfolio: { size: 50, top: 5, picks: [] },
      };
      backend.expectOne('/api/v1/backtests/90').flush({
        ...run,
        id: 90,
        kind: 'momentum_rotation',
        symbol: 'SPY',
        result: { ...run.result, study },
      });
      fixture.detectChanges();
      expect(text()).toContain('momentum_rotation, top 5 of 50');
      expect(text()).toContain('All 50 equally, same bars');
      expect(text()).toContain('did not beat holding all 50 equally on these bars');
    });

    it('a rule that holds less of SPY lost to SPY alone, and its drop is said with it', () => {
      const own = {
        ...asked,
        runId: 92,
        kind: 'volatility_managed',
        params: { target: '12', window: '21' },
        provider: 'alpaca',
        medianReturnPct: 120.5,
        medianBenchmarkReturnPct: 240.75,
        beatHold: 0,
        symbol: 'SPY',
        portfolio: {
          size: 1,
          top: 1,
          held: 'SPY and BIL',
          against: 'SPY alone',
          marketReturnPct: null,
          maxDrawdownPct: 14.2,
          holdMaxDrawdownPct: 33.7,
        },
      };
      showing(own, onFifty);
      expect(rows()[0]).toContain('SPY and BIL, held together');
      expect(rows()[0]).toMatch(/\+240\.75%\s*SPY alone/);
      expect(rows()[0]).not.toContain('—');
      expect(text()).toContain(
        'did not beat holding SPY alone: +120.50% against +240.75%. Its largest drop was 14.20%, against 33.70%.',
      );
      // It is one of the tests that can be judged, and it did not beat holding.
      expect(text()).toContain('of 2');
      expect(text()).toContain('its whole list held equally or SPY alone');

      open('volatility_managed');
      backend.expectOne('/api/v1/studies/summary/92').flush({
        rule: 'Hold less.',
        warnings: [],
        whole: { madeMoney: 1, beatHold: 0, beatEveryDay: null, symbols: 1 },
        years: [],
        readings: [],
        symbols: [{ symbol: 'SPY', runId: 92 }],
        portfolio: {
          ...own.portfolio,
          returnPct: 120.5,
          returnBeforeCostsPct: 121,
          wholeListReturnPct: 240.75,
          wholeListMaxDrawdownPct: 33.7,
          marketMaxDrawdownPct: null,
        },
      });
      fixture.detectChanges();
      button('Show what it held')!.click();
      backend.expectOne('/api/v1/backtests/92').flush({
        ...run,
        id: 92,
        kind: 'volatility_managed',
        symbol: 'SPY',
        totalReturnPct: 120.5,
        benchmarkReturnPct: 240.75,
        result: {
          ...run.result,
          study: {
            rule: 'Hold less.',
            slippage_bps: '5',
            commission_per_order: '0',
            whole: {
              label: 'Whole period',
              trades: 9,
              total_return_pct: '120.50',
              benchmark_return_pct: '240.75',
              max_drawdown_pct: '14.20',
              benchmark_max_drawdown_pct: '33.70',
              every_day_trades: null,
              every_day_avg_net_pct: null,
            },
            in_sample: null,
            out_of_sample: null,
            years: [],
            readings: [],
            days: [],
            handling: [],
            portfolio: { ...own.portfolio, picks: [] },
          },
        },
      });
      fixture.detectChanges();
      expect(text()).toContain('volatility_managed on SPY and BIL');
      expect(text()).toContain('SPY alone, same bars');
      expect(text()).toContain(
        'did not beat holding SPY alone on these bars. Its largest drop was 14.20%, against 33.70%.',
      );
    });

    it('the same rule on two lists is two lines, and each says which list', () => {
      const rotation = {
        ...asked,
        kind: 'momentum_rotation',
        params: { top: '5' },
        provider: 'alpaca',
        symbol: 'SPY',
      };
      showing(
        {
          ...rotation,
          runId: 91,
          params: { top: '5', universe: 'funds_2016' },
          portfolio: { size: 21, top: 5, holds: 'funds', marketReturnPct: 9 },
        },
        {
          ...rotation,
          runId: 90,
          portfolio: { size: 50, top: 5, holds: null, marketReturnPct: 9 },
        },
        { ...onFifty, symbols: 21, params: { fast: '20', universe: 'funds_2016' } },
      );
      expect(rows()[0]).toContain('top 5, list: funds_2016');
      expect(rows()[0]).toContain('top 5 of 21 funds, held together');
      expect(rows()[0]).toContain('all 21 funds equally');
      expect(rows()[1]).toContain('top 5 of 50, held together');
      expect(rows()[1]).not.toContain('funds');
      expect(rows()[2]).toContain('list: funds_2016');
      expect(text()).toContain('did not beat holding all 21 funds equally:');
      expect(text()).toContain('did not beat holding all 50 equally:');
    });

    it('a portfolio that lost to the whole list says so by itself', () => {
      showing({
        ...asked,
        portfolio: { size: 50, top: 5, marketReturnPct: 9 },
      });
      expect(text()).toContain(
        '(fake bars) did not beat holding all 50 equally: +3.10% against +8.25%, and +9.00% for SPY.',
      );
      expect(text()).not.toContain(nothing);
    });

    it('opens under its own line to its symbols, each with its hold return, and closes again', () => {
      showing(onFifty, asked);
      expect(element().querySelector('tr.evidence')).toBeNull();
      open('Moving-average crossover (fast average 20');
      expect(text()).toContain('Loading its symbols');
      expect(element().querySelector('tr.asked:first-child + tr.evidence')).not.toBeNull();
      expect(text()).toContain('made money on 41 of 50');
      expect(text()).toContain('51 runs, the newest of each symbol counted');

      const spy = { ...run, id: 71, symbol: 'SPY', totalReturnPct: 12.5, trades: 33 };
      const spyFull = { ...spy, params: onFifty.params, provider: 'alpaca' };
      backend.expectOne(runsOf(70)).flush([{ ...run, id: 70 }, spy]);
      fixture.detectChanges();
      expect(text()).not.toContain('Loading its symbols');
      expect(symbolRows()).toHaveLength(2);
      expect(symbolRows()[1]).toContain('SPY');
      expect(symbolRows()[1]).toContain('+12.50% / +8.25%');
      expect(symbolRows()[1]).toContain('-1.80%');
      expect(symbolRows()[1]).toContain('33');

      element().querySelector<HTMLButtonElement>('[aria-label="Show backtest of SPY"]')!.click();
      fixture.detectChanges();
      expect(text()).toContain('Loading that result');
      backend.expectOne('/api/v1/backtests/71').flush(spyFull);
      fixture.detectChanges();
      expect(element().querySelector('tr.evidence')!.textContent).toContain(
        'Moving-average crossover on SPY',
      );
      expect(text()).not.toContain('Loading that result');

      button('Back to all 50 symbols')!.click();
      fixture.detectChanges();
      expect(text()).not.toContain('Moving-average crossover on SPY');
      expect(element().querySelector('[aria-label="Show backtest of SPY"]')).not.toBeNull();

      button('Hide')!.click();
      fixture.detectChanges();
      expect(element().querySelector('tr.evidence')).toBeNull();
    });

    it('a question put to one symbol opens straight to its result, or says it could not', () => {
      showing(asked);
      open('Moving-average crossover');
      backend.expectOne('/api/v1/backtests/3').flush(null, { status: 500, statusText: 'Error' });
      fixture.detectChanges();
      expect(element().querySelector('tr.evidence')!.textContent).toContain(
        'Could not load that backtest.',
      );
      expect(text()).not.toContain('Loading that result');

      button('Hide')!.click();
      fixture.detectChanges();
      open('Moving-average crossover');
      backend.expectOne('/api/v1/backtests/3').flush(run);
      fixture.detectChanges();
      expect(text()).not.toContain('Could not load that backtest.');
      const shown = element().querySelector('tr.evidence')!.textContent!;
      expect(shown.indexOf('Read these before the numbers')).toBeGreaterThan(-1);
      expect(shown.indexOf('Read these before the numbers')).toBeLessThan(shown.indexOf('+3.10%'));
    });

    it('lists the first trades and says how many more there are', () => {
      showing(asked);
      open('Moving-average crossover');
      const [trade] = run.result.trades;
      const trades = Array.from({ length: 13 }, () => trade);
      backend.expectOne('/api/v1/backtests/3').flush({ ...run, result: { ...run.result, trades } });
      fixture.detectChanges();
      expect(symbolRows()).toHaveLength(10);
      button('Show 3 more trades')!.click();
      fixture.detectChanges();
      expect(symbolRows()).toHaveLength(13);
      expect(button('Show only the first 10')).toBeDefined();
    });

    it('a list of symbols that could not be read says so, beside the scoreboard', () => {
      showing(onFifty);
      open('Moving-average crossover');
      backend.expectOne(runsOf(70)).flush(null, { status: 500, statusText: 'Error' });
      fixture.detectChanges();
      expect(text()).toContain('Could not load the symbols of that backtest');
      expect(text()).not.toContain('Loading its symbols');
      expect(rows()).toHaveLength(1);
    });

    it('a result explains the words it uses, and trading within one day only when it did', () => {
      const words = () =>
        [...element().querySelectorAll('app-backtest-result app-words dt')].map((d) =>
          d.textContent!.trim(),
        );
      const showRun = (body: object) => {
        showing(asked);
        open('Moving-average crossover');
        backend.expectOne('/api/v1/backtests/3').flush(body);
        fixture.detectChanges();
      };
      showRun({ ...run, dayTrades: 0, warnings: [] });
      expect(words()).toEqual(
        expect.arrayContaining(['Next-bar fill', 'Slippage', 'Largest drop']),
      );
      expect(words()).not.toContain('Trading within one day');

      fixture = TestBed.createComponent(StrategiesComponent);
      fixture.detectChanges();
      showRun({ ...run, dayTrades: 2, warnings: [] });
      expect(words()).toContain('Trading within one day');
      expect(text()).toContain('A cash account was never under that rule');
      expect(text()).toContain('Alpaca has been on the new rule since that day');
      expect(text()).not.toContain('That is the old rule');

      // One kept from before still has its old sentence, and what has changed is said after it.
      fixture = TestBed.createComponent(StrategiesComponent);
      fixture.detectChanges();
      const old =
        'Under $25,000 of equity a margin account is limited to three day trades per five business days.';
      showRun({ ...run, dayTrades: 0, warnings: [old] });
      expect(words()).toContain('Trading within one day');
      expect(text()).toContain(
        `${old} That is the old rule: FINRA replaced it on June 4, 2026. Alpaca has been on the new one since that day.`,
      );
    });

    it('a single backtest is asked about before it goes', () => {
      showing(asked);
      open('Moving-average crossover');
      backend.expectOne('/api/v1/backtests/3').flush(run);
      fixture.detectChanges();
      const bin = () =>
        element().querySelector<HTMLButtonElement>('[aria-label="Remove backtest 3"]')!;
      bin().click();
      expect(question()).toContain(
        'Remove this backtest? Moving-average crossover (fast average 10, slow average 30) on AAPL, ' +
          'daily bars, Sep 26, 2025 to Sep 26, 2026.',
      );
      expect(question()).not.toContain('the run before takes its place');
      answerAsked('keep');
      backend.expectNone((r) => r.method === 'DELETE');
      bin().click();
      answerAsked('yes');
      backend.expectOne({ method: 'DELETE', url: '/api/v1/backtests/3' }).flush(null);
      backend.expectOne('/api/v1/backtests/questions').flush([]);
      fixture.detectChanges();
      expect(element().querySelector('table.score')).toBeNull();
    });

    it('removing one symbol reads the counts and the open list again', () => {
      showing(onFifty);
      open('Moving-average crossover');
      backend.expectOne(runsOf(70)).flush([{ ...run, id: 70 }]);
      fixture.detectChanges();
      pick('More for the backtest of AAPL', 'Remove this backtest');
      // Never a return without holding's beside it, here too.
      expect(question()).toContain('It returned +3.10%, against +8.25% for buying and holding.');
      expect(question()).toContain('the run before takes its place');
      answerAsked('keep');
      backend.expectNone('/api/v1/backtests/70');
      pick('More for the backtest of AAPL', 'Remove this backtest');
      answerAsked('yes');
      const gone = backend.expectOne('/api/v1/backtests/70');
      expect(gone.request.method).toBe('DELETE');
      gone.flush(null);
      // Its newest run is another one now, and it is still the same question.
      backend
        .expectOne('/api/v1/backtests/questions')
        .flush([{ ...onFifty, runId: 69, symbols: 49, beatHold: 5 }]);
      backend.expectOne(runsOf(69)).flush([{ ...run, id: 69, symbol: 'MSFT' }]);
      fixture.detectChanges();
      expect(rows()[0]).toContain('5 of 49');
      expect(symbolRows()[0]).toContain('MSFT');
    });
  });

  it('a study runs from its own card, is one line of the scoreboard, and cannot be saved to run live', () => {
    const rule = {
      kind: 'ibs_dip',
      label: 'Buy the dip',
      description: 'Late in the day.',
      intraday: true,
      study: true,
      params: [],
    };
    const studied = { ...run, id: 9, kind: 'ibs_dip', params: {}, timeframe: '15Min' };
    const study = { ...onFifty, runId: 9, kind: 'ibs_dip', params: {}, timeframe: '15Min' };
    answerAll({
      '/api/v1/strategies/catalog': { body: [...catalog, rule] },
      '/api/v1/backtests/questions': { body: [asked, study] },
    });
    fixture.detectChanges();
    backend.expectOne('/api/v1/studies/universes').flush(null);
    backend.expectOne('/api/v1/studies/current').flush(null);
    fixture.detectChanges();

    expect(component['quick']().map((c: { kind: string }) => c.kind)).not.toContain('ibs_dip');
    expect(text()).toContain('Study a rule over years');
    expect(element().querySelectorAll('tr.asked')).toHaveLength(2);
    expect(text()).toContain('Buy the dip');
    // A study opens to its comparison, and that to one symbol's result.
    open('Buy the dip');
    backend.expectOne('/api/v1/studies/summary/9').flush(null);
    fixture.detectChanges();
    expect(element().querySelector('tr.evidence app-study-comparison')).not.toBeNull();

    component['shown'].set(studied);
    fixture.detectChanges();
    expect(text()).toContain('can be studied but not switched on');
    expect(button('Save strategy')).toBeUndefined();

    component['shown'].set(run);
    fixture.detectChanges();
    expect(text()).not.toContain('can be studied but not switched on');
    expect(button('Save strategy')).toBeDefined();
  });

  it('a study under way is said while the forms are closed, and a list goes by its name', () => {
    const rule = { ...catalog[0], kind: 'trend', label: 'Trend', study: true, params: [] };
    const params = { universe: 'funds_2016' };
    answerAll({
      '/api/v1/strategies/catalog': { body: [...catalog, rule] },
      '/api/v1/backtests/questions': { body: [{ ...onFifty, kind: 'trend', params }] },
    });
    fixture.detectChanges();
    const list = { key: 'funds_2016', name: 'Broad funds', chosen_on: '2026-12-25', symbols: [] };
    backend.expectOne('/api/v1/studies/universes').flush([list]);
    const progress = { state: 'running', total: 2, current: 'SPY', done: [], failed: [] };
    backend.expectOne('/api/v1/studies/current').flush(progress);
    fixture.detectChanges();
    const said = [...element().querySelectorAll('[role="status"]')].find((s) =>
      s.textContent?.includes('A study is running. 0 of 2 symbols done. Reading SPY.'),
    );
    expect(said).toBeDefined();
    expect(hiddenAround(said)).toBeNull();
    expect(element().querySelector('tr.asked')!.textContent).toContain('list: Broad funds');
    fixture.destroy();
  });

  describe('removing a study', () => {
    const dip = {
      kind: 'ibs_dip',
      label: 'Buy the dip',
      description: 'Late in the day.',
      intraday: true,
      study: true,
      params: [],
    };
    const studied = { ...run, id: 9, kind: 'ibs_dip', params: { threshold: '0.2' } };
    const other = { ...studied, id: 8, symbol: 'MSFT' };
    const study = {
      ...onFifty,
      runId: 9,
      kind: 'ibs_dip',
      params: { threshold: '0.2' },
      provider: 'fake',
    };
    const summary = {
      kind: 'ibs_dip',
      rule: 'Buy late.',
      provider: 'alpaca',
      warnings: [],
      whole: { madeMoney: 0, beatHold: 0, beatEveryDay: null, symbols: 50 },
      inSample: null,
      outOfSample: null,
      years: [],
      readings: [],
      symbols: Array.from({ length: 50 }, (_, i) => ({
        symbol: `S${i}`,
        runId: i,
        trades: 0,
        avgGrossPct: null,
        avgCostPct: null,
        avgNetPct: null,
        heldOutAvgNetPct: null,
        totalReturnPct: 0,
        benchmarkReturnPct: 0,
      })),
    };
    const removal = 'Remove the study of Buy the dip? Buy the dip (threshold 0.2) on 50 symbols';
    const removeButton = () =>
      element().querySelector<HTMLButtonElement>('[aria-label="Remove the study of Buy the dip"]');

    beforeEach(() => {
      answerAll({
        '/api/v1/strategies/catalog': { body: [...catalog, dip] },
        '/api/v1/backtests/questions': { body: [study, asked] },
      });
      fixture.detectChanges();
      backend.expectOne('/api/v1/studies/universes').flush(null);
      backend.expectOne('/api/v1/studies/current').flush(null);
      fixture.detectChanges();
      expect(removeButton()).toBeNull();
      open('Buy the dip');
      backend.expectOne('/api/v1/studies/summary/9').flush(summary);
      fixture.detectChanges();
      expect(text()).toContain('50 symbols together');
      expect(text()).not.toContain('Remove the study of');
      removeButton()!.click();
      backend.expectOne('/api/v1/studies/summary/9').flush(summary);
      fixture.detectChanges();
    });

    it('names the strategy and the number of symbols, and removes nothing until told to', () => {
      expect(question()).toContain(removal);
      expect(question()).toContain('this cannot be undone');
      answerAsked('keep');
      fixture.detectChanges();
      expect(question()).toBeNull();
      backend.expectNone((r) => r.method === 'DELETE');
      expect(element().querySelectorAll('tr.asked')).toHaveLength(2);
    });

    it('removes it whole, with the result on show and the comparison', () => {
      component['shown'].set(other);
      fixture.detectChanges();
      answerAsked('yes');
      const request = backend.expectOne((r) => r.url === '/api/v1/studies/9');
      expect(request.request.method).toBe('DELETE');
      expect(request.request.params.toString()).toBe('kind=ibs_dip&symbols=50');
      request.flush(null);
      backend.expectOne('/api/v1/backtests/questions').flush([asked]);
      fixture.detectChanges();
      expect(question()).toBeNull();
      expect(text()).not.toContain('50 symbols together');
      expect(component['shown']()).toBeNull();
      expect(removeButton()).toBeNull();
      expect(text()).not.toContain('still running');
    });

    it('a refusal is said in its own words', () => {
      answerAsked('yes');
      backend
        .expectOne((r) => r.url === '/api/v1/studies/9')
        .flush(
          { detail: 'That study is still running. Stop it first.' },
          { status: 422, statusText: 'Unprocessable' },
        );
      fixture.detectChanges();
      expect(text()).toContain('That study is still running. Stop it first.');
      expect(removeButton()).not.toBeNull();
    });
  });
});
