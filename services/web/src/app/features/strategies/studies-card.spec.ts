import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { StudiesCardComponent } from './studies-card';
import { StudyComparisonComponent } from './study-comparison';
import { StudyReportComponent } from './study-report';

/** A study is a claim over fifty symbols: its doubts come first, and its failures are named. */
describe('StudiesCardComponent', () => {
  let backend: HttpTestingController;
  let fixture: ReturnType<typeof TestBed.createComponent<StudiesCardComponent>>;
  let component: Record<string, any>;

  const element = () => fixture.nativeElement as HTMLElement;
  const text = () => (element().textContent ?? '').replace(/\s+/g, ' ');
  const button = (label: string) =>
    [...element().querySelectorAll('button')].find((b) => b.textContent?.trim() === label);

  const rules = [
    {
      kind: 'close_overnight_agree',
      label: 'Close and overnight agree',
      description: 'Both up, buy the open.',
      intraday: true,
      study: true,
      params: [
        {
          name: 'after_hours',
          label: 'After hours',
          type: 'choice' as const,
          description: 'How far to look',
          default: '1',
          min: '1',
          max: '2',
          options: [
            { value: '1', label: 'Through the next morning' },
            { value: '2', label: 'That evening only' },
          ],
        },
      ],
    },
    {
      kind: 'trend_200',
      label: 'Hold above the 200-day average',
      description: 'Smaller losses, not a higher return.',
      intraday: false,
      study: true,
      timeframe: '1Day' as const,
      portfolio: false,
      initial_cash: '10000',
      params: [
        {
          name: 'average',
          label: 'Long average',
          type: 'int' as const,
          description: 'Days in the average',
          default: '200',
          min: '2',
          max: '400',
        },
      ],
    },
    {
      kind: 'momentum_rotation',
      label: 'Momentum rotation',
      description: 'One portfolio out of the whole list.',
      intraday: false,
      study: true,
      timeframe: '1Day' as const,
      portfolio: true,
      initial_cash: '1000000',
      params: [
        {
          name: 'top',
          label: 'How many to hold',
          type: 'int' as const,
          description: 'The best ranked',
          default: '5',
          min: '1',
          max: '25',
        },
      ],
    },
    {
      kind: 'volatility_managed',
      label: 'Volatility-managed holding',
      description: 'Hold less of SPY when it has been swinging hard.',
      intraday: false,
      study: true,
      timeframe: '1Day' as const,
      portfolio: true,
      funds: ['SPY', 'BIL'],
      initial_cash: '1000000',
      params: [],
    },
  ];
  const universe = {
    key: 'traded_2026',
    name: 'Fifty names',
    chosen_on: '2026-12-24',
    how: 'Written down first.',
    caution: 'They lasted.',
    symbols: ['SPY', 'AAPL'],
    holds: null,
  };
  const funds = {
    key: 'funds_2016',
    name: 'Broad funds',
    chosen_on: '2026-12-25',
    how: 'Chosen by a rule.',
    caution: 'Hindsight is small, but it is not zero.',
    symbols: ['XLB', 'SPY', 'GLD'],
    holds: 'funds',
  };
  const running = {
    state: 'running',
    kind: 'close_overnight_agree',
    params: { after_hours: '1' },
    timeframe: '15Min',
    start: '2016-01-04',
    end: '2026-12-23',
    total: 2,
    current: 'SPY',
    done: [],
    failed: [],
    note: null,
    startedAt: '2026-12-24T15:00:00Z',
    finishedAt: null,
  };
  const finished = {
    ...running,
    state: 'finished',
    current: null,
    done: [{ symbol: 'SPY', runId: 11, kept: false }],
    failed: [{ symbol: 'AAPL', reason: 'Alpaca answered 503 after reading as far as Mar 3, 2019' }],
  };
  function open(progress: unknown = null, status = 200) {
    fixture = TestBed.createComponent(StudiesCardComponent);
    component = fixture.componentInstance as unknown as Record<string, any>;
    fixture.componentRef.setInput('rules', rules);
    fixture.detectChanges();
    backend.expectOne('/api/v1/studies/universes').flush([universe, funds]);
    backend
      .expectOne('/api/v1/studies/current')
      .flush(progress as never, { status, statusText: status === 200 ? 'OK' : 'Error' });
    fixture.detectChanges();
  }

  beforeEach(() => {
    vi.useFakeTimers();
    TestBed.configureTestingModule({
      providers: [
        provideZonelessChangeDetection(),
        provideHttpClient(),
        provideHttpClientTesting(),
      ],
    });
    backend = TestBed.inject(HttpTestingController);
  });

  afterEach(() => {
    fixture.destroy();
    vi.useRealTimers();
    backend.verify();
  });

  it('offers the readings in words and the list with how it was chosen', async () => {
    open();
    // A select takes up its first value a tick after it is drawn.
    await Promise.resolve();
    fixture.detectChanges();
    expect(text()).toContain('Both up, buy the open.');
    expect(text()).toContain('Through the next morning');
    expect(text()).toContain('2 symbols, fixed on Dec 24, 2026');
    expect(text()).toContain('Written down first. They lasted.');
    expect(element().querySelector('[aria-label="Study progress"]')).toBeNull();
    expect(button('Stop')).toBeUndefined();
  });

  it('starts the whole list, follows it, and leads to its results', () => {
    open();
    const ended = vi.fn();
    fixture.componentInstance.ended.subscribe(ended);
    component['params'].controls['after_hours'].setValue('2');
    button('Start study')!.click();

    const request = backend.expectOne('/api/v1/studies');
    expect(request.request.body).toMatchObject({
      kind: 'close_overnight_agree',
      params: { after_hours: '2' },
      symbols: null,
      timeframe: '15Min',
      start: '2016-01-04',
      slippageBps: '5',
      outOfSampleFraction: '0.3',
    });
    request.flush(running);
    fixture.detectChanges();
    expect(text()).toContain('0 of 2 symbols done. Reading SPY.');
    expect(text()).toContain('You can leave this screen');
    expect(button('Start study')!.disabled).toBe(true);
    expect(button('Stop')).toBeDefined();

    vi.advanceTimersByTime(4000);
    backend.expectOne('/api/v1/studies/current').flush(finished);
    fixture.detectChanges();

    const body = text();
    expect(body).toContain('1 of 2 symbols done.');
    expect(body).not.toContain('You can leave this screen');
    expect(body).toContain('1 symbol could not be read:');
    expect(body).toContain('AAPL: Alpaca answered 503 after reading as far as Mar 3, 2019');
    // Its results are a line of the scoreboard, once that has been read again.
    expect(button('Show its results')).toBeUndefined();
    fixture.componentRef.setInput('kept', [4, 11]);
    fixture.detectChanges();
    const opened = vi.fn();
    fixture.componentInstance.opened.subscribe(opened);
    button('Show its results')!.click();
    expect(opened).toHaveBeenCalledWith(11);
    expect(ended).toHaveBeenCalledTimes(1);
    // It has ended, so nothing asks again.
    vi.advanceTimersByTime(20000);
  });

  it('asks for one symbol by name', () => {
    open();
    component['form'].patchValue({ scope: 'one', symbol: 'aapl' });
    fixture.detectChanges();
    button('Start study')!.click();
    const request = backend.expectOne('/api/v1/studies');
    expect(request.request.body.symbols).toEqual(['AAPL']);
    request.flush(
      { detail: 'A study is already running. Wait for it, or stop it first.' },
      { status: 422, statusText: 'Unprocessable' },
    );
    fixture.detectChanges();
    expect(text()).toContain('A study is already running.');
  });

  const choose = async (kind: string) => {
    component['form'].controls['kind'].setValue(kind);
    await Promise.resolve();
    fixture.detectChanges();
  };

  it('a daily rule shows its own settings and asks for daily bars', async () => {
    open();
    await choose('trend_200');
    expect(text()).toContain('Smaller losses, not a higher return.');
    expect(text()).toContain('Long average');
    expect(text()).not.toContain('After hours');
    expect(text()).toContain('Run on');
    button('Start study')!.click();
    const request = backend.expectOne('/api/v1/studies');
    expect(request.request.body).toMatchObject({
      kind: 'trend_200',
      params: { average: '200' },
      timeframe: '1Day',
      initialCash: '10000',
      symbols: null,
    });
    request.flush({ detail: 'No.' }, { status: 422, statusText: 'Unprocessable' });
  });

  it('a portfolio rule takes the whole list, with its own starting cash', async () => {
    open();
    component['form'].patchValue({ scope: 'one', symbol: 'AAPL' });
    await choose('momentum_rotation');
    expect(text()).toContain('How many to hold');
    // There is no list to choose: choosing it would be choosing the result.
    expect(text()).not.toContain('Run on');
    button('Start study')!.click();
    const request = backend.expectOne('/api/v1/studies');
    expect(request.request.body).toMatchObject({
      kind: 'momentum_rotation',
      params: { top: '5' },
      symbols: null,
      timeframe: '1Day',
      initialCash: '1000000',
    });
    request.flush({ ...running, kind: 'momentum_rotation', total: 1, portfolio: true });
    fixture.detectChanges();
    expect(text()).toContain('Reading the whole list.');
    expect(text()).not.toContain('0 of 1 symbol');
    // Another rule starts with its own cash again.
    await choose('trend_200');
    expect(component['form'].controls['initialCash'].value).toBe('10000');
    expect(text()).toContain('Run on');
  });

  it('a rule with its own funds names them, offers no list and sends none', async () => {
    open();
    await choose('volatility_managed');
    expect(text()).toContain('which are part of the rule: SPY, BIL.');
    expect(text()).not.toContain('Fifty names');
    expect(text()).not.toContain('Run on');
    button('Start study')!.click();
    const request = backend.expectOne('/api/v1/studies');
    expect(request.request.body).toMatchObject({
      kind: 'volatility_managed',
      symbols: null,
      universe: null,
      initialCash: '1000000',
    });
    request.flush({ ...running, kind: 'volatility_managed', total: 1, portfolio: true });
    fixture.detectChanges();
    expect(text()).toContain('Reading its funds.');
    expect(text()).not.toContain('ranked');
  });

  it('runs on the other list by its name, and says how that one was chosen', async () => {
    open();
    await choose('momentum_rotation');
    expect(text()).toContain('Fifty names');
    expect(text()).toContain('Written down first.');
    component['form'].controls['universe'].setValue('funds_2016');
    await Promise.resolve();
    fixture.detectChanges();
    expect(text()).toContain('3 symbols, fixed on Dec 25, 2026');
    expect(text()).toContain('Chosen by a rule. Hindsight is small, but it is not zero.');
    expect(text()).not.toContain('Written down first.');
    button('Start study')!.click();
    const request = backend.expectOne('/api/v1/studies');
    expect(request.request.body).toMatchObject({ universe: 'funds_2016', symbols: null });
    request.flush({ detail: 'No.' }, { status: 422, statusText: 'Unprocessable' });

    // One symbol by name is on no list.
    await choose('trend_200');
    component['form'].patchValue({ scope: 'one', symbol: 'AAPL' });
    fixture.detectChanges();
    expect(text()).not.toContain('Chosen by a rule.');
    button('Start study')!.click();
    const one = backend.expectOne('/api/v1/studies');
    expect(one.request.body).toMatchObject({ universe: null, symbols: ['AAPL'] });
    one.flush({ detail: 'No.' }, { status: 422, statusText: 'Unprocessable' });
  });

  it('a stopped study says why', () => {
    open({ ...finished, state: 'stopped', note: 'Stopped because 3 symbols in a row failed.' });
    expect(text()).toContain('Stopped because 3 symbols in a row failed.');
  });

  it('a failed progress request is a sentence', () => {
    open(null, 500);
    expect(text()).toContain('Could not check the study.');
  });
});

