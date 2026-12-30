import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { ActivatedRoute, convertToParamMap, provideRouter } from '@angular/router';
import { BehaviorSubject } from 'rxjs';
import { SymbolComponent } from './symbol';
import { answerAsked, asked as question } from '../../shared/ask-first.testing';

/**
 * Nine parts, each with a request of its own. What is pinned is what a person reads: which part
 * is loading, which failed, which has nothing, and who said each figure and when.
 */
describe('SymbolComponent', () => {
  const PARTS = '/api/v1/market/symbols/';
  const ALERTS = '/api/v1/market/alerts';
  const LIMIT =
    "Alpaca's free plan does not provide: fundamentals such as earnings, P/E and market value.";
  const AT = '2026-12-24T17:00:00Z';

  let backend: HttpTestingController;
  let fixture: ReturnType<typeof TestBed.createComponent<SymbolComponent>>;
  let params: BehaviorSubject<ReturnType<typeof convertToParamMap>>;

  const element = () => fixture.nativeElement as HTMLElement;
  const text = () => (element().textContent ?? '').replace(/\s+/g, ' ');
  const card = (name: string) =>
    (element().querySelector(`mat-card.${name}`)?.textContent ?? '').replace(/\s+/g, ' ');
  const button = (label: string) =>
    [...element().querySelectorAll('button')].find((b) => b.textContent?.includes(label));

  const points = [
    { date: '2025-12-23', close: 100 },
    { date: '2026-06-23', close: 130 },
    { date: '2026-12-23', close: 125 },
  ];
  const latest = {
    price: 126.5,
    previousClose: 125,
    previousCloseAt: null,
    changePct: 1.2,
    asOf: AT,
    closeDate: null as string | null,
    source: 'alpaca',
    behind: 'It is asked every 5 minutes, so this can be that far behind.',
  };
  const prices = {
    symbol: 'AAPL',
    known: true,
    name: 'Example Company',
    crypto: false,
    cash: false,
    latest: latest as typeof latest | null,
    noQuote: null as string | null,
    points,
    sources: ['alpaca'],
    ranges: [
      { key: '1m', label: '1 month', from: null, to: null, changePct: null, whole: true },
      { key: '1y', label: '1 year', from: points[0], to: points[2], changePct: 25, whole: true },
      { key: '5y', label: '5 years', from: points[0], to: points[2], changePct: 25, whole: false },
    ],
    high: points[1],
    low: points[0],
    yearIsWhole: true,
    history: 'Closing prices are kept from Dec 23, 2025 to Dec 23, 2026.',
    notes: [] as string[],
    wantsMore: false,
    move: { outcome: 'usual', says: null } as object | null,
  };
  const position = {
    accountId: 4,
    accountName: 'Example brokerage',
    snapshotAsOf: '2026-12-01',
    quantity: 10,
    snapshotValue: 1200,
    costBasis: 900 as number | null,
    livePrice: 126.5,
    liveValue: 1265 as number | null,
    quoteAsOf: AT,
    quoteCloseDate: null,
    quoteSource: 'alpaca',
    paid: 1000,
    received: 0,
    historyFrom: '2025-12-23' as string | null,
    historyShares: 10,
    historyIsWhole: true,
  };
  const owned = {
    positions: [position],
    heldForOthers: [] as object[],
    total: { quantity: 10, snapshotValue: 1200, liveValue: 1265 } as object | null,
    trades: [] as object[],
    unreadable: 0,
  };
  const test = {
    runId: 12,
    kind: 'sma_cross',
    params: { fast: '5', slow: '20' },
    timeframe: '1Day',
    start: '2016-01-04',
    end: '2026-12-23',
    provider: 'alpaca',
    trades: 84,
    returnPct: 41.2,
    holdReturnPct: 212.4,
    outOfSampleReturnPct: null,
    createdAt: AT,
  };
  const told = (outcome: string, answer: object | null, over: object = {}) => ({
    symbol: 'AAPL',
    outcome,
    says: null,
    answeredAt: AT,
    answer,
    notProvided: null,
    ...over,
  });
  const about = {
    source: 'alpaca',
    name: 'Example Company',
    exchange: 'NASDAQ',
    assetClass: 'us_equity',
    status: 'active',
    tradable: true,
    fractionable: null,
    description: null,
    pricedFrom: null,
    pricedTo: null,
  };
  const dividend = {
    exDate: '2026-11-10',
    amount: 0.26,
    payableDate: '2026-11-14',
    special: false,
  };
  const actions = {
    source: 'alpaca',
    since: '2021-12-24',
    dividends: [dividend],
    splits: [{ exDate: '2024-06-10', oldShares: 1, newShares: 10 }],
  };
  const news = {
    source: 'alpaca',
    since: '2026-11-24',
    articles: [
      {
        headline: 'A made-up headline',
        source: 'example wire',
        at: AT,
        url: 'https://news.example/1',
      },
    ],
  };
  const filing = {
    accessionNumber: '0000320193-26-000024',
    form: '8-K',
    filedOn: '2026-11-02',
    kind: 'results',
    words: ['results'],
    url: 'https://www.sec.gov/Archives/edgar/data/320193/000032019326000024/aapl.htm' as
      string | null,
  };
  const none = { count: 0, newest: [] as object[] };
  const filings = {
    symbol: 'AAPL',
    outcome: 'found',
    says: null as string | null,
    answeredAt: AT as string | null,
    since: '2025-12-24' as string | null,
    reports: { count: 1, newest: [filing] },
    insider: none,
    other: none,
  };
  const CAUTION =
    'All of this is estimated, from a feed whose trades are 15 minutes late. A put can be a hedge ' +
    'as easily as a bet, and none of it says what the share will do.';
  const session = (day: string, movePct: number | null = 1.88) => ({
    day,
    volume: 6700,
    putCallRatio: 0.1754 as number | null,
    movePct,
    moveExpiresOn: movePct === null ? null : '2026-12-31',
    whole: true,
  });
  const PRICED =
    'Options that expire on Dec 31, 2026 price in a move of about 1.9% either way by then (estimated).';
  const NOT_YET =
    'There is not enough history yet to say what is unusual for it: 20 earlier sessions are needed, and 0 are kept.';
  const options = {
    symbol: 'AAPL',
    outcome: 'found',
    says: null as string | null,
    day: '2026-12-23',
    readAt: AT as string | null,
    price: 125,
    source: 'alpaca' as string | null,
    pricedIn: [PRICED],
    unusual: [] as string[],
    history: NOT_YET as string | null,
    large: [] as string[],
    figures: ['6,700 contracts traded on Dec 23, 2026: 5,700 calls and 1,000 puts.'],
    notes: ['Options that expire after Dec 23, 2026 and by Feb 6, 2027 are counted.'],
    caution: CAUTION as string | null,
    sessions: [session('2026-12-23')],
  };
  const alert = {
    id: 9,
    securityId: 1,
    symbol: 'AAPL',
    rule: 'above',
    threshold: 200,
    active: true,
    armed: true,
    lastFiredAt: null,
    note: null,
    crypto: false,
  };

  const usual: Record<string, unknown> = {
    [`${PARTS}prices`]: prices,
    [`${PARTS}owned`]: owned,
    [`${PARTS}tested`]: [test],
    [`${PARTS}about`]: told('found', about, { notProvided: LIMIT }),
    [`${PARTS}actions`]: told('found', actions),
    [`${PARTS}news`]: told('found', news),
    [`${PARTS}filings`]: filings,
    [`${PARTS}options`]: options,
    [ALERTS]: [alert, { ...alert, id: 10, symbol: 'SPY', threshold: 700 }],
    '/api/v1/strategies/catalog': [
      { kind: 'sma_cross', label: 'Moving-average crossover', params: [] },
    ],
  };
  const FAILS = Symbol('fails');

  /** Answers every request waiting. A part given FAILS answers with a 500. */
  function answer(overrides: Record<string, unknown> = {}) {
    const all: Record<string, unknown> = { ...usual, ...overrides };
    for (const request of backend.match((r) => r.method === 'GET' && r.url in all)) {
      const body = all[request.request.url];
      if (body === FAILS) request.flush(null, { status: 500, statusText: 'Error' });
      else request.flush(body as never);
    }
    fixture.detectChanges();
  }
  /** One part answered its own way, and the rest as usual. */
  const part = (name: string, body: unknown) => answer({ [PARTS + name]: body });

  function open(symbol = 'AAPL') {
    params = new BehaviorSubject(convertToParamMap({ symbol }));
    TestBed.configureTestingModule({
      providers: [
        provideZonelessChangeDetection(),
        provideHttpClient(),
        provideHttpClientTesting(),
        provideRouter([]),
        { provide: ActivatedRoute, useValue: { paramMap: params } },
      ],
    });
    backend = TestBed.inject(HttpTestingController);
    fixture = TestBed.createComponent(SymbolComponent);
    fixture.detectChanges();
  }

  afterEach(() => backend.verify());

  it('says of each part that it is loading, and nothing about it being empty', () => {
    open();
    expect(card('prices')).toContain('Loading prices.');
    expect(card('owned')).toContain('Loading what you own of it.');
    expect(card('owned')).not.toContain('You do not own any');
    expect(card('alerts')).toContain('Loading its alerts.');
    expect(card('alerts')).not.toContain('No alerts');
    expect(card('tested')).toContain('Loading what was tested.');
    expect(card('tested')).not.toContain('Nothing yet');
    expect(card('about')).toContain('Loading its details.');
    expect(card('actions')).toContain('Loading its dividends and splits.');
    expect(card('news')).toContain('Loading its news.');
    expect(card('filings')).toContain('Loading its filings.');
    expect(card('options')).toContain('Loading its options.');
    answer();
    expect(text()).not.toContain('Loading');
  });

  const strip = () =>
    (element().querySelector('.strip')?.textContent ?? '').replace(/\s+/g, ' ').trim();
  const isOpen = (name: string) =>
    element().querySelector<HTMLDetailsElement>(`mat-card.${name} details`)!.open;

  it('opens on the price, what is owned by the file and by the quote, and the year', () => {
    open();
    expect(strip()).toBe('');
    answer();
    expect(strip()).toContain('Latest price$126.50');
    expect(strip()).toContain('52-week low and high$100.00 to $130.00');
    expect(strip()).toContain('Dec 23, 2025 and Jun 23, 2026, by closing price.');
    expect(strip()).toContain(
      'What you own, by the positions file$1,200.00 $1,265.00 at the latest quote',
    );
    expect(['tested', 'about', 'actions', 'news', 'filings', 'options'].map(isOpen)).toEqual([
      false,
      false,
      false,
      false,
      false,
      false,
    ]);
  });

  it('a part a source could not be asked for is open, and one it does not have is not', () => {
    open();
    part('about', {
      symbol: 'AAPL',
      outcome: 'could_not_ask',
      says: 'Alpaca could not be asked just now.',
      answeredAt: null,
      answer: null,
      notProvided: null,
    });
    part('news', {
      symbol: 'AAPL',
      outcome: 'not_in_plan',
      says: 'The plan does not cover news.',
      answeredAt: null,
      answer: null,
      notProvided: null,
    });
    expect(isOpen('about')).toBe(true);
    expect(isOpen('news')).toBe(false);
    answer();
  });

  const failures: [string, string, string, string][] = [
    ['prices', `${PARTS}prices`, 'Could not load the prices.', 'Closing prices are kept'],
    ['owned', `${PARTS}owned`, 'Could not load what you own of it.', 'You do not own any'],
    ['alerts', ALERTS, 'Could not load its alerts.', 'No alerts on it yet'],
    ['tested', `${PARTS}tested`, 'Could not load what was tested on it.', 'Nothing yet'],
    ['about', `${PARTS}about`, 'Could not load its details.', 'NASDAQ'],
    ['actions', `${PARTS}actions`, 'Could not load its dividends and splits.', 'None since'],
    ['news', `${PARTS}news`, 'Could not load its news.', 'No headlines'],
    ['filings', `${PARTS}filings`, 'Could not load its filings.', 'The SEC has no filings'],
    ['options', `${PARTS}options`, 'Could not load its options.', 'estimated, from'],
  ];
  it.each(failures)(
    'a failed request for %s is said in its own card only',
    (name, url, says, not) => {
      open();
      answer({ [url]: FAILS });
      expect(card(name)).toContain(says);
      expect(card(name)).not.toContain(not);
      if (['tested', 'about', 'actions', 'news', 'filings', 'options'].includes(name))
        expect(isOpen(name)).toBe(true);
      expect(element().querySelectorAll('[role="alert"]')).toHaveLength(1);
    },
  );

  describe('the price', () => {
    it('is a moment with its time, its source and how far behind it can be', () => {
      open();
      answer();
      expect(strip()).toContain('$126.50');
      expect(strip()).toContain('+1.20%');
      expect(strip()).toMatch(/As of Dec 24, 2026, \d+:00 (AM|PM) · Alpaca/);
      expect(strip()).toContain('asked every 5 minutes');
      expect(strip()).not.toContain('As of close of');
      expect(text()).not.toContain('made up');
    });

    it("of a fund is a day's close, and has no age", () => {
      open();
      part('prices', {
        ...prices,
        latest: { ...latest, closeDate: '2026-12-23', source: 'tiingo' },
      });
      expect(strip()).toContain('As of close of Dec 23, 2026 · Tiingo.');
      expect(strip()).toContain('that day');
      expect(strip()).not.toMatch(/(minute|hour|day)s? old/);
      answer();
    });

    it('changes with the stretch, says from which close to which, and gives the year', () => {
      open();
      answer();
      expect(card('prices')).toContain(
        '+25.00% from the close of Dec 23, 2025 ($100.00) to the close of Dec 23, 2026 ($125.00).',
      );
      expect(card('prices')).not.toContain('do not reach back');

      button('5 years')!.click();
      fixture.detectChanges();
      expect(button('5 years')!.getAttribute('aria-pressed')).toBe('true');
      expect(card('prices')).toContain('do not reach back the whole 5 years');

      button('1 month')!.click();
      fixture.detectChanges();
      expect(card('prices')).toContain('No closing prices are kept from the last 1 month.');
      expect(element().querySelector('app-symbol-chart')).toBeNull();
    });

    it('one close is not a change, and no star is explained that is not there', () => {
      open();
      const only = points[2];
      part('prices', {
        ...prices,
        points: [only],
        ranges: [
          { key: '1y', label: '1 year', from: only, to: only, changePct: null, whole: false },
        ],
      });
      expect(card('prices')).toContain('One closing price is kept here');
      expect(card('prices')).not.toContain('*');
      answer();
    });

    it('with no closes draws nothing and asks once for more, without fetching any itself', () => {
      open();
      const none = { ...prices, points: [], ranges: [], sources: [], high: null, low: null };
      part('prices', { ...none, history: 'No closing prices are kept.', wantsMore: true });
      expect(card('prices')).toContain('No closing prices are kept.');
      expect(element().querySelector('app-symbol-chart')).toBeNull();

      const asked = backend.expectOne(`${PARTS}closes`);
      expect(asked.request.method).toBe('POST');
      expect(asked.request.body).toEqual({ symbol: 'AAPL' });
      asked.flush({ ...none, history: 'They have been asked for, back to Dec 24, 2016.' });
      fixture.detectChanges();
      expect(card('prices')).toContain('They have been asked for, back to Dec 24, 2016.');
      answer();
    });

    it('says when older closes could not be asked for, and keeps the line', () => {
      open();
      part('prices', { ...prices, wantsMore: true });
      backend.expectOne(`${PARTS}closes`).flush(null, { status: 500, statusText: 'Error' });
      fixture.detectChanges();
      expect(card('prices')).toContain('Older closing prices could not be asked for just now.');
      expect(element().querySelector('app-symbol-chart')).not.toBeNull();
      answer();
    });

    it('that nobody gives says why', () => {
      open();
      part('prices', { ...prices, latest: null, noQuote: 'No price source carries this.' });
      expect(card('prices')).toContain('No price source carries this.');
      expect(card('prices')).not.toContain('Refresh prices to ask');
      answer();
    });

    it('from the stand-in is called made up at the top of the page', () => {
      open();
      part('prices', { ...prices, latest: { ...latest, source: 'fake' } });
      expect(text()).toContain('Some of this is made up.');
      expect(strip()).toContain('· fake');
      answer();
    });
  });

  describe('a move against its own past', () => {
    const SAYS = 'AAPL fell 6.2% today. In the 500 sessions kept, only 7 days moved more.';

    it('is one line under the price when it is unusual', () => {
      open();
      part('prices', { ...prices, move: { outcome: 'unusual', says: SAYS } });
      expect(strip()).toContain(SAYS);
      expect(element().querySelectorAll('.unusual')).toHaveLength(1);
      expect(card('prices')).not.toContain(SAYS);
      answer();
    });

    it('is not mentioned when it is usual, or when nothing can be said', () => {
      open();
      answer();
      expect(element().querySelector('.unusual')).toBeNull();
      expect(text()).not.toContain('moved more');
      params.next(convertToParamMap({ symbol: 'MSFT' }));
      answer({ [`${PARTS}prices`]: { ...prices, move: null } });
      expect(element().querySelector('.unusual')).toBeNull();
    });

    it('with too few closes says so beside the closes, and not under the price', () => {
      open();
      const few = '87 closing prices are kept from before that day, and 120 are needed';
      part('prices', { ...prices, move: { outcome: 'not_enough_history', says: few } });
      expect(card('prices')).toContain(few);
      expect(strip()).not.toContain(few);
      answer();
    });
  });

  describe('its filings', () => {
    it('are in plain words with their day, and open at the SEC in a tab of their own', () => {
      open();
      part('filings', {
        ...filings,
        reports: {
          count: 2,
          newest: [
            { ...filing, words: ['Regulation FD disclosure', 'other events'] },
            { ...filing, accessionNumber: 'b', words: ['results'], url: null },
          ],
        },
      });
      expect(card('filings')).toContain(
        'Regulation FD disclosure; other events 8-K, filed Nov 2, 2026',
      );
      expect(card('filings')).toContain('Results 8-K, filed Nov 2, 2026');
      const links = element().querySelectorAll('.filings a');
      expect(links, 'one that has no link is words').toHaveLength(1);
      expect(links[0].getAttribute('href')).toBe(filing.url);
      expect(links[0].getAttribute('target')).toBe('_blank');
      expect(links[0].getAttribute('rel')).toBe('noopener noreferrer');
      expect(card('filings')).toMatch(/Since Dec 24, 2025\. From the SEC, Dec 24, 2026/);
      expect(card('filings')).not.toContain('insider');
      answer();
    });

    it("fold insiders' and other forms under their counts, and never say bought or sold", () => {
      open();
      const insider = { ...filing, form: '4', kind: 'insider', words: ['insider filing'] };
      part('filings', {
        ...filings,
        insider: { count: 140, newest: [insider, { ...insider, accessionNumber: 'b' }] },
        other: { count: 1, newest: [{ ...filing, form: 'DEF 14A', kind: 'other', words: [] }] },
      });
      const folds = [...element().querySelectorAll<HTMLDetailsElement>('.filings .lesser')];
      expect(folds.map((f) => f.open)).toEqual([false, false]);
      expect(folds.map((f) => f.querySelector('summary')!.textContent!.trim())).toEqual([
        '140 insider filings',
        '1 other filing',
      ]);
      expect(folds[0].textContent).toContain('does not say whether shares were bought or sold');
      expect(folds[0].textContent!.replace(/\s+/g, ' ')).toContain('The newest 2 are here.');
      expect(folds[1].textContent!.replace(/\s+/g, ' ')).toContain('DEF 14A Filed Nov 2, 2026');
      expect(folds[1].textContent).not.toContain('The newest');
      answer();
    });

    it('show six until the rest are asked for', () => {
      open();
      const many = Array.from({ length: 8 }, (_, i) => ({ ...filing, accessionNumber: `${i}` }));
      part('filings', { ...filings, reports: { count: 8, newest: many } });
      expect(element().querySelectorAll('.filings li')).toHaveLength(6);
      button('Show all 8 filings')!.click();
      fixture.detectChanges();
      expect(element().querySelectorAll('.filings li')).toHaveLength(8);
      answer();
    });

    const nothing: [string, string, boolean][] = [
      ['could_not_ask', 'The SEC refused the request (429). It is tried again after noon.', true],
      ['not_carried', "The SEC's list of companies does not have this ticker.", false],
      ['nothing_in_range', 'The SEC has no filings from it since Dec 24, 2025.', false],
      ['off', 'Company filings are off. Set SEC_CONTACT_EMAIL.', false],
      ['not_asked', 'Its filings have not been looked up yet.', false],
      ['not_applicable', 'A coin files nothing with the SEC.', false],
    ];
    it.each(nothing)('with %s has its own sentence and no other', (outcome, says, opens) => {
      open();
      part('filings', {
        ...filings,
        outcome,
        says,
        answeredAt: null,
        since: null,
        reports: none,
      });
      expect(card('filings')).toContain(says);
      for (const [other, words] of nothing) {
        if (other !== outcome) expect(card('filings')).not.toContain(words);
      }
      expect(card('filings')).not.toContain('From the SEC,');
      expect(element().querySelectorAll('.filings li')).toHaveLength(0);
      expect(isOpen('filings')).toBe(opens);
      answer();
    });
  });

  describe('its options', () => {
    const UNUSUAL =
      'AAPL options traded 412,000 contracts today, more than on 19 of the 20 earlier sessions kept.';
    const LARGE =
      '5,200 of the AAPL 270 calls expiring Jan 15, 2027 traded today against 310 open.';

    it('say what is priced in and what traded, that it is all estimated, and what is not known yet', () => {
      open();
      answer();
      expect(card('options')).toContain(PRICED);
      expect(card('options')).toContain('6,700 contracts traded on Dec 23, 2026');
      expect(card('options').split(CAUTION)).toHaveLength(2);
      expect(card('options')).toContain(NOT_YET);
      expect(card('options')).toContain('by Feb 6, 2027 are counted.');
      expect(card('options')).toMatch(/From Alpaca, Dec 24, 2026/);
      expect(card('options')).not.toContain('Out of the ordinary');
      expect(card('options')).not.toContain('No expiration had quotes');
    });

    it('name what is unusual and a large contract only when there is one, and in no colour', () => {
      open();
      part('options', { ...options, history: null, unusual: [UNUSUAL], large: [LARGE] });
      expect(card('options')).toContain('Out of the ordinary');
      expect(card('options')).toContain(UNUSUAL);
      expect(card('options')).toContain(LARGE);
      expect(card('options')).not.toContain('not enough history');
      expect(element().querySelector('.options .amount--positive')).toBeNull();
      expect(card('options')).not.toMatch(/bullish|bearish|betting/i);
      answer();
    });

    it('with no expiration that can say, says that and draws nothing for it', () => {
      open();
      part('options', { ...options, pricedIn: [], sessions: [session('2026-12-23', null)] });
      expect(card('options')).toContain('No expiration had quotes good enough to say.');
      expect(card('options')).not.toContain('price in a move');
      expect(element().querySelector('.sessions tbody')!.textContent).toContain('—');
      answer();
    });

    it('have a line only from five sessions, in percent, in blue', () => {
      const days = ['17', '18', '21', '22', '23'].map((d) => session(`2026-12-${d}`));
      open();
      part('options', { ...options, sessions: days.slice(1) });
      expect(element().querySelector('.options app-time-chart')).toBeNull();
      expect(element().querySelectorAll('.sessions tbody tr')).toHaveLength(4);
      answer();

      params.next(convertToParamMap({ symbol: 'MSFT' }));
      fixture.detectChanges();
      part('options', { ...options, sessions: days });
      const chart = element().querySelector('.options app-time-chart')!;
      expect(chart.querySelector('.tone-in polyline.line')).not.toBeNull();
      const labels = [...chart.querySelectorAll('text.dollars')].map((t) => t.textContent!.trim());
      expect(labels.every((l) => /^[\d.]+%$/.test(l))).toBe(true);
      expect(card('options')).toContain('rises again when the next one takes its place');
      answer();
    });

    it('list the sessions newest first, ten until the rest are asked for', () => {
      open();
      const days = Array.from({ length: 12 }, (_, i) =>
        session(`2026-12-${String(i + 1).padStart(2, '0')}`),
      );
      days[11] = { ...days[11], whole: false, putCallRatio: null };
      part('options', { ...options, sessions: days });
      const rows = () =>
        [...element().querySelectorAll('.sessions tbody tr')].map((r) =>
          r.textContent!.replace(/\s+/g, ' ').trim(),
        );
      expect(rows()).toHaveLength(10);
      expect(rows()[0]).toMatch(/^Dec 12, 2026 ?6,700 in part ?— ?1\.9% by Dec 31, 2026$/);
      expect(rows()[1]).toContain('0.18');
      button('Show all 12 sessions')!.click();
      fixture.detectChanges();
      expect(rows()).toHaveLength(12);
      answer();
    });

    const nothing: [string, string, boolean][] = [
      ['could_not_ask', 'Alpaca answered 403: OPRA agreement is not signed.', true],
      ['off', 'The options watch is off. The stand-in price source has no options.', false],
      ['nothing_listed', 'It has no options listed.', false],
      ['not_asked', 'Its options have not been looked at yet.', false],
      ['not_applicable', 'This is a coin. Options are looked at for shares and ETFs only.', false],
    ];
    it.each(nothing)('with %s have its own sentence and no figures', (outcome, says, opens) => {
      open();
      part('options', {
        ...options,
        outcome,
        says,
        day: null,
        readAt: null,
        source: null,
        pricedIn: [],
        history: null,
        figures: [],
        notes: [],
        caution: null,
        sessions: [],
      });
      expect(card('options')).toContain(says);
      for (const [other, words] of nothing) {
        if (other !== outcome) expect(card('options')).not.toContain(words);
      }
      expect(card('options')).not.toContain('No expiration had quotes');
      expect(card('options')).not.toContain('From ');
      expect(element().querySelector('.options table')).toBeNull();
      expect(isOpen('options')).toBe(opens);
      answer();
    });

    it('from an earlier session say which and why, and the figures stay', () => {
      open();
      const says = 'This is from the session of Dec 23, 2026. Alpaca answered 500.';
      part('options', { ...options, says });
      expect(card('options')).toContain(says);
      expect(card('options')).toContain(PRICED);
      answer();
    });
  });

  describe('what is owned', () => {
    it("has the file's value first, the quote's beside it, and what was paid", () => {
      open();
      answer();
      expect(card('owned')).toContain('$1,200.00');
      expect(card('owned')).toContain('10 shares, as of Dec 1, 2026');
      expect(card('owned')).toContain('$1,265.00 at the latest quote');
      expect(card('owned')).toContain('Paid $900.00, by the positions file.');
      expect(card('owned')).toContain(
        'Purchases since Dec 23, 2025 cost $1,000.00, by its history.',
      );
      expect(card('owned')).not.toContain('not everything that was paid');
      expect(card('owned')).not.toContain('Held for others');
      expect(element().querySelector('.owned a')!.getAttribute('href')).toBe('/accounts/4');
    });

    it('says when the history does not account for every share', () => {
      open();
      part('owned', {
        ...owned,
        positions: [{ ...position, costBasis: null, historyShares: 4, historyIsWhole: false }],
      });
      expect(card('owned')).toContain('accounts for 4 of its 10 shares');
      expect(card('owned')).not.toContain('by the positions file.');
      answer();
    });

    it('keeps what is held for others out of the total and off the line', () => {
      open();
      part('owned', {
        ...owned,
        positions: [position, { ...position, accountId: 5, accountName: 'Example retirement' }],
        total: { quantity: 20, snapshotValue: 2400, liveValue: 2530 },
        heldForOthers: [
          { ...position, accountId: 6, accountName: 'Kept for another', snapshotValue: 77 },
        ],
        trades: [
          {
            date: '2026-06-23',
            accountId: 6,
            accountName: 'Kept for another',
            kind: 'buy',
            quantity: 1,
            cash: -130,
            price: 130,
            heldForOthers: true,
            listedAs: null,
          },
        ],
      });
      answer();
      expect(card('owned')).toContain('All together, 20 shares$2,400.00');
      expect(card('owned')).toContain('Held for othersNot yours, and not in the figures above.');
      expect(card('owned')).toContain('$77.00');
      expect(card('owned')).toContain(
        'Bought 1 at $130.00 Jun 23, 2026, Kept for another, held for others',
      );
      expect(element().querySelector('app-symbol-chart .mark')).toBeNull();
    });

    it('says which rows its file lists under an earlier ticker, and only those', () => {
      open();
      const trade = {
        date: '2026-06-23',
        accountId: 4,
        accountName: 'Example plan',
        kind: 'buy',
        quantity: 2,
        cash: -260,
        price: 130,
        heldForOthers: false,
        listedAs: null as string | null,
      };
      part('owned', {
        ...owned,
        trades: [trade, { ...trade, date: '2026-06-09', quantity: 1, listedAs: 'OLDX' }],
      });
      answer();
      expect(card('owned')).toContain(
        'Bought 1 at $130.00 Jun 9, 2026, Example plan, listed as OLDX',
      );
      expect(card('owned')).toContain('Bought 2 at $130.00 Jun 23, 2026, Example plan');
      expect(card('owned').split('listed as').length).toBe(2);
    });

    it('is none, and is said to be none', () => {
      open();
      part('owned', { ...owned, positions: [], total: null });
      expect(card('owned')).toContain('You do not own any.');
      expect(card('owned')).not.toContain('It was held before');
      answer();
    });
  });

  describe('alerts', () => {
    it("lists this symbol's alone, and says when there are none", () => {
      open();
      answer();
      expect(card('alerts')).toContain('rises above $200.00');
      expect(card('alerts')).toContain('armed · never fired');
      const [listed, form] = ['.alert', '.alert-form'].map((part) =>
        element().querySelector(`mat-card.alerts ${part}`)!,
      );
      expect(listed.compareDocumentPosition(form)).toBe(Node.DOCUMENT_POSITION_FOLLOWING);
      expect(card('alerts')).not.toContain('$700.00');
      expect(card('alerts')).not.toContain('No alerts on it yet.');

      params.next(convertToParamMap({ symbol: 'VTI' }));
      answer();
      expect(card('alerts')).toContain('No alerts on it yet.');
    });

    it('sets one on this symbol with its price as a string, and shows it', () => {
      open();
      answer({ [ALERTS]: [] });
      const threshold = element().querySelector<HTMLInputElement>('[formControlName="threshold"]')!;
      threshold.value = '210.50';
      threshold.dispatchEvent(new Event('input'));
      fixture.detectChanges();
      button('Set alert')!.click();

      const sent = backend.expectOne((r) => r.method === 'POST' && r.url === ALERTS);
      expect(sent.request.body).toEqual({
        symbol: 'AAPL',
        rule: 'above',
        threshold: '210.50',
        note: null,
      });
      sent.flush(alert);
      answer({ [ALERTS]: [{ ...alert, threshold: 210.5 }] });
      expect(card('alerts')).toContain('rises above $210.50');
    });

    const choose = (what: string) => {
      element()
        .querySelector<HTMLButtonElement>('[aria-label="More for rises above $200.00"]')!
        .click();
      fixture.detectChanges();
      [...document.querySelectorAll<HTMLButtonElement>('.mat-mdc-menu-panel button')]
        .find((b) => b.textContent?.includes(what))!
        .click();
      fixture.detectChanges();
    };

    it('pauses one and removes one', () => {
      open();
      answer();
      choose('Pause it');
      const paused = backend.expectOne(`${ALERTS}/9/active`);
      expect(paused.request.body).toEqual({ active: false });
      paused.flush({ ...alert, active: false });
      answer({ [ALERTS]: [{ ...alert, active: false }] });
      expect(card('alerts')).toContain('paused');
      expect(card('alerts')).not.toContain('armed');

      choose('Remove this alert');
      expect(question()).toMatch(/^Remove the alert on /);
      expect(question()).toContain('This cannot be undone.');
      answerAsked('keep');
      backend.expectNone((r) => r.method === 'DELETE');
      choose('Remove this alert');
      answerAsked('yes');
      backend.expectOne((r) => r.method === 'DELETE' && r.url === `${ALERTS}/9`).flush(null);
      answer({ [ALERTS]: [] });
      expect(card('alerts')).toContain('No alerts on it yet.');
    });
  });

  describe('what was tested', () => {
    it('has holding beside every return, and a link to the result', () => {
      open();
      answer();
      expect(card('tested')).toContain('Moving-average crossover (fast 5, slow 20)');
      expect(card('tested')).toContain('+41.20% the rule');
      expect(card('tested')).toContain('+212.40% holding');
      expect(card('tested')).toContain('84 trades, alpaca bars');
      expect(element().querySelector('.tested a')!.getAttribute('href')).toBe('/strategies?run=12');
    });

    it('is nothing yet, and says where a rule can be tried', () => {
      open();
      part('tested', []);
      expect(card('tested')).toContain('Nothing yet.');
      expect(card('tested')).toContain('A rule can be tried on Strategies.');
      answer();
    });
  });

  describe('what the source says', () => {
    it('is shown with who said it and when, and what the plan does not give', () => {
      open();
      answer();
      expect(card('about')).toContain('NASDAQ');
      expect(card('about')).toContain('US stock or fund');
      expect(card('about')).toMatch(/From Alpaca, Dec 24, 2026/);
      expect(card('about')).toContain(LIMIT);
      // Not said by the source, so not answered with a no.
      expect(card('about')).not.toContain('Part of a share');

      expect(card('actions')).toContain('Split 10 for 1 Jun 10, 2024');
      expect(card('actions')).toContain('Nov 10, 2026, paid Nov 14, 2026');
      expect(card('actions')).toContain('$0.26 a share');
      expect(card('news')).toContain('example wire, Dec 24, 2026');
      const link = element().querySelector('.news a')!;
      expect(link.getAttribute('href')).toBe('https://news.example/1');
      expect(link.getAttribute('rel')).toContain('noopener');
    });

    it('still names what the plan does not give when the details could not be read', () => {
      open();
      part(
        'about',
        told('could_not_ask', null, { says: 'Alpaca could not be asked.', notProvided: LIMIT }),
      );
      expect(card('about')).toContain('Alpaca could not be asked.');
      expect(card('about')).toContain('does not provide: fundamentals');
      expect(card('about')).not.toContain('From Alpaca');
      answer();
    });

    it('says none only when it was asked and there were none', () => {
      open();
      answer({
        [`${PARTS}actions`]: told('nothing_in_range', { ...actions, dividends: [], splits: [] }),
        [`${PARTS}news`]: told('not_in_plan', null, {
          says: 'The free plan does not cover news.',
        }),
      });
      expect(card('actions')).toContain('None since Dec 24, 2021.');
      expect(card('news')).toContain('The free plan does not cover news.');
      expect(card('news')).not.toContain('No headlines since');
      answer();
    });

    it('shows six dividends until the rest are asked for', () => {
      open();
      const many = Array.from({ length: 8 }, (_, i) => ({
        ...dividend,
        exDate: `2026-0${i + 1}-10`,
      }));
      part('actions', told('found', { ...actions, dividends: many }));
      const count = () => (card('actions').match(/a share/g) ?? []).length;
      expect(count()).toBe(6);
      button('Show all 8 dividends')!.click();
      fixture.detectChanges();
      expect(count()).toBe(8);
      answer();
    });
  });

  it('sends a crypto pair whole, as a parameter', () => {
    open('BTC/USD');
    const requests = backend.match((r) => r.url.startsWith(PARTS));
    expect(requests).toHaveLength(8);
    for (const request of requests) {
      expect(request.request.params.get('symbol')).toBe('BTC/USD');
    }
    answer();
  });

  it("another symbol never stands under the last one's figures", () => {
    open();
    answer();
    params.next(convertToParamMap({ symbol: 'VTI' }));
    fixture.detectChanges();
    expect(text()).not.toContain('$126.50');
    expect(card('prices')).toContain('Loading prices.');
    answer();
  });

  it('a symbol nothing here knows is offered to watch, with no empty cards about it', () => {
    open('ZZZZ');
    part('prices', {
      ...prices,
      symbol: 'ZZZZ',
      name: null,
      known: false,
      latest: null,
      points: [],
      ranges: [],
      history: 'Nothing here follows ZZZZ yet.',
    });
    expect(text()).toContain('Nothing here follows ZZZZ yet.');
    expect(element().querySelector('mat-card.owned')).toBeNull();
    button('Watch ZZZZ')!.click();
    const sent = backend.expectOne((r) => r.method === 'POST' && r.url.endsWith('/watchlist'));
    expect(sent.request.body.symbol).toBe('ZZZZ');
    sent.flush({ symbol: 'ZZZZ' });
    answer();
    expect(element().querySelector('mat-card.owned')).not.toBeNull();
  });
});
