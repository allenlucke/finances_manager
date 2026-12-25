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

  const nothingYet = {
    banks: {
      startsOn: null,
      startReason: 'No bank account or card has anything on record yet.',
      span: null,
      points: [],
    },
    netWorth: {
      startsOn: null,
      startReason: 'No account has anything on record yet.',
      span: null,
      points: [],
    },
    investments: null,
    fillingIn: null,
    investmentNotes: [],
    notes: [],
  };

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
      '/api/v1/digest/hidden': ok([]),
      '/api/v1/digest/settings': ok({ notifierConfigured: true }),
      '/api/v1/reminders': ok([]),
      '/api/v1/entities': ok([]),
      '/api/v1/reports/net-worth': ok([]),
      '/api/v1/reports/net-worth/worked-history': ok(nothingYet),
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

  const worked = {
    banks: {
      startsOn: '2026-12-01',
      startReason: 'Starts on Dec 1, 2026, the first day every bank account and card is known.',
      span: 'Dec 1, 2026 to Dec 11, 2026, one point a day. Up $500.00 from first to last.',
      points: [
        { asOf: '2026-12-01', amount: 1000 },
        { asOf: '2026-12-02', amount: 900 },
        { asOf: '2026-12-11', amount: 1500 },
      ],
    },
    netWorth: {
      startsOn: '2026-12-06',
      startReason:
        'Starts on Dec 6, 2026, the first day every account is known. Example brokerage starts last.',
      span: 'Dec 6, 2026 to Dec 11, 2026, one point a day. Down $250.00 from first to last.',
      points: [
        { asOf: '2026-12-06', amount: 9250 },
        { asOf: '2026-12-11', amount: 9000 },
      ],
    },
    investments: null as unknown,
    fillingIn: null as string | null,
    investmentNotes: [] as string[],
    notes: ['Unused savings has nothing on record yet and is in neither line.'],
  };
  const host = () => fixture.nativeElement as HTMLElement;
  const trendText = () =>
    (host().querySelector('.net-worth')?.textContent ?? '').replace(/\s+/g, ' ');
  const line = (key: string) => host().querySelector(`[data-line="${key}"] polyline`);

  it('draws both lines on one time axis, and says from when each is known and why', () => {
    answerAll({ '/api/v1/reports/net-worth/worked-history': ok(worked) });
    fixture.detectChanges();

    // By date over the ten days both share: the net worth line begins halfway along.
    expect(line('banks')?.getAttribute('points')).toBe('0.00,32.00 10.00,38.00 100.00,2.00');
    expect(line('net-worth')?.getAttribute('points')).toBe('50.00,2.00 100.00,38.00');
    expect(trendText()).toContain(
      'Dec 1, 2026 to Dec 11, 2026, one point a day. Up $500.00 from first to last.',
    );
    expect(trendText()).toContain(
      'Starts on Dec 6, 2026, the first day every account is known. Example brokerage starts last.',
    );
    expect(trendText()).toContain('High $1,500.00');
    expect(trendText()).toContain('Low $900.00');
    expect(trendText()).toContain('High $9,250.00');
    expect(trendText()).toContain('Each line has its own scale.');
    expect(trendText()).toContain('Unused savings has nothing on record yet');
    // Hovering names the day and the figure.
    const titles = [...host().querySelectorAll('[data-line="banks"] rect title')];
    expect(titles.map((t) => t.textContent)).toEqual([
      'Dec 1, 2026: $1,000.00',
      'Dec 2, 2026: $900.00',
      'Dec 11, 2026: $1,500.00',
    ]);
    expect(trendText()).not.toContain('Could not load');
  });

  it('has the same figures in a table, newest first, with a dash where a line is not known', () => {
    answerAll({ '/api/v1/reports/net-worth/worked-history': ok(worked) });
    fixture.detectChanges();

    const rows = [...host().querySelectorAll('.figures tbody tr')].map((r) =>
      [...r.querySelectorAll('td')].map((c) => c.textContent),
    );
    expect(rows).toEqual([
      ['Dec 11, 2026', '$9,000.00', '$1,500.00'],
      ['Dec 6, 2026', '$9,250.00', '—'],
      ['Dec 2, 2026', '—', '$900.00'],
      ['Dec 1, 2026', '—', '$1,000.00'],
    ]);
  });

  const invested = {
    ...worked,
    investments: {
      startsOn: '2026-11-21',
      startReason:
        'Starts on Nov 21, 2026, the first day every account in this line is known. ' +
        'That is as far back as Example brokerage is known: its trade history on record starts that day.',
      span: 'Nov 21, 2026 to Dec 11, 2026, one point a day. Up $750.00 from first to last.',
      points: [
        { asOf: '2026-11-21', amount: 7000 },
        { asOf: '2026-12-11', amount: 7750 },
      ],
    },
  };

  it('draws investments in a panel of their own, on the same axis, with its own start', () => {
    answerAll({ '/api/v1/reports/net-worth/worked-history': ok(invested) });
    fixture.detectChanges();

    // The axis now begins with the investments, ten days before the banks.
    expect(line('investments')?.getAttribute('points')).toBe('0.00,38.00 100.00,2.00');
    expect(line('banks')?.getAttribute('points')).toBe('50.00,32.00 55.00,38.00 100.00,2.00');
    const panel = host().querySelector('[data-line="investments"]')?.textContent;
    expect(panel).toContain('Investments over time');
    expect(panel).toContain('High $7,750.00');
    expect(panel).toContain('Starts on Nov 21, 2026');
    expect(panel).toContain('its trade history on record starts that day.');
    expect(trendText()).not.toContain('still being filled in');
    expect(trendText()).not.toContain('not in this line');

    const row = (i: number) =>
      [...host().querySelectorAll('.figures tr')[i].children].map((c) => c.textContent?.trim());
    expect(row(0)).toEqual(['Day', 'Net worth', 'Bank accounts and cards', 'Investments']);
    expect(row(1)).toEqual(['Dec 11, 2026', '$9,000.00', '$1,500.00', '$7,750.00']);
    expect(row(5)).toEqual(['Nov 21, 2026', '—', '—', '$7,000.00']);
  });

  it('says that prices are still being filled in, and which accounts are left out and why', () => {
    const filling =
      'Closing prices are still being filled in for Example brokerage: 1 of 2 symbols are in.';
    const leftOut =
      'Old plan is not in this line. It is not known before Dec 6, 2026: no price source carries ZZTRUST.';
    answerAll({
      '/api/v1/reports/net-worth/worked-history': ok({
        ...worked,
        investments: {
          startsOn: null,
          startReason: 'No investment account is known before its first positions file yet.',
          span: null,
          points: [],
        },
        fillingIn: filling,
        investmentNotes: [leftOut],
      }),
    });
    fixture.detectChanges();

    const panel = host().querySelector('[data-line="investments"]');
    expect(panel?.textContent).toContain(filling);
    expect(panel?.textContent).toContain(leftOut);
    expect(panel?.textContent).toContain('No investment account is known before');
    expect(panel?.querySelector('svg')).toBeNull();
    // Said in that panel and in no other, and there is no column of dashes for it.
    expect(host().querySelector('[data-line="banks"]')?.textContent).not.toContain('filled in');
    expect(host().querySelectorAll('.figures th')).toHaveLength(3);
  });

  it('says a name is waiting, a file has no shares, and what hour a crypto price is from, only when so', () => {
    const waiting =
      'Example brokerage is not known before Nov 21, 2026: the name "MU GROWTH FD" in its trade history is waiting to be matched to a symbol.';
    const noShares =
      'Old plan is not in this line. Its history file lists contributions and no shares, so it is known only from its first positions file.';
    const hour =
      "A day's price of ZZC/USD is its last one before 1:00 AM New York time the next day.";
    answerAll({
      '/api/v1/reports/net-worth/worked-history': ok({
        ...invested,
        investmentNotes: [waiting, noShares, hour],
      }),
    });
    fixture.detectChanges();

    const said = [...host().querySelectorAll('[data-line="investments"] .says')].map((p) =>
      p.textContent?.trim(),
    );
    expect(said).toContain(waiting);
    expect(said).toContain(noShares);
    expect(said).toContain(hour);
    expect(host().querySelector('[data-line="banks"]')?.textContent).not.toContain('MU GROWTH FD');
  });

  it('says none of it when nothing is waiting', () => {
    answerAll({ '/api/v1/reports/net-worth/worked-history': ok(invested) });
    fixture.detectChanges();
    expect(trendText()).not.toContain('waiting to be matched');
    expect(trendText()).not.toContain('contributions and no shares');
    expect(trendText()).not.toContain('New York time');
  });

  it('has no investments panel when no account has a positions file', () => {
    answerAll({ '/api/v1/reports/net-worth/worked-history': ok(worked) });
    fixture.detectChanges();
    expect(host().querySelector('[data-line="investments"]')).toBeNull();
    expect(trendText()).not.toContain('Investments over time');
  });

  it('draws a single day as a dot, and a flat line without a low', () => {
    const one = {
      ...worked,
      netWorth: {
        ...worked.netWorth,
        span: 'Dec 11, 2026 only, so there is no line yet.',
        points: [{ asOf: '2026-12-11', amount: 800 }],
      },
    };
    answerAll({ '/api/v1/reports/net-worth/worked-history': ok(one) });
    fixture.detectChanges();

    expect(line('net-worth')?.getAttribute('points')).toBe('100.00,20.00 100.00,20.00');
    expect(line('net-worth')?.classList.contains('dot')).toBe(true);
    expect(line('banks')?.classList.contains('dot')).toBe(false);
    const panel = host().querySelector('[data-line="net-worth"]')?.textContent;
    expect(panel).toContain('Every day $800.00');
    expect(panel).not.toContain('Low');
    expect(panel).toContain('Dec 11, 2026 only, so there is no line yet.');
  });

  it('a history that cannot be loaded is a sentence, not an empty graph', () => {
    answerAll({ '/api/v1/reports/net-worth/worked-history': failed() });
    fixture.detectChanges();

    expect(trendText()).toContain(
      'Could not load the net worth history. Reload the page to try again.',
    );
    expect(host().querySelector('.trend')).toBeNull();
    expect(trendText()).not.toContain('on record yet');
  });

  it('with nothing on record says that, and draws nothing', () => {
    answerAll();
    fixture.detectChanges();

    expect(trendText()).toContain('No account has anything on record yet.');
    expect(host().querySelector('.trend')).toBeNull();
    expect(trendText()).not.toContain('Could not load');
  });
});
