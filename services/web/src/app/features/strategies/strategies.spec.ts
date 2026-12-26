import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { ActivatedRoute, convertToParamMap, provideRouter } from '@angular/router';
import { StrategiesComponent } from './strategies';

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

  it('says market data is off, in text, and will not run', () => {
    answerAll({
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

    const body = text();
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
    expect(element().querySelector('polyline')?.getAttribute('points')).toContain('0.00,');
    expect(component['saveForm'].controls.name.value).toBe('Moving-average crossover on AAPL');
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
    expect(text()).toContain('Moving-average crossover (fast 5, slow 20)');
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
  });

  describe('what has been tested', () => {
    const nothing = 'Nothing tested so far beat buying and holding on most symbols.';
    const rows = () =>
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
      expect(rows()[0]).toContain('Moving-average crossover (fast 20, slow 50)');
      expect(rows()[0]).toContain('50 symbols');
      expect(rows()[0]).toContain('51 runs, the newest of each symbol counted');
      expect(rows()[0]).toContain('Made money 41 of 50');
      expect(rows()[0]).toContain('Beat holding 6 of 50');
      expect(rows()[0]).toContain('+60.50% / +210.25%');
      expect(rows()[0]).toContain('typical');
      // One symbol keeps its own run's figures, and nothing about "of 1".
      expect(rows()[1]).toContain('AAPL');
      expect(rows()[1]).toContain('+3.10% / +8.25%');
      expect(rows()[1]).toContain('Held out -1.80%');
      expect(rows()[1]).toContain('2 things to doubt');
      expect(rows()[1]).not.toContain('Made money');
      expect(rows()[1]).not.toContain('typical');
      expect(rows()[1]).not.toContain('runs');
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
          '(fast 5, slow 9) on 25 of 50, Sep 26, 2025 to Sep 26, 2026.',
      );
    });

    it('draws no verdict from one symbol', () => {
      showing(asked);
      expect(rows()).toHaveLength(1);
      expect(text()).not.toContain(nothing);
      expect(text()).not.toContain('Beat buying and holding');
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
      expect(rows()[0]).toContain('+310.50% / +280.00%');
      expect(rows()[0]).toContain('all 50 equally');
      expect(rows()[0]).toContain('SPY +240.75%');
      // It is not a count of symbols, so it changes nothing said about them.
      expect(text()).toContain(nothing);
      expect(text()).toContain(
        'beat holding all 50 equally: +310.50% against +280.00%, and +240.75% for SPY.',
      );

      element().querySelector<HTMLButtonElement>('[aria-label="Show backtest 90"]')!.click();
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
      expect(text()).toContain('momentum_rotation, top 5 of 50, 1Day bars');
      expect(text()).toContain('All 50 equally, same bars');
      expect(text()).toContain('did not beat holding all 50 equally on these bars');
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
      expect(rows()[0]).toContain('momentum_rotation (top 5, list funds_2016)');
      expect(rows()[0]).toContain('top 5 of 21 funds, held together');
      expect(rows()[0]).toContain('all 21 funds equally');
      expect(rows()[1]).toContain('top 5 of 50, held together');
      expect(rows()[1]).not.toContain('funds');
      expect(rows()[2]).toContain('list funds_2016');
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

    it('opens to its symbols, each with its hold return, and closes again', () => {
      showing(onFifty, asked);
      button('Symbols')!.click();
      fixture.detectChanges();
      expect(text()).toContain('Loading its symbols');
      expect(rows()).toHaveLength(2);

      const spy = { ...run, id: 71, symbol: 'SPY', totalReturnPct: 12.5, trades: 33 };
      backend.expectOne(runsOf(70)).flush([{ ...run, id: 70 }, spy]);
      fixture.detectChanges();
      expect(text()).not.toContain('Loading its symbols');
      expect(rows()).toHaveLength(4);
      expect(rows()[3]).toContain('SPY');
      expect(rows()[3]).toContain('+12.50% / +8.25%');
      expect(rows()[3]).toContain('-1.80%');
      expect(rows()[3]).toContain('33');

      element().querySelector<HTMLButtonElement>('[aria-label="Show backtest of SPY"]')!.click();
      backend.expectOne('/api/v1/backtests/71').flush(spy);
      fixture.detectChanges();
      expect(text()).toContain('Moving-average crossover on SPY');

      button('Hide')!.click();
      fixture.detectChanges();
      expect(rows().filter((r) => r.includes('SPY'))).toHaveLength(0);
    });

    it('a list of symbols that could not be read says so, beside the scoreboard', () => {
      showing(onFifty);
      button('Symbols')!.click();
      backend.expectOne(runsOf(70)).flush(null, { status: 500, statusText: 'Error' });
      fixture.detectChanges();
      expect(text()).toContain('Could not load the symbols of that backtest');
      expect(text()).not.toContain('Loading its symbols');
      expect(rows()).toHaveLength(1);
    });

    it('removing one symbol reads the counts and the open list again', () => {
      showing(onFifty);
      button('Symbols')!.click();
      backend.expectOne(runsOf(70)).flush([{ ...run, id: 70 }]);
      fixture.detectChanges();
      element().querySelector<HTMLButtonElement>('[aria-label="Remove backtest of AAPL"]')!.click();
      const gone = backend.expectOne('/api/v1/backtests/70');
      expect(gone.request.method).toBe('DELETE');
      gone.flush(null);
      // Its newest run is another one now, and it is still the same question.
      backend
        .expectOne('/api/v1/backtests/questions')
        .flush([{ ...onFifty, runId: 69, symbols: 49, beatHold: 5 }]);
      backend.expectOne(runsOf(69)).flush([{ ...run, id: 69, symbol: 'MSFT' }]);
      fixture.detectChanges();
      expect(rows()[0]).toContain('Beat holding 5 of 49');
      expect(rows()[1]).toContain('MSFT');
    });
  });

  it('a study runs from its own card, reads as one line in the past, and cannot be saved to run live', () => {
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
      // An ordinary question is newer; the studies card still compares the study.
      '/api/v1/backtests/questions': { body: [asked, study] },
    });
    fixture.detectChanges();
    backend.expectOne('/api/v1/studies/universes').flush(null);
    backend.expectOne('/api/v1/studies/current').flush(null);
    backend.expectOne('/api/v1/studies/summary/9').flush(null);
    fixture.detectChanges();

    expect(component['quick']().map((c: { kind: string }) => c.kind)).not.toContain('ibs_dip');
    expect(text()).toContain('Study a rule over years');
    expect(element().querySelectorAll('tr.mat-mdc-row')).toHaveLength(2);
    expect(text()).toContain('Buy the dip');
    // A study opens its report, not a list of symbols: the card above has that.
    expect(button('Symbols')).toBeUndefined();
    expect(element().querySelector('[aria-label="Show backtest 9"]')).not.toBeNull();

    component['shown'].set(studied);
    fixture.detectChanges();
    expect(text()).toContain('can be studied but not switched on');
    expect(button('Save strategy')).toBeUndefined();

    component['shown'].set(run);
    fixture.detectChanges();
    expect(text()).not.toContain('can be studied but not switched on');
    expect(button('Save strategy')).toBeDefined();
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
    const question = 'Remove the study of Buy the dip (threshold 0.2) on 50 symbols?';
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
      backend.expectOne('/api/v1/studies/summary/9').flush(summary);
      fixture.detectChanges();
      expect(text()).toContain('50 symbols together');
      expect(text()).not.toContain('Remove the study of');
      removeButton()!.click();
      backend.expectOne('/api/v1/studies/summary/9').flush(summary);
      fixture.detectChanges();
    });

    it('names the strategy and the number of symbols, and removes nothing until told to', () => {
      expect(text()).toContain(question);
      expect(text()).toContain('this cannot be undone');
      button('Keep it')!.click();
      fixture.detectChanges();
      expect(text()).not.toContain(question);
      expect(element().querySelector('[aria-label="Remove backtest 3"]')).not.toBeNull();
    });

    it('removes it whole, with the result on show and the comparison', () => {
      component['shown'].set(other);
      fixture.detectChanges();
      backend.expectOne('/api/v1/studies/summary/8').flush(summary);
      button('Remove the study')!.click();
      const request = backend.expectOne((r) => r.url === '/api/v1/studies/9');
      expect(request.request.method).toBe('DELETE');
      expect(request.request.params.toString()).toBe('kind=ibs_dip&symbols=50');
      request.flush(null);
      backend.expectOne('/api/v1/backtests/questions').flush([asked]);
      fixture.detectChanges();
      expect(text()).not.toContain(question);
      expect(text()).not.toContain('50 symbols together');
      expect(component['shown']()).toBeNull();
      expect(removeButton()).toBeNull();
      expect(text()).not.toContain('still running');
    });

    it('a refusal is said in its own words', () => {
      button('Remove the study')!.click();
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
