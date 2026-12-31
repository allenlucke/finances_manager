import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { provideRouter } from '@angular/router';
import { Beside, BesidePeriod, Performance } from '../../core/models';
import { PerformanceCard } from './performance-card';

/** What a person reads about the investments beside the index, read from the DOM, there and not there. */
describe('PerformanceCard', () => {
  let backend: HttpTestingController;
  let fixture: ReturnType<typeof TestBed.createComponent<PerformanceCard>>;

  const root = () => fixture.nativeElement as HTMLElement;
  const words = (from: Element | null | undefined) =>
    (from?.textContent ?? '').replace(/\s+/g, ' ').trim();
  const text = () => words(root());

  const beside = (over: Partial<Beside> = {}): Beside => ({
    from: '2025-06-02',
    to: '2025-06-24',
    worth: 1305,
    index: 1590.75,
    difference: -285.75,
    verdict: '$285.75 behind SPY',
    note: null,
    putIn: 1200,
    rate: 8.5,
    indexRate: 31.9,
    yearly: false,
    ...over,
  });
  const period = (over: Partial<BesidePeriod>): BesidePeriod => ({
    key: 'since',
    label: 'Since known',
    keys: ['since'],
    same: null,
    sentence:
      'This account is worth $1,305.00. The same money put into the S&P 500 (SPY) on the same days would be worth $1,590.75.',
    household: beside(),
    accounts: [{ accountId: 7, name: 'Example brokerage', comparison: beside(), why: null }],
    others: [],
    leftOut: [],
    small: null,
    othersSmall: null,
    points: [
      { asOf: '2025-06-02', worth: 1000, index: 1000, putIn: 1000 },
      { asOf: '2025-06-24', worth: 1305, index: 1590.75, putIn: 1200 },
    ],
    ...over,
  });
  const never = period({
    key: '5y',
    label: '5 years',
    keys: ['5y'],
    sentence: "None of the household's accounts can be compared over this.",
    household: null,
    accounts: [],
    leftOut: ['Example brokerage is known only from Jun 2, 2025, so it is not in this.'],
    points: [],
  });
  const answer: Performance = {
    index: 'SPY',
    waiting: null,
    cautions: ['This is what happened. It does not say what will happen next, or what to do.'],
    notes: [],
    periods: [period({}), never],
    holdings: {
      rows: [
        {
          securityId: 1,
          symbol: 'AAPL',
          name: null,
          comparison: beside({
            worth: 600,
            index: 598.43,
            difference: 1.57,
            verdict: '$1.57 ahead of SPY',
          }),
          recent: null,
        },
      ],
      cannot: null,
      notCompared: [],
      leftOut: null,
    },
  };

  beforeEach(() => {
    sessionStorage.clear();
    TestBed.configureTestingModule({
      providers: [
        provideZonelessChangeDetection(),
        provideHttpClient(),
        provideHttpClientTesting(),
        provideRouter([]),
      ],
    });
    fixture = TestBed.createComponent(PerformanceCard);
    backend = TestBed.inject(HttpTestingController);
    fixture.detectChanges();
  });

  afterEach(() => backend.verify());

  const show = (over: Partial<Performance> = {}) => {
    backend.expectOne('/api/v1/portfolio/performance').flush({ ...answer, ...over });
    fixture.detectChanges();
  };
  const choose = (label: string) => {
    [...root().querySelectorAll<HTMLButtonElement>('mat-button-toggle button')]
      .find((b) => words(b) === label)!
      .click();
    fixture.detectChanges();
  };

  it('answers in dollars first, with the cautions before the figures', () => {
    show();

    expect(words(root().querySelector('.answer'))).toBe(answer.periods[0].sentence);
    const tiles = [...root().querySelectorAll('.strip > div')].map((tile) =>
      [...tile.children].map(words).join(' '),
    );
    expect(tiles).toEqual([
      'These accounts $1,305.00 8.5% over 22 days',
      'The same money in SPY $1,590.75 31.9% over 22 days',
      'The difference -$285.75 $285.75 behind SPY.',
    ]);
    expect(text().indexOf('This is what happened.')).toBeLessThan(text().indexOf('$1,305.00'));
    expect(root().querySelector('.waiting')).toBeNull();
    expect(root().querySelector('.left-out')).toBeNull();
    expect(root().querySelector('table.others')).toBeNull();
    expect(words(root().querySelector('table.accounts'))).toContain('Example brokerage');
    expect(root().querySelectorAll('app-lines-chart polyline').length).toBe(2);
  });

  it('gives neither side a colour that says good or bad', () => {
    show();
    expect(root().querySelector('.strip .in, .strip .out, .strip .kept, .strip .warn')).toBeNull();
    expect(root().querySelector('.positive, .negative, .caution')).toBeNull();
  });

  it('says what is waited for, and shows no figure with it', () => {
    show({
      waiting: "SPY's dividends are not in yet, so there is no comparison yet.",
      cautions: [],
      periods: [],
      holdings: null,
    });

    expect(words(root().querySelector('.waiting'))).toContain("SPY's dividends are not in yet");
    expect(text()).not.toContain('$');
    expect(root().querySelector('mat-button-toggle')).toBeNull();
    expect(root().querySelector('.holdings')).toBeNull();
  });

  it('names an account a period leaves out, and draws nothing for it', () => {
    show();
    choose('5 years');

    expect(words(root().querySelector('.left-out'))).toBe(never.leftOut[0]);
    expect(words(root().querySelector('.answer'))).toBe(never.sentence);
    expect(root().querySelector('.strip')).toBeNull();
    expect(root().querySelector('app-lines-chart')).toBeNull();
    expect(root().querySelector('table.accounts')).toBeNull();
  });

  it('keeps what is held for someone else in a table of its own', () => {
    show({
      periods: [
        period({
          others: [
            {
              accountId: 9,
              name: "A child's brokerage",
              comparison: beside({ worth: 40 }),
              why: null,
            },
          ],
        }),
      ],
    });

    expect(words(root().querySelector('table.others'))).toContain("A child's brokerage");
    expect(words(root().querySelector('table.accounts'))).not.toContain("A child's brokerage");
    expect(text()).toContain('In none of the figures above.');
  });

  it('says on its own row why one held for someone else cannot be measured yet', () => {
    const why = "A child's brokerage has only one day in this that can be used.";
    show({
      periods: [
        period({ others: [{ accountId: 9, name: "A child's brokerage", comparison: null, why }] }),
      ],
    });

    expect(words(root().querySelector('table.others'))).toContain(why);
    expect(words(root().querySelector('table.others'))).not.toContain('$');
    expect(root().querySelector('.left-out')).toBeNull();
  });

  it('counts accounts with next to nothing in them, and says nothing when there are none', () => {
    const small = '2 accounts with less than $1.00 in each are not listed.';
    show({ periods: [period({ small })] });
    expect(words(root().querySelector('.next-to-nothing'))).toBe(small);
    expect(root().querySelectorAll('.next-to-nothing').length).toBe(1);
  });

  it('shows two periods that are the same days once, and says so', () => {
    sessionStorage.setItem('investments.beside', '1y');
    fixture = TestBed.createComponent(PerformanceCard);
    fixture.detectChanges();
    const same = 'These come to the same days today, so they are shown once: This year, 1 year.';
    const answers = backend.match('/api/v1/portfolio/performance');
    answers.forEach((a) =>
      a.flush({
        ...answer,
        periods: [
          period({}),
          period({ key: 'year', keys: ['year', '1y'], label: 'This year, 1 year', same }),
        ],
      }),
    );
    fixture.detectChanges();

    expect(root().querySelectorAll('mat-button-toggle').length).toBe(2);
    // The choice kept was the one that is now under the other's name.
    expect(words(root().querySelector('.mat-button-toggle-checked'))).toBe('This year, 1 year');
    expect(words(root().querySelector('.same'))).toBe(same);
    choose('Since known');
    expect(root().querySelector('.same')).toBeNull();
    expect(root().querySelector('.next-to-nothing')).toBeNull();
  });

  it('gives a yearly rate when there is a year of it, and a dash when there is no rate', () => {
    const note = 'The same money in SPY would have been used up on Jun 9, 2025.';
    show({
      periods: [period({ household: beside({ yearly: true, indexRate: null, note }) })],
    });

    const tiles = [...root().querySelectorAll('.strip > div')].map(words);
    expect(tiles[0]).toContain('8.5% a year');
    expect(tiles[1]).toContain('—');
    expect(tiles[2]).toContain(note);
  });

  it('lists each holding, and says which cannot be compared and why', () => {
    show();
    const holdings = () => root().querySelector('.holdings');
    expect(words(holdings()?.querySelector('[data-beside="AAPL"]'))).toContain('Since Jun 2, 2025');
    expect(holdings()?.querySelector('.cannot')).toBeNull();
    expect(holdings()?.querySelector('.options')).toBeNull();
  });

  it('says a holding is recent, which are not compared, and what is left out', () => {
    show({
      holdings: {
        rows: [
          {
            ...answer.holdings!.rows[0],
            recent: 'First purchased on Jun 3, 2025. A month is not a record.',
          },
        ],
        cannot: '1 holding cannot be compared.',
        notCompared: [{ symbol: 'MSFT', why: 'no purchase of it is on record' }],
        leftOut: 'Options and crypto are not held beside the index, so 1 option is left out.',
      },
    });

    const holdings = root().querySelector('.holdings');
    expect(words(holdings)).toContain('A month is not a record.');
    expect(words(holdings)).not.toContain('Since Jun 2, 2025');
    expect(words(holdings?.querySelector('.cannot'))).toBe('1 holding cannot be compared.');
    expect(words(holdings?.querySelector('.not-compared'))).toBe(
      'MSFT: no purchase of it is on record.',
    );
    expect(words(holdings?.querySelector('.options'))).toContain('1 option is left out');
  });

  it('says it could not load, which is not the same as nothing to show', () => {
    backend
      .expectOne('/api/v1/portfolio/performance')
      .flush(null, { status: 500, statusText: 'Server Error' });
    fixture.detectChanges();

    expect(words(root().querySelector('[role="alert"]'))).toContain('Could not load');
    expect(root().querySelector('.answer')).toBeNull();
    expect(root().querySelector('.waiting')).toBeNull();
  });
});
