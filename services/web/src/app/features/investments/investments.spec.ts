import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { provideRouter } from '@angular/router';
import { Portfolio, PortfolioHolding } from '../../core/models';
import { InvestmentsComponent } from './investments';

/** What a person reads about the investments as a whole, read from the DOM, there and not there. */
describe('InvestmentsComponent', () => {
  let backend: HttpTestingController;
  let fixture: ReturnType<typeof TestBed.createComponent<InvestmentsComponent>>;

  const root = () => fixture.nativeElement as HTMLElement;
  const words = (from: Element | null | undefined) =>
    (from?.textContent ?? '').replace(/\s+/g, ' ').trim();
  const text = () => words(root());

  const holding = (over: Partial<PortfolioHolding>): PortfolioHolding => ({
    securityId: 1,
    symbol: 'NVDA',
    name: 'NVIDIA CORP',
    cash: false,
    kind: 'equity',
    kindFrom: 'source',
    saidBy: null,
    saidAt: null,
    sourceName: 'NVIDIA Corporation Common Stock',
    value: 30250,
    share: 19.2,
    accounts: 2,
    taxable: 20250,
    retirement: 10000,
    ...over,
  });
  const nvda = holding({});
  const unsaid = { kind: 'unknown', kindFrom: null, sourceName: null, accounts: 1 } as const;
  const report: Portfolio = {
    total: 157600,
    nothing: null,
    oldestFile: '2026-12-22',
    newestFile: '2026-12-22',
    by: 'by the positions files of Dec 22, 2026',
    heldForOthers: 0,
    largestCompany: nvda,
    companies: { value: 30250, share: 19.2 },
    cash: { value: 5000, share: 3.2 },
    taxable: { value: 147600, share: 93.7 },
    retirement: { value: 10000, share: 6.3 },
    holdings: [
      holding({
        securityId: 2,
        symbol: 'VTI',
        name: null,
        kind: 'etf',
        kindFrom: 'person',
        saidBy: 'person',
        value: 112935,
        share: 71.7,
        accounts: 1,
        taxable: 112935,
        retirement: 0,
      }),
      nvda,
      holding({
        ...unsaid,
        securityId: 3,
        symbol: 'BND',
        value: 9415,
        share: 6,
        taxable: 9415,
        retirement: 0,
      }),
      holding({
        securityId: 4,
        symbol: 'SPAXX',
        cash: true,
        kind: 'cash',
        kindFrom: 'file',
        value: 5000,
        share: 3.2,
        accounts: 1,
        taxable: 5000,
        retirement: 0,
      }),
    ],
    notKnown: '1 holding worth $9,415.00 is not known to be a company or a fund.',
    withoutFile: null,
    belowCost: [
      {
        securityId: 2,
        symbol: 'VTI',
        name: null,
        accountId: 7,
        accountName: 'Example brokerage',
        value: 112935,
        cost: 114435,
        difference: -1500,
        addedOn: '2026-12-10',
        added:
          'Shares of VTI were added on Dec 10, 2026 in Example plan, which is in the last 30 days.',
      },
    ],
    costUnknown: null,
  };

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        provideZonelessChangeDetection(),
        provideHttpClient(),
        provideHttpClientTesting(),
        provideRouter([]),
      ],
    });
    fixture = TestBed.createComponent(InvestmentsComponent);
    backend = TestBed.inject(HttpTestingController);
    fixture.detectChanges();
  });

  afterEach(() => backend.verify());

  const show = (over: Partial<Portfolio> = {}) => {
    backend.expectOne('/api/v1/portfolio').flush({ ...report, ...over });
    fixture.detectChanges();
    // Its own card with its own request, in performance-card.spec.ts. With no file it is not there.
    if (over.total !== null) {
      backend
        .expectOne('/api/v1/portfolio/performance')
        .flush({ waiting: 'Not in yet.', cautions: [], notes: [], periods: [], holdings: null });
      fixture.detectChanges();
    }
  };
  const row = (symbol: string) => root().querySelector(`[data-holding="${symbol}"]`);
  const menuOf = (symbol: string) => {
    row(symbol)!.querySelector<HTMLButtonElement>('.row-menu')!.click();
    fixture.detectChanges();
    return [...document.querySelectorAll<HTMLButtonElement>('.mat-mdc-menu-panel button')];
  };

  it('is loading until it has an answer, and shows no figure before it', () => {
    expect(root().querySelector('mat-progress-bar')).not.toBeNull();
    expect(text()).not.toContain('$');
    expect(text()).not.toContain('No positions file');

    show();
    expect(root().querySelector('mat-progress-bar')).toBeNull();
  });

  it('says a request failed, and never that nothing is owned', () => {
    backend
      .expectOne('/api/v1/portfolio')
      .flush(null, { status: 500, statusText: 'Internal Server Error' });
    fixture.detectChanges();

    expect(words(root().querySelector('[role="alert"]'))).toBe(
      'Could not load the investments. Reload the page to try again.',
    );
    expect(text()).not.toContain('$');
    expect(root().querySelector('.nothing')).toBeNull();
  });

  it('says there is no positions file in words, and never as zero dollars', () => {
    show({
      total: null,
      nothing: "No positions file has been brought in for the household's investment accounts yet.",
      by: null,
      largestCompany: null,
      companies: null,
      cash: null,
      taxable: null,
      retirement: null,
      holdings: [],
      notKnown: null,
      belowCost: [],
    });

    expect(text()).toContain('No positions file has been brought in');
    expect(text()).not.toContain('$');
    expect(root().querySelector('.strip')).toBeNull();
    expect(root().querySelector('.nothing a')?.getAttribute('href')).toBe('/import');
  });

  it('opens on three figures, with the day of the files under the first', () => {
    show();
    const tiles = [...root().querySelectorAll('.strip > div')].map(words);

    expect(tiles[0]).toContain('$157,600.00');
    expect(tiles[0]).toContain('By the positions files of Dec 22, 2026.');
    expect(tiles[0]).not.toContain('held for someone else');
    expect(tiles[1]).toContain('NVDA 19.2%');
    expect(tiles[1]).toContain('$30,250.00. All single companies together are $30,250.00, 19.2%.');
    expect(tiles[2]).toContain('$5,000.00');
    expect(tiles[2]).toContain('3.2% of the whole');
    expect(words(root().querySelector('.pair'))).toContain('$147,600.00');
  });

  it('has the card that holds them beside the index, with a request of its own', () => {
    show();
    const card = words(root().querySelector('app-performance-card'));
    expect(card).toContain('Beside the S&P 500');
    expect(card).toContain('Not in yet.');
  });

  it('names what is held for others apart, and says when no company is known', () => {
    show({ heldForOthers: 50000, largestCompany: null, companies: { value: 0, share: 0 } });

    expect(words(root().querySelector('.apart'))).toBe(
      '$50,000.00 held for someone else is kept apart from it.',
    );
    expect(words(root().querySelector('.company'))).toContain(
      'No holding is known to be a company.',
    );
  });

  it('lists every holding as the legend of the donut, with whose word its kind is', () => {
    show();

    expect(root().querySelectorAll('app-donut path').length).toBe(4);
    // One table, not the donut's own beside it.
    expect(root().querySelectorAll('app-donut table').length).toBe(1);
    expect(words(row('NVDA'))).toContain('NVIDIA CORP · 2 accounts');
    expect(words(row('NVDA'))).toContain('Company by the price source $30,250.00 19.2%');
    expect(words(row('NVDA'))).toContain('$20,250.00 $10,000.00');
    expect(words(row('VTI'))).toContain('ETF you said');
    expect(words(row('BND'))).toContain('Not known');
    expect(row('NVDA')!.querySelector('a')?.getAttribute('href')).toBe('/markets/NVDA');
    expect(row('SPAXX')!.querySelector('a')).toBeNull();
    expect(row('SPAXX')!.querySelector('.row-menu')).toBeNull();
    // The largest has the first colour.
    expect(row('VTI')!.querySelector<HTMLElement>('.swatch')!.style.background).toBe('var(--s1)');
  });

  it('counts what is not known in one sentence, and says nothing when all are', () => {
    show();
    expect(words(root().querySelector('.not-known'))).toContain(
      '1 holding worth $9,415.00 is not known to be a company or a fund.',
    );
  });

  it('has no sentence about what is not known when everything is', () => {
    show({ notKnown: null });
    expect(root().querySelector('.not-known')).toBeNull();
    expect(text()).not.toContain('not known to be');
  });

  it('sends what a person says a holding is, and shows the answer', () => {
    show();
    const items = menuOf('BND');
    expect(items.map(words)).toEqual([
      'It is a company',
      'It is a fund (ETF)',
      'It is a mutual fund',
      'It is a bond',
      'It is crypto',
    ]);
    items[1].click();

    const put = backend.expectOne('/api/v1/portfolio/securities/3/kind');
    expect(put.request.method).toBe('PUT');
    expect(put.request.body).toEqual({ kind: 'etf' });
    const said = report.holdings.map((h) =>
      h.symbol === 'BND' ? { ...h, kind: 'etf', kindFrom: 'person', saidBy: 'person' } : h,
    );
    put.flush({ ...report, holdings: said, notKnown: null });
    fixture.detectChanges();

    expect(words(row('BND'))).toContain('ETF you said');
    expect(root().querySelector('.not-known')).toBeNull();
  });

  it('lets what was said be taken back', () => {
    show();
    const back = menuOf('VTI').at(-1)!;
    expect(words(back)).toBe('Take back what was said');
    back.click();

    const put = backend.expectOne('/api/v1/portfolio/securities/2/kind');
    expect(put.request.body).toEqual({ kind: 'unknown' });
    put.flush(report);
  });

  it('keeps the figures when an answer is refused, and says why', () => {
    show();
    menuOf('BND')[0].click();
    backend
      .expectOne('/api/v1/portfolio/securities/3/kind')
      .flush({ detail: 'There is no such security.' }, { status: 404, statusText: 'Not Found' });
    fixture.detectChanges();

    expect(words(root().querySelector('[role="alert"]'))).toBe('There is no such security.');
    expect(text()).toContain('$157,600.00');
  });

  it('cautions in amber where shares were added in the last 30 days, and says why it matters', () => {
    show();
    const below = root().querySelector('.below');

    expect(words(below)).toContain('$112,935.00 $114,435.00 -$1,500.00');
    expect(words(below!.querySelector('.caution'))).toBe(report.belowCost[0].added);
    expect(words(below!.querySelector('.why'))).toContain('This is called a wash sale.');
    // A loss on paper is a figure with a minus sign and no colour.
    expect(below!.querySelector('.amount--positive, .amount--negative')).toBeNull();
    expect(text().toLowerCase()).not.toContain('you should');
  });

  it('has no caution where none were added, and counts a cost nobody knows', () => {
    show({
      belowCost: [{ ...report.belowCost[0], addedOn: null, added: null }],
      costUnknown:
        '1 taxable holding has no cost in its file, so it is not compared: BND in Example brokerage.',
    });

    expect(words(root().querySelector('.below'))).toContain('-$1,500.00');
    expect(root().querySelector('.caution')).toBeNull();
    expect(words(root().querySelector('.cost-unknown'))).toContain('BND in Example brokerage');
  });

  it('says when nothing is below its cost', () => {
    show({ belowCost: [] });

    expect(words(root().querySelector('.below'))).toContain(
      'No taxable holding with a known cost is worth $100.00 or more less',
    );
    expect(root().querySelector('.why')).toBeNull();
    expect(root().querySelector('.cost-unknown')).toBeNull();
  });
});
