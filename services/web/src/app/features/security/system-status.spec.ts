import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { SystemStatusComponent } from './system-status';

/** Every row is a verdict in words; colour never carries it alone; a failed check is a sentence. */
describe('SystemStatusComponent', () => {
  let backend: HttpTestingController;
  let fixture: ReturnType<typeof TestBed.createComponent<SystemStatusComponent>>;

  const text = () =>
    ((fixture.nativeElement as HTMLElement).textContent ?? '').replace(/\s+/g, ' ');

  const quiet = {
    now: '2026-09-26T18:00:00Z',
    zone: 'America/Chicago',
    aiService: 'unreachable',
    marketData: { provider: 'none', available: false, detail: "MARKET_DATA_PROVIDER is 'none'." },
    marketScheduled: false,
    marketRefreshEvery: 'PT5M',
    lastMarketRefresh: null,
    lastMarketRefreshOutcome: null,
    broker: {
      broker: 'none',
      available: false,
      paper: true,
      marketOpen: null,
      buyingPower: null,
      portfolioValue: null,
      detail: "TRADING_BROKER is 'none'.",
    },
    tradingEnabled: false,
    tradingDailyCap: 1000,
    digestScheduled: true,
    lastDigest: null,
    lastSnapshot: null,
    anyBalance: false,
    activeStrategies: 0,
    strategyEvaluateEvery: 'PT1M',
    notifierConfigured: false,
    channels: [
      { name: 'ntfy', configured: false },
      { name: 'Slack', configured: false },
    ],
  };

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        provideZonelessChangeDetection(),
        provideHttpClient(),
        provideHttpClientTesting(),
      ],
    });
    fixture = TestBed.createComponent(SystemStatusComponent);
    backend = TestBed.inject(HttpTestingController);
  });

  afterEach(() => backend.verify());

  it('says what is off, unreachable or not yet run, in words', () => {
    backend.expectOne('/api/v1/system/status').flush(quiet);
    fixture.detectChanges();

    expect(text()).toContain('unreachable: imports and categorization will fail');
    expect(text()).toContain("off (MARKET_DATA_PROVIDER is 'none'.)");
    expect(text()).toContain('never since the API started');
    expect(text()).toContain("none (TRADING_BROKER is 'none'.); trading off");
    expect(text()).toContain('scheduled, has not run yet');
    expect(text()).toContain('no channel is set up: briefs and alerts are kept on the Briefs page');
    expect(text()).toContain('none yet: the first is taken once an account has a balance');
    expect(text()).toContain('none live');
    expect((fixture.nativeElement as HTMLElement).querySelector('details')!.open).toBe(false);
    expect(text()).toMatch(/System \d things to know about/);
    expect(
      (fixture.nativeElement as HTMLElement).querySelectorAll('.sr-only').length,
    ).toBeGreaterThan(0);
  });

  it('says what ran and whether it got through', () => {
    backend.expectOne('/api/v1/system/status').flush({
      ...quiet,
      aiService: 'ok',
      marketData: { provider: 'alpaca', available: true, detail: null },
      marketScheduled: true,
      lastMarketRefresh: '2026-09-26T17:55:00Z',
      lastMarketRefreshOutcome: '4 quotes from alpaca',
      broker: { ...quiet.broker, broker: 'alpaca_paper', available: true, detail: null },
      tradingEnabled: true,
      lastDigest: {
        id: 3,
        forDate: '2026-09-26',
        ranAt: '2026-09-26T12:30:00Z',
        manual: false,
        items: 2,
        sent: false,
        deliveryError: 'ntfy answered 502',
        body: '',
      },
      lastSnapshot: '2026-09-26',
      activeStrategies: 2,
      notifierConfigured: true,
      channels: [
        { name: 'ntfy', configured: true },
        { name: 'Slack', configured: false },
      ],
    });
    fixture.detectChanges();

    expect(text()).toContain('answering');
    expect(text()).toContain('alpaca, polling every 5 minutes');
    expect(text()).toContain('4 quotes from alpaca');
    expect(text()).toContain('alpaca_paper (paper), trading on, cap $1,000.00 a day');
    expect(text()).toContain('last run Sep 26, 2026, 2 items, not delivered: ntfy answered 502');
    expect(text()).toContain('ntfy set up, Slack not set up');
    expect(text()).toContain('last taken Sep 26, 2026');
    expect(text()).toContain('2 live, asked every 1 minute');
  });

  it('a brief with nothing new in it is quiet, not a failure', () => {
    backend.expectOne('/api/v1/system/status').flush({
      ...quiet,
      lastDigest: {
        id: 4,
        forDate: '2026-09-26',
        ranAt: '2026-09-26T17:00:00Z',
        manual: false,
        slot: 2,
        slotTime: '12:00:00',
        items: 2,
        sent: false,
        deliveryError: null,
        body: '',
      },
    });
    fixture.detectChanges();

    expect(text()).toContain('2 items, kept quiet: nothing in it was new');
    expect(text()).not.toContain('not delivered');
  });

  it('a brief kept here because no channel is set up is not a failure either', () => {
    backend.expectOne('/api/v1/system/status').flush({
      ...quiet,
      lastDigest: {
        forDate: '2026-09-26',
        items: 2,
        sent: false,
        noChannel: true,
        deliveryError: null,
      },
    });
    fixture.detectChanges();

    expect(text()).toContain('2 items, kept on the Briefs page: no channel is set up');
    expect(text()).not.toContain('not delivered');
    expect(text()).not.toContain('kept quiet');
  });

  it('no channel is a quiet line, and one that is set up and fails is a caution', () => {
    const allWell = {
      ...quiet,
      aiService: 'ok',
      lastSnapshot: '2026-09-26',
      lastDigest: {
        forDate: '2026-09-26',
        items: 2,
        sent: false,
        noChannel: true,
        deliveryError: null,
      },
    };
    const page = fixture.nativeElement as HTMLElement;
    const row = (label: string) =>
      [...page.querySelectorAll('.fact')].find((f) =>
        f.querySelector('dt')!.textContent!.includes(label),
      )!;

    backend.expectOne('/api/v1/system/status').flush(allWell);
    fixture.detectChanges();

    expect(row('Notifications').querySelector('dd')!.textContent).toBe(
      'no channel is set up: briefs and alerts are kept on the Briefs page',
    );
    expect(row('Notifications').querySelector('.sr-only')!.textContent).toBe('off:');
    expect(page.querySelector('.state-warn')).toBeNull();
    expect(page.querySelector('.caution')).toBeNull();
    expect(text()).not.toContain('to know about');
    expect(text()).toContain('whether each part of the app is running');
    expect(page.querySelector('details')!.open).toBe(false);

    page.querySelector<HTMLButtonElement>('.again')!.click();
    backend.expectOne('/api/v1/system/status').flush({
      ...allWell,
      notifierConfigured: true,
      channels: [
        { name: 'ntfy', configured: false },
        { name: 'Slack', configured: true },
      ],
      lastDigest: { ...allWell.lastDigest, noChannel: false, deliveryError: 'Slack answered 500' },
    });
    fixture.detectChanges();

    expect(page.querySelector('.caution')!.textContent).toContain('1 thing to know about');
    expect(row('Briefs').classList).toContain('state-warn');
    expect(row('Briefs').textContent).toContain('not delivered: Slack answered 500');
    expect(text()).not.toContain('no channel is set up');
  });

  it('says why there is no net worth snapshot, and a balance is not the reason once there is one', () => {
    const needsOne = 'none yet: the first is taken once an account has a balance';
    const notRun = 'none yet: the daily job that takes them has not run';
    const notHere = 'none yet: the daily job that takes them is not scheduled here';
    const say = (more: object) => {
      backend.expectOne('/api/v1/system/status').flush({ ...quiet, ...more });
      fixture.detectChanges();
      const said = [needsOne, notRun, notHere].filter((s) => text().includes(s));
      (fixture.nativeElement as HTMLElement).querySelector<HTMLButtonElement>('.again')!.click();
      return said;
    };
    expect(say({ anyBalance: false })).toEqual([needsOne]);
    expect(say({ anyBalance: true })).toEqual([notRun]);
    expect(say({ anyBalance: true, digestScheduled: false })).toEqual([notHere]);
    expect(say({ anyBalance: true, lastSnapshot: '2026-09-26' })).toEqual([]);
    backend.expectOne('/api/v1/system/status').flush(quiet);
  });

  it('a failed check is a sentence', () => {
    backend.expectOne('/api/v1/system/status').flush(null, { status: 500, statusText: 'Error' });
    fixture.detectChanges();

    expect(text()).toContain('Could not ask the API how it is doing');
    expect((fixture.nativeElement as HTMLElement).querySelector('details')!.open).toBe(true);
  });
});
