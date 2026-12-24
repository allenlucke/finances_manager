import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { StudiesCardComponent } from './studies-card';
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
  ];
  const universe = {
    name: 'fifty',
    chosen_on: '2026-12-24',
    how: 'Written down first.',
    caution: 'They lasted.',
    symbols: ['SPY', 'AAPL'],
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

  function open(progress: unknown = null, status = 200) {
    fixture = TestBed.createComponent(StudiesCardComponent);
    component = fixture.componentInstance as unknown as Record<string, any>;
    fixture.componentRef.setInput('rules', rules);
    fixture.detectChanges();
    backend.expectOne('/api/v1/studies/universe').flush(universe);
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

  it('starts the whole list, follows it, and then shows the doubts before the numbers', () => {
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
    backend.expectOne('/api/v1/studies/summary/11').flush(summary);
    fixture.detectChanges();

    const body = text();
    expect(body).toContain('1 of 2 symbols done.');
    expect(body).not.toContain('You can leave this screen');
    expect(body).toContain('1 symbol could not be read:');
    expect(body).toContain('AAPL: Alpaca answered 503 after reading as far as Mar 3, 2019');
    expect(body).toContain('+0.034%');
    expect(body).toContain('-0.100%');
    expect(body.indexOf(adds)).toBeGreaterThan(-1);
    expect(body.indexOf(adds)).toBeLessThan(body.indexOf('+0.034%'));
    expect(body).toContain('Made money on 0 of 1 symbol.');
    expect(ended).toHaveBeenCalledTimes(1);
    // It has ended, so nothing asks again.
    vi.advanceTimersByTime(20000);
  });

  it('opens one symbol, with buy and hold beside its return', () => {
    open(finished);
    fixture.componentRef.setInput('runId', 11);
    fixture.detectChanges();
    backend.expectOne('/api/v1/studies/summary/11').flush({ ...summary, warnings: [] });
    fixture.detectChanges();
    expect(text()).not.toContain('Read these before the numbers');
    expect(text()).toContain('-37.5%');
    expect(text()).toContain('280.3%');

    const opened = vi.fn();
    fixture.componentInstance.opened.subscribe(opened);
    button('SPY')!.click();
    expect(opened).toHaveBeenCalledWith(11);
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

  it('a stopped study says why', () => {
    open({ ...finished, state: 'stopped', note: 'Stopped because 3 symbols in a row failed.' });
    expect(text()).toContain('Stopped because 3 symbols in a row failed.');
  });

  it('a failed progress request is a sentence', () => {
    open(null, 500);
    expect(text()).toContain('Could not check the study.');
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
});
