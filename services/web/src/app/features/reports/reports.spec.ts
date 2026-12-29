import { BreakpointObserver } from '@angular/cdk/layout';
import { of } from 'rxjs';
import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { provideRouter, Router } from '@angular/router';
import { ReportsComponent } from './reports';

/** The review queue is named before the totals, transfers are absent, and a failure is a sentence. */
describe('ReportsComponent', () => {
  let backend: HttpTestingController;
  let fixture: ReturnType<typeof TestBed.createComponent<ReportsComponent>>;
  let component: Record<string, any>;

  const text = () =>
    ((fixture.nativeElement as HTMLElement).textContent ?? '').replace(/\s+/g, ' ');
  const year = new Date().getFullYear();

  const review = {
    year,
    ledgerEntityId: 1,
    entityName: 'Personal',
    income: 3000,
    expenses: 180.5,
    net: 2819.5,
    uncategorizedOut: 45,
    uncategorizedIn: 0,
    uncategorizedCount: 1,
    categories: [
      { categoryId: 2, name: 'Groceries', kind: 'expense', amount: 180.5, count: 3 },
      { categoryId: 3, name: 'Salary', kind: 'income', amount: 3000, count: 1 },
    ],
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
    fixture = TestBed.createComponent(ReportsComponent);
    component = fixture.componentInstance as unknown as Record<string, any>;
    backend = TestBed.inject(HttpTestingController);
    backend.expectOne('/api/v1/reports/paid-for-business').flush([
      {
        ledgerEntityId: 2,
        name: 'Shop LLC',
        count: 2,
        total: 164,
        years: [
          { year: 2024, count: 1, total: 120 },
          { year: 2026, count: 1, total: 44 },
        ],
      },
    ]);
  });

  /** Asked for beside the year; what they draw is read in the tests that are about them. */
  const beside = ['/api/v1/reports/spending-by-category', '/api/v1/reports/over-time'];
  afterEach(() => {
    backend.match((r) => beside.includes(r.url));
    backend.verify();
  });

  const month = (iso: string, income: number, spending: number, more = {}) => ({
    month: `${iso}-01`,
    income,
    spending,
    kept: income - spending,
    uncategorizedOut: 0,
    uncategorizedIn: 0,
    uncategorizedCount: 0,
    complete: true,
    onRecord: true,
    ...more,
  });
  const flushMonths = (months: object[], ledgerEntityId: number | null = 1) =>
    backend
      .expectOne((r) => r.url === '/api/v1/reports/over-time')
      .flush({ ledgerEntityId, months, categories: [], summary: '' });
  const root = () => fixture.nativeElement as HTMLElement;
  const textOf = (selector: string) =>
    (root().querySelector(selector)?.textContent ?? '').replace(/\s+/g, ' ').trim();

  const flushEntities = () =>
    backend
      .expectOne('/api/v1/entities')
      .flush([{ id: 1, name: 'Personal', kind: 'personal', active: true }]);
  const flushYear = (body: unknown, status = 200) =>
    backend
      .expectOne((r) => r.url === '/api/v1/reports/year')
      .flush(body as never, { status, statusText: status === 200 ? 'OK' : 'Error' });

  it('names the uncategorized before the totals, and shows income and spending by category', () => {
    flushEntities();
    flushYear(review);
    fixture.detectChanges();

    const body = text();
    expect(body).toContain('1 transaction worth $45.00 out is still uncategorized');
    expect(body.indexOf('still uncategorized')).toBeLessThan(body.indexOf('$3,000.00'));
    expect(textOf('.strip .in')).toBe(`Came in, ${year} so far$3,000.00`);
    expect(textOf('.strip .out')).toBe(`Spent, ${year} so far$180.50`);
    expect(textOf('.strip .kept')).toBe(`Kept, ${year} so far$2,819.50`);
    expect(textOf('.every')).toContain('Groceries');
    expect(body).toContain('Transfers are neither income nor spending');
    // Where it went, then the months, then the folds.
    const order = [...root().querySelectorAll('.where, .by-month, .came, .every, .paid')];
    expect(
      order.map((c) =>
        ['where', 'by-month', 'came', 'every', 'paid'].find((n) => c.classList.contains(n)),
      ),
    ).toEqual(['where', 'by-month', 'came', 'every', 'paid']);
    expect(root().querySelectorAll('.fold-card details[open]')).toHaveLength(0);
  });

  it('lists income largest first, as the spending beside it is', () => {
    flushEntities();
    flushYear({
      ...review,
      categories: [
        { categoryId: 4, name: 'Interest', kind: 'income', amount: 12.4, count: 1 },
        { categoryId: 3, name: 'Salary', kind: 'income', amount: 3000, count: 1 },
      ],
    });
    fixture.detectChanges();
    expect(text().indexOf('Salary')).toBeLessThan(text().indexOf('Interest'));
  });

  it('asks for the chosen year and set of books', () => {
    flushEntities();
    flushYear({ ...review, uncategorizedCount: 0 });
    fixture.detectChanges();
    expect(text()).not.toContain('still uncategorized');

    component['setYear'](year - 1);
    const request = backend.expectOne((r) => r.url === '/api/v1/reports/year');
    expect(request.request.params.get('year')).toBe(String(year - 1));
    expect(request.request.params.has('ledgerEntityId')).toBe(false);
    request.flush({
      ...review,
      year: year - 1,
      entityName: null,
      categories: [],
      income: 0,
      expenses: 0,
      net: 0,
      uncategorizedCount: 0,
    });
    fixture.detectChanges();

    // A year that is over is not "so far".
    expect(textOf('.strip .in')).toBe(`Came in, ${year - 1}$0.00`);
    expect(text()).toContain(`No categorized spending in ${year - 1}`);
    expect(text()).toContain('as money going out is given a category');
  });

  it('does not call the total every set of books when some are held for others', () => {
    backend.expectOne('/api/v1/entities').flush([
      { id: 1, name: 'Personal', kind: 'personal', active: true },
      { id: 2, name: 'Held', kind: 'held', active: true },
    ]);
    flushYear({ ...review, entityName: null });
    fixture.detectChanges();

    expect(text()).toContain('All but held for others');
    expect(text()).not.toMatch(/all sets of books/i);
  });

  it('a failed request is a sentence, not a year of zeros', () => {
    flushEntities();
    flushYear(null, 500);
    fixture.detectChanges();

    expect(text()).toContain('Could not load the year');
    expect(text()).not.toContain('$0.00');
  });

  it('offers the year as a CSV link for the chosen scope', () => {
    flushEntities();
    flushYear(review);
    fixture.detectChanges();

    const link = (fixture.nativeElement as HTMLElement).querySelector(
      'a[download]',
    ) as HTMLAnchorElement;
    expect(link.getAttribute('href')).toBe(`/api/v1/reports/year.csv?year=${year}`);
    component['setEntity'](1);
    backend.expectOne((r) => r.url === '/api/v1/reports/year').flush(review);
    fixture.detectChanges();
    expect(link.getAttribute('href')).toBe(
      `/api/v1/reports/year.csv?year=${year}&ledgerEntityId=1`,
    );
  });

  it('says what the household put into the business, by year, and never calls it owed', () => {
    flushEntities();
    flushYear(review);
    fixture.detectChanges();

    expect(text()).toContain('Shop LLC: $164.00 across 2 transactions');
    expect(text()).toContain('2024: $120.00');
    expect(text()).toContain('not money owed to you');
  });

  it('has the figures beside the bars on a desk, and folded under them on a phone', () => {
    const look = () => {
      backend
        .match(() => true)
        .forEach((request) => {
          // Only the two lists of categories are read here; the rest is still on its way.
          if (request.request.url.endsWith('/year')) request.flush(review);
          else if (!beside.includes(request.request.url)) request.flush([]);
        });
      fixture.detectChanges();
      const cards = [...(fixture.nativeElement as HTMLElement).querySelectorAll('.beside')];
      return cards.map((card) => ({
        folded: card.querySelector('details') !== null,
        rows: [...card.querySelectorAll('td')].map((c) => c.textContent?.trim()),
      }));
    };
    const rows = [
      ['Salary', '1', '$3,000.00'],
      ['Groceries', '3', '$180.50'],
    ];
    expect(look()).toEqual(rows.map((r) => ({ folded: true, rows: r })));

    vi.spyOn(TestBed.inject(BreakpointObserver), 'observe').mockReturnValue(
      of({ matches: true, breakpoints: {} }),
    );
    fixture = TestBed.createComponent(ReportsComponent);
    expect(look()).toEqual(rows.map((r) => ({ folded: false, rows: r })));
  });

  it('draws each side by category; a category leads to its transactions when every set is on show', () => {
    flushEntities();
    flushYear(review);
    fixture.detectChanges();
    const bars = () => [
      ...(fixture.nativeElement as HTMLElement).querySelectorAll('app-category-bars li'),
    ];
    expect(bars().map((b) => b.textContent?.replace(/\s+/g, ' ').trim())).toEqual([
      'Salary $3,000.00',
      'Groceries $180.50',
    ]);
    // The ledger cannot be asked for one set of books, so its figures would not be these.
    expect(bars()[0].querySelector('a')).toBeNull();

    component['setEntity'](null);
    flushYear({ ...review, ledgerEntityId: null, entityName: null });
    fixture.detectChanges();
    expect(bars()[1].querySelector('a')?.getAttribute('href')).toBe(
      `/transactions?categoryId=2&from=${year}-01-01&to=${year}-12-31`,
    );
  });

  it('draws the year’s own months, which add up to its figures, and says how it stands to last year', () => {
    flushEntities();
    flushYear({ ...review, income: 600, expenses: 90, net: 510 });
    // January is over and February is not, so January alone is held against January.
    flushMonths([
      month(`${year - 1}-01`, 250, 80),
      month(`${year - 1}-02`, 999, 999),
      month(`${year}-01`, 400, 60),
      month(`${year}-02`, 200, 30, { complete: false }),
    ]);
    fixture.detectChanges();

    expect(textOf('.strip .in')).toContain(`January: $150.00 more than in ${year - 1}`);
    expect(textOf('.strip .out')).toContain(`January: $20.00 less than in ${year - 1}`);
    expect(textOf('.strip .kept')).toContain(`January: $170.00 more than in ${year - 1}`);
    expect(textOf('.notes')).toContain(`${year} is not over, so only its finished months`);
    const rows = [...root().querySelectorAll('.by-month tbody tr, .by-month tfoot tr')].map((r) =>
      (r.textContent ?? '').replace(/\s+/g, ' ').trim(),
    );
    expect(rows).toEqual([
      `February ${year} so far $200.00$30.00$170.00`,
      `January ${year} $400.00$60.00$340.00`,
      `All of ${year} so far$600.00$90.00$510.00`,
    ]);
  });

  it('says so when there is no year before, and when its own records start late', () => {
    flushEntities();
    flushYear(review);
    flushMonths([month(`${year}-03`, 3000, 180.5)]);
    fixture.detectChanges();
    expect(textOf('.notes')).toBe(
      `Records begin in March ${year}, so this is not a whole year. ${year} is the only year on record, so there is nothing to compare it with.`,
    );
    expect(textOf('.strip')).not.toContain('than in');
  });

  it('offers the years that have records, and the last four when that could not be asked', () => {
    const offered = () => {
      root().querySelector<HTMLElement>('.pick mat-select')!.click();
      fixture.detectChanges();
      return [...document.querySelectorAll('mat-option')].map((o) => o.textContent?.trim());
    };
    flushEntities();
    flushYear(review);
    flushMonths([
      month(`${year - 2}-11`, 0, 0, { onRecord: false }),
      month(`${year - 1}-02`, 10, 5),
      month(`${year}-01`, 10, 5),
    ]);
    fixture.detectChanges();
    expect(offered()).toEqual([`${year}`, `${year - 1}`]);
    expect(textOf('.notes')).not.toContain('only year on record');

    component['months'].error.set('Could not load the months.');
    component['months'].value.set(null);
    fixture.detectChanges();
    expect(component['years']()).toEqual([year, year - 1, year - 2, year - 3]);
  });

  it('a year with nothing on record is not a year of zeros', () => {
    flushEntities();
    flushYear({ ...review, income: 0, expenses: 0, net: 0, uncategorizedCount: 0, categories: [] });
    flushMonths([month(`${year}-01`, 0, 0, { onRecord: false })]);
    fixture.detectChanges();
    expect(textOf('.unknown')).toContain(`Nothing is on record for Personal in ${year}.`);
    expect(text()).not.toContain('$0.00');
    expect(root().querySelector('.strip')).toBeNull();
  });

  it('months that failed are a failure in their own place, and the year stands', () => {
    flushEntities();
    flushYear(review);
    backend
      .expectOne((r) => r.url === '/api/v1/reports/over-time')
      .flush(null, { status: 500, statusText: 'Error' });
    backend
      .expectOne((r) => r.url === '/api/v1/reports/spending-by-category')
      .flush(null, { status: 500, statusText: 'Error' });
    fixture.detectChanges();
    expect(textOf('.by-month [role="alert"]')).toContain('Could not load the months.');
    expect(textOf('.where [role="alert"]')).toContain('Could not load spending by category.');
    expect(textOf('.notes')).toBe(
      `The months did not load, so there is nothing to compare with ${year - 1}.`,
    );
    expect(textOf('.strip .in')).toContain('$3,000.00');
    expect(root().querySelector('.unknown')).toBeNull();
  });

  it('the chart of where it went is of the whole year, and a slice leads to its transactions only with every set on show', () => {
    flushEntities();
    flushYear({ ...review, ledgerEntityId: null, entityName: null });
    const asked = backend.expectOne((r) => r.url === '/api/v1/reports/spending-by-category');
    expect(asked.request.params.get('from')).toBe(`${year}-01-01`);
    expect(asked.request.params.get('to')).toBe(`${year}-12-31`);
    const spent = {
      from: `${year}-01-01`,
      to: `${year}-12-31`,
      total: 180.5,
      charted: 180.5,
      heldForOthers: 0,
      categories: [{ categoryId: 2, name: 'Groceries', amount: 180.5, count: 3, position: 1 }],
    };
    asked.flush(spent);
    fixture.detectChanges();
    expect(textOf('.where')).toContain('Pick a category to see its transactions.');
    const go = vi.spyOn(TestBed.inject(Router), 'navigate').mockResolvedValue(true);
    root().querySelector<HTMLButtonElement>('.where button.pick')!.click();
    expect(go).toHaveBeenCalledWith(['/transactions'], {
      queryParams: { categoryId: 2, from: `${year}-01-01`, to: `${year}-12-31` },
    });

    component['setEntity'](1);
    flushYear(review);
    const own = backend.expectOne((r) => r.url === '/api/v1/reports/spending-by-category');
    expect(own.request.params.get('ledgerEntityId')).toBe('1');
    own.flush(spent);
    fixture.detectChanges();
    expect(textOf('.where')).toContain('Groceries');
    expect(textOf('.where')).not.toContain('Pick a category');
    expect(root().querySelector('.where button.pick')).toBeNull();
  });
});
