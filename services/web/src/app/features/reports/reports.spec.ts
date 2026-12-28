import { BreakpointObserver } from '@angular/cdk/layout';
import { of } from 'rxjs';
import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { provideRouter } from '@angular/router';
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

  afterEach(() => backend.verify());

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
    expect(body).toContain(`Income, ${year}, Personal`);
    expect(body).toContain('-$180.50');
    expect(body).toContain('$2,819.50');
    expect(body).toContain('Groceries');
    expect(body).toContain('Transfers are not spending');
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

    expect(text()).toContain(`Income, ${year - 1}, all sets of books`);
    expect(text()).toContain(`No categorized spending in ${year - 1}`);
    expect(text()).toContain('as money going out is given a category');
    // Nothing earned and nothing spent, in neither green nor red.
    expect(text()).toContain('$0.00');
    expect(
      (fixture.nativeElement as HTMLElement).querySelector('.amount--negative, .amount--positive'),
    ).toBeNull();
  });

  it('does not call the total every set of books when some are held for others', () => {
    backend.expectOne('/api/v1/entities').flush([
      { id: 1, name: 'Personal', kind: 'personal', active: true },
      { id: 2, name: 'Held', kind: 'held', active: true },
    ]);
    flushYear({ ...review, entityName: null });
    fixture.detectChanges();

    expect(text()).toContain('all but held for others');
    expect(text()).not.toContain('all sets of books');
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
        .forEach((request) => request.flush(request.request.url.endsWith('/year') ? review : []));
      fixture.detectChanges();
      const cards = [...(fixture.nativeElement as HTMLElement).querySelectorAll('.beside')];
      return cards.map((card) => ({
        folded: card.querySelector('details') !== null,
        rows: [...card.querySelectorAll('td')].map((c) => c.textContent?.trim()),
      }));
    };
    const rows = [
      ['Groceries', '3', '$180.50'],
      ['Salary', '1', '$3,000.00'],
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
      'Groceries $180.50',
      'Salary $3,000.00',
    ]);
    // The ledger cannot be asked for one set of books, so its figures would not be these.
    expect(bars()[0].querySelector('a')).toBeNull();

    component['setEntity'](null);
    flushYear({ ...review, ledgerEntityId: null, entityName: null });
    fixture.detectChanges();
    expect(bars()[0].querySelector('a')?.getAttribute('href')).toBe(
      `/transactions?categoryId=2&from=${year}-01-01&to=${year}-12-31`,
    );
  });
});
