import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { ActivatedRoute, convertToParamMap, provideRouter } from '@angular/router';
import { BehaviorSubject } from 'rxjs';
import { today } from '../../core/money';
import { readLine } from '../../shared/read-chart.testing';
import { AccountComponent } from './account';

/** One account, read from the DOM: a failure is a sentence, and so is an account that is not there. */
describe('AccountComponent', () => {
  let backend: HttpTestingController;
  let fixture: ReturnType<typeof TestBed.createComponent<AccountComponent>>;
  let params: BehaviorSubject<ReturnType<typeof convertToParamMap>>;

  const root = () => fixture.nativeElement as HTMLElement;
  const textOf = (selector: string) =>
    (root().querySelector(selector)?.textContent ?? '').replace(/\s+/g, ' ').trim();
  const text = () => (root().textContent ?? '').replace(/\s+/g, ' ');

  const checking = {
    id: 7,
    name: 'Everyday checking',
    accountType: 'checking',
    ledgerEntityId: 1,
    currency: 'USD',
    active: true,
    balance: 949.5,
    transactionCount: 40,
    lastActivity: '2026-12-20',
    mask: '1234',
    balanceSource: 'checkpoint',
    balanceAsOf: '2026-12-10',
    costBasis: null,
    owner: 'Sam',
    securedByAccountId: null,
    openedOn: null as string | null,
    formerMasks: [],
  };
  const history = {
    basis: 'It was $1,200.00 at the end of Dec 10, 2026, from a statement.',
    checkpoints: [
      { id: 2, asOf: '2026-12-10', balance: 1200, source: 'import', filename: 'december.csv' },
      { id: 1, asOf: '2026-11-10', balance: 800, source: 'manual', filename: null },
    ],
    files: [
      {
        importId: 5,
        filename: 'december.csv',
        at: '2026-12-11T18:00:00Z',
        transactions: 12,
        holdings: 0,
      },
      {
        importId: 4,
        filename: 'again.csv',
        at: '2026-12-01T18:00:00Z',
        transactions: 0,
        holdings: 0,
      },
    ],
    months: [
      { month: '2026-12-01', moneyIn: 100, moneyOut: 350.5, complete: false },
      { month: '2026-11-01', moneyIn: 2000, moneyOut: 450.25, complete: true },
    ],
    insideCount: 0,
  };
  const transactions = {
    content: [
      { id: 1, transactionDate: '2026-12-20', description: 'Tires', signedAmount: -350.5 },
      {
        id: 2,
        transactionDate: '2025-10-02',
        description: 'Card payment',
        signedAmount: -60,
        transfer: true,
      },
    ],
    totalElements: 40,
    totalPages: 20,
    number: 0,
    size: 25,
  };

  function open(id = '7') {
    params = new BehaviorSubject(convertToParamMap({ id }));
    TestBed.configureTestingModule({
      providers: [
        provideZonelessChangeDetection(),
        provideHttpClient(),
        provideHttpClientTesting(),
        provideRouter([]),
        { provide: ActivatedRoute, useValue: { paramMap: params } },
      ],
    });
    fixture = TestBed.createComponent(AccountComponent);
    backend = TestBed.inject(HttpTestingController);
    backend
      .expectOne('/api/v1/entities')
      .flush([{ id: 1, name: 'Household', kind: 'personal', active: true }]);
  }
  const error = { status: 500, statusText: 'Error' };
  const recentRequest = () => backend.expectOne((r) => r.url === '/api/v1/transactions');

  const spendingRequest = () =>
    backend.expectOne((r) => r.url === '/api/v1/reports/spending-by-category');

  afterEach(() => {
    // Asked for with every account; what it draws is read in the tests that are about it.
    backend.match((r) => r.url === '/api/v1/reports/spending-by-category');
    backend.match((r) => r.url.endsWith('/worked-history'));
    backend.match((r) => r.url === '/api/v1/quiet-stretches');
    backend.match((r) => r.url === '/api/v1/security-names');
    backend.verify();
  });

  it('shows the balance and why, the months, the balances and files on record, and recent rows', () => {
    open();
    backend.expectOne('/api/v1/accounts/7').flush(checking);
    backend.expectOne('/api/v1/accounts/7/history').flush(history);
    const recent = recentRequest();
    expect(recent.request.params.get('accountId')).toBe('7');
    expect(recent.request.params.get('size')).toBe('25');
    recent.flush(transactions);
    fixture.detectChanges();

    expect(textOf('h1')).toBe('Everyday checking');
    for (const fact of ['Checking', 'ending 1234', 'Sam', 'Books: Household']) {
      expect(textOf('.facts')).toContain(fact);
    }
    expect(textOf('.balance')).toContain('$949.50');
    expect(textOf('.balance')).toContain('It was $1,200.00 at the end of Dec 10, 2026');
    expect(textOf('.balance')).toContain('Last brought in Dec 11, 2026, from december.csv.');

    // The month under way, as the months below have it, and every record folded.
    expect(textOf('.strip .in')).toBe('Came in, December 2026 so far$100.00Transfers included.');
    expect(textOf('.strip .out')).toBe('Went out, December 2026 so far$350.50Transfers included.');
    expect(root().querySelectorAll('.fold-card details[open]')).toHaveLength(0);
    expect(root().querySelector('.balance.owed')).toBeNull();

    const months = [...root().querySelectorAll('.months tr.mat-mdc-row')];
    expect(
      months.map((m) =>
        [...m.children].map((c) => c.textContent?.replace(/\s+/g, ' ').trim()).join(' '),
      ),
    ).toEqual(['December 2026 so far $100.00 $350.50', 'November 2026 $2,000.00 $450.25']);
    // Only the month under way is drawn fainter.
    expect(months.map((m) => m.classList.contains('partial'))).toEqual([true, false]);

    expect(textOf('.checkpoints')).toContain('Dec 10, 2026 december.csv $1,200.00');
    expect(textOf('.checkpoints')).toContain('Nov 10, 2026 typed in $800.00');
    expect(textOf('.files')).toContain('12 transactions');
    expect(textOf('.files')).toContain('nothing new');
    expect(textOf('.recent')).toContain('Tires');
    expect(textOf('.recent')).toContain('Card payment · transfer');
    expect(textOf('.recent')).toContain('The newest 2 of 40.');

    expect(root().querySelector('.recent .rest')).toBeNull();

    // To the ledger, for this account, back to the oldest thing shown here.
    const link = root().querySelector('.more a')?.getAttribute('href');
    expect(link).toBe(`/transactions?accountId=7&from=2025-10-02&to=${today()}`);

    expect(root().querySelector('.holdings')).toBeNull();
    expect(text()).not.toContain('inside the account');
    expect(root().querySelector('[role="alert"]')).toBeNull();
  });

  it('an investment account shows what it holds and what it does not count', () => {
    open('9');
    backend.expectOne('/api/v1/accounts/9').flush({
      ...checking,
      id: 9,
      name: 'Example brokerage',
      accountType: 'brokerage',
      balanceSource: 'holdings',
    });
    backend
      .expectOne('/api/v1/accounts/9/history')
      .flush({ ...history, checkpoints: [], insideCount: 3 });
    recentRequest().flush({ ...transactions, content: [], totalElements: 0 });
    backend.expectOne('/api/v1/holdings/account/9').flush([
      {
        id: 1,
        accountId: 9,
        symbol: 'FUNDA',
        name: 'Example fund',
        cash: false,
        securityType: 'etf',
        asOf: '2026-12-05',
        quantity: 10,
        lastPrice: 95,
        marketValue: 950,
        costBasis: 900,
        totalGainLoss: 50,
      },
    ]);
    fixture.detectChanges();

    // What it holds comes first, then the line, then the rows.
    const order = [...root().querySelectorAll('.holdings, .over-time, .recent')];
    expect(order.map((c) => c.classList[c.classList.length - 1])).toHaveLength(3);
    expect(order[0].classList.contains('holdings')).toBe(true);
    expect(textOf('.cost')).toContain('Not known: not every holding has what it cost.');
    expect(root().querySelector('.strip .in, .strip .out')).toBeNull();
    expect(textOf('.holdings')).toContain('As of Dec 5, 2026');
    expect(textOf('.holdings')).toContain('FUNDA');
    expect(textOf('.holdings app-category-bars li')).toBe('FUNDA · 100.0% $950.00');
    expect(textOf('.holdings')).toContain('$950.00');
    expect(textOf('.months')).toContain(
      '3 purchases, sales and other moves inside the account are not counted',
    );
    expect(textOf('.recent')).toContain('No transactions are on record for this account.');
    // Its balance is its holdings, so nobody is sent to type one in.
    expect(textOf('.checkpoints')).toContain('None, and none needed.');
    expect(textOf('.checkpoints')).not.toContain('set it yourself');
  });

  it('an account that does not exist is a sentence with a way back, and asks for nothing more', () => {
    open('404');
    backend.expectOne('/api/v1/accounts/404').flush(null, { status: 404, statusText: 'Not Found' });
    fixture.detectChanges();

    expect(text()).toContain('There is no account at this address.');
    expect(root().querySelector('p a[href="/accounts"]')).not.toBeNull();
    expect(text()).not.toContain('Could not load');
    expect(text()).not.toContain('Balance');
  });

  it('an address that is not a number is the same sentence, without asking', () => {
    open('nonsense');
    fixture.detectChanges();
    expect(text()).toContain('There is no account at this address.');
  });

  it('a failed request is a failure, never a missing account', () => {
    open();
    backend.expectOne('/api/v1/accounts/7').flush(null, error);
    fixture.detectChanges();

    expect(textOf('[role="alert"]')).toBe(
      'Could not load this account. Reload the page to try again.',
    );
    expect(text()).not.toContain('There is no account');
  });

  it('a list that could not be loaded says so and leaves the balance standing', () => {
    open();
    backend.expectOne('/api/v1/accounts/7').flush(checking);
    backend.expectOne('/api/v1/accounts/7/history').flush(null, error);
    recentRequest().flush(null, error);
    fixture.detectChanges();

    expect(text()).toContain('$949.50');
    expect(text()).toContain('Could not load what is on record for this account.');
    expect(textOf('.recent')).toContain('Could not load transactions.');
    expect(text()).not.toContain('No transactions are on record');
    expect(text()).not.toContain('None yet');
    expect(text()).not.toContain('No file has been brought in');
  });

  it('going to another account drops the last one’s figures at once', () => {
    open();
    backend.expectOne('/api/v1/accounts/7').flush(checking);
    backend.expectOne('/api/v1/accounts/7/history').flush(history);
    recentRequest().flush(transactions);
    fixture.detectChanges();
    expect(text()).toContain('$949.50');

    params.next(convertToParamMap({ id: '8' }));
    fixture.detectChanges();
    expect(text()).not.toContain('$949.50');
    expect(text()).not.toContain('december.csv');
    backend.expectOne('/api/v1/accounts/8').flush(null, { status: 404, statusText: 'Not Found' });
  });

  const spent = {
    from: '2026-01-01',
    to: '2026-12-25',
    accountId: 7,
    total: 100,
    charted: 100,
    heldForOthers: 0,
    categories: [{ categoryId: 3, name: 'Groceries', amount: 100, count: 2, position: 1 }],
  };

  it('shows where this account’s money went, over a year and then in a month', () => {
    open();
    backend.expectOne('/api/v1/accounts/7').flush(checking);
    backend.expectOne('/api/v1/accounts/7/history').flush(history);
    recentRequest().flush(transactions);
    const year = spendingRequest();
    expect(year.request.params.get('accountId')).toBe('7');
    expect(year.request.params.get('to')).toBe(today());
    expect(year.request.params.get('from')).toMatch(/-01$/);
    year.flush(spent);
    fixture.detectChanges();
    expect(textOf('.spending')).toContain('Where it went');
    expect(textOf('.spending')).toContain('Groceries$100.00100.0%');

    (fixture.componentInstance as unknown as Record<string, any>)['pickSpending']('2026-11-01');
    const month = spendingRequest();
    expect(month.request.params.get('from')).toBe('2026-11-01');
    expect(month.request.params.get('to')).toBe('2026-11-30');
    month.flush({ ...spent, total: 0, charted: 0, categories: [] });
    fixture.detectChanges();
    expect(textOf('.spending')).toContain('Nothing was spent from this account in that time.');
    expect(textOf('.spending')).not.toContain('Groceries');
  });

  it('spending that could not be loaded is a failure, and an investment account with none has no card', () => {
    open('9');
    backend
      .expectOne('/api/v1/accounts/9')
      .flush({ ...checking, id: 9, accountType: 'brokerage', balanceSource: 'holdings' });
    backend.expectOne('/api/v1/accounts/9/history').flush(history);
    recentRequest().flush(transactions);
    backend.expectOne('/api/v1/holdings/account/9').flush([]);
    spendingRequest().flush({ ...spent, categories: [], total: 0, charted: 0 });
    fixture.detectChanges();
    expect(root().querySelector('.spending')).toBeNull();

    params.next(convertToParamMap({ id: '7' }));
    backend.expectOne('/api/v1/accounts/7').flush(checking);
    backend.expectOne('/api/v1/accounts/7/history').flush(history);
    recentRequest().flush(transactions);
    spendingRequest().flush(null, error);
    fixture.detectChanges();
    expect(textOf('.spending [role="alert"]')).toContain('Could not load spending by category.');
    expect(textOf('.spending')).not.toContain('Nothing was spent');
  });

  const line = {
    startsOn: '2026-11-10',
    startReason: 'Starts on Nov 10, 2026, the first day this account is known.',
    span: 'Nov 10, 2026 to Dec 20, 2026. Up $149.50 from first to last.',
    points: [
      { asOf: '2026-11-10', amount: 800 },
      { asOf: '2026-12-20', amount: 949.5 },
    ],
  };
  const load = () => {
    open();
    backend.expectOne('/api/v1/accounts/7').flush(checking);
    backend.expectOne('/api/v1/accounts/7/history').flush(history);
    recentRequest().flush(transactions);
  };
  const workedRequest = () => backend.expectOne('/api/v1/accounts/7/worked-history');

  it('draws the balance over time and says from when it is known', () => {
    load();
    fixture.detectChanges();
    expect(textOf('.over-time')).toBe('Balance over time');
    expect(root().querySelector('.over-time mat-progress-bar')).not.toBeNull();

    workedRequest().flush(line);
    fixture.detectChanges();
    expect(readLine(root().querySelector('.over-time')).map((p) => p.across)).toEqual([0, 100]);
    expect(textOf('.over-time')).toContain(line.span);
    expect(textOf('.over-time')).toContain(line.startReason);
    // It has rows, so it is not a stated value.
    expect(textOf('.over-time')).not.toContain('holds until the next one');
    expect(textOf('.over-time tbody')).toBe('Dec 20, 2026$949.50Nov 10, 2026$800.00');
  });

  it('a stated value holds until the next one, from the day it was stated', () => {
    open();
    backend
      .expectOne('/api/v1/accounts/7')
      .flush({ ...checking, name: 'Test house', accountType: 'property' });
    backend.expectOne('/api/v1/accounts/7/history').flush({
      ...history,
      months: [],
      files: [],
      checkpoints: [
        { id: 2, asOf: '2026-02-20', balance: 300, source: 'manual', filename: null },
        { id: 1, asOf: '2026-01-01', balance: 200, source: 'manual', filename: null },
      ],
    });
    recentRequest().flush({ ...transactions, content: [], totalElements: 0 });
    // The server's points are month ends here, and none of them is the day the value was stated.
    workedRequest().flush({
      ...line,
      points: [
        { asOf: '2026-01-01', amount: 200 },
        { asOf: '2026-01-31', amount: 200 },
        { asOf: '2026-04-11', amount: 300 },
      ],
    });
    fixture.detectChanges();
    // Jan 31 is day 30 of 100 and Feb 20 is day 50: straight up there, and never a slope.
    expect(readLine(root().querySelector('.over-time'))).toEqual([
      { across: 0, dollars: 200 },
      { across: 30, dollars: 200 },
      { across: 30, dollars: 200 },
      { across: 50, dollars: 200 },
      { across: 50, dollars: 300 },
      { across: 100, dollars: 300 },
      { across: 100, dollars: 300 },
    ]);
    expect(textOf('.over-time')).toContain('Each value that was stated holds until the next one.');
  });

  it('the month chart ends with the last month something moved in, and says so', () => {
    const month = (iso: string, moneyIn: number, moneyOut: number) => ({
      month: iso,
      moneyIn,
      moneyOut,
      complete: iso !== '2026-12-01',
    });
    const opened = (months: object[]) => {
      open();
      backend.expectOne('/api/v1/accounts/7').flush(checking);
      backend.expectOne('/api/v1/accounts/7/history').flush({ ...history, months });
      recentRequest().flush(transactions);
      fixture.detectChanges();
      return root().querySelectorAll('.months app-column-chart rect.hit').length;
    };
    const still = [month('2026-12-01', 0, 0), month('2026-11-01', 0, 0)];
    expect(opened([...still, month('2026-10-01', 5, 0), month('2026-09-01', 0, 7)])).toBe(2);
    expect(textOf('.months')).toContain(
      'Nothing has gone through it since October 2026, so the drawing ends there.',
    );
    // The table still has every month.
    expect(root().querySelectorAll('.months tr.mat-mdc-row')).toHaveLength(4);

    TestBed.resetTestingModule();
    expect(opened(still)).toBe(0);
    expect(textOf('.months')).toContain('Nothing came in or went out in any of these months.');

    TestBed.resetTestingModule();
    expect(opened([month('2026-12-01', 1, 0), month('2026-11-01', 0, 0)])).toBe(2);
    expect(textOf('.months')).not.toContain('the drawing ends there');
    expect(textOf('.months')).not.toContain('Nothing came in or went out');
  });

  it('a balance over time that failed is a failure, and one with nothing on record is not', () => {
    load();
    workedRequest().flush(null, error);
    fixture.detectChanges();
    expect(textOf('.over-time [role="alert"]')).toBe(
      'Could not load what this account was worth over time. Reload the page to try again.',
    );
    expect(textOf('.over-time')).not.toContain('Nothing is on record');
    expect(root().querySelector('.over-time svg')).toBeNull();

    TestBed.resetTestingModule();
    load();
    workedRequest().flush({
      startsOn: null,
      startReason: 'Nothing is on record for this account yet.',
      span: null,
      points: [],
    });
    fixture.detectChanges();
    expect(textOf('.over-time')).toContain('Nothing is on record for this account yet.');
    expect(root().querySelector('.over-time svg, .over-time [role="alert"]')).toBeNull();
  });

  it('says when it opened, and lists the stretches said to be quiet with a way back', () => {
    open();
    backend.expectOne('/api/v1/accounts/7').flush({ ...checking, openedOn: '2023-05-01' });
    backend.expectOne('/api/v1/accounts/7/history').flush(history);
    recentRequest().flush(transactions);
    workedRequest().flush(line);
    const asked = () =>
      backend.expectOne((r) => r.method === 'GET' && r.url === '/api/v1/quiet-stretches');
    const first = asked();
    expect(first.request.params.get('accountId')).toBe('7');
    first.flush([
      {
        id: 4,
        accountId: 7,
        accountName: 'Everyday checking',
        from: '2023-03-15',
        to: '2023-04-03',
        note: 'the search shows nothing',
        saidBy: 'person',
        saidAt: '2026-12-28T18:00:00Z',
      },
    ]);
    fixture.detectChanges();
    expect(textOf('.facts')).toContain('opened May 1, 2023');
    expect(text()).toContain('Stretches you said were quiet');
    expect(text()).toContain('Mar 15, 2023 to Apr 3, 2023');
    expect(text()).toMatch(/Said by you on Dec 28, 2026.*: the search shows nothing/);

    root().querySelector<HTMLButtonElement>('app-quiet-stretches button')!.click();
    backend.expectOne({ method: 'DELETE', url: '/api/v1/quiet-stretches/4' }).flush(null);
    asked().flush([]);
    fixture.detectChanges();
    expect(text()).not.toContain('Stretches you said were quiet');
  });

  it('stretches that could not be loaded are a failure and not an empty list', () => {
    load();
    workedRequest().flush(line);
    backend.expectOne((r) => r.url === '/api/v1/quiet-stretches').flush(null, error);
    fixture.detectChanges();
    // Open, because nobody unfolds a part to find that it failed.
    expect(root().querySelector<HTMLDetailsElement>('.quiet details')?.open).toBe(true);
    expect(textOf('.quiet [role="alert"]')).toContain(
      'Could not load the stretches you said were quiet.',
    );
  });

  it('puts holdings past the eighth in one bar, and the same symbol in one', () => {
    open('9');
    backend
      .expectOne('/api/v1/accounts/9')
      .flush({ ...checking, id: 9, accountType: 'brokerage', balanceSource: 'holdings' });
    backend.expectOne('/api/v1/accounts/9/history').flush(history);
    recentRequest().flush(transactions);
    // 100 twice, then 90, 80 ... 10, and 5: 100 + 100 + 450 + 5 = 655.
    const held = [100, 100, 90, 80, 70, 60, 50, 40, 30, 20, 10, 5].map((marketValue, i) => ({
      id: i,
      accountId: 9,
      symbol: i < 2 ? 'ZZTWICE' : `ZZ${i}`,
      name: null,
      cash: i === 11,
      securityType: 'etf',
      asOf: '2026-12-05',
      quantity: 1,
      lastPrice: marketValue,
      marketValue,
      costBasis: null,
      totalGainLoss: null,
    }));
    backend.expectOne('/api/v1/holdings/account/9').flush(held);
    fixture.detectChanges();
    const bars = [...root().querySelectorAll('.holdings app-category-bars li')].map((b) =>
      b.textContent?.replace(/\s+/g, ' ').trim(),
    );
    expect(bars).toHaveLength(9);
    expect(bars[0]).toBe('ZZTWICE · 30.5% $200.00');
    // 20 + 10 + 5.
    expect(bars[8]).toBe('Other, 3 holdings · 5.3% $35.00');
  });

  it('shows a dozen of the recent rows, and the rest when asked', () => {
    open();
    backend.expectOne('/api/v1/accounts/7').flush(checking);
    backend.expectOne('/api/v1/accounts/7/history').flush(history);
    const row = (n: number) => ({ ...transactions.content[0], id: n, description: `Row ${n}` });
    recentRequest().flush({
      ...transactions,
      content: Array.from({ length: 25 }, (_, i) => row(i + 1)),
    });
    fixture.detectChanges();
    const rows = () => root().querySelectorAll('.recent tr.mat-mdc-row').length;
    expect(rows()).toBe(12);
    expect(textOf('.recent')).toContain('The newest 12 of 40.');
    const more = root().querySelector<HTMLButtonElement>('.recent .rest')!;
    expect(more.textContent?.trim()).toBe('Show 13 more');
    more.click();
    fixture.detectChanges();
    expect(rows()).toBe(25);
    expect(textOf('.recent')).toContain('The newest 25 of 40.');
    expect(root().querySelector('.recent .rest')).toBeNull();
  });

  it('a category picked in the picture lists only its rows, and there is a way back', () => {
    load();
    spendingRequest().flush(spent);
    fixture.detectChanges();
    expect(root().querySelector('.only')).toBeNull();

    root().querySelector<HTMLButtonElement>('.spending button.pick')!.click();
    const only = recentRequest();
    expect(only.request.params.get('categoryId')).toBe('3');
    expect(only.request.params.get('accountId')).toBe('7');
    expect(only.request.params.get('from')).toMatch(/-01$/);
    only.flush({ ...transactions, content: [transactions.content[0]], totalElements: 1 });
    fixture.detectChanges();
    expect(textOf('.only')).toContain('Only Groceries');
    expect(textOf('.recent')).not.toContain('Card payment');
    expect(root().querySelector('.more a')?.getAttribute('href')).toContain('categoryId=3');

    root().querySelector<HTMLButtonElement>('.only button')!.click();
    const all = recentRequest();
    expect(all.request.params.has('categoryId')).toBe(false);
    all.flush(transactions);
    fixture.detectChanges();
    expect(root().querySelector('.only')).toBeNull();
    expect(textOf('.recent')).toContain('Card payment');
  });

  it('money out and money owed are in no colour of failure', () => {
    open();
    backend
      .expectOne('/api/v1/accounts/7')
      .flush({ ...checking, accountType: 'credit_card', balance: -250 });
    backend.expectOne('/api/v1/accounts/7/history').flush(history);
    recentRequest().flush(transactions);
    fixture.detectChanges();
    expect(root().querySelector('.balance.owed .figure')?.textContent).toBe('-$250.00');
    expect(textOf('.recent')).toContain('-$350.50');
    expect(root().querySelector('.amount--negative, .state-error-inline')).toBeNull();
  });

  it('lists the earlier numbers it had, only when it had one', () => {
    load();
    fixture.detectChanges();
    expect(root().querySelector('.earlier')).toBeNull();

    TestBed.resetTestingModule();
    open();
    backend.expectOne('/api/v1/accounts/7').flush({
      ...checking,
      formerMasks: [
        {
          mask: '5678',
          note: 'replaced as lost',
          saidBy: 'person',
          saidAt: '2026-12-28T18:00:00Z',
        },
      ],
    });
    backend.expectOne('/api/v1/accounts/7/history').flush(history);
    recentRequest().flush(transactions);
    fixture.detectChanges();
    expect(textOf('.earlier')).toContain('••••5678 replaced as lost');
    expect(textOf('.earlier')).toContain('Said by you on Dec 28, 2026');
  });

  describe('what its history calls things', () => {
    const invests = () => {
      open('9');
      backend
        .expectOne('/api/v1/accounts/9')
        .flush({ ...checking, id: 9, accountType: 'retirement', balanceSource: 'holdings' });
      backend.expectOne('/api/v1/accounts/9/history').flush(history);
      recentRequest().flush(transactions);
      backend.expectOne('/api/v1/holdings/account/9').flush([]);
      return backend.expectOne('/api/v1/security-names');
    };
    const match = {
      id: 1,
      accountId: 9,
      kind: 'name',
      called: 'Example Growth Fund',
      symbol: 'ZZFUND',
      status: 'waiting',
      evidence: 'Its prices are not in yet.',
      saidBy: 'person',
      saidAt: '2026-12-28T18:00:00Z',
    };

    it('says each match, whether it is used and why, and what nobody has said', () => {
      invests().flush({
        matches: [match, { ...match, id: 2, accountId: 8, called: 'Another account’s' }],
        unmatched: [
          { accountId: 9, name: 'Example Bond Fund', cusip: null, rows: 3 },
          { accountId: 8, name: 'Not this one', cusip: null, rows: 1 },
        ],
      });
      fixture.detectChanges();
      expect(textOf('.names')).toContain('1 not matched');
      expect(textOf('.names')).toContain('Example Growth Fund is ZZFUND: waiting, so not used');
      expect(textOf('.names')).toContain('Its prices are not in yet. Said by you on Dec 28, 2026');
      expect(textOf('.names')).toContain('Example Bond Fund 3 rows');
      expect(textOf('.names')).not.toContain('Another account');
      expect(textOf('.names')).not.toContain('Not this one');
    });

    it('is not there with nothing to say, and is open with a failure', () => {
      invests().flush({ matches: [], unmatched: [] });
      fixture.detectChanges();
      expect(root().querySelector('.names')).toBeNull();

      TestBed.resetTestingModule();
      invests().flush(null, error);
      fixture.detectChanges();
      expect(root().querySelector<HTMLDetailsElement>('.names details')?.open).toBe(true);
      expect(root().querySelector('.names [role="alert"]')).not.toBeNull();
    });

    it('is not asked for an account that holds no shares', () => {
      load();
      backend.expectNone('/api/v1/security-names');
    });
  });
});