/** A study's results are its symbols put together: the doubts come before the numbers. */
describe('StudyComparisonComponent', () => {
  let backend: HttpTestingController;
  let fixture: ReturnType<typeof TestBed.createComponent<StudyComparisonComponent>>;

  const element = () => fixture.nativeElement as HTMLElement;
  const text = () => (element().textContent ?? '').replace(/\s+/g, ' ');
  const button = (label: string) =>
    [...element().querySelectorAll('button')].find((b) => b.textContent?.trim() === label);

  const pooled = {
    label: 'Whole period',
    symbols: 1,
    trades: 709,
    avgGrossPct: 0.034,
    avgCostPct: 0.1,
    avgNetPct: -0.066,
    everyDayAvgNetPct: -0.05,
    madeMoney: 0,
    beatHold: 0,
    beatEveryDay: 0,
  };
  const adds = 'The signal adds nothing: its trades averaged -0.066% after costs.';
  const summary = {
    kind: 'close_overnight_agree',
    rule: 'Buy the 9:30 am open.',
    provider: 'alpaca',
    warnings: [adds],
    whole: pooled,
    inSample: null,
    outOfSample: null,
    years: [{ ...pooled, label: '2016' }],
    readings: [],
    symbols: [
      {
        symbol: 'SPY',
        runId: 11,
        trades: 709,
        avgGrossPct: 0.034,
        avgCostPct: 0.1,
        avgNetPct: -0.066,
        everyDayAvgNetPct: -0.05,
        heldOutAvgNetPct: -0.08,
        totalReturnPct: -37.5,
        benchmarkReturnPct: 280.25,
      },
    ],
  };

  function open(answer: unknown = summary, status = 200) {
    fixture = TestBed.createComponent(StudyComparisonComponent);
    fixture.componentRef.setInput('runId', 11);
    fixture.detectChanges();
    expect(text()).toContain('Loading its symbols.');
    backend
      .expectOne('/api/v1/studies/summary/11')
      .flush(answer as never, { status, statusText: status === 200 ? 'OK' : 'Error' });
    fixture.detectChanges();
    expect(text()).not.toContain('Loading its symbols.');
  }

  beforeEach(() => {
    vi.useFakeTimers();
    TestBed.configureTestingModule({
      providers: [
        provideZonelessChangeDetection(),
        provideHttpClient(),
        provideHttpClientTesting(),
      ],
    });
    backend = TestBed.inject(HttpTestingController);
  });

  afterEach(() => {
    fixture.destroy();
    vi.useRealTimers();
    backend.verify();
  });

  it('shows the doubts before the numbers', () => {
    open();
    const body = text();
    expect(body).toContain('+0.034%');
    expect(body).toContain('-0.100%');
    expect(body.indexOf(adds)).toBeGreaterThan(-1);
    expect(body.indexOf(adds)).toBeLessThan(body.indexOf('+0.034%'));
    expect(body).toContain('Made money on 0 of 1 symbol.');
    const heading = [...element().querySelectorAll<HTMLElement>('.symbols th')].find(
      (th) => th.textContent?.trim() === 'Held out',
    )!;
    expect(heading.tabIndex).toBe(0);
    expect(document.querySelector('.mat-mdc-tooltip')).toBeNull();
    heading.dispatchEvent(new Event('mouseenter'));
    vi.advanceTimersByTime(50);
    expect(document.querySelector('.mat-mdc-tooltip')?.textContent).toContain(
      'over the last part of the period only',
    );
  });

  it('a comparison that could not be read is a sentence', () => {
    open(null, 500);
    expect(text()).toContain('Could not compare the symbols.');
  });

  it('opens one symbol, with buy and hold beside its return', () => {
    open({ ...summary, warnings: [] });
    fixture.detectChanges();
    expect(text()).not.toContain('Read these before the numbers');
    expect(text()).toContain('-37.5%');
    expect(text()).toContain('280.3%');

    const opened = vi.fn();
    fixture.componentInstance.opened.subscribe(opened);
    button('SPY')!.click();
    expect(opened).toHaveBeenCalledWith(11);
  });

  it('says which list a study was of, unless it was the default one', () => {
    open();
    const show = (id: number, extra: object) => {
      fixture.componentRef.setInput('runId', id);
      fixture.detectChanges();
      backend.expectOne(`/api/v1/studies/summary/${id}`).flush({ ...summary, ...extra });
      fixture.detectChanges();
    };
    show(12, {});
    expect(text()).toContain('1 symbol together');
    expect(text()).not.toContain('from the list');
    show(13, { universe: 'funds_2016' });
    expect(text()).toContain('1 symbol together, from the list funds_2016');
    show(14, {
      universe: 'funds_2016',
      portfolio: {
        size: 21,
        top: 5,
        holds: 'funds',
        returnPct: 90,
        returnBeforeCostsPct: 95,
        wholeListReturnPct: 100,
        marketReturnPct: 240,
        maxDrawdownPct: 20,
        wholeListMaxDrawdownPct: 25,
        marketMaxDrawdownPct: 33,
      },
    });
    expect(text()).toContain('The top 5 of 21 funds, held as one portfolio');
    expect(text()).toContain('Top 5 of 21 funds, after costs');
    expect(text()).toContain('All 21 funds equally');
  });

  it('a portfolio is shown beside the whole list and SPY, and not as one symbol', () => {
    const first = 'The 50 names were written down in 2026.';
    open({
      ...summary,
      kind: 'momentum_rotation',
      warnings: [first],
      whole: { ...pooled, exposurePct: 100 },
      portfolio: {
        size: 50,
        top: 5,
        returnPct: 310.5,
        returnBeforeCostsPct: 330.25,
        wholeListReturnPct: 280,
        marketReturnPct: 240.75,
        maxDrawdownPct: 31.2,
        wholeListMaxDrawdownPct: 28.4,
        marketMaxDrawdownPct: 33.7,
      },
    });
    fixture.detectChanges();
    const body = text();
    expect(body).toContain('The top 5 of 50, held as one portfolio');
    expect(body).toMatch(/Top 5 of 50, after costs\s*\+310\.50% -31\.20% 100%/);
    expect(body).toMatch(/Top 5 of 50, before costs\s*\+330\.25% — —/);
    expect(body).toMatch(/All 50 equally\s*\+280\.00% -28\.40% 100%/);
    expect(body).toMatch(/SPY\s*\+240\.75% -33\.70% 100%/);
    expect(body.indexOf(first)).toBeLessThan(body.indexOf('+310.50%'));
    expect(body).not.toContain('Made money on');
    expect(body).not.toContain('Symbol by symbol');

    const opened = vi.fn();
    fixture.componentInstance.opened.subscribe(opened);
    button('Show what it held')!.click();
    expect(opened).toHaveBeenCalledWith(11);
  });

  it('a rule compared with SPY alone is two sides, and SPY is not said twice', () => {
    open({
      ...summary,
      kind: 'volatility_managed',
      whole: { ...pooled, exposurePct: 100 },
      portfolio: {
        size: 1,
        top: 1,
        held: 'SPY and BIL',
        against: 'SPY alone',
        returnPct: 120.5,
        returnBeforeCostsPct: 121,
        wholeListReturnPct: 240.75,
        marketReturnPct: null,
        maxDrawdownPct: 14.2,
        wholeListMaxDrawdownPct: 33.7,
        marketMaxDrawdownPct: null,
      },
    });
    fixture.detectChanges();
    const body = text();
    expect(body).toContain('SPY and BIL, held as one portfolio');
    expect(body).toMatch(/The rule, after costs\s*\+120\.50% -14\.20% 100%/);
    expect(body).toMatch(/SPY alone\s*\+240\.75% -33\.70% 100%/);
    expect(body).not.toMatch(/equally|Top 1|SPY\s*—/);
  });

  it('shows how far each symbol fell beside holding it, once that was measured', () => {
    open();
    const show = (extra: object, row: object) => {
      fixture.componentRef.setInput('runId', fixture.componentInstance.runId() + 1);
      fixture.detectChanges();
      backend
        .expectOne((r) => r.url.startsWith('/api/v1/studies/summary/'))
        .flush({
          ...summary,
          whole: { ...pooled, ...extra },
          symbols: [{ ...summary.symbols[0], ...row }],
        });
      fixture.detectChanges();
    };
    show({}, {});
    expect(text()).not.toContain('Largest drop');
    expect(text()).not.toContain('Before costs it made money');

    show(
      { maxDrawdownPct: 12.5, holdMaxDrawdownPct: 33.7, madeMoneyBeforeCosts: 1 },
      { maxDrawdownPct: 12.5, holdMaxDrawdownPct: 33.7 },
    );
    expect(text()).toContain("Hold's drop");
    expect(text()).toContain('-12.5%');
    expect(text()).toContain('-33.7%');
    expect(text()).toContain('Before costs it made money on 1.');
  });
});

