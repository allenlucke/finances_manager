import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { provideRouter } from '@angular/router';
import { GivingComponent } from './giving';
import { answerAsked, asked as question } from '../../shared/ask-first.testing';

/** The standing is the server's sentence, the table can be checked by hand, a refusal is read out. */
describe('GivingComponent', () => {
  let backend: HttpTestingController;
  let fixture: ReturnType<typeof TestBed.createComponent<GivingComponent>>;
  let component: Record<string, any>;

  const text = () =>
    ((fixture.nativeElement as HTMLElement).textContent ?? '').replace(/\s+/g, ' ');

  const categories = [
    { id: 1, name: 'Paycheck', kind: 'income', parentId: null, active: true },
    { id: 2, name: 'Giving', kind: 'expense', parentId: null, active: true },
    { id: 3, name: 'Groceries', kind: 'expense', parentId: null, active: true },
  ];
  /** Two full months and a part of one, which is in no total. */
  const year = {
    ledgerEntityId: null,
    months: [
      { month: '2026-09-01', complete: true, onRecord: false },
      { month: '2026-10-01', complete: true, onRecord: true },
      { month: '2026-11-01', complete: true, onRecord: true },
      { month: '2026-12-01', complete: false, onRecord: true },
    ],
    categories: [
      { categoryId: 1, name: 'Paycheck', kind: 'income', amounts: [0, 4000.1, 4000.2, 999] },
      { categoryId: 2, name: 'Giving', kind: 'expense', amounts: [0, 150, 200, 75] },
    ],
  };
  const plan = {
    percent: 10,
    startsOn: '2027-01-01',
    givingCategory: { id: 2, name: 'Giving' },
    incomeCategories: [{ id: 1, name: 'Paycheck' }],
    countWithdrawals: false,
    exceptions: [],
  };
  const standing = {
    plan,
    months: [
      { month: '2027-01-01', income: 5476.58, investmentGain: 0, due: 547.66, given: 500 },
      { month: '2027-02-01', income: 6150.37, investmentGain: 0, due: 615.04, given: 650 },
    ],
    income: 11626.95,
    investmentGain: 0,
    withdrawals: [],
    unresolved: 0,
    exceptions: [],
    due: 1162.7,
    given: 1150,
    behind: 12.7,
    closed: { through: '2027-01-01', due: 547.66, behind: 47.66 },
    summary:
      'Since January 1, 2027: $11,626.95 came in as Paycheck, 10% of that is $1,162.70, and $1,150.00 was tithed. $12.70 short.',
  };
  const none = {
    plan: null,
    months: [],
    income: 0,
    investmentGain: 0,
    withdrawals: [],
    unresolved: 0,
    exceptions: [],
    due: 0,
    given: 0,
    behind: 0,
    closed: null,
    summary: 'No tithing plan is set.',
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
    fixture = TestBed.createComponent(GivingComponent);
    component = fixture.componentInstance as unknown as Record<string, any>;
    backend = TestBed.inject(HttpTestingController);
    backend.expectOne('/api/v1/categories').flush(categories);
    backend.expectOne((r) => r.url === '/api/v1/reports/over-time').flush(year);
  });

  afterEach(() => {
    vi.useRealTimers();
    backend.verify();
  });

  const flushGiving = (body: unknown, status = 200) =>
    backend
      .expectOne({ method: 'GET', url: '/api/v1/giving' })
      .flush(body as never, { status, statusText: status === 200 ? 'OK' : 'Error' });

  it('says how tithing stands and shows each month with the totals', () => {
    flushGiving(standing);
    fixture.detectChanges();

    const body = text();
    expect(body).toContain('$12.70 short.');
    expect(body).toContain('payments filed under Giving and its sub-categories');
    expect(body).toContain('$5,476.58');
    expect(body).toContain('$615.04');
    expect(body).toContain('Since the start');
    expect(body).toContain('$1,162.70');
    // Newest month first.
    expect(body.indexOf('$6,150.37')).toBeLessThan(body.indexOf('$5,476.58'));
    expect(body).toContain('Remove the plan');
    // The owner's word, everywhere but in the category, whose name is the person's own.
    expect(body).toContain('Tithed');
    expect(
      body.replaceAll(/under Giving|Giving (?=Also|<|$)/g, '').match(/giving/gi) ?? [],
    ).toEqual(
      // Once more: its checkbox, among the categories pay could be filed under.
      ['Giving'],
    );
  });

  const strip = () =>
    [...(fixture.nativeElement as HTMLElement).querySelectorAll('.strip > div')].map((d) => [
      d.className,
      (d.textContent ?? '').replace(/\s+/g, ' ').trim(),
    ]);

  it('opens on the tithe, what was tithed and the shortfall, to the end of last month', () => {
    flushGiving(standing);
    fixture.detectChanges();
    expect(strip()).toEqual([
      ['looks', 'Tithe$547.6610% of what counts, through January 2027'],
      ['out', 'Tithed$1,150.00everything paid so far'],
      ['warn', 'Short$47.66to the end of January 2027'],
    ]);
    // The sentence counts the month under way as well, and says that it does.
    expect(text()).toContain('The same with February so far. Since January 1, 2027:');
  });

  it('says ahead with no sign and no caution, and neither when it is even', () => {
    flushGiving({ ...standing, closed: { through: '2027-01-01', due: 547.66, behind: -602.34 } });
    fixture.detectChanges();
    expect(strip()[2]).toEqual(['kept', 'Ahead$602.34to the end of January 2027']);
    expect(text()).not.toContain('Short');
    component['report'].value.set({
      ...standing,
      closed: { through: '2027-01-01', due: 1150, behind: 0 },
    });
    fixture.detectChanges();
    expect(strip()[2]).toEqual(['looks', 'Exactly on it$0.00to the end of January 2027']);
  });

  it('in the first month there are no three figures, only the sentence', () => {
    flushGiving({ ...standing, closed: null, months: standing.months.slice(0, 1) });
    fixture.detectChanges();
    expect(strip()).toEqual([]);
    expect((fixture.nativeElement as HTMLElement).querySelector('.lead')?.textContent).toContain(
      '$12.70 short.',
    );
    expect(text()).not.toContain('The same with');
  });

  it('the months are open and the rest is folded, unless there is no plan or a failure to say', () => {
    flushGiving(standing);
    fixture.detectChanges();
    const fold = (name: string) =>
      (fixture.nativeElement as HTMLElement).querySelector<HTMLDetailsElement>(`.${name} details`)!;
    expect(fold('plan').open).toBe(false);
    expect(fold('counts').open).toBe(false);
    expect(fold('counts').textContent).toContain('Paycheck');

    component['past'].error.set('Could not load what came in under each category.');
    component['categories'].error.set('Could not load categories.');
    fixture.detectChanges();
    expect(fold('counts').open).toBe(true);
    expect(fold('plan').open).toBe(true);

    component['categories'].error.set(null);
    component['planOpen'].set(false);
    component['report'].value.set(none);
    fixture.detectChanges();
    expect(fold('plan').open).toBe(true);
  });

  it('with no plan it offers to set one and shows no table of zeros', () => {
    flushGiving(none);
    fixture.detectChanges();

    expect(text()).toContain('No tithing plan is set.');
    expect(text()).toContain('Set up tithing in three steps');
    expect(text()).not.toContain('Month by month');
    expect(text()).not.toContain('$0.00');
    expect(text()).not.toContain('Remove the plan');
  });

  it('a failed request is a sentence, not an empty plan', () => {
    flushGiving(null, 500);
    fixture.detectChanges();

    expect(text()).toContain('Could not load the tithing plan.');
    expect(text()).not.toContain('Set up tithing in three steps');
    expect(text()).not.toContain('No tithing plan is set.');
  });

  it('saves the plan as typed and shows the new standing', () => {
    flushGiving(none);
    fixture.detectChanges();
    expect(component['canSave']()).toBe(false);

    component['startsOn'].set('2027-01-01');
    component['givingCategoryId'].set(2);
    component['incomeCategoryIds'].set([1]);
    expect(component['canSave']()).toBe(true);
    component['save']();

    const request = backend.expectOne({ method: 'PUT', url: '/api/v1/giving' });
    expect(request.request.body).toEqual({
      percent: '10',
      startsOn: '2027-01-01',
      givingCategoryId: 2,
      incomeCategoryIds: [1],
      countWithdrawals: false,
      exceptions: [],
    });
    request.flush(standing);
    fixture.detectChanges();

    expect(text()).toContain('$12.70 short.');
    expect(text()).not.toContain('No tithing plan is set.');
  });

  it("reads out the server's reason when a plan is refused, and nothing when it is not", () => {
    flushGiving(standing);
    fixture.detectChanges();
    expect(text()).not.toContain('cannot also be money');

    component['incomeCategoryIds'].set([2]);
    component['save']();
    backend
      .expectOne({ method: 'PUT', url: '/api/v1/giving' })
      .flush(
        { detail: 'The tithing category cannot also be money the tithe is taken from.' },
        { status: 422, statusText: 'Unprocessable' },
      );
    fixture.detectChanges();

    expect(text()).toContain('The tithing category cannot also be money the tithe is taken from.');
    // The standing it had is still on screen: a refused save is not a lost plan.
    expect(text()).toContain('$12.70 short.');
  });

  const counting = {
    ...standing,
    plan: { ...plan, countWithdrawals: true },
    // 5,000 of pay and 3,000 of gain: 8,000, and a tenth is 800.
    months: [{ month: '2027-01-01', income: 5000, investmentGain: 3000, due: 800, given: 0 }],
    income: 5000,
    investmentGain: 3000,
    due: 800,
    given: 0,
    behind: 800,
    withdrawals: [
      {
        transactionId: 9,
        date: '2027-01-10',
        accountName: 'Brokerage One',
        description: 'Wire out',
        amount: 10000,
        counted: 3000,
        how: '30.0% of the account was gain on January 5, 2027 (worth $100,000.00, put in $70,000.00).',
      },
    ],
    summary: 'Since January 1, 2027: the sentence the server wrote.',
  };

  it('a plan that counts withdrawals shows the gain by month and each withdrawal with its arithmetic', () => {
    flushGiving(counting);
    fixture.detectChanges();

    expect(text()).toContain('Investment gain');
    expect(text()).toContain('Taken out of investments');
    expect(text()).toContain('Brokerage One');
    expect(text()).toContain('$10,000.00');
    expect(text()).toContain('$3,000.00');
    expect(text()).toContain('30.0% of the account was gain on January 5, 2027');
    expect(text()).toContain('1 withdrawal');
    expect(text()).not.toContain('not worked out');
    expect(text()).not.toContain('Nothing has been taken out');
    expect(text()).not.toContain('Transfers are never counted');
    expect(component['countWithdrawals']()).toBe(true);
  });

  it('a plan that does not count them shows neither, and says transfers never count', () => {
    flushGiving(standing);
    fixture.detectChanges();

    expect(text()).toContain('Transfers are never counted, in or out.');
    expect(text()).not.toContain('Investment gain');
    expect(text()).not.toContain('Taken out of investments');
    expect(text()).not.toContain('Nothing has been taken out');
    // The choice is offered, with what it means.
    expect(text()).toContain('Also count money I take out of investments');
    expect(text()).toContain('a retirement account counts in full.');
  });

  it('a gain that could not be worked out is said, not shown as nothing', () => {
    flushGiving({
      ...counting,
      withdrawals: [
        {
          ...counting.withdrawals[0],
          counted: null,
          how: 'The gain could not be worked out: no positions have been imported for this account.',
        },
      ],
      unresolved: 1,
    });
    fixture.detectChanges();

    const row = (fixture.nativeElement as HTMLElement).querySelector('.taken-out tr.mat-mdc-row');
    expect(row?.textContent).toContain('not worked out');
    expect(row?.textContent).toContain('no positions have been imported for this account.');
    expect(row?.textContent).not.toContain('$0.00');
    expect(row?.textContent).not.toContain('—');
    // Said on the fold too, which is closed.
    expect(
      (fixture.nativeElement as HTMLElement).querySelector('.taken-out summary')?.textContent,
    ).toContain('1 not worked out');
  });

  it('says so when nothing has been taken out, and only then', () => {
    flushGiving({ ...counting, withdrawals: [] });
    fixture.detectChanges();

    expect(text()).toContain('Nothing has been taken out of investments since the plan started.');
    expect((fixture.nativeElement as HTMLElement).querySelector('.taken-out table')).toBeNull();
  });

  it('ticking the box saves the choice', async () => {
    flushGiving(standing);
    fixture.detectChanges();
    // A control inside a form is wired up a tick after it is drawn.
    await fixture.whenStable();
    const box = (fixture.nativeElement as HTMLElement).querySelector<HTMLInputElement>(
      '.withdrawals-choice input',
    );
    box!.click();
    component['save']();

    const request = backend.expectOne({ method: 'PUT', url: '/api/v1/giving' });
    expect(request.request.body.countWithdrawals).toBe(true);
    request.flush(counting);
    fixture.detectChanges();
    expect(text()).toContain('Taken out of investments');
  });

  it('removing the plan asks again and shows that none is set', () => {
    flushGiving(standing);
    fixture.detectChanges();

    button('Remove the plan')!.click();
    expect(question()).toMatch(/It is 10% of Paycheck, (from|since) Jan 1, 2027\./);
    expect(question()).toContain(
      'Every payment filed under Giving stays in the ledger, and so do your categories.',
    );
    expect(question()).not.toContain('left out on purpose');
    answerAsked('keep');
    backend.expectNone({ method: 'DELETE', url: '/api/v1/giving' });
    fixture.detectChanges();
    expect(text()).toContain('Month by month');

    button('Remove the plan')!.click();
    answerAsked('yes');
    backend.expectOne({ method: 'DELETE', url: '/api/v1/giving' }).flush(null);
    flushGiving(none);
    fixture.detectChanges();

    expect(text()).toContain('No tithing plan is set.');
    expect(text()).not.toContain('Month by month');
  });

  it('the question names what else goes with the plan', () => {
    flushGiving({
      ...standing,
      plan: {
        ...plan,
        countWithdrawals: true,
        exceptions: [{ category: { id: 3, name: 'Groceries' }, reason: 'Paid back' }],
      },
    });
    fixture.detectChanges();
    button('Remove the plan')!.click();
    expect(question()).toContain('10% of Paycheck and money taken out of investments');
    expect(question()).toContain('the 1 category left out on purpose and why');
    answerAsked('keep');
  });

  const step = (n: number) =>
    ((fixture.nativeElement as HTMLElement).querySelector(`[data-step="${n}"]`)?.textContent ?? '')
      .replace(/\s+/g, ' ')
      .trim();
  const button = (label: string) =>
    [...(fixture.nativeElement as HTMLElement).querySelectorAll('button')].find(
      (b) => b.textContent?.trim() === label,
    );
  const readBack = () =>
    ((fixture.nativeElement as HTMLElement).querySelector('.read-back')?.textContent ?? '').trim();

  it('step 1 says what the percentage means, with the number as typed', () => {
    flushGiving(none);
    fixture.detectChanges();
    expect(step(1)).toContain('What share do you tithe, and from when?');
    expect(step(1)).toContain('10% means $10 of every $100 that counts.');

    component['percent'].set('12.5');
    fixture.detectChanges();
    expect(step(1)).toContain('12.5% means $12.50 of every $100 that counts.');
    expect(step(1)).not.toContain('10% means');
  });

  it('starts on the first of next month until it is changed', () => {
    flushGiving(none);
    const next = new Date();
    next.setDate(1);
    next.setMonth(next.getMonth() + 1);
    expect(component['startsOn']()).toBe(
      `${next.getFullYear()}-${String(next.getMonth() + 1).padStart(2, '0')}-01`,
    );
  });

  it('step 2 lists the income categories with what came in, over full months on record', async () => {
    flushGiving(none);
    fixture.detectChanges();
    await fixture.whenStable();

    expect(step(2)).toContain('Which money coming in counts?');
    expect(step(2)).toContain('a paycheck usually counts');
    // 4,000.10 + 4,000.20. Not the month under way, nor one nobody has records for.
    expect(step(2)).toContain('Paycheck $8,000.30 in the 2 full months on record');
    expect(step(2)).toContain('Pay that is filed somewhere else');
    const list = (fixture.nativeElement as HTMLElement).querySelector('[data-step="2"] .choices')!;
    expect(list.textContent).not.toContain('Groceries');

    list.querySelector<HTMLInputElement>('input')!.click();
    expect(component['incomeCategoryIds']()).toEqual([1]);
    list.querySelector<HTMLInputElement>('input')!.click();
    expect(component['incomeCategoryIds']()).toEqual([]);
  });

  it('step 3 says what the category is for, and what is already filed there', () => {
    flushGiving(none);
    fixture.detectChanges();
    expect(step(3)).toContain('Where do you file the tithe when you pay it?');
    expect(step(3)).toContain('you give that payment this category, and $200 counts as tithed');
    expect(step(3)).not.toContain('was filed under');

    component['givingCategoryId'].set(2);
    fixture.detectChanges();
    expect(step(3)).toContain('$350.00 was filed under Giving in the 2 full months on record.');
  });

  it('creates a category named Tithing only after asking, and picks it', () => {
    flushGiving(none);
    fixture.detectChanges();
    button('None of these fit? Add a category named Tithing')!.click();
    fixture.detectChanges();
    expect(step(3)).toContain('This adds an expense category named Tithing to your list.');
    backend.expectNone('/api/v1/categories');

    button('Create Tithing')!.click();
    const request = backend.expectOne({ method: 'POST', url: '/api/v1/categories' });
    expect(request.request.body).toEqual({ name: 'Tithing', kind: 'expense' });
    request.flush({ id: 8, name: 'Tithing', kind: 'expense', parentId: null, active: true });
    fixture.detectChanges();
    expect(component['givingCategoryId']()).toBe(8);
    expect(step(3)).not.toContain('None of these fit?');
    expect(step(3)).not.toContain('Create it?');
  });

  it('says why the category could not be created', () => {
    flushGiving(none);
    component['confirmingCategory'].set(true);
    fixture.detectChanges();
    expect(step(3)).not.toContain('Could not create the category.');
    button('Create Tithing')!.click();
    backend
      .expectOne({ method: 'POST', url: '/api/v1/categories' })
      .flush(null, { status: 500, statusText: 'Error' });
    fixture.detectChanges();
    expect(step(3)).toContain('Could not create the category.');
    expect(component['givingCategoryId']()).toBeNull();
  });

  it('says what is still needed, then reads the plan back before it can be saved', () => {
    flushGiving(none);
    component['startsOn'].set('2027-01-01');
    fixture.detectChanges();
    expect(readBack()).toBe(
      'Still needed: at least one kind of money coming in in step 2 and a category for the payments in step 3.',
    );
    expect(button('Start this tithing plan')!.disabled).toBe(true);

    component['categories'].value.set([
      ...categories,
      { id: 4, name: 'Bonus', kind: 'income', parentId: null, active: true },
      { id: 8, name: 'Tithing', kind: 'expense', parentId: null, active: true },
    ]);
    component['incomeCategoryIds'].set([1, 4]);
    component['givingCategoryId'].set(8);
    fixture.detectChanges();
    expect(readBack()).toBe(
      'From Jan 1, 2027: 10% of Paycheck and Bonus. Payments filed under Tithing count as tithed.',
    );
    expect(button('Start this tithing plan')!.disabled).toBe(false);

    component['countWithdrawals'].set(true);
    component['percent'].set('0');
    fixture.detectChanges();
    expect(readBack()).toBe('Still needed: a percentage above 0 and at most 100 in step 1.');
    component['percent'].set('10');
    fixture.detectChanges();
    expect(readBack()).toContain('Growth taken out of investments counts too.');
  });

  it('with no income categories it says where to add one', () => {
    flushGiving(none);
    fixture.detectChanges();
    expect(step(2)).not.toContain('There are no income categories yet.');

    component['categories'].value.set([]);
    fixture.detectChanges();
    expect(step(2)).toContain('There are no income categories yet.');
    expect(
      (fixture.nativeElement as HTMLElement).querySelector('a[href="/budget"]'),
    ).not.toBeNull();
  });

  it('works without the past totals, and says they could not be loaded', () => {
    flushGiving(none);
    component['past'].value.set(null);
    component['past'].error.set('Could not load what came in under each category.');
    fixture.detectChanges();
    expect(step(2)).toContain('Could not load what came in under each category.');
    expect(step(2)).toContain('Paycheck');
    expect(step(2)).not.toContain('nothing in');
    expect(step(2)).not.toContain('$0.00');
  });

  const shop = {
    category: { id: 3, name: 'Returned to Household' },
    reason: 'the shop tithes its own sales',
  };
  const leavingOut = {
    ...standing,
    plan: { ...plan, exceptions: [shop] },
    exceptions: [
      {
        ...shop,
        months: [
          { month: '2027-01-01', cameIn: 4000 },
          { month: '2027-02-01', cameIn: 0 },
        ],
        total: 4000,
        sentence:
          'Returned to Household: $4,000.00 came in since Jan 1, 2027 and is not tithed here. Why: the shop tithes its own sales.',
      },
    ],
  };
  const leftOut = () =>
    (fixture.nativeElement as HTMLElement)
      .querySelector('.left-out')
      ?.textContent?.replace(/\s+/g, ' ')
      .trim();

  it('shows what is left out on purpose, with its reason, under the months', () => {
    flushGiving(leavingOut);
    fixture.detectChanges();
    expect(leftOut()).toBe(
      'Left out on purpose 1 categoryReturned to Household: $4,000.00 came in since Jan 1, 2027 and is not tithed here. Why: the shop tithes its own sales.',
    );
    expect(text().indexOf('Left out on purpose')).toBeGreaterThan(text().indexOf('Month by month'));
    expect(readBack()).toBe(
      'From Jan 1, 2027: 10% of Paycheck; 1 category is left out on purpose. Payments filed under Giving count as tithed.',
    );
  });

  it('a plan that leaves nothing out has no such section and does not mention it', () => {
    flushGiving(standing);
    fixture.detectChanges();
    expect(leftOut()).toBeUndefined();
    expect(text()).not.toContain('Left out on purpose');
    expect(readBack()).not.toContain('left out');
  });

  it('a plan that has not started still shows what it leaves out', () => {
    const sentence =
      'Returned to Household: nothing has come in yet, counting from Jan 1, 2027. Why: the shop tithes its own sales.';
    flushGiving({
      ...leavingOut,
      months: [],
      exceptions: [{ ...shop, months: [], total: 0, sentence }],
    });
    fixture.detectChanges();
    expect(text()).not.toContain('Month by month');
    expect(leftOut()).toContain(sentence);
  });

  it('adds an exception with its reason, and will not save one that was typed and not added', () => {
    flushGiving(standing);
    fixture.detectChanges();
    // Not what counts, nor where the tithe is filed.
    expect(component['canLeaveOut']().map((c: { name: string }) => c.name)).toEqual(['Groceries']);

    component['newExceptionId'].set(3);
    fixture.detectChanges();
    expect(button('Leave it out')!.disabled).toBe(true);
    component['newReason'].set('  the shop tithes its own sales ');
    fixture.detectChanges();
    expect(readBack()).toBe(
      'Still needed: the money you are leaving out in step 2, to be added or cleared.',
    );
    expect(button('Save these changes')!.disabled).toBe(true);

    button('Leave it out')!.click();
    fixture.detectChanges();
    expect(step(2)).toContain('Groceries: the shop tithes its own sales');
    expect(readBack()).toContain('1 category is left out on purpose');
    button('Save these changes')!.click();
    const request = backend.expectOne({ method: 'PUT', url: '/api/v1/giving' });
    expect(request.request.body.exceptions).toEqual([
      { categoryId: 3, reason: 'the shop tithes its own sales' },
    ]);
    request.flush(leavingOut);
    fixture.detectChanges();
    expect(leftOut()).toContain('$4,000.00 came in');
  });

  it('removing an exception saves the plan without it', () => {
    flushGiving(leavingOut);
    fixture.detectChanges();
    expect(step(2)).toContain('Returned to Household: the shop tithes its own sales');

    (fixture.nativeElement as HTMLElement)
      .querySelector<HTMLButtonElement>(
        '[aria-label="Remove Returned to Household from what is left out"]',
      )!
      .click();
    fixture.detectChanges();
    expect(step(2)).not.toContain('the shop tithes its own sales');
    component['save']();
    const request = backend.expectOne({ method: 'PUT', url: '/api/v1/giving' });
    expect(request.request.body.exceptions).toEqual([]);
    request.flush(standing);
    fixture.detectChanges();
    expect(leftOut()).toBeUndefined();
  });

  it('draws the tithe beside what was tithed, each month', () => {
    // February is the month under way in these figures, whatever month the test runs in.
    vi.useFakeTimers({ toFake: ['Date'] });
    vi.setSystemTime(new Date(2027, 1, 10, 12));
    flushGiving(standing);
    fixture.detectChanges();
    const chart = (fixture.nativeElement as HTMLElement).querySelector('app-column-chart')!;
    expect(chart.querySelectorAll('path.tone-due')).toHaveLength(2);
    expect(chart.querySelectorAll('path.tone-out')).toHaveLength(2);
    chart
      .querySelector('.chart-scroll svg')!
      .dispatchEvent(new KeyboardEvent('keydown', { key: 'Home' }));
    fixture.detectChanges();
    expect(chart.querySelector('.tip')?.textContent?.replace(/\s+/g, ' ').trim()).toBe(
      'January 2027$547.66Tithe$500.00Tithed',
    );
  });
});
