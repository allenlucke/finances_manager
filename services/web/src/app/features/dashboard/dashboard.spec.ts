import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { provideRouter, Router } from '@angular/router';
import { firstOfThisMonth } from '../../core/money';
import { readLine } from '../../shared/read-chart.testing';
import { DashboardComponent } from './dashboard';
import { answerAsked, asked as question } from '../../shared/ask-first.testing';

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

  afterEach(() => {
    backend.verify();
    sessionStorage.clear();
  });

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
    known: {
      startsOn: null,
      startReason: 'No account has anything on record yet.',
      span: null,
      points: [],
      joined: [],
      neverIn: [],
      apart: null,
      debtOnly: null,
      leavesOut: null,
    },
    investments: null,
    fillingIn: null,
    investmentNotes: [],
    gaps: [],
    notes: [],
  };

  /** The donut's report. The whole and the total are the server's; here nothing is refunded. */
  const spending = (categories: [number | null, string | null, number][], heldForOthers = 0) => {
    const total = categories.reduce((sum, [, , amount]) => sum + amount, 0);
    return {
      from: firstOfThisMonth(),
      to: firstOfThisMonth(),
      accountId: null,
      total,
      charted: total,
      heldForOthers,
      categories: categories.map(([categoryId, name, amount], i) => ({
        categoryId,
        name,
        amount,
        count: 1,
        position: categoryId === null ? null : i + 1,
      })),
    };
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
      '/api/v1/briefs/unread': ok({ count: 0, newest: null }),
      '/api/v1/entities': ok([]),
      '/api/v1/reports/net-worth': ok([]),
      '/api/v1/reports/net-worth/worked-history': ok(nothingYet),
      '/api/v1/reports/reconciliation': ok([]),
      '/api/v1/reports/spend-vs-target': ok([]),
      '/api/v1/reports/spending-by-category': ok(spending([])),
      '/api/v1/accounts': ok([]),
      ...overrides,
    };
    for (const [path, answer] of Object.entries(answers)) {
      const pending = backend.match(
        (request) => request.url === path || request.url.startsWith(path + '?'),
      );
      if (
        pending.length === 0 &&
        (path.startsWith('/api/v1/digest') ||
          path.startsWith('/api/v1/briefs') ||
          path.startsWith('/api/v1/reminders'))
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

  const words = (el: Element | null | undefined) =>
    (el?.textContent ?? '').replace(/\s+/g, ' ').trim();
  const tile = (name: string) =>
    (fixture.nativeElement as HTMLElement).querySelector(`.strip .${name}`)!;
  const text = () => (fixture.nativeElement as HTMLElement).textContent ?? '';

  it('shows a dash, not $0.00, when net worth cannot be loaded', () => {
    answerAll({ '/api/v1/reports/net-worth': failed() });
    fixture.detectChanges();

    expect(component['combined']()).toBeNull();
    expect(text()).toContain('Could not load net worth.');
    expect(words(tile('worth').querySelector('.figure'))).toBe('—');
    expect(text().match(/Reload the page to try again\./g)).toHaveLength(1);
    expect(tile('worth').textContent).not.toContain('$0.00');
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
    // One set of books that counts is the headline itself, so there is nothing to split.
    expect(host().querySelector('.entity-split')).toBeNull();
  });

  it('says what the headline is made of, never with held books, and not while books are unknown', () => {
    const three = [...books, { id: 3, name: 'Shop LLC', kind: 'business', active: true }];
    const rows = [worth(1, 1500, 0), worth(2, 300, 300), worth(3, 500, 0), worth(null, 2000, 300)];
    answerAll({ '/api/v1/entities': ok(three), '/api/v1/reports/net-worth': ok(rows) });
    fixture.detectChanges();
    expect(words(host().querySelector('.entity-split'))).toBe(
      "Today's $2,000.00 is Household $1,500.00, Shop LLC $500.00.",
    );

    component['entities'].clear();
    component['refresh']();
    answerAll({ '/api/v1/entities': failed(), '/api/v1/reports/net-worth': ok(rows) });
    fixture.detectChanges();
    // Which of them is held is not known, so they are not said to add up to it.
    expect(host().querySelector('.entity-split')).toBeNull();
    expect(words(host().querySelector('.net-worth'))).toContain(
      'Could not load the sets of books.',
    );
    expect(text()).not.toContain('Unknown');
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

    const fold = host().querySelector('.statements')!;
    expect(words(fold.querySelector('summary'))).toBe('Statements that do not match 2');
    expect(fold.querySelector('details')!.open).toBe(false);
    expect(text().match(/summed from the beginning of the ledger/g)).toHaveLength(1);
    expect(text()).toContain('earlier history was never imported');
  });

  it('lists the statements that differ only by dates under one sentence, apart from the ones that do not match', () => {
    const note =
      'Blue card: 2 statements differ from the ledger only by purchases dated either side of a ' +
      'closing day, Jan 2026 to Feb 2026. Together they come to nothing.';
    const row = {
      accountId: 7,
      periodStart: '2026-01-01',
      closingBalance: 100,
      computedBalance: 90,
      reconciled: false,
      baseline: 'opening_balance',
    };
    const pair = [
      { ...row, statementId: 2, periodEnd: '2026-02-28', difference: -171.9, datedNote: note },
      { ...row, statementId: 1, periodEnd: '2026-01-31', difference: 171.9, datedNote: note },
    ];
    const alone = {
      ...row,
      statementId: 3,
      periodEnd: '2026-03-31',
      difference: 16,
      datedNote: null,
    };
    answerAll({ '/api/v1/reports/reconciliation': ok([alone, ...pair]) });
    fixture.detectChanges();

    const fold = () => host().querySelector('.statements')!;
    // Only the one that does not match is counted, and it alone can be reviewed.
    expect(words(fold().querySelector('summary'))).toBe('Statements that do not match 1');
    expect(fold().querySelectorAll('.alert-row')).toHaveLength(1);
    expect(words(fold()).split(note)).toHaveLength(2);
    expect(words(fold().querySelector('.dated details'))).toBe(
      '2 statements, each with its figure Period ending Feb 28, 2026 -$171.90' +
        'Period ending Jan 31, 2026 $171.90',
    );

    fixture = TestBed.createComponent(DashboardComponent);
    answerAll({ '/api/v1/reports/reconciliation': ok(pair) });
    fixture.detectChanges();
    expect(words(fold().querySelector('summary'))).toBe('Statements that do not match');
    expect(words(fold())).not.toContain('missing, duplicated');
    expect(words(fold())).toContain(note);

    fixture = TestBed.createComponent(DashboardComponent);
    answerAll({ '/api/v1/reports/reconciliation': ok([{ ...alone, difference: 0 }]) });
    fixture.detectChanges();
    expect(host().querySelector('.statements')).toBeNull();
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
    expect(question()).toContain(
      'the statement for Aug 1, 2026 to Aug 31, 2026 closed at $100.00. The ledger comes to $90.00, ' +
        'a difference of $10.00.',
    );
    expect(question()).toContain('No transaction is touched.');
    answerAsked('keep');
    backend.expectNone('/api/v1/statements/5');

    button!.click();
    answerAsked('yes');
    backend
      .expectOne('/api/v1/statements/5')
      .flush(null, { status: 204, statusText: 'No Content' });
    backend.expectOne('/api/v1/reports/reconciliation').flush([]);
    fixture.detectChanges();
    expect(host().querySelector('.statements')).toBeNull();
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
    // Banks from the start; the brokerage is counted from Dec 6 with 8,200, and they are one line from then.
    known: {
      startsOn: '2026-12-01',
      startReason: 'Starts on Dec 1, 2026, the first day any account is known, with Checking.',
      span:
        'Dec 1, 2026 to Dec 11, 2026, one point a day. Up $8,000.00 from first to last. ' +
        'Accounts whose records begin later added $8,200.00, and everything else took off $200.00.',
      points: [
        { asOf: '2026-12-01', amount: 1000 },
        { asOf: '2026-12-02', amount: 900 },
        { asOf: '2026-12-05', amount: 1050 },
        { asOf: '2026-12-06', amount: 9250 },
        { asOf: '2026-12-11', amount: 9000 },
      ],
      joined: [
        { accountId: 1, name: 'Checking', asOf: '2026-12-01', amount: 1000, together: [] },
        { accountId: 2, name: 'Example brokerage', asOf: '2026-12-06', amount: 8200, together: [] },
      ],
      leavesOut: 'Before Dec 6, 2026 this leaves out: Example brokerage (until Dec 6, 2026).' as
        string | null,
      neverIn: [] as string[],
      apart: null as unknown,
      debtOnly: null as unknown,
    },
    investments: null as unknown,
    fillingIn: null as string | null,
    investmentNotes: [] as string[],
    gaps: [] as unknown[],
    notes: ['Unused savings has nothing on record yet and is in neither line.'],
  };
  const host = () => fixture.nativeElement as HTMLElement;
  const trendText = () =>
    (host().querySelector('.net-worth')?.textContent ?? '').replace(/\s+/g, ' ');
  const panel = (key: string) => host().querySelector(`[data-line="${key}"]`);
  const line = (key: string) => readLine(panel(key));
  const press = (key: string, name: string) => {
    panel(key)!
      .querySelector('svg')!
      .dispatchEvent(new KeyboardEvent('keydown', { key: name }));
    fixture.detectChanges();
  };
  const tip = () => (host().querySelector('.tip')?.textContent ?? '').replace(/\s+/g, ' ').trim();

  it('draws what is known, lighter until every account is in it, and marks who is counted from when', () => {
    answerAll({ '/api/v1/reports/net-worth/worked-history': ok(worked) });
    fixture.detectChanges();

    expect(readLine(panel('net-worth'), 'polyline.lighter')).toEqual([
      { across: 0, dollars: 1000 },
      { across: 10, dollars: 900 },
      { across: 40, dollars: 1050 },
      { across: 50, dollars: 9250 },
    ]);
    expect(line('net-worth')).toEqual([
      { across: 50, dollars: 9250 },
      { across: 100, dollars: 9000 },
    ]);
    const said = (panel('net-worth')?.textContent ?? '').replace(/\s+/g, ' ');
    expect(panel('net-worth')?.querySelector('.mark-name')?.textContent?.trim()).toBe(
      'Example brokerage counted from here, +$8,200',
    );
    expect(said).toContain('Some accounts are not known yet');
    expect(panel('net-worth')?.querySelector('.leaves-out')?.textContent).toBe(
      'Before Dec 6, 2026 this leaves out: Example brokerage (until Dec 6, 2026).',
    );
    expect(said).toContain(
      'Accounts whose records begin later added $8,200.00, and everything else took off',
    );
    expect(said).toContain('Dec 1, 2026: starts with Checking at $1,000.00');
    expect(said).toContain('Dec 6, 2026: Example brokerage is counted from this day, +$8,200.00');
    expect(said).toContain("Where each account's records begin");
    expect(said).toContain(
      'which is not when it was opened. Importing an older file can move that day back.',
    );
    expect(said).not.toMatch(/\bjoin/);
  });

  it('says of the day pointed at what was in the figure, and who is first counted on it', () => {
    answerAll({ '/api/v1/reports/net-worth/worked-history': ok(worked) });
    fixture.detectChanges();
    expect(tip()).toBe('');

    press('net-worth', 'Home');
    expect(tip()).toContain('$1,000.00');
    expect(tip()).toContain('Dec 1, 2026');
    expect(tip()).toContain('Includes only Checking');
    press('net-worth', 'ArrowRight');
    press('net-worth', 'ArrowRight');
    press('net-worth', 'ArrowRight');
    expect(tip()).toContain('$9,250.00');
    expect(tip()).toContain('Includes all 2 accounts');
    expect(tip()).toContain('Example brokerage is counted from this day, +$8,200.00');
  });

  it('with every account known from the first day says nothing of leaving out or of records beginning', () => {
    const points = worked.netWorth.points;
    const known = {
      ...worked.known,
      points,
      startsOn: '2026-12-06',
      leavesOut: null,
      joined: worked.known.joined.map((j) => ({ ...j, asOf: '2026-12-06' })),
    };
    answerAll({ '/api/v1/reports/net-worth/worked-history': ok({ ...worked, known }) });
    fixture.detectChanges();

    expect(line('net-worth')).toHaveLength(2);
    expect(
      panel('net-worth')?.querySelector('.lighter, .mark-name, .leaves-out, .legend'),
    ).toBeNull();
    expect(panel('net-worth')?.textContent).not.toContain('not known yet');
    expect(panel('net-worth')?.querySelector('.joined')).toBeNull();
  });

  it('names a debt that comes in below zero, and two counted from one day together', () => {
    const known = {
      ...worked.known,
      joined: [
        worked.known.joined[0],
        { accountId: 3, name: 'Example fund', asOf: '2026-12-06', amount: 200000, together: [] },
        { accountId: 4, name: 'Car loan', asOf: '2026-12-06', amount: -210000, together: [] },
      ],
    };
    answerAll({ '/api/v1/reports/net-worth/worked-history': ok({ ...worked, known }) });
    fixture.detectChanges();
    expect(panel('net-worth')?.querySelector('.mark-name')?.textContent?.trim()).toBe(
      'Example fund and Car loan counted from here, -$10,000',
    );
    expect(trendText()).toContain('Car loan is counted from this day, -$210,000.00');
  });

  it('a debt and what it is secured by are one mark and one line, with their net', () => {
    const known = {
      ...worked.known,
      leavesOut:
        'Before Dec 6, 2026 this leaves out: Holdings and Margin loan (until Dec 6, 2026).',
      joined: [
        worked.known.joined[0],
        {
          accountId: 3,
          name: 'Holdings and Margin loan',
          asOf: '2026-12-06',
          amount: 8200,
          together: [
            { accountId: 3, name: 'Holdings', amount: 200000 },
            { accountId: 4, name: 'Margin loan', amount: -191800 },
          ],
        },
      ],
    };
    answerAll({ '/api/v1/reports/net-worth/worked-history': ok({ ...worked, known }) });
    fixture.detectChanges();

    expect(
      [...panel('net-worth')!.querySelectorAll('.mark-name')].map((m) => m.textContent?.trim()),
    ).toEqual(['Holdings and Margin loan from here, +$8,200 net']);
    const listed = [...panel('net-worth')!.querySelectorAll('.joined li')].map((li) =>
      li.textContent?.replace(/\s+/g, ' ').trim(),
    );
    expect(listed).toEqual([
      'Dec 1, 2026: starts with Checking at $1,000.00',
      'Dec 6, 2026: Holdings and Margin loan are counted from this day, +$8,200.00 net (Holdings +$200,000.00, Margin loan -$191,800.00)',
    ]);
    expect(panel('net-worth')?.querySelector('.leaves-out')?.textContent).toContain(
      'Holdings and Margin loan (until Dec 6, 2026)',
    );
    press('net-worth', 'End');
    expect(tip()).toContain('Includes all 3 accounts');
    press('net-worth', 'ArrowLeft');
    expect(tip()).toContain('Holdings and Margin loan are counted from this day, +$8,200.00 net');
  });

  it('three or more counted from one day are a number, and never said to join', () => {
    const more = (accountId: number, name: string, amount: number) => ({
      ...worked.known.joined[1],
      accountId,
      name,
      amount,
    });
    const known = {
      ...worked.known,
      joined: [...worked.known.joined, more(3, 'Savings', 300), more(4, 'Car loan', -500)],
    };
    answerAll({ '/api/v1/reports/net-worth/worked-history': ok({ ...worked, known }) });
    fixture.detectChanges();
    expect(panel('net-worth')?.querySelector('.mark-name')?.textContent?.trim()).toBe(
      '3 accounts counted from here, +$8,000',
    );
  });

  it('says under the line what property is kept out of it, and does not call the line net worth', () => {
    const sentence =
      'House and Mortgage are kept beside this line: $50,500.00 between them today. House has one ' +
      'stated value, from Dec 9, 2026, so it has no past to draw. Mortgage is known from Dec 1, 2026. ' +
      'With them, net worth today is $59,500.00.';
    const house = {
      accountId: 3,
      name: 'House',
      amount: 200000,
      asOf: '2026-12-09',
      property: true,
      startsOn: '2026-12-09',
      statedOn: ['2026-12-09'],
      points: [
        { asOf: '2026-12-09', amount: 200000 },
        { asOf: '2026-12-11', amount: 200000 },
      ],
    };
    const mortgage = {
      accountId: 4,
      name: 'Mortgage',
      amount: -149500,
      asOf: '2026-12-06',
      property: false,
      startsOn: '2026-12-01',
      statedOn: ['2026-12-01', '2026-12-06'],
      points: [
        { asOf: '2026-12-01', amount: -150000 },
        { asOf: '2026-12-06', amount: -149500 },
        { asOf: '2026-12-11', amount: -149500 },
      ],
    };
    const apart = {
      net: 50500,
      sentence,
      groups: [
        {
          name: 'House and Mortgage',
          net: 50500,
          accounts: [house, mortgage],
          netFrom: '2026-12-09',
          points: [
            { asOf: '2026-12-09', amount: 50500 },
            { asOf: '2026-12-11', amount: 50500 },
          ],
        },
      ],
    };
    // The house is known last, so the line of every account starts after this one is complete.
    const netWorth = {
      ...worked.netWorth,
      startsOn: '2026-12-11',
      points: [{ asOf: '2026-12-11', amount: 59500 }],
    };
    answerAll({
      '/api/v1/reports/net-worth/worked-history': ok({
        ...worked,
        netWorth,
        known: { ...worked.known, apart },
      }),
    });
    fixture.detectChanges();

    expect(panel('net-worth')?.querySelector('.apart')?.textContent).toBe(sentence);
    // Solid from the day its own last account is in, and not from the day the house is known.
    expect(line('net-worth')).toEqual([
      { across: 50, dollars: 9250 },
      { across: 100, dollars: 9000 },
    ]);
    press('net-worth', 'End');
    expect(tip()).toContain('Net worth without property, Dec 11, 2026');
    expect(tip()).toContain('Includes all 2 accounts in this line');
    const heads = [...host().querySelectorAll('.figures th')].map((h) => h.textContent?.trim());
    expect(heads).toContain('Without property');

    // Beneath it, each of the two from the day it is known, and their net from when both are.
    const beside = panel('property')!;
    const words = (el: Element | null) => (el?.textContent ?? '').replace(/\s+/g, ' ').trim();
    expect(words(beside.querySelector('h3'))).toBe('Property and what is owed on it');
    expect([...beside.querySelectorAll('.legend > span')].map(words)).toEqual([
      'House, from Dec 9, 2026',
      'Mortgage, from Dec 1, 2026',
      'Net of them, from Dec 9, 2026',
    ]);
    const drawn = (name: string) => readLine(beside, `[data-series="${name}"] .line`);
    expect(drawn('Mortgage').map((p) => p.across)).toEqual([0, 50, 100]);
    expect(drawn('Mortgage')[0].dollars).toBe(-150000);
    // In steps, so a point more for each figure after the first.
    expect(drawn('House')).toEqual([
      { across: 80, dollars: 200000 },
      { across: 100, dollars: 200000 },
      { across: 100, dollars: 200000 },
    ]);
    // Read off a drawing 170 tall that spans 350,000, so to the nearest thousand.
    expect(drawn('Net of them')[0].across).toBe(80);
    expect(drawn('Net of them')[0].dollars / 1000).toBeCloseTo(50.5, 0);
    expect(beside.querySelectorAll('.ring')).toHaveLength(1);
    expect(words(beside)).toContain(
      'What is owed is below zero. A ring marks each day a value was stated for House. It holds until the next one.',
    );
    press('property', 'Home');
    expect(words(beside.querySelector('.tip'))).toBe(
      'Dec 1, 2026House: not knownMortgage: -$150,000.00Net of them: not known',
    );
  });

  it('says an account opened, marks its first money, and never calls it missing or a gain', () => {
    const base = worked.known.joined[0];
    const known = {
      ...worked.known,
      leavesOut: null,
      span: 'Up. That has in it the first money put into Rainy day, which is not money made.',
      points: [
        { asOf: '2026-12-01', amount: 1000 },
        { asOf: '2026-12-04', amount: 1000 },
        { asOf: '2026-12-08', amount: 1300 },
        { asOf: '2026-12-11', amount: 1300 },
      ],
      joined: [
        { ...base, openedOn: null, opened: false, firstMoney: null },
        {
          accountId: 9,
          name: 'Rainy day',
          asOf: '2026-12-04',
          amount: 0,
          together: [],
          openedOn: '2026-12-04',
          opened: true,
          firstMoney: { asOf: '2026-12-08', amount: 300 },
        },
      ],
    };
    answerAll({ '/api/v1/reports/net-worth/worked-history': ok({ ...worked, known }) });
    fixture.detectChanges();

    const names = [...panel('net-worth')!.querySelectorAll('.mark-name')].map((t) =>
      t.textContent?.trim(),
    );
    expect(names).toContain('Rainy day opened, first money in Dec 8, 2026');
    expect(panel('net-worth')!.querySelectorAll('.ring')).toHaveLength(2);
    expect(trendText()).toContain('Dec 4, 2026: Rainy day opened, first money in Dec 8, 2026');
    expect(trendText()).toContain('One that says when it opened is counted from that day');
    expect(trendText()).not.toContain('Rainy day is counted from this day');
    expect(trendText()).not.toContain('leaves out');
    expect(trendText()).not.toContain('not known yet');
    // The day before it opened, nothing is missing.
    press('net-worth', 'Home');
    expect(tip()).toContain('Includes the one account open then');
    press('net-worth', 'ArrowRight');
    expect(tip()).toContain('Includes all 2 accounts');
    expect(tip()).toContain('Rainy day opened, first money in Dec 8, 2026');
    press('net-worth', 'ArrowRight');
    expect(tip()).toContain('First money into Rainy day, +$300.00. That is not money made.');
  });

  it('is lighter only from the day an account opened whose first days nobody knows', () => {
    const joined = [
      worked.known.joined[0],
      {
        ...worked.known.joined[1],
        openedOn: '2026-12-05',
        opened: false,
        firstMoney: null,
      },
    ];
    answerAll({
      '/api/v1/reports/net-worth/worked-history': ok({
        ...worked,
        known: { ...worked.known, joined },
      }),
    });
    fixture.detectChanges();
    const across = (part: string) => readLine(panel('net-worth'), part).map((p) => p.across);
    expect(across('polyline.early')).toEqual([0, 10]);
    expect(across('polyline.lighter')).toEqual([10, 40, 50]);
    expect(across('polyline.line')).toEqual([50, 100]);
    expect(trendText()).toContain('If you know when one opened, say so on the Accounts screen.');
    press('net-worth', 'Home');
    expect(tip()).toContain('Includes the one account open then');
  });

  it('a gap in the history files can be said to be quiet, and is asked about once first', () => {
    const note = 'No history file for Old plan covers Mar 15, 2023 to Apr 3, 2023. Import it.';
    const other = 'Example fund is not in this line.';
    const gap = {
      accountId: 7,
      accountName: 'Old plan',
      from: '2023-03-15',
      to: '2023-04-03',
      note,
    };
    const url = '/api/v1/reports/net-worth/worked-history';
    const investments = { ...worked.banks };
    answerAll({
      [url]: ok({ ...worked, investments, investmentNotes: [other, note], gaps: [gap] }),
    });
    fixture.detectChanges();
    const button = (name: string) =>
      [...host().querySelectorAll('button')].filter((b) => b.textContent?.trim() === name);
    expect(button('Nothing happened then')).toHaveLength(1);
    button('Nothing happened then')[0].click();
    fixture.detectChanges();
    expect(trendText()).toContain(
      'Say that nothing happened in Old plan from Mar 15, 2023 to Apr 3, 2023? Only say this if the broker shows it.',
    );
    backend.expectNone('/api/v1/quiet-stretches');

    button('Yes, it was quiet')[0].click();
    const refused = backend.expectOne('/api/v1/quiet-stretches');
    expect(refused.request.body).toEqual({
      accountId: 7,
      from: '2023-03-15',
      to: '2023-04-03',
      note: null,
    });
    refused.flush({ detail: 'Those days were not quiet.' }, { status: 422, statusText: 'No' });
    fixture.detectChanges();
    expect(host().querySelector('app-quiet-gap [role="alert"]')?.textContent).toContain(
      'Those days were not quiet.',
    );

    button('Yes, it was quiet')[0].click();
    backend.expectOne('/api/v1/quiet-stretches').flush({ id: 1 });
    backend.expectOne(url).flush({ ...worked, investments, investmentNotes: [other], gaps: [] });
    fixture.detectChanges();
    expect(trendText()).toContain(other);
    expect(trendText()).not.toContain('No history file');
    expect(button('Nothing happened then')).toHaveLength(0);
  });

  it('with nothing kept apart says nothing of it', () => {
    answerAll({ '/api/v1/reports/net-worth/worked-history': ok(worked) });
    fixture.detectChanges();
    expect(panel('net-worth')?.querySelector('.apart')).toBeNull();
    expect(trendText()).not.toContain('not in this line');
    press('net-worth', 'End');
    expect(tip()).toContain('Net worth, as far as known');
    expect(tip()).not.toContain('in this line');
    expect(host().querySelector('.figures')?.textContent).toContain('What is known');
  });

  it('with an account that is never in it draws all of it lighter, and does not say all are in', () => {
    const known = { ...worked.known, leavesOut: null, neverIn: ['Mortgage'] };
    const note = 'What is known leaves out Mortgage altogether.';
    answerAll({
      '/api/v1/reports/net-worth/worked-history': ok({ ...worked, known, notes: [note] }),
    });
    fixture.detectChanges();

    expect(readLine(panel('net-worth'), 'polyline.lighter')).toHaveLength(5);
    const said = (panel('net-worth')?.textContent ?? '').replace(/\s+/g, ' ');
    expect(said).toContain('Some accounts are left out');
    expect(said).not.toContain('All of its accounts are known');
    expect(said).toContain(note);
    press('net-worth', 'End');
    expect(tip()).toContain('Includes only Checking and Example brokerage');
  });

  /** The same history, with a figure at the end of January and one in September. */
  const long = () => {
    const older = [
      { asOf: '2026-01-31', amount: 500 },
      { asOf: '2026-09-30', amount: 700 },
    ];
    return {
      ...worked,
      banks: { ...worked.banks, points: [...older, ...worked.banks.points] },
      known: { ...worked.known, points: [...older, ...worked.known.points] },
    };
  };
  const choices = () => [
    ...host().querySelectorAll<HTMLButtonElement>('.net-worth mat-button-toggle button'),
  ];
  const chooseRange = (name: string) => {
    choices()
      .find((b) => words(b) === name)!
      .click();
    fixture.detectChanges();
  };

  it('offers how far back to show once there is more than a month, for every graph at once', () => {
    answerAll({ '/api/v1/reports/net-worth/worked-history': ok(worked) });
    fixture.detectChanges();
    expect(host().querySelector('.net-worth mat-button-toggle-group')).toBeNull();

    component['refresh']();
    answerAll({ '/api/v1/reports/net-worth/worked-history': ok(long()) });
    fixture.detectChanges();
    expect(choices().map(words)).toEqual([
      '1 month',
      '3 months',
      '6 months',
      'This year',
      '1 year',
      'All',
    ]);
    expect(line('banks')).toHaveLength(5);

    chooseRange('1 month');
    expect(line('banks')).toHaveLength(3);
    expect(readLine(panel('net-worth'), 'polyline.lighter')).toHaveLength(4);
    expect(host().querySelector('.reaches-past')).toBeNull();
    // Three months back is September 11: the month's end nearest it is where the graph begins.
    chooseRange('3 months');
    expect(line('banks')).toHaveLength(4);
    expect(host().querySelector('.reaches-past')).toBeNull();
    // The table still has all of it.
    expect(host().querySelector('.figures')?.textContent).toContain('Jan 31, 2026');
  });

  it('a range that goes back past the line says so, draws no empty stretch, and is kept', () => {
    answerAll({ '/api/v1/reports/net-worth/worked-history': ok(long()) });
    fixture.detectChanges();
    chooseRange('1 year');
    const said = () => words(host().querySelector('.reaches-past'));
    expect(said()).toBe(
      'That goes back to Dec 11, 2025, and the line begins on Jan 31, 2026. It is drawn from there.',
    );
    expect(readLine(panel('net-worth'), 'polyline.lighter')![0]).toEqual({
      across: 0,
      dollars: 500,
    });
    chooseRange('This year');
    expect(said()).toContain('That goes back to Jan 1, 2026,');
    chooseRange('All');
    expect(host().querySelector('.reaches-past')).toBeNull();
    chooseRange('6 months');

    // Coming back to the screen in the same tab.
    fixture = TestBed.createComponent(DashboardComponent);
    answerAll({ '/api/v1/reports/net-worth/worked-history': ok(long()) });
    fixture.detectChanges();
    expect(words(host().querySelector('.net-worth .mat-button-toggle-checked'))).toBe('6 months');
  });

  it('net worth over time comes before what needs a look and where the money went', () => {
    answerAll({ '/api/v1/reports/net-worth/worked-history': ok(worked) });
    fixture.detectChanges();
    expect([...host().querySelectorAll('h2')].map(words).slice(0, 3)).toEqual([
      'Net worth over time',
      'Needs a look',
      'Where the money went',
    ]);
  });

  it('draws the banks on the same time axis, and says from when each is known and why', () => {
    answerAll({ '/api/v1/reports/net-worth/worked-history': ok(worked) });
    fixture.detectChanges();

    // By date over the ten days they share.
    expect(line('banks')).toEqual([
      { across: 0, dollars: 1000 },
      { across: 10, dollars: 900 },
      { across: 100, dollars: 1500 },
    ]);
    expect(trendText()).toContain(
      'Dec 1, 2026 to Dec 11, 2026, one point a day. Up $500.00 from first to last.',
    );
    expect(trendText()).toContain(
      'Starts on Dec 6, 2026, the first day every account is known. Example brokerage starts last.',
    );
    expect(trendText()).toContain('Down $250.00 from first to last.');
    expect(trendText()).toContain('Each graph has its own dollar scale.');
    expect(trendText()).toContain('Unused savings has nothing on record yet');
    // Pointing at it names the day and the figure, every one of them.
    for (const [key, figure, day] of [
      ['Home', '$1,000.00', 'Dec 1, 2026'],
      ['ArrowRight', '$900.00', 'Dec 2, 2026'],
      ['ArrowRight', '$1,500.00', 'Dec 11, 2026'],
    ]) {
      press('banks', key);
      expect(tip()).toBe(`${figure}Total, ${day}`);
    }
    expect(trendText()).not.toContain('Could not load');
  });

  it('has the same figures in a table, newest first, with a dash where a line is not known', () => {
    answerAll({ '/api/v1/reports/net-worth/worked-history': ok(worked) });
    fixture.detectChanges();

    const rows = [...host().querySelectorAll('.figures tbody tr')].map((r) =>
      [...r.querySelectorAll('td')].map((c) => c.textContent),
    );
    expect(rows).toEqual([
      ['Dec 11, 2026', '$9,000.00', '$9,000.00', '$1,500.00'],
      ['Dec 6, 2026', '$9,250.00', '$9,250.00', '—'],
      ['Dec 5, 2026', '$1,050.00', '—', '—'],
      ['Dec 2, 2026', '$900.00', '—', '$900.00'],
      ['Dec 1, 2026', '$1,000.00', '—', '$1,000.00'],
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
    expect(line('investments')).toEqual([
      { across: 0, dollars: 7000 },
      { across: 100, dollars: 7750 },
    ]);
    expect(line('banks').map((p) => p.across)).toEqual([50, 55, 100]);
    // One line and no second: the browser suite counts them.
    expect(panel('investments')?.querySelectorAll('polyline')).toHaveLength(1);
    const said = panel('investments')?.textContent;
    expect(said).toContain('Investments over time');
    expect(said).toContain('Starts on Nov 21, 2026');
    expect(said).toContain('its trade history on record starts that day.');
    expect(trendText()).not.toContain('still being filled in');
    expect(trendText()).not.toContain('not in this line');

    const row = (i: number) =>
      [...host().querySelectorAll('.figures tr')[i].children].map((c) => c.textContent?.trim());
    expect(row(0)).toEqual([
      'Day',
      'What is known',
      'Net worth',
      'Bank accounts and cards',
      'Investments',
    ]);
    expect(row(1)).toEqual(['Dec 11, 2026', '$9,000.00', '$9,000.00', '$1,500.00', '$7,750.00']);
    expect(row(6)).toEqual(['Nov 21, 2026', '—', '—', '—', '$7,000.00']);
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

    const investments = panel('investments');
    expect(investments?.textContent).toContain(filling);
    expect(investments?.textContent).toContain(leftOut);
    expect(investments?.textContent).toContain('No investment account is known before');
    expect(investments?.querySelector('svg')).toBeNull();
    // Said in that panel and in no other, and there is no column of dashes for it.
    expect(host().querySelector('[data-line="banks"]')?.textContent).not.toContain('filled in');
    expect(host().querySelectorAll('.figures th')).toHaveLength(4);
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

  it('draws a single day as a dot, and says there is no line yet', () => {
    const points = [{ asOf: '2026-12-11', amount: 800 }];
    const span = 'Dec 11, 2026 only, so there is no line yet.';
    const known = {
      ...worked.known,
      startsOn: '2026-12-11',
      span,
      points,
      joined: [{ accountId: 1, name: 'Checking', asOf: '2026-12-11', amount: 800, together: [] }],
      leavesOut: null,
    };
    answerAll({
      '/api/v1/reports/net-worth/worked-history': ok({
        ...worked,
        netWorth: { ...worked.netWorth, span, points },
        known,
      }),
    });
    fixture.detectChanges();

    expect(panel('net-worth')?.querySelector('polyline')).toBeNull();
    expect(panel('net-worth')?.querySelectorAll('circle.dot')).toHaveLength(1);
    expect(panel('banks')?.querySelectorAll('polyline')).toHaveLength(1);
    expect(panel('net-worth')?.textContent).toContain(span);
    press('net-worth', 'End');
    expect(tip()).toContain('$800.00');
    expect(tip()).toContain('Includes the one account');
  });

  const debtOnly = {
    from: '2024-01-10',
    to: '2026-11-30',
    sentence:
      'Before Dec 1, 2026 the only things on record are Example card and Student loan, which are debts. ' +
      'That is not net worth, so the line starts when something you own is first on record.',
    accounts: [
      { accountId: 8, name: 'Example card', asOf: '2024-01-10', amount: -800, together: [] },
      { accountId: 9, name: 'Student loan', asOf: '2025-06-20', amount: -200, together: [] },
    ],
    points: [
      { asOf: '2024-01-10', amount: -800 },
      { asOf: '2025-06-19', amount: -500 },
      { asOf: '2025-06-20', amount: -700 },
      { asOf: '2026-11-30', amount: -600 },
    ],
  };
  const owedFold = () => host().querySelector<HTMLDetailsElement>('details.owed');

  it('days with only a debt on record are not in the line: a sentence says so, and a fold draws what was owed', () => {
    const known = { ...worked.known, debtOnly };
    answerAll({ '/api/v1/reports/net-worth/worked-history': ok({ ...worked, known }) });
    fixture.detectChanges();

    // The line and its axis start where they did without those days.
    const main = panel('net-worth')!.querySelector('app-time-chart');
    expect(readLine(main, 'polyline.lighter')[0]).toEqual({ across: 0, dollars: 1000 });
    expect(words(panel('net-worth')?.querySelector('.debt-only'))).toBe(debtOnly.sentence);

    const fold = owedFold()!;
    expect(fold.open).toBe(false);
    expect(words(fold.querySelector('summary'))).toBe('Show what was owed before then');
    expect(words(fold.querySelector('h3'))).toBe('What was owed');
    expect(readLine(fold).map((p) => p.dollars)).toEqual([-800, -500, -700, -600]);
    expect(words(fold)).toContain('Jan 10, 2024 to Nov 30, 2026. What was owed is below zero.');
    expect(words(fold)).not.toMatch(/net worth/i);
    expect(fold.querySelector('svg')?.getAttribute('aria-label')).not.toMatch(/net worth/i);
    expect(words(fold.querySelector('.mark-name'))).toBe('Student loan counted from here, -$200');
    press('owed', 'Home');
    expect(tip()).toBe('-$800.00Owed, Jan 10, 2024Includes Example card');
    press('owed', 'End');
    expect(tip()).toContain('Includes Example card and Student loan');

    // The figures under the graphs start with the line, and the earlier days are under the fold.
    const days = (table: Element) =>
      [...table.querySelectorAll('tbody tr')].map((r) => words(r.firstElementChild));
    expect(days(host().querySelector('[data-line="net-worth"] > .figures')!).at(-1)).toBe(
      'Dec 1, 2026',
    );
    expect(days(fold)).toEqual(['Nov 30, 2026', 'Jun 20, 2025', 'Jun 19, 2025', 'Jan 10, 2024']);
  });

  it('with something owned from the first day says nothing of days with only a debt', () => {
    answerAll({ '/api/v1/reports/net-worth/worked-history': ok(worked) });
    fixture.detectChanges();
    expect(owedFold()).toBeNull();
    expect(host().querySelector('.debt-only')).toBeNull();
    expect(trendText()).not.toContain('owed before then');
  });

  it('with only debts ever on record draws no line, says why, and offers what was owed', () => {
    const none = { startsOn: null, span: null, points: [] };
    const sentence =
      'The only thing on record is Student loan, which is a debt. That is not net worth, so there ' +
      'is no line until something you own is on record.';
    const known = {
      ...worked.known,
      ...none,
      startReason: 'Nothing you own is counted here yet, so there is no line.',
      joined: [],
      leavesOut: null,
      debtOnly: { ...debtOnly, sentence, accounts: [debtOnly.accounts[1]] },
    };
    const banks = {
      ...none,
      startReason: 'No bank account or card has anything on record yet.',
    };
    const netWorth = {
      ...none,
      startReason: 'Only debts are on record, and that is not net worth.',
    };
    answerAll({
      '/api/v1/reports/net-worth/worked-history': ok({ ...worked, known, banks, netWorth }),
    });
    fixture.detectChanges();

    expect(words(panel('net-worth')?.querySelector('.debt-only'))).toBe(sentence);
    expect(panel('net-worth')?.querySelectorAll('app-time-chart')).toHaveLength(1);
    expect(words(owedFold()!.querySelector('summary'))).toBe('Show what was owed');
    expect(readLine(owedFold())).toHaveLength(4);
    // No empty table of figures under no graph.
    expect(host().querySelector('[data-line="net-worth"] > .figures')).toBeNull();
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

  const spent = (categoryId: number, name: string, amount: number, target: number | null) => ({
    month: firstOfThisMonth(),
    categoryId,
    categoryName: name,
    categoryKind: 'expense',
    ledgerEntityId: 1,
    netAmount: amount,
    targetAmount: target,
    remaining: target === null ? null : target - amount,
    transactionCount: 2,
    targetCadence: null as string | null,
    yearTarget: null as number | null,
    yearSpent: null as number | null,
    yearRemaining: null as number | null,
    yearCarriedIn: null as number | null,
  });

  const yearly = (yearTarget: number, yearSpent: number, yearCarriedIn: number | null = null) => ({
    targetCadence: 'yearly',
    yearTarget,
    yearSpent,
    yearCarriedIn,
    yearRemaining: yearTarget + (yearCarriedIn ?? 0) - yearSpent,
  });
  const watch = () => host().querySelector('app-budget-watch')!;
  const group = (key: string) =>
    [...watch().querySelectorAll(`[data-group="${key}"] li`)].map(words);

  it('against the budget lists what is over or nearly used, by its own period, and counts the rest', () => {
    answerAll({
      '/api/v1/entities': ok([
        ...books,
        { id: 3, name: 'Shop LLC', kind: 'business', active: true },
      ]),
      '/api/v1/reports/spend-vs-target': ok([
        spent(5, 'Groceries', 430, 400),
        { ...spent(12, 'Software', 89, 80), ledgerEntityId: 3 },
        spent(6, 'Phone', 90, 100),
        spent(7, 'Fuel', 89.99, 100),
        // A bill that came to its target exactly is as planned.
        spent(8, 'Rent', 1650, 1650),
        spent(13, 'Haircuts', 0, 45),
        // One big month of a yearly target is not over it. This one's year is.
        { ...spent(4, 'Computers', 1100, null), ...yearly(4800, 1115) },
        { ...spent(9, 'Travel', 0, null), ...yearly(1200, 1240) },
        // 1,000 for the year and 500 carried in: 1,400 of 1,500.
        { ...spent(10, 'Car repair', 0, null), ...yearly(1000, 1400, 500) },
        // No target, books held for someone else, and income are none of it.
        spent(11, 'Pets', 70, null),
        { ...spent(14, 'Swimming', 90, 10), ledgerEntityId: 2 },
        { ...spent(15, 'Paycheck', -3000, 3100), categoryKind: 'income' },
      ]),
    });
    fixture.detectChanges();

    expect(group('over')).toEqual([
      'Travel this year $1,240.00 of $1,200.00',
      'Groceries this month $430.00 of $400.00',
      'Software Shop LLC, this month $89.00 of $80.00',
    ]);
    expect(group('near')).toEqual([
      'Car repair fund, this year $1,400.00 of $1,500.00',
      'Phone this month $90.00 of $100.00',
    ]);
    expect(words(watch().querySelector('.rest'))).toBe(
      '4 other targets are within what was planned. Open the budget',
    );
    expect(watch().querySelector('.rest a')?.getAttribute('href')).toBe('/budget');
    // Said in Needs a look, by the server, and not a second time here.
    expect(words(watch())).not.toMatch(/\$30\.00|over its/);
    for (const absent of ['Haircuts', 'Pets', 'Swimming', 'Paycheck', 'Rent', '$0.00']) {
      expect(words(watch())).not.toContain(absent);
    }
  });

  it('with every target kept says so in one line, and with none says where to set one', () => {
    answerAll({
      '/api/v1/entities': ok(books),
      '/api/v1/reports/spend-vs-target': ok([
        spent(5, 'Groceries', 100, 400),
        spent(6, 'Phone', 20, 100),
      ]),
    });
    fixture.detectChanges();
    expect(watch().querySelector('ul, h4')).toBeNull();
    expect(words(watch())).toContain('All 2 targets are within what was planned.');

    component['refresh']();
    answerAll({
      '/api/v1/entities': ok(books),
      '/api/v1/reports/spend-vs-target': ok([spent(5, 'Groceries', 100, null)]),
    });
    fixture.detectChanges();
    expect(words(watch())).toContain('No spending target is in effect this month.');
    expect(words(watch())).not.toContain('within what was planned');
    // No targets is not $0.00 of $0.00.
    expect(tile('month').querySelector('.plan')).toBeNull();
  });

  it("the month's figure is the donut's, beside the household's monthly targets added up", () => {
    answerAll({
      '/api/v1/entities': ok([
        ...books,
        { id: 3, name: 'Shop LLC', kind: 'business', active: true },
      ]),
      '/api/v1/reports/spending-by-category': ok(
        spending([
          [5, 'Groceries', 430],
          [4, 'Fuel', 40],
          [null, null, 60],
        ]),
      ),
      '/api/v1/reports/spend-vs-target': ok([
        spent(5, 'Groceries', 430, 400),
        spent(4, 'Fuel', 40, 100),
        { ...spent(12, 'Software', 89, 80), ledgerEntityId: 3 },
        { ...spent(9, 'Travel', 10, null), ...yearly(1200, 1240) },
      ]),
    });
    fixture.detectChanges();

    expect(words(tile('month').querySelector('.figure'))).toBe('$530.00');
    expect(words(tile('month').querySelector('.plan'))).toMatch(
      /^\$470\.00 of the household's \$500\.00 in monthly targets\. Day \d+ of \d+\.$/,
    );
    const rows = [...host().querySelectorAll('app-spending-donut tbody tr')].map(words);
    expect(rows).toEqual(['Groceries$430.0081.1%', 'Fuel$40.007.5%', 'Uncategorized$60.0011.3%']);
  });

  it('a category picked in the donut opens its transactions in the month, and so does Uncategorized', () => {
    const go = vi.spyOn(TestBed.inject(Router), 'navigate').mockResolvedValue(true);
    answerAll({
      '/api/v1/reports/spending-by-category': ok(
        spending([
          [5, 'Groceries', 430],
          [null, null, 60],
        ]),
      ),
    });
    fixture.detectChanges();
    const picks = host().querySelectorAll<HTMLButtonElement>('app-spending-donut .pick');
    picks.forEach((pick) => pick.click());
    const [year, month] = firstOfThisMonth().split('-').map(Number);
    const from = firstOfThisMonth();
    const to = `${from.slice(0, 8)}${new Date(year, month, 0).getDate()}`;
    expect(go.mock.calls).toEqual([
      [['/transactions'], { queryParams: { categoryId: 5, from, to } }],
      [['/transactions'], { queryParams: { uncategorized: true, from, to } }],
    ]);
  });

  const showPeriod = (name: string) => {
    host().querySelector<HTMLElement>('.period .mat-mdc-select-trigger')!.click();
    fixture.detectChanges();
    const options = [...document.querySelectorAll<HTMLElement>('mat-option')];
    options.find((o) => words(o) === name)!.click();
    fixture.detectChanges();
  };
  const spendingAsked = () =>
    backend.expectOne((r) => r.url.startsWith('/api/v1/reports/spending-by-category'));

  it('where the money went can cover another period, and the headline stays this month', async () => {
    const go = vi.spyOn(TestBed.inject(Router), 'navigate').mockResolvedValue(true);
    answerAll({
      '/api/v1/reports/spending-by-category': ok(spending([[5, 'Groceries', 430]])),
    });
    fixture.detectChanges();
    const card = () => words(host().querySelector('.this-month'));
    const notBeside = 'Targets are held against the month under way';
    // The select shows its choice a moment after it is drawn.
    await fixture.whenStable();
    fixture.detectChanges();
    expect(card()).toContain('This month so far');
    expect(card()).toContain('No spending target is in effect this month.');
    expect(card()).not.toContain(notBeside);

    const lastYear = new Date().getFullYear() - 1;
    showPeriod('Last year');
    const asked = spendingAsked();
    expect(asked.request.urlWithParams).toContain(`from=${lastYear}-01-01`);
    expect(asked.request.urlWithParams).toContain(`to=${lastYear}-12-31`);
    // Not this month's figures under last year's name while it loads.
    expect(card()).not.toContain('$430.00');
    asked.flush(spending([[4, 'Fuel', 900]]));
    fixture.detectChanges();
    expect(card()).toContain(`${lastYear}. Pick a category to see its transactions.`);
    expect(card()).toContain('Fuel$900.00');
    expect(card()).toContain(notBeside);
    expect(host().querySelector('.this-month .no-budget a')?.getAttribute('href')).toBe('/budget');
    expect(host().querySelector('app-budget-watch')).toBeNull();
    expect(words(tile('month').querySelector('dt'))).toContain('so far');
    expect(words(tile('month').querySelector('.figure'))).toBe('$430.00');
    host().querySelector<HTMLButtonElement>('app-spending-donut tbody .pick')!.click();
    expect(go.mock.calls[0][1]?.queryParams).toEqual({
      categoryId: 4,
      from: `${lastYear}-01-01`,
      to: `${lastYear}-12-31`,
    });

    // Back to this month: nothing is asked again, and the budget is beside it.
    showPeriod('This month so far');
    expect(card()).toContain('Groceries$430.00');
    expect(card()).not.toContain(notBeside);
  });

  it('a period with nothing says so in words, a failed one does not, and the choice is kept', () => {
    answerAll();
    const lastYear = new Date().getFullYear() - 1;
    const card = () => words(host().querySelector('.this-month'));
    const nothing = `No spending is on record for ${lastYear}.`;
    showPeriod('Last year');
    spendingAsked().flush(spending([]));
    fixture.detectChanges();
    expect(card()).toContain(nothing);
    expect(card()).not.toContain('Nothing has been spent this month yet.');

    // Coming back to the screen in the same tab.
    fixture = TestBed.createComponent(DashboardComponent);
    fixture.detectChanges();
    const both = backend.match((r) => r.url.startsWith('/api/v1/reports/spending-by-category'));
    expect(both).toHaveLength(2);
    // The rest of the screen is not what this is about.
    backend.match(() => true);
    both[0].flush(spending([[5, 'Groceries', 430]]));
    both[1].flush(null, { status: 500, statusText: 'Error' });
    fixture.detectChanges();
    expect(card()).toContain('Could not load where the money went.');
    expect(card()).not.toContain(nothing);
    expect(words(tile('month').querySelector('.figure'))).toBe('$430.00');
  });

  it('spending that failed, is still loading, and is nothing are three different things', () => {
    fixture.detectChanges();
    const card = () => words(host().querySelector('.this-month'));
    const nothing = 'Nothing has been spent this month yet.';
    expect(card()).not.toContain(nothing);
    expect(card()).not.toContain('Could not load');
    expect(words(tile('month').querySelector('.figure'))).toBe('—');

    answerAll({ '/api/v1/reports/spending-by-category': failed() });
    fixture.detectChanges();
    expect(card()).toContain('Could not load where the money went.');
    expect(card()).not.toContain(nothing);
    expect(words(tile('month'))).toContain('—This did not load.');
    expect(words(tile('month'))).not.toContain('$0.00');
    // Its own failure, and nobody else's.
    expect(card()).toContain('No spending target is in effect this month.');

    component['refresh']();
    answerAll({ '/api/v1/reports/spend-vs-target': failed() });
    fixture.detectChanges();
    expect(card()).toContain(nothing);
    expect(words(watch())).toContain('Could not load the budget.');
    expect(words(watch())).not.toContain('No spending target');
    expect(words(tile('month').querySelector('.figure'))).toBe('$0.00');
  });

  it('counts what needs a look, is amber only for more than low, and a failure is no count', () => {
    const item = (severity: string, n: number) => ({
      kind: 'stale',
      severity,
      text: `Example ${n}`,
      link: '/import',
      key: `stale:${n}`,
    });
    answerAll({
      '/api/v1/digest/preview': ok([item('high', 1), item('low', 2), item('low', 3)]),
    });
    fixture.detectChanges();
    expect(words(tile('looks'))).toBe('Needs a look31 high, 2 low');
    expect(tile('looks').classList).toContain('warn');

    component['refresh']();
    answerAll({ '/api/v1/digest/preview': ok([item('low', 2)]) });
    fixture.detectChanges();
    expect(words(tile('looks'))).toBe('Needs a look11 low');
    expect(tile('looks').classList).not.toContain('warn');

    component['refresh']();
    answerAll({ '/api/v1/digest/preview': ok([]) });
    fixture.detectChanges();
    expect(words(tile('looks'))).toBe('Needs a lookNothing');

    component['refresh']();
    answerAll({ '/api/v1/digest/preview': failed() });
    fixture.detectChanges();
    expect(words(tile('looks'))).toContain('—This did not load.');
    expect(words(tile('looks'))).not.toContain('Nothing');
  });

  it('what is folded opens for a failure, and Go on a statement unfolds the statements', () => {
    const fold = (name: string) => host().querySelector<HTMLDetailsElement>(`.${name} details`)!;
    const row = {
      statementId: 1,
      accountId: 7,
      periodStart: '2026-08-01',
      periodEnd: '2026-08-31',
      difference: 10,
      baseline: 'opening_balance',
    };
    const account = {
      id: 7,
      name: 'Everyday checking',
      accountType: 'checking',
      active: true,
      balance: 5,
    };
    answerAll({
      '/api/v1/accounts': ok([account]),
      '/api/v1/reports/reconciliation': ok([row]),
      '/api/v1/digest/preview': ok([
        {
          kind: 'reconciliation',
          severity: 'high',
          text: 'Everyday checking disagrees',
          link: '/dashboard',
          key: 'reconciliation:1',
        },
      ]),
    });
    fixture.detectChanges();
    expect(fold('accounts').open).toBe(false);
    expect(words(fold('accounts').querySelector('summary'))).toBe(
      'Accounts 1, with what each one holds',
    );
    expect(fold('statements').open).toBe(false);
    host()
      .querySelector<HTMLButtonElement>('[aria-label="Go to the statements on this screen"]')!
      .click();
    fixture.detectChanges();
    expect(fold('statements').open).toBe(true);

    component['refresh']();
    answerAll({ '/api/v1/accounts': failed(), '/api/v1/reports/reconciliation': failed() });
    fixture.detectChanges();
    expect(fold('accounts').open).toBe(true);
    expect(words(fold('accounts'))).toContain('Could not load accounts.');
    expect(words(fold('statements'))).toContain('Could not check statements.');
  });

  it('three or more notes fold under how many there are, and fewer are read where they stand', () => {
    const notes = ['One is left out.', 'Two has no price.', 'Three is waiting.'];
    const url = '/api/v1/reports/net-worth/worked-history';
    answerAll({ [url]: ok({ ...invested, investmentNotes: notes, fillingIn: 'Prices to come.' }) });
    fixture.detectChanges();
    const fold = panel('investments')!.querySelector<HTMLDetailsElement>('details.notes')!;
    expect(fold.open).toBe(false);
    expect(words(fold.querySelector('summary'))).toBe('3 notes about this line');
    for (const note of notes) expect(words(fold)).toContain(note);
    expect(words(fold)).not.toContain('Prices to come.');
    expect(words(panel('investments'))).toContain('Prices to come.');
    expect(words(host().querySelector('details.parts > summary'))).toBe(
      'Bank accounts and cards, and investments, each by itself',
    );

    component['refresh']();
    answerAll({ [url]: ok({ ...invested, investmentNotes: notes.slice(1) }) });
    fixture.detectChanges();
    expect(host().querySelector('details.notes')).toBeNull();
    expect(words(panel('investments'))).toContain('Three is waiting.');
  });
});
