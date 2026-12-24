import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { provideRouter } from '@angular/router';
import { GivingComponent } from './giving';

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
  const plan = {
    percent: 10,
    startsOn: '2027-01-01',
    givingCategory: { id: 2, name: 'Giving' },
    incomeCategories: [{ id: 1, name: 'Paycheck' }],
    countWithdrawals: false,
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
    due: 1162.7,
    given: 1150,
    behind: 12.7,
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
    due: 0,
    given: 0,
    behind: 0,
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
  });

  afterEach(() => backend.verify());

  const flushGiving = (body: unknown, status = 200) =>
    backend
      .expectOne({ method: 'GET', url: '/api/v1/giving' })
      .flush(body as never, { status, statusText: status === 200 ? 'OK' : 'Error' });

  it('says how tithing stands and shows each month with the totals', () => {
    flushGiving(standing);
    fixture.detectChanges();

    const body = text();
    expect(body).toContain('$12.70 short.');
    expect(body).toContain('what was spent under Giving and its sub-categories');
    expect(body).toContain('$5,476.58');
    expect(body).toContain('$615.04');
    expect(body).toContain('Since the start');
    expect(body).toContain('$1,162.70');
    // Newest month first.
    expect(body.indexOf('$6,150.37')).toBeLessThan(body.indexOf('$5,476.58'));
    expect(body).toContain('Remove the plan');
    // The owner's word, everywhere but in the category, whose name is the person's own.
    expect(body).toContain('Tithed');
    expect(body.replaceAll('under Giving', '').replaceAll('Giving is booked', 'x')).not.toMatch(
      /giving|\bshare\b/i,
    );
  });

  it('with no plan it offers to set one and shows no table of zeros', () => {
    flushGiving(none);
    fixture.detectChanges();

    expect(text()).toContain('No tithing plan is set.');
    expect(text()).toContain('Set a tithing plan');
    expect(text()).not.toContain('Month by month');
    expect(text()).not.toContain('$0.00');
    expect(text()).not.toContain('Remove the plan');
  });

  it('a failed request is a sentence, not an empty plan', () => {
    flushGiving(null, 500);
    fixture.detectChanges();

    expect(text()).toContain('Could not load the tithing plan.');
    expect(text()).not.toContain('Set a tithing plan');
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
    expect(text()).toContain('Count the gain when money is taken out of investments');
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
      'mat-checkbox input',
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

    component['remove']();
    backend.expectOne({ method: 'DELETE', url: '/api/v1/giving' }).flush(null);
    flushGiving(none);
    fixture.detectChanges();

    expect(text()).toContain('No tithing plan is set.');
    expect(text()).not.toContain('Month by month');
  });

  it('with no categories to choose from it says where to add them', () => {
    flushGiving(none);
    fixture.detectChanges();
    expect(text()).not.toContain('there are none yet');

    component['categories'].value.set([]);
    fixture.detectChanges();
    expect(text()).toContain('A plan needs a category for your pay and one for tithing');
    expect(
      (fixture.nativeElement as HTMLElement).querySelector('a[href="/budget"]'),
    ).not.toBeNull();
  });
});