describe('StudyReportComponent', () => {
  const slice = {
    label: 'Whole period',
    days: 2700,
    trades: 709,
    avg_gross_pct: '0.034',
    avg_cost_pct: '0.100',
    avg_net_pct: '-0.066',
    win_rate_pct: '48.00',
    total_return_pct: '-37.50',
    benchmark_return_pct: '280.25',
    every_day_trades: 2699,
    every_day_avg_gross_pct: '0.050',
    every_day_avg_net_pct: '-0.051',
    every_day_return_pct: '-75.00',
  };
  const study = {
    rule: 'Buy the 9:30 am open.',
    slippage_bps: '5',
    commission_per_order: '0',
    whole: slice,
    in_sample: { ...slice, label: 'In sample' },
    out_of_sample: { ...slice, label: 'Out of sample' },
    years: [{ ...slice, label: '2016', trades: 0, avg_gross_pct: null, avg_net_pct: null }],
    readings: [{ ...slice, label: 'Last hour, that evening only' }],
    days: [{ label: 'Both down: did nothing', days: 600 }],
    handling: ['On a half day the close is 1:00 pm.'],
    requests: 18,
  };

  function render(report: unknown): string {
    TestBed.configureTestingModule({ providers: [provideZonelessChangeDetection()] });
    const fixture = TestBed.createComponent(StudyReportComponent);
    fixture.componentRef.setInput('study', report);
    fixture.detectChanges();
    return (fixture.nativeElement.textContent as string).replace(/\s+/g, ' ');
  }

  it('shows the move beside the cost, by part, by year and by reading', () => {
    const body = render(study);
    expect(body).toContain('Slippage of 5 bps is taken on every fill.');
    expect(body).toContain('+0.034%');
    expect(body).toContain('-0.100%');
    expect(body).toContain('Every morning');
    expect(body).toContain('Out of sample');
    expect(body).toContain('+280.25%');
    expect(body).toContain('Every reading of the rule');
    expect(body).toContain('Last hour, that evening only');
    expect(body).toContain('Both down: did nothing: 600');
    expect(body).toContain('On a half day the close is 1:00 pm.');
  });

  it('says nothing about every morning or readings for a rule that has neither', () => {
    const whole = { ...slice, every_day_trades: null, every_day_avg_net_pct: null };
    const body = render({
      ...study,
      whole,
      in_sample: null,
      out_of_sample: null,
      years: [whole],
      readings: [],
    });
    expect(body).not.toContain('Every morning');
    expect(body).not.toContain('Every reading');
  });

  it('puts the drops and the time in beside the returns, when they were measured', () => {
    expect(render(study)).not.toContain('Side by side');
    TestBed.resetTestingModule();
    const whole = {
      ...slice,
      total_gross_return_pct: '-4.10',
      exposure_pct: '61.20',
      max_drawdown_pct: '40.00',
      benchmark_max_drawdown_pct: '33.70',
    };
    const body = render({ ...study, whole });
    expect(body).toMatch(/The rule, after costs\s*-37\.50% -40\.00% 61%/);
    expect(body).toMatch(/The rule, before costs\s*-4\.10% — —/);
    expect(body).toMatch(/Buy and hold\s*\+280\.25% -33\.70% 100%/);
    expect(body).not.toContain('SPY');
  });

  it('a portfolio is measured against the whole list, with SPY beside it and its picks listed', () => {
    const whole = {
      ...slice,
      every_day_trades: null,
      every_day_avg_net_pct: null,
      total_gross_return_pct: '-4.10',
      exposure_pct: '100.00',
      max_drawdown_pct: '40.00',
      benchmark_max_drawdown_pct: '33.70',
      spy_return_pct: '240.00',
      spy_max_drawdown_pct: '34.10',
    };
    const body = render({
      ...study,
      whole,
      in_sample: null,
      out_of_sample: null,
      years: [{ ...whole, label: '2017' }],
      readings: [],
      portfolio: {
        size: 50,
        top: 5,
        picks: [{ bought_on: '2017-02-01', symbols: ['NVDA', 'AMD'] }],
      },
    });
    expect(body).toContain('All 50 equally');
    expect(body).not.toContain('Buy and hold');
    expect(body).toMatch(/SPY\s*\+240\.00% -34\.10% 100%/);
    expect(body).toContain('Feb 1, 2017: NVDA, AMD');

    TestBed.resetTestingModule();
    const onFunds = render({
      ...study,
      whole,
      portfolio: { size: 21, top: 5, holds: 'funds', picks: [] },
    });
    expect(onFunds).toContain('Top 5 of 21 funds, after costs');
    expect(onFunds).toContain('All 21 funds equally');

    TestBed.resetTestingModule();
    const own = render({
      ...study,
      whole: { ...whole, spy_return_pct: null, spy_max_drawdown_pct: null },
      portfolio: {
        size: 1,
        top: 1,
        held: 'SPY and BIL',
        against: 'SPY alone',
        picks: [{ bought_on: '2017-02-01', symbols: ['SPY', 'BIL'], parts: ['63.20', '36.80'] }],
      },
    });
    expect(own).toContain('The rule, after costs');
    expect(own).toContain('SPY alone');
    expect(own).toContain('Feb 1, 2017: SPY 63%, BIL 37%');
    expect(own).not.toContain('best ranked first');
  });
});
