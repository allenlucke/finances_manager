import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { provideRouter } from '@angular/router';
import { MarketsComponent } from './markets';
import { answerAsked, asked as question } from '../../shared/ask-first.testing';

/**
 * A price is not money, and a fake price is not a price. Every claim this screen makes about
 * where a number came from is asserted in the DOM.
 */
describe('MarketsComponent', () => {
  let backend: HttpTestingController;
  let fixture: ReturnType<typeof TestBed.createComponent<MarketsComponent>>;
  let component: Record<string, any>;

  const text = () => (fixture.nativeElement as HTMLElement).textContent ?? '';

  const liveStatus = {
    provider: 'alpaca',
    available: true,
    detail: null,
    scheduled: true,
    refreshEvery: 'PT5M',
    notifierConfigured: false,
    lastRefreshAt: '2026-09-25T20:00:00Z',
    lastRefreshOutcome: '2 quotes from alpaca',
    fundSource: 'tiingo',
    fundSourceDetail: 'Mutual funds are priced by Tiingo, once a day at the close.',
  };

  const aapl = {
    securityId: 1,
    symbol: 'AAPL',
    name: 'Apple',
    price: 189.3,
    previousClose: 187.1,
    changePct: 1.1758,
    asOf: '2026-09-25T19:59:58Z',
    previousCloseAt: null as string | null,
    crypto: false,
    closeDate: null as string | null,
    source: 'alpaca',
    noPriceNote: null as string | null,
    watched: true,
    held: false,
  };

  const tradingOff = {
    enabled: false,
    dailyNotionalCap: 1000,
    usedToday: 0,
    remainingToday: 1000,
    broker: {
      broker: 'none',
      available: false,
      paper: true,
      marketOpen: null,
      buyingPower: null,
      portfolioValue: null,
      detail: "TRADING_BROKER is 'none'.",
    },
  };

  type Answer = { body: unknown; status?: number };
  function answerAll(overrides: Partial<Record<string, Answer>> = {}) {
    // The orders card is a child; it asks for its data when the template first renders.
    fixture.detectChanges();
    const answers: Record<string, Answer> = {
      '/api/v1/market/status': { body: liveStatus },
      '/api/v1/market/watchlist': { body: [] },
      '/api/v1/market/quotes': { body: [] },
      '/api/v1/market/holdings': { body: [] },
      '/api/v1/market/alerts/events': { body: [] },
      '/api/v1/market/alerts': { body: [] },
      '/api/v1/orders/status': { body: tradingOff },
      '/api/v1/orders': { body: [] },
      ...overrides,
    };
    for (const [path, answer] of Object.entries(answers)) {
      const pending = backend.match((r) => r.url === path || r.url.startsWith(path + '?'));
      // The card's own requests are only issued once; a reload of this screen does not repeat them.
      if (pending.length === 0 && path.startsWith('/api/v1/orders')) continue;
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
    fixture = TestBed.createComponent(MarketsComponent);
    component = fixture.componentInstance as unknown as Record<string, any>;
    backend = TestBed.inject(HttpTestingController);
  });

  afterEach(() => backend.verify());

  it("shows the quote, today's move with its sign, and where it came from", () => {
    answerAll({ '/api/v1/market/quotes': { body: [aapl] } });
    fixture.detectChanges();

    expect(text()).toContain('AAPL');
    expect(text()).toContain('$189.30');
    expect(text()).toContain('+1.18%');
    expect(text()).toContain('Quotes from alpaca');
    expect(text()).not.toContain('fake prices');
    expect(text()).toContain('alerts are recorded but not pushed anywhere');
  });

  it('has the orders directly under the watchlist, before the holdings and the alerts', () => {
    answerAll({ '/api/v1/market/quotes': { body: [aapl] } });
    fixture.detectChanges();
    const cards = [...(fixture.nativeElement as HTMLElement).querySelectorAll('mat-card')];
    expect(cards.map((c) => c.querySelector('h2')?.textContent?.trim())).toEqual([
      'Watchlist',
      'Orders',
      'Holdings at last quote',
      'Price alerts',
    ]);
    // Where it is changes nothing about when it is open: no draft waits here.
    expect(cards[1].querySelector('details')!.open).toBe(false);
  });

  const menuOf = (what: string) => {
    (fixture.nativeElement as HTMLElement)
      .querySelector<HTMLButtonElement>(`button[aria-label="More for ${what}"]`)!
      .click();
    fixture.detectChanges();
    return [...document.querySelectorAll<HTMLButtonElement>('.mat-mdc-menu-panel button')];
  };
  const tiles = () =>
    [...(fixture.nativeElement as HTMLElement).querySelectorAll('.strip > div')].map((d) => [
      d.className,
      (d.textContent ?? '').replace(/\s+/g, ' ').trim(),
    ]);
  const fold = (name: string) =>
    (fixture.nativeElement as HTMLElement).querySelector<HTMLDetailsElement>(`.${name} details`)!;
  const firedAlert = {
    id: 1,
    securityId: 1,
    symbol: 'AAPL',
    rule: 'above',
    threshold: 190,
    active: true,
    armed: false,
    lastFiredAt: '2026-09-25T15:05:00Z',
    note: null,
  };

  it('opens on what is followed, the alerts that are on and the drafts waiting', () => {
    answerAll({
      '/api/v1/market/quotes': {
        body: [
          { ...aapl, held: false },
          { ...aapl, securityId: 2, symbol: 'VTI', held: true },
        ],
      },
      '/api/v1/market/alerts': { body: [firedAlert, { ...firedAlert, id: 2, active: false }] },
    });
    fixture.detectChanges();
    expect(tiles()).toEqual([
      ['in', 'Prices followed21 of them held'],
      ['warn', 'Alerts on1 1 fired, and still past its line'],
      ['looks', 'Draft orders0nothing waiting for you'],
    ]);
  });

  it('asks before it removes an alert or stops watching, and a no changes nothing', () => {
    answerAll({
      '/api/v1/market/quotes': { body: [aapl] },
      '/api/v1/market/watchlist': {
        body: [
          {
            id: 4,
            securityId: 1,
            symbol: 'AAPL',
            name: 'Apple',
            note: 'Wait for spring',
            createdAt: '2026-08-31T15:00:00Z',
          },
        ],
      },
      '/api/v1/market/alerts': { body: [firedAlert] },
    });
    fixture.detectChanges();
    const choose = (trigger: string, item: string) => {
      (fixture.nativeElement as HTMLElement).querySelector<HTMLButtonElement>(trigger)!.click();
      fixture.detectChanges();
      [...document.querySelectorAll<HTMLButtonElement>('.mat-mdc-menu-panel button')]
        .find((b) => b.textContent!.includes(item))!
        .click();
      fixture.detectChanges();
    };

    const watched = 'button[aria-label="More for AAPL"]';
    choose(watched, 'Stop watching');
    expect(question()).toContain('Stop watching AAPL? On your list since Aug 31, 2026.');
    expect(question()).toContain('Your note goes with it: Wait for spring');
    expect(question()).toContain('Any alert on it stays set.');
    expect(question()).not.toContain('You hold it');
    answerAsked('keep');
    backend.expectNone((r) => r.method === 'DELETE');

    const alert = '.alerts button[aria-label^="More for"]';
    choose(alert, 'Remove this alert');
    expect(question()).toContain('Remove the alert on AAPL?');
    expect(question()).toContain('Its record of every time it fired goes with it.');
    expect(question()).not.toContain('It has never fired');
    answerAsked('keep');
    backend.expectNone((r) => r.method === 'DELETE');

    choose(alert, 'Remove this alert');
    answerAsked('yes');
    backend.expectOne({ method: 'DELETE', url: '/api/v1/market/alerts/1' }).flush(null);
    answerAll();
  });

  it('a figure that could not be loaded is left out, never nought', () => {
    answerAll({
      '/api/v1/market/quotes': { body: null, status: 500 },
      '/api/v1/market/alerts': { body: null, status: 500 },
      '/api/v1/orders': { body: null, status: 500 },
    });
    fixture.detectChanges();
    expect(tiles()).toEqual([]);
    // Both folds have something to say, so both are open.
    expect(fold('alerts').open).toBe(true);
    expect(fold('orders').open).toBe(true);
  });

  it('the alerts and the orders are folded while neither needs anything', () => {
    answerAll();
    fixture.detectChanges();
    expect(fold('alerts').open).toBe(false);
    expect(fold('orders').open).toBe(false);
  });

  it('draws each move from the middle, against the largest, and pauses an alert from its menu', () => {
    answerAll({
      '/api/v1/market/quotes': {
        body: [
          { ...aapl, changePct: 4 },
          { ...aapl, securityId: 2, symbol: 'VTI', changePct: -1 },
          { ...aapl, securityId: 3, symbol: 'NEW', changePct: null },
        ],
      },
      '/api/v1/market/alerts': { body: [firedAlert] },
    });
    fixture.detectChanges();
    const bars = [...(fixture.nativeElement as HTMLElement).querySelectorAll('.move i')].map(
      (b) => [(b as HTMLElement).style.width, b.className],
    );
    expect(bars).toEqual([
      ['50%', ''],
      ['12.5%', 'down'],
    ]);
    menuOf('AAPL alert')
      .find((b) => b.textContent?.includes('Pause it'))!
      .click();
    const request = backend.expectOne('/api/v1/market/alerts/1/active');
    expect(request.request.body).toEqual({ active: false });
    request.flush({ ...firedAlert, active: false });
    answerAll();
  });

  it('says market data is off, in text, and disables the refresh', () => {
    answerAll({
      '/api/v1/market/status': {
        body: {
          ...liveStatus,
          provider: 'none',
          available: false,
          detail: "MARKET_DATA_PROVIDER is 'none'.",
        },
      },
    });
    fixture.detectChanges();

    expect(text()).toContain('Market data is off');
    expect(text()).toContain('MARKET_DATA_PROVIDER');
    const refresh = [...(fixture.nativeElement as HTMLElement).querySelectorAll('button')].find(
      (b) => b.textContent?.includes('Refresh quotes'),
    );
    expect(refresh?.disabled).toBe(true);
  });

  it('labels fake prices as fake, on the banner and on every row', () => {
    answerAll({
      '/api/v1/market/status': { body: { ...liveStatus, provider: 'fake' } },
      '/api/v1/market/quotes': { body: [{ ...aapl, source: 'fake' }] },
    });
    fixture.detectChanges();

    expect(text()).toContain('These are fake prices');
    expect(text().match(/fake/g)?.length ?? 0).toBeGreaterThanOrEqual(2);
  });

  it('shows a holding two ways and says which one the balance uses', () => {
    answerAll({
      '/api/v1/market/holdings': {
        body: [
          {
            accountId: 1,
            accountName: 'Brokerage',
            securityId: 2,
            symbol: 'FXAIX',
            securityName: 'Fidelity 500',
            cash: false,
            snapshotAsOf: '2026-08-27',
            quantity: 10,
            snapshotPrice: 200,
            snapshotValue: 2000,
            livePrice: 201.44,
            quoteAsOf: '2026-09-25T20:00:00Z',
            quoteCloseDate: null,
            quoteSource: 'alpaca',
            liveValue: 2014.4,
            noPriceNote: null,
          },
        ],
      },
    });
    fixture.detectChanges();

    expect(text()).toContain('$2,000.00');
    expect(text()).toContain('as of Aug 27, 2026');
    expect(text()).toContain('refreshing every 5 minutes');
    expect(text()).not.toContain('PT5M');
    expect(text()).toContain('$2,014.40');
    expect(text()).toContain('Balances and net worth use the first');
  });

  const NOBODY = 'No price source carries this. Its value comes from the last positions file.';
  const stock = {
    accountId: 1,
    accountName: 'Brokerage',
    securityId: 1,
    symbol: 'AAPL',
    securityName: 'Apple',
    cash: false,
    snapshotAsOf: '2026-12-01',
    quantity: 1,
    snapshotPrice: 180,
    snapshotValue: 180,
    livePrice: 189.3,
    quoteAsOf: '2026-09-25T19:59:58Z',
    quoteCloseDate: null as string | null,
    quoteSource: 'alpaca' as string | null,
    liveValue: 189.3 as number | null,
    noPriceNote: null as string | null,
  };
  /** The cells of one row in the holdings table, which is the one with a "Quote as of" heading. */
  const holdingRow = (symbol: string) => {
    const root = fixture.nativeElement as HTMLElement;
    const table = [...root.querySelectorAll('table')].find((t) =>
      t.textContent?.includes('Quote as of'),
    );
    const row = [...(table?.querySelectorAll('tbody tr') ?? [])].find((r) =>
      r.textContent?.includes(symbol),
    );
    return (row?.textContent ?? '').replace(/\s+/g, ' ');
  };

  it('every symbol leads to its own page, and cash to none', () => {
    answerAll({
      '/api/v1/market/quotes': { body: [aapl, { ...aapl, securityId: 3, symbol: 'BTC/USD' }] },
      '/api/v1/market/holdings': {
        body: [
          { ...stock, symbol: 'VTI' },
          { ...stock, symbol: 'SPAXX', cash: true },
        ],
      },
      '/api/v1/market/alerts': {
        body: [
          {
            id: 1,
            securityId: 5,
            symbol: 'SPY',
            rule: 'above',
            threshold: 700,
            active: true,
            armed: true,
            lastFiredAt: null,
            note: null,
            crypto: false,
          },
        ],
      },
    });
    fixture.detectChanges();

    const links = [
      ...(fixture.nativeElement as HTMLElement).querySelectorAll('a[href^="/markets/"]'),
    ].map((a) => a.getAttribute('href'));
    expect(links.sort()).toEqual([
      '/markets/AAPL',
      '/markets/BTC%2FUSD',
      '/markets/SPY',
      '/markets/VTI',
    ]);
    expect(text()).toContain('SPAXX');
  });

  it('writes a closing price as the close of its day, and a trade as a moment', () => {
    answerAll({
      '/api/v1/market/quotes': {
        body: [
          aapl,
          {
            ...aapl,
            securityId: 2,
            symbol: 'VFINX',
            price: 141.92,
            asOf: '2026-12-23T21:00:00Z',
            closeDate: '2026-12-23',
            source: 'tiingo',
          },
        ],
      },
    });
    fixture.detectChanges();

    const rows = [...(fixture.nativeElement as HTMLElement).querySelectorAll('tbody tr')].map((r) =>
      (r.textContent ?? '').replace(/\s+/g, ' '),
    );
    const trade = rows.find((r) => r.includes('AAPL'))!;
    const close = rows.find((r) => r.includes('VFINX'))!;
    expect(close).toContain('close of Dec 23, 2026 · Tiingo');
    expect(close).toContain('+1.18% that day');
    expect(close).not.toMatch(/\d (AM|PM)/);
    expect(trade).toMatch(/Sep 25, 2026, \d+:59 (AM|PM) · Alpaca/);
    expect(trade).not.toContain('close of');
    expect(trade).not.toContain('that day');
  });

  it("labels a share's official close as a fund's is, and never gives it a time", () => {
    const shut = { ...aapl, asOf: '2026-12-28T21:00:00Z', closeDate: '2026-12-28' };
    answerAll({ '/api/v1/market/quotes': { body: [shut] } });
    fixture.detectChanges();
    const row = () =>
      (fixture.nativeElement as HTMLElement)
        .querySelector('tbody tr')!
        .textContent!.replace(/\s+/g, ' ');
    expect(row()).toContain('close of Dec 28, 2026 · Alpaca');
    expect(row()).toContain('that day');
    expect(row()).not.toMatch(/\d (AM|PM)/);
  });

  it('labels a holding at a closing price, and one at a trade, each with its source', () => {
    answerAll({
      '/api/v1/market/holdings': {
        body: [
          stock,
          {
            ...stock,
            symbol: 'VFINX',
            quoteAsOf: '2026-12-23T21:00:00Z',
            quoteCloseDate: '2026-12-23',
            quoteSource: 'tiingo',
          },
        ],
      },
    });
    fixture.detectChanges();

    expect(holdingRow('VFINX')).toContain('close of Dec 23, 2026 · Tiingo');
    expect(holdingRow('AAPL')).toContain('· Alpaca');
    expect(holdingRow('AAPL')).not.toContain('close of');
    expect(text()).not.toContain('No price source carries this');
  });

  it("says why a holding has no price and shows the file's value, only where that is so", () => {
    const unpriced = {
      ...stock,
      livePrice: null,
      quoteAsOf: null,
      quoteSource: null,
      liveValue: null,
    };
    answerAll({
      '/api/v1/market/holdings': {
        body: [
          { ...unpriced, symbol: 'PLANTRUST', snapshotValue: 300, noPriceNote: NOBODY },
          { ...unpriced, symbol: 'NEWONE' },
          stock,
        ],
      },
    });
    fixture.detectChanges();

    expect(holdingRow('PLANTRUST')).toContain(NOBODY);
    expect(holdingRow('PLANTRUST').match(/\$300\.00/g)).toHaveLength(2);
    expect(holdingRow('PLANTRUST')).not.toContain('no quote yet');
    const labels = [
      ...(fixture.nativeElement as HTMLElement).querySelectorAll('[data-label="From the file"]'),
    ].map((cell) => cell.textContent?.trim());
    expect(labels).toEqual(['$300.00']);
    expect(holdingRow('NEWONE')).toContain('no quote yet');
    expect(holdingRow('NEWONE')).not.toContain('No price source');
    expect(holdingRow('AAPL')).not.toContain('No price source');
  });

  it('says where mutual funds are priced, or which setting would price them', () => {
    answerAll();
    fixture.detectChanges();
    expect(text()).toContain('Mutual funds are priced by Tiingo, once a day at the close.');
    expect(text()).not.toContain('TIINGO_API_TOKEN');

    component['reload']();
    answerAll({
      '/api/v1/market/status': {
        body: {
          ...liveStatus,
          fundSource: null,
          fundSourceDetail:
            "Mutual funds are not priced. Set TIINGO_API_TOKEN to price them at each day's close.",
        },
      },
    });
    fixture.detectChanges();
    expect(text()).toContain('Set TIINGO_API_TOKEN');
    expect(text()).not.toContain('priced by Tiingo');
  });

  it('sends the alert threshold as a string and the symbol uppercased', () => {
    answerAll();
    component['alertForm'].setValue({
      symbol: 'aapl',
      rule: 'above',
      threshold: '190.50',
      note: '',
    });
    component['addAlert']();

    const request = backend.expectOne('/api/v1/market/alerts');
    expect(request.request.method).toBe('POST');
    expect(request.request.body).toEqual({
      symbol: 'AAPL',
      rule: 'above',
      threshold: '190.50',
      note: null,
    });
    request.flush({ id: 1 });
    answerAll();
  });

  it('describes an alert in words and shows whether it is armed', () => {
    answerAll({
      '/api/v1/market/alerts': {
        body: [
          {
            id: 1,
            securityId: 1,
            symbol: 'AAPL',
            name: 'Apple',
            rule: 'above',
            threshold: 190,
            active: true,
            armed: false,
            lastFiredAt: '2026-09-25T15:05:00Z',
            note: 'take profit',
          },
          {
            id: 2,
            securityId: 1,
            symbol: 'MSFT',
            name: null,
            rule: 'pct_move',
            threshold: 3,
            active: false,
            armed: true,
            lastFiredAt: null,
            note: null,
          },
        ],
      },
    });
    fixture.detectChanges();

    expect(text()).toContain('rises above $190.00');
    expect(text()).toContain('fired, and re-arms when the condition clears');
    expect(text()).toContain('moves more than 3%');
    expect(text()).toContain('paused');
    const shares = [
      ...(fixture.nativeElement as HTMLElement).querySelectorAll('.alerts td.cell-main'),
    ].map((e) => e.textContent!.replace(/\s+/g, ' ').trim());
    expect(shares).toEqual(['AAPL Apple', 'MSFT']);
  });

  it('shows an undelivered firing with the reason', () => {
    answerAll({
      '/api/v1/market/alerts/events': {
        body: [
          {
            id: 1,
            alertId: 1,
            symbol: 'AAPL',
            rule: 'above',
            threshold: 190,
            price: 195,
            firedAt: '2026-09-25T15:20:00Z',
            message: 'AAPL is above 190: 195',
            delivered: false,
            deliveryError: 'ntfy answered 502',
          },
        ],
      },
    });
    fixture.detectChanges();

    expect(text()).toContain('AAPL is above 190: 195');
    expect(text()).toContain('no: ntfy answered 502');
    expect(text()).not.toContain('held for the next brief');
    expect(text()).not.toContain('kept here');
  });

  it('a firing with no channel set up is kept here, and is not a failure', () => {
    answerAll({
      '/api/v1/market/alerts/events': {
        body: [
          {
            id: 1,
            alertId: 1,
            symbol: 'AAPL',
            rule: 'above',
            threshold: 190,
            price: 195,
            firedAt: '2026-09-25T15:20:00Z',
            message: 'AAPL is above 190: 195',
            delivered: false,
            deliveryError: null,
            noChannel: true,
          },
        ],
      },
    });
    fixture.detectChanges();

    expect(text()).toContain('kept here, no channel is set up');
    expect((fixture.nativeElement as HTMLElement).querySelector('td .failed')).toBeNull();
  });

  it('a firing held for a brief is not shown as a failure, and says which brief once it was in one', () => {
    const held = {
      alertId: 1,
      symbol: 'AAPL',
      rule: 'above',
      threshold: 190,
      price: 195,
      firedAt: '2026-09-25T15:20:00Z',
      message: 'AAPL is above 190: 195',
      delivered: false,
      deliveryError: null,
      held: true,
    };
    answerAll({
      '/api/v1/market/alerts/events': {
        body: [
          { ...held, id: 2, briefedAt: null },
          { ...held, id: 1, briefedAt: '2026-09-25T17:00:00Z' },
        ],
      },
    });
    fixture.detectChanges();

    expect(text()).toContain('held for the next brief');
    expect(text()).toMatch(/in the brief of Sep 25, 2026/);
    expect((fixture.nativeElement as HTMLElement).querySelector('td .failed')).toBeNull();
  });

  it('a failed quotes request is a sentence, not "nothing watched yet"', () => {
    answerAll({ '/api/v1/market/quotes': { body: null, status: 500 } });
    fixture.detectChanges();

    expect(text()).toContain('Could not load quotes');
    expect(text()).not.toContain('Nothing watched yet');
  });

  it('says so when the watchlist failed, because a symbol cannot be taken off it', () => {
    answerAll({
      '/api/v1/market/quotes': { body: [aapl] },
      '/api/v1/market/watchlist': { body: null, status: 500 },
    });
    fixture.detectChanges();

    expect(text()).toContain('AAPL');
    expect(text()).toContain('Could not load the watchlist.');
    const stop = menuOf('AAPL').find((b) => b.textContent?.includes('Stop watching'));
    expect(stop?.disabled).toBe(true);
  });

  const btc = {
    ...aapl,
    securityId: 2,
    symbol: 'BTC/USD',
    name: null,
    price: 105,
    changePct: 5,
    previousCloseAt: '2026-09-25T05:00:00Z',
    crypto: true,
  };
  const clean = () => text().replace(/\s+/g, ' ');

  it('labels a crypto pair and says since when it moved, never "today"', () => {
    answerAll({ '/api/v1/market/quotes': { body: [btc] } });
    fixture.detectChanges();

    expect(clean()).toContain('BTC/USD · crypto');
    // The hour is on this browser's clock, so only that there is one is asserted.
    expect(clean()).toMatch(/\+5\.00% since Sep 2[45], 2026, \d+:\d\d [AP]M/);
    const cell = (fixture.nativeElement as HTMLElement).querySelector('td.mat-column-change');
    expect(cell?.getAttribute('data-label')).toBeNull();
  });

  it('says "since its last daily close" when the source gave no hour, and nothing of a share', () => {
    answerAll({ '/api/v1/market/quotes': { body: [aapl, { ...btc, previousCloseAt: null }] } });
    fixture.detectChanges();

    expect(clean()).toContain('+5.00% since its last daily close');
    expect(clean().match(/since its last/g)).toHaveLength(1);
    expect(clean()).not.toContain('AAPL · crypto');
  });

  it('takes a crypto pair for a watch and an alert, and says what a wrong one should look like', () => {
    answerAll();
    const wrong = 'A ticker (AAPL) or a crypto pair (BTC/USD)';
    const input = (fixture.nativeElement as HTMLElement).querySelector(
      'input[formControlName="symbol"]',
    ) as HTMLInputElement;
    const type = (value: string) => {
      input.value = value;
      input.dispatchEvent(new Event('input'));
      input.dispatchEvent(new Event('blur'));
      fixture.detectChanges();
    };
    type('BTC/');
    expect(text()).toContain(wrong);
    type('btc/usd');
    expect(text()).not.toContain(wrong);

    component['watch']();
    const watched = backend.expectOne(
      (r) => r.method === 'POST' && r.url === '/api/v1/market/watchlist',
    );
    expect(watched.request.body.symbol).toBe('BTC/USD');
    watched.flush({ id: 1, securityId: 2, symbol: 'BTC/USD', crypto: true });
    answerAll();

    component['alertForm'].setValue({
      symbol: 'btc/usd',
      rule: 'below',
      threshold: '90',
      note: '',
    });
    component['addAlert']();
    const alert = backend.expectOne(
      (r) => r.method === 'POST' && r.url === '/api/v1/market/alerts',
    );
    expect(alert.request.body.symbol).toBe('BTC/USD');
    alert.flush({});
    answerAll();
  });
});
