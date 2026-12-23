import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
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
  };
  const standing = {
    plan,
    months: [
      { month: '2027-01-01', income: 5476.58, due: 547.66, given: 500 },
      { month: '2027-02-01', income: 6150.37, due: 615.04, given: 650 },
    ],
    income: 11626.95,
    due: 1162.7,
    given: 1150,
    behind: 12.7,
    summary:
      'Since January 1, 2027: $11,626.95 came in as Paycheck, 10% of that is $1,162.70, and $1,150.00 was given. $12.70 short.',
  };
  const none = {
    plan: null,
    months: [],
    income: 0,
    due: 0,
    given: 0,
    behind: 0,
    summary: 'No giving plan is set.',
  };

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        provideZonelessChangeDetection(),
        provideHttpClient(),
        provideHttpClientTesting(),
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

  it('says how giving stands and shows each month with the totals', () => {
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
  });

  it('with no plan it offers to set one and shows no table of zeros', () => {
    flushGiving(none);
    fixture.detectChanges();

    expect(text()).toContain('No giving plan is set.');
    expect(text()).toContain('Set a giving plan');
    expect(text()).not.toContain('Month by month');
    expect(text()).not.toContain('$0.00');
    expect(text()).not.toContain('Remove the plan');
  });

  it('a failed request is a sentence, not an empty plan', () => {
    flushGiving(null, 500);
    fixture.detectChanges();

    expect(text()).toContain('Could not load the giving plan.');
    expect(text()).not.toContain('Set a giving plan');
    expect(text()).not.toContain('No giving plan is set.');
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
    });
    request.flush(standing);
    fixture.detectChanges();

    expect(text()).toContain('$12.70 short.');
    expect(text()).not.toContain('No giving plan is set.');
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
        { detail: 'The giving category cannot also be money the share is taken from.' },
        { status: 422, statusText: 'Unprocessable' },
      );
    fixture.detectChanges();

    expect(text()).toContain('The giving category cannot also be money the share is taken from.');
    // The standing it had is still on screen: a refused save is not a lost plan.
    expect(text()).toContain('$12.70 short.');
  });

  it('removing the plan asks again and shows that none is set', () => {
    flushGiving(standing);
    fixture.detectChanges();

    component['remove']();
    backend.expectOne({ method: 'DELETE', url: '/api/v1/giving' }).flush(null);
    flushGiving(none);
    fixture.detectChanges();

    expect(text()).toContain('No giving plan is set.');
    expect(text()).not.toContain('Month by month');
  });
});
