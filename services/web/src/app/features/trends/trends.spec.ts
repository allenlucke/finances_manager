import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { provideRouter } from '@angular/router';
import { TrendsComponent } from './trends';

/** The household's books first, the month under way marked, and a failure never a row of zeros. */
describe('TrendsComponent', () => {
  let backend: HttpTestingController;
  let fixture: ReturnType<typeof TestBed.createComponent<TrendsComponent>>;
  let component: Record<string, any>;

  const text = () =>
    ((fixture.nativeElement as HTMLElement).textContent ?? '').replace(/\s+/g, ' ');
  const entities = [
    { id: 1, name: 'Personal', kind: 'personal', active: true },
    { id: 2, name: 'Shop LLC', kind: 'business', active: true },
  ];
  const month = (
    m: string,
    income: number,
    spending: number,
    complete = true,
    onRecord = true,
  ) => ({
    month: m,
    income,
    spending,
    kept: income - spending,
    uncategorizedOut: 0,
    uncategorizedIn: 0,
    uncategorizedCount: 0,
    complete,
    onRecord,
  });
  const report = {
    ledgerEntityId: 1,
    months: [
      month('2026-10-01', 4000, 2100),
      month('2026-11-01', 4000, 2150),
      month('2026-12-01', 0, 80, false),
    ],
    categories: [
      { categoryId: 5, name: 'Groceries', kind: 'expense', amounts: [600, 650, 80] },
      { categoryId: 6, name: 'Salary', kind: 'income', amounts: [4000, 4000, 0] },
    ],
    averageIncome: 4000,
    averageSpending: 2125,
    averageKept: 1875,
    uncategorizedOut: 0,
    uncategorizedIn: 0,
    uncategorizedCount: 0,
    summary:
      'Over the last 2 full months, an average of $4,000.00 came in and $2,125.00 went out each month, leaving $1,875.00.',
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
    fixture = TestBed.createComponent(TrendsComponent);
    component = fixture.componentInstance as unknown as Record<string, any>;
    backend = TestBed.inject(HttpTestingController);
  });

  afterEach(() => backend.verify());

  const expectReport = () => backend.expectOne((r) => r.url === '/api/v1/reports/over-time');

  it("opens on the household's own books and shows the averages, what they are of, and the months", () => {
    backend.expectOne('/api/v1/entities').flush(entities);
    const request = expectReport();
    expect(request.request.params.get('ledgerEntityId')).toBe('1');
    expect(request.request.params.get('months')).toBe('12');
    request.flush(report);
    fixture.detectChanges();

    const body = text();
    const tiles = [...(fixture.nativeElement as HTMLElement).querySelectorAll('.strip > div')];
    expect(tiles.map((t) => t.textContent?.replace(/\s+/g, ' ').trim())).toEqual([
      'Came in, an average month$4,000.00',
      'Spent, an average month$2,125.00',
      'Kept, an average month$1,875.00',
    ]);
    expect(body).toContain(
      'Averages of the 2 full months shown. December 2026 is not over, so it is left out.',
    );
    // The figures are above; the server's sentence would say them again.
    expect(body).not.toContain('leaving $1,875.00.');
    expect(body).toContain('Average, full months');
    expect(body).toContain('$2,125.00');
    // Newest first, and the month under way says so, once.
    const table = (
      (fixture.nativeElement as HTMLElement).querySelector('table')?.textContent ?? ''
    ).replace(/\s+/g, ' ');
    expect(table.indexOf('$2,150.00')).toBeLessThan(table.indexOf('$2,100.00'));
    expect(table.match(/so far/g)).toHaveLength(1);
    expect(body).not.toContain('still uncategorized');
    expect(body).not.toContain('Nothing is on record');
  });

  const chart = () => (fixture.nativeElement as HTMLElement).querySelector('figure.chart');
  const read = (key: string) => {
    chart()!
      .querySelector('.chart-scroll svg')!
      .dispatchEvent(new KeyboardEvent('keydown', { key }));
    fixture.detectChanges();
    return chart()!.querySelector('.tip')?.textContent?.replace(/\s+/g, ' ').trim();
  };

  it('draws what came in, went out and was kept for each month, and says each figure', () => {
    backend.expectOne('/api/v1/entities').flush(entities);
    expectReport().flush(report);
    fixture.detectChanges();

    // Nothing came in in December, so there is no bar for it; it went below the line.
    expect(chart()!.querySelectorAll('path.tone-in')).toHaveLength(2);
    expect(chart()!.querySelectorAll('path.tone-out')).toHaveLength(3);
    expect(chart()!.querySelectorAll('path.tone-kept')).toHaveLength(3);
    expect(chart()!.querySelectorAll('g.partial path')).toHaveLength(2);
    expect(read('Home')).toBe('October 2026$4,000.00Came in$2,100.00Spent$1,900.00Kept');
    expect(read('ArrowRight')).toBe('November 2026$4,000.00Came in$2,150.00Spent$1,850.00Kept');
    expect(read('End')).toBe('December 2026 so far$0.00Came in$80.00Spent-$80.00Kept');
    expect(chart()!.querySelector('.legend')?.textContent).toContain('Fainter: the month so far');
    // The dollars are not in what scrolls, so they stay while the months move.
    const dollars = [...chart()!.querySelectorAll('text.dollars')].map((t) => t.textContent);
    expect(dollars).toEqual(['$0', '$2,000', '$4,000']);
    expect(chart()!.querySelectorAll('.chart-scroll text:not(.month)')).toHaveLength(0);
  });

  it('leaves out the months before the first record and says so, instead of showing them as $0.00', () => {
    backend.expectOne('/api/v1/entities').flush(entities);
    expectReport().flush({
      ...report,
      months: [
        month('2026-08-01', 0, 0, true, false),
        month('2026-09-01', 0, 0, true, false),
        ...report.months,
      ],
      categories: [
        { categoryId: 5, name: 'Groceries', kind: 'expense', amounts: [0, 0, 600, 650, 80] },
      ],
    });
    component['categoryId'].set(5);
    fixture.detectChanges();

    expect(text()).toContain(
      'Nothing is on record before October 2026, so the 2 months before it are not shown.',
    );
    expect(text()).not.toContain('September 2026');
    expect(text()).not.toContain('August 2026');
    // The average is over months somebody knows about: (600 + 650) / 2, never / 4.
    expect(text()).toContain('Groceries averages $625.00 a month');
    const svg = (fixture.nativeElement as HTMLElement).querySelector(
      'figure.chart .chart-scroll svg',
    )!;
    expect(svg.querySelectorAll('text.month')).toHaveLength(3);
  });

  it('says so when nothing at all is on record, and draws no empty chart', () => {
    backend.expectOne('/api/v1/entities').flush(entities);
    expectReport().flush({
      ...report,
      months: [month('2026-11-01', 0, 0, true, false), month('2026-12-01', 0, 0, false, false)],
      categories: [],
    });
    fixture.detectChanges();

    expect(text()).toContain('Nothing is on record for these books in these months.');
    expect(text()).not.toContain('$0.00');
    expect((fixture.nativeElement as HTMLElement).querySelector('figure.chart')).toBeNull();
  });

  it('with no full month yet gives the reason, and no average', () => {
    backend.expectOne('/api/v1/entities').flush(entities);
    const summary = 'No full month is on record yet, so there is no average.';
    expectReport().flush({
      ...report,
      months: [month('2026-12-01', 500, 80, false)],
      categories: [],
      averageIncome: 0,
      averageSpending: 0,
      averageKept: 0,
      summary,
    });
    fixture.detectChanges();

    expect(text()).toContain(summary);
    expect((fixture.nativeElement as HTMLElement).querySelector('.strip')).toBeNull();
    expect(text()).toContain('$500.00');
    expect(text()).not.toContain('$0.00');
  });

  it('names what is still uncategorized before anything else', () => {
    backend.expectOne('/api/v1/entities').flush(entities);
    expectReport().flush({
      ...report,
      uncategorizedOut: 45,
      uncategorizedIn: 0,
      uncategorizedCount: 1,
    });
    fixture.detectChanges();

    const body = text();
    expect(body).toContain('1 transaction worth $45.00 out is still uncategorized');
    expect(body.indexOf('still uncategorized')).toBeLessThan(body.indexOf('$4,000.00'));
  });

  it('shows one category month by month with its average over full months', () => {
    backend.expectOne('/api/v1/entities').flush(entities);
    expectReport().flush(report);
    fixture.detectChanges();
    expect(text()).not.toContain('averages');

    component['categoryId'].set(5);
    fixture.detectChanges();

    expect(text()).toContain('Groceries averages $625.00 a month');
    expect(text()).toContain('$650.00');
    expect(text()).toContain('Spent');
    // And drawn, in the colour of money out, with the month under way fainter.
    const one = (fixture.nativeElement as HTMLElement).querySelector('.one figure.chart')!;
    expect(one.querySelectorAll('path.tone-out')).toHaveLength(3);
    expect(one.querySelectorAll('g.partial path')).toHaveLength(1);
  });

  it('asks again for another span or set of books, and drops a category the answer lacks', () => {
    backend.expectOne('/api/v1/entities').flush(entities);
    expectReport().flush(report);
    component['categoryId'].set(5);

    component['setEntity'](null);
    const all = expectReport();
    expect(all.request.params.has('ledgerEntityId')).toBe(false);
    all.flush({ ...report, ledgerEntityId: null, categories: [report.categories[1]] });
    expect(component['categoryId']()).toBeNull();

    component['setSpan'](24);
    const longer = expectReport();
    expect(longer.request.params.get('months')).toBe('24');
    longer.flush(report);
  });

  it('a failed report is a sentence, not a table of zeros', () => {
    backend.expectOne('/api/v1/entities').flush(entities);
    expectReport().flush(null, { status: 500, statusText: 'Error' });
    fixture.detectChanges();

    expect(text()).toContain('Could not load money over time.');
    expect(text()).not.toContain('$0.00');
    expect(text()).not.toContain('Month by month');
  });

  it('without the list of books it says so and still shows every set together', () => {
    backend.expectOne('/api/v1/entities').flush(null, { status: 500, statusText: 'Error' });
    const request = expectReport();
    expect(request.request.params.has('ledgerEntityId')).toBe(false);
    request.flush({ ...report, ledgerEntityId: null });
    fixture.detectChanges();

    expect(text()).toContain(
      'Could not load the sets of books. Showing every set of books together. Reload the page to try again.',
    );
    expect(text()).toContain('Kept, an average month');
  });

  it('an empty window draws no chart and says nothing is categorized', () => {
    backend.expectOne('/api/v1/entities').flush(entities);
    expectReport().flush({
      ...report,
      months: [month('2026-11-01', 0, 0), month('2026-12-01', 0, 0, false)],
      categories: [],
      averageIncome: 0,
      averageSpending: 0,
      averageKept: 0,
    });
    fixture.detectChanges();

    expect((fixture.nativeElement as HTMLElement).querySelector('figure.chart svg')).toBeNull();
    expect(text()).toContain('Nothing is categorized in these months yet.');
  });

  it('"All" asks for every month on record, and a long chart names quarters and years', () => {
    backend.expectOne('/api/v1/entities').flush(entities);
    expectReport().flush(report);
    component['setSpan']('all');
    const all = expectReport();
    expect(all.request.params.get('all')).toBe('true');
    expect(all.request.params.has('months')).toBe(false);
    // Twenty-eight months, September 2024 to December 2026, the last under way.
    const months = Array.from({ length: 28 }, (_, i) => {
      const at = 8 + i;
      const iso = `${2024 + Math.floor(at / 12)}-${`${(at % 12) + 1}`.padStart(2, '0')}-01`;
      return month(iso, 100, 50, i < 27);
    });
    all.flush({ ...report, months, categories: [] });
    fixture.detectChanges();

    const svg = (fixture.nativeElement as HTMLElement).querySelector(
      'figure.chart .chart-scroll svg',
    )!;
    const labels = [...svg.querySelectorAll('text.month')].map((t) => t.textContent);
    expect(labels.filter(Boolean)).toEqual([
      'Oct',
      '2025',
      'Apr',
      'Jul',
      'Oct',
      '2026',
      'Apr',
      'Jul',
      'Oct',
      'Dec',
    ]);
    expect(text()).toContain('December 2026 so far');
    expect(text()).toContain('September 2024');
    expect(text()).not.toContain('Nothing is on record');
  });
});
