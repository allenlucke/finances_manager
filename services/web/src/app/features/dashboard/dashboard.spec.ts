import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { provideRouter } from '@angular/router';
import { firstOfThisMonth } from '../../core/money';
import { DashboardComponent } from './dashboard';

/**
 * A failed request must never look like an empty ledger, and a missing net worth must never look
 * like $0.00. Both were true before. Every message a person reads here is asserted in the DOM.
 */
describe('DashboardComponent', () => {
  let backend: HttpTestingController;
  let component: Record<string, any>;
  let fixture: ReturnType<typeof TestBed.createComponent<DashboardComponent>>;

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        provideZonelessChangeDetection(),
        provideHttpClient(),
        provideHttpClientTesting(),
        provideRouter([]),
      ],
    });
    fixture = TestBed.createComponent(DashboardComponent);
    component = fixture.componentInstance as unknown as Record<string, any>;
    backend = TestBed.inject(HttpTestingController);
  });

  afterEach(() => backend.verify());

  type Answer = { body: unknown; status?: number };
  const ok = (body: unknown): Answer => ({ body });
  const failed = (): Answer => ({ body: null, status: 500 });

  /** Answers the five requests the dashboard fires, with defaults for the ones a test ignores. */
  function answerAll(overrides: Partial<Record<string, Answer>> = {}) {
    // The needs-a-look card is a child; it asks for its data when the template first renders,
    // and a reload of this screen does not repeat those two requests.
    fixture.detectChanges();
    const answers: Record<string, Answer> = {
      '/api/v1/digest/preview': ok([]),
      '/api/v1/digest/settings': ok({ notifierConfigured: true }),
      '/api/v1/reminders': ok([]),
      '/api/v1/entities': ok([]),
      '/api/v1/reports/net-worth': ok([]),
      '/api/v1/reports/net-worth/history': ok([]),
      '/api/v1/reports/reconciliation': ok([]),
      '/api/v1/reports/spend-vs-target': ok([]),
      '/api/v1/reports/monthly-totals': ok([]),
      '/api/v1/accounts': ok([]),
      ...overrides,
    };
    for (const [path, answer] of Object.entries(answers)) {
      const pending = backend.match(
        (request) => request.url === path || request.url.startsWith(path + '?'),
      );
      if (
        pending.length === 0 &&
        (path.startsWith('/api/v1/digest') || path.startsWith('/api/v1/reminders'))
      )
        continue;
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

  const text = () => (fixture.nativeElement as HTMLElement).textContent ?? '';

  it('shows a dash, not $0.00, when net worth cannot be loaded', () => {
    answerAll({ '/api/v1/reports/net-worth': failed() });
    fixture.detectChanges();

    expect(component['combined']()).toBeNull();
    expect(text()).toContain('Could not load net worth.');
    // What to do about it is said once, under the list.
    const banner = (fixture.nativeElement as HTMLElement).querySelector('.state-error');
    expect(banner?.textContent?.match(/Reload the page to try again\./g)).toHaveLength(1);
    expect(text()).not.toContain('$0.00');
  });

  it('a failed accounts request is an error, not "no accounts yet"', () => {
    answerAll({ '/api/v1/accounts': failed() });
    fixture.detectChanges();

    expect(text()).toContain('Could not load accounts.');
    expect(text()).not.toContain('No accounts yet');
  });

  it('a genuinely empty ledger is empty', () => {
    answerAll({
      '/api/v1/reports/net-worth': ok([
        { ledgerEntityId: null, netWorth: 0, snapshotAccounts: 0, oldestSnapshot: null },
      ]),
    });
    fixture.detectChanges();

    expect(text()).toContain('No accounts yet');
    expect(component['combined']()).toBe(0);
  });

  it('says when part of net worth is a holdings snapshot, and how old it is', () => {
    // A brokerage balance is its last positions import. A deposit made since is not in the
    // figure until the next one, so the number without its date can be quietly wrong.
    answerAll({
      '/api/v1/reports/net-worth': ok([
        {
          ledgerEntityId: null,
          netWorth: 12000,
          snapshotAccounts: 1,
          oldestSnapshot: '2026-08-27',
        },
      ]),
    });
    fixture.detectChanges();

    expect(text()).toContain('1 brokerage account valued as of');
    expect(text()).toContain('2026');
  });

  it('says nothing about snapshots when every balance comes from the ledger', () => {
    answerAll({
      '/api/v1/reports/net-worth': ok([
        { ledgerEntityId: null, netWorth: 12000, snapshotAccounts: 0, oldestSnapshot: null },
      ]),
    });
    fixture.detectChanges();

    expect(text()).not.toContain('valued as of');
  });

  const books = [
    { id: 1, name: 'Household', kind: 'personal', active: true },
    { id: 2, name: 'Children', kind: 'held', active: true },
  ];
  const worth = (ledgerEntityId: number | null, netWorth: number, heldForOthers: number) => ({
    ledgerEntityId,
    netWorth,
    heldForOthers,
    snapshotAccounts: 0,
    oldestSnapshot: null,
  });

  it('names what is held for others beneath the figure it is not in', () => {
    answerAll({
      '/api/v1/entities': ok(books),
      '/api/v1/reports/net-worth': ok([
        worth(1, 1500, 0),
        worth(2, 300, 300),
        worth(null, 1500, 300),
      ]),
    });
    fixture.detectChanges();

    expect(component['combined']()).toBe(1500);
    expect(text()).toContain(
      'Held for others: $300.00 in Children, kept apart from the figure above.',
    );
    // The figures under the headline are the ones that add up to it.
    const split = (fixture.nativeElement as HTMLElement).querySelector('.entity-split');
    expect(split?.textContent).toContain('Household');
    expect(split?.textContent).not.toContain('Children');
  });

  it('says nothing about others when nothing is held for them', () => {
    answerAll({
      '/api/v1/entities': ok(books),
      '/api/v1/reports/net-worth': ok([worth(1, 1800, 0), worth(null, 1800, 0)]),
    });
    fixture.detectChanges();

    expect(text()).toContain('$1,800.00');
    expect(text()).not.toContain('Held for others');
    expect(text()).not.toContain('kept apart');
  });

  it('says, in text, when a mismatch was computed by summing the whole ledger — and only then', () => {
    // The API returns `baseline` per row; the branch on it was dead for two weeks because the
    // endpoint did not select the column, and no spec rendered this template to notice. Two rows,
    // one of each kind, so the assertion proves the sentence appears exactly where it should.
    const row = {
      accountId: 7,
      periodStart: '2026-08-01',
      periodEnd: '2026-08-31',
      closingBalance: 100,
      computedBalance: 90,
      difference: 10,
      reconciled: false,
    };
    answerAll({
      '/api/v1/reports/reconciliation': ok([
        { ...row, statementId: 1, baseline: 'full_history' },
        { ...row, statementId: 2, periodEnd: '2026-07-31', baseline: 'opening_balance' },
      ]),
    });
    fixture.detectChanges();

    expect(text()).toContain('2 statements do not match the ledger');
    expect(text().match(/summed from the beginning of the ledger/g)).toHaveLength(1);
    expect(text()).toContain('earlier history was never imported');
  });

  it('offers to remove a checkpoint, and reloads the report when it is gone', () => {
    answerAll({
      '/api/v1/reports/reconciliation': ok([
        {
          statementId: 5,
          accountId: 7,
          periodStart: '2026-08-01',
          periodEnd: '2026-08-31',
          closingBalance: 100,
          computedBalance: 90,
          difference: 10,
          reconciled: false,
          baseline: 'full_history',
        },
      ]),
    });
    fixture.detectChanges();
    const button = [...(fixture.nativeElement as HTMLElement).querySelectorAll('button')].find(
      (b) => b.textContent?.includes('Remove checkpoint'),
    );
    expect(button, 'a remove button on the mismatch row').toBeDefined();

    button!.click();

    backend
      .expectOne('/api/v1/statements/5')
      .flush(null, { status: 204, statusText: 'No Content' });
    backend.expectOne('/api/v1/reports/reconciliation').flush([]);
    fixture.detectChanges();
    expect(text()).not.toContain('do not match the ledger');
  });

  it("shows the month's money out, and how much of it is still uncategorized", () => {
    // Every row in the spending card is categorized spend, so a month that is mostly still in
    // the review queue looked cheap here with nothing to say so.
    answerAll({
      '/api/v1/reports/monthly-totals': ok([
        {
          month: firstOfThisMonth(),
          ledgerEntityId: null,
          moneyOut: 1234.5,
          moneyIn: 3000,
          uncategorizedOut: 400,
          uncategorizedCount: 7,
          transactionCount: 20,
        },
        {
          month: firstOfThisMonth(),
          ledgerEntityId: 1,
          moneyOut: 1234.5,
          moneyIn: 3000,
          uncategorizedOut: 400,
          uncategorizedCount: 7,
          transactionCount: 20,
        },
      ]),
    });
    fixture.detectChanges();

    expect(text()).toContain('$1,234.50');
    expect(text()).toContain('out this month');
    expect(text()).toContain('$400.00 in 7 rows not yet categorized');
  });

  it('says nothing about uncategorized rows when there are none', () => {
    answerAll({
      '/api/v1/reports/monthly-totals': ok([
        {
          month: firstOfThisMonth(),
          ledgerEntityId: null,
          moneyOut: 50,
          moneyIn: 0,
          uncategorizedOut: 0,
          uncategorizedCount: 0,
          transactionCount: 1,
        },
      ]),
    });
    fixture.detectChanges();

    expect(text()).toContain('$50.00');
    expect(text()).not.toContain('not yet categorized');
  });

  it('refresh moves the clock so the month follows the calendar', () => {
    answerAll();
    const before = component['now']();

    component['refresh']();

    expect(component['now']().getTime()).toBeGreaterThanOrEqual(before.getTime());
    answerAll();
  });

  /** Combined and per-books rows for one day, as the API sends them. */
  const day = (asOf: string, netWorth: number, snapshotAccounts = 0) => [
    { asOf, ledgerEntityId: null, netWorth, snapshotAccounts },
    { asOf, ledgerEntityId: 1, netWorth, snapshotAccounts },
  ];
  const trendText = () =>
    ((fixture.nativeElement as HTMLElement).querySelector('.net-worth')?.textContent ?? '').replace(
      /\s+/g,
      ' ',
    );
  const line = () => (fixture.nativeElement as HTMLElement).querySelector('.trend polyline');

  it('draws a week or more, and says over what time, from where to where, and how high and low', () => {
    answerAll({
      '/api/v1/reports/net-worth/history': ok([
        ...day('2026-12-01', 1000),
        ...day('2026-12-02', 1200),
        ...day('2026-12-03', 900),
        ...day('2026-12-04', 1300),
        ...day('2026-12-05', 1350),
        ...day('2026-12-06', 1400),
        // The 7th to the 10th are missing: the app was off.
        ...day('2026-12-11', 1500),
      ]),
    });
    fixture.detectChanges();

    expect(trendText()).toContain(
      'Dec 1, 2026 to Dec 11, 2026, one point a day, 4 days not on record. Up $500.00 from first to last.',
    );
    expect(trendText()).toContain('High $1,500.00');
    expect(trendText()).toContain('Low $900.00');
    const ends = [
      ...(fixture.nativeElement as HTMLElement).querySelectorAll('.trend .ends span'),
    ].map((e) => e.textContent);
    expect(ends).toEqual(['Dec 1, 2026', 'Dec 11, 2026']);
    // By date: ten days across, so each is a tenth; 900 is the bottom and 1,500 the top.
    expect(line()?.getAttribute('points')).toBe(
      '0.00,32.00 10.00,20.00 20.00,38.00 30.00,14.00 40.00,11.00 50.00,8.00 100.00,2.00',
    );
    expect(trendText()).not.toContain('A line appears here');
    expect(trendText()).not.toContain('left out');
  });

  it('with less than a week it says how many days there are and draws nothing', () => {
    answerAll({
      '/api/v1/reports/net-worth/history': ok([
        ...day('2026-12-22', 1000),
        ...day('2026-12-23', 1500),
      ]),
    });
    fixture.detectChanges();

    expect(trendText()).toContain(
      '2 days of net worth are on record, Dec 22, 2026 to Dec 23, 2026. A line appears here after a week.',
    );
    expect(line()).toBeNull();
    expect(trendText()).not.toContain('left out');
  });

  it('leaves out the days before any account had a balance, and says so', () => {
    answerAll({
      '/api/v1/reports/net-worth/history': ok([
        ...day('2026-12-22', 0),
        ...day('2026-12-23', 1500, 2),
      ]),
    });
    fixture.detectChanges();

    expect(trendText()).toContain('1 day of net worth is on record, Dec 23, 2026.');
    expect(trendText()).toContain(
      '1 earlier day is left out, because no account had a balance yet.',
    );
  });

  it('keeps a household with no brokerage: no holdings is not no balance', () => {
    // snapshotAccounts counts accounts valued from a positions file. Leaving out every zero there
    // would have left a family of checking accounts with no history at all.
    const days = Array.from({ length: 7 }, (_, i) => day(`2026-12-0${i + 1}`, 800)).flat();
    answerAll({ '/api/v1/reports/net-worth/history': ok(days) });
    fixture.detectChanges();

    expect(line()).not.toBeNull();
    expect(trendText()).toContain('Every day $800.00');
    expect(trendText()).toContain('No change from first to last.');
    expect(trendText()).not.toContain('left out');
    expect(trendText()).not.toContain('Low');
  });

  it('with no history yet, says when there will be some rather than drawing nothing', () => {
    answerAll();
    fixture.detectChanges();

    expect(trendText()).toContain('No history yet. Net worth is kept once a day');
    expect(line()).toBeNull();
  });
});
