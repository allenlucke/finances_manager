import { provideZonelessChangeDetection } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { NEVER, of, throwError } from 'rxjs';
import { LoadState } from '../../core/load-state';
import { BudgetPlan, PlannedCategory } from '../../core/models';
import { PlanDonutComponent } from './plan-donut';

/** Where a year of the plan goes, read from the DOM. */
describe('PlanDonutComponent', () => {
  let fixture: ReturnType<typeof TestBed.createComponent<PlanDonutComponent>>;
  let state: LoadState<BudgetPlan>;

  const root = () => fixture.nativeElement as HTMLElement;
  const text = () => (root().textContent ?? '').replace(/\s+/g, ' ').trim();
  const words = (e: Element) => (e.textContent ?? '').replace(/\s+/g, ' ').trim();
  const rows = (part = 'tbody') =>
    [...root().querySelectorAll(`${part} tr`)].map((row) => [...row.children].map(words));
  const slices = () => [...root().querySelectorAll('path.slice')];

  const planned = (
    categoryId: number,
    name: string,
    perYear: number,
    more: Partial<PlannedCategory> = {},
  ): PlannedCategory => ({
    categoryId,
    name,
    cadence: 'yearly',
    amount: perYear,
    perYear,
    carriesForward: false,
    position: categoryId,
    ...more,
  });
  // 400 x 12 = 4,800, 25 x 52 = 1,300 and a fund of 1,900: 8,000 of 10,000, which leaves 2,000.
  const three = [
    planned(1, 'Groceries', 4800, { cadence: 'monthly', amount: 400 }),
    planned(2, 'Vehicles', 1900, { carriesForward: true }),
    planned(3, 'Lessons', 1300, { cadence: 'weekly', amount: 25, position: null }),
  ];
  const show = (
    categories: PlannedCategory[],
    income: Partial<BudgetPlan['income']> = {},
    more: Partial<BudgetPlan> = {},
  ) => {
    const perYear = categories.reduce((sum, c) => sum + c.perYear, 0);
    const came = { basis: 'targets', perYear: 10000, ...income } as BudgetPlan['income'];
    state.run(
      of({
        targetCount: categories.length,
        monthsOnRecord: 12,
        spending: { count: categories.length, perYear, categories },
        income: came,
        difference: came.perYear === null ? null : came.perYear - perYear,
        ...more,
      } as BudgetPlan),
    );
    fixture.detectChanges();
  };

  beforeEach(() => {
    TestBed.configureTestingModule({ providers: [provideZonelessChangeDetection()] });
    fixture = TestBed.createComponent(PlanDonutComponent);
    state = new LoadState<BudgetPlan>('Could not add up the plan.');
    fixture.componentRef.setInput('plan', state);
  });

  it('has a slice for each target and one for what is not planned, which add up to the income', () => {
    show(three);
    expect(rows()).toEqual([
      ['Groceries $400.00 a month', '$4,800.00', '48.0%'],
      ['Vehicles a fund that builds up', '$1,900.00', '19.0%'],
      ['Lessons $25.00 a week', '$1,300.00', '13.0%'],
      ['Not planned', '$2,000.00', '20.0%'],
    ]);
    expect(rows('tfoot')).toEqual([['Expected income', '$10,000.00', '100%']]);
    expect(slices().map((s) => s.getAttribute('aria-label'))).toEqual([
      'Groceries: $4,800.00, 48.0% of expected income',
      'Vehicles: $1,900.00, 19.0% of expected income',
      'Lessons: $1,300.00, 13.0% of expected income',
      'Not planned: $2,000.00, 20.0% of expected income',
    ]);
    expect(text()).toContain('Shares of $10,000.00, a year of the income your targets expect.');
    expect(text()).toContain('Leaving some is a choice, not a problem.');
    expect(text()).toContain('A fund counts what each year adds, not what it carried in.');
    // Quiet, and in no colour a category or a caution has.
    expect(slices()[3].classList).toContain('unplanned');
    expect(root().querySelector('.warn, .over, [role=alert]')).toBeNull();
    expect(text()).not.toContain('$0.00');
  });

  it('says when the whole is what came in, and for how long', () => {
    show(three, { basis: 'received' });
    expect(text()).toContain(
      'Shares of $10,000.00, which is what came in over the last 12 full months.',
    );
    expect(rows('tfoot')[0][0]).toBe('What came in');
    expect(text()).not.toContain('your targets expect');
    show(three, { basis: 'received' }, { monthsOnRecord: 5 });
    expect(text()).toContain('over the 5 full months on record, as a yearly rate.');
    expect(text()).not.toContain('last 12 full months');
  });

  it('is of what is planned when that is more than comes in, or there is no income to go by', () => {
    show(three, { perYear: 7000 });
    expect(text()).toContain(
      'Shares of the $8,000.00 planned for a year, which is $1,000.00 more than comes in.',
    );
    expect(rows().map((r) => r[0])).not.toContain('Not planned');
    expect(rows('tfoot')).toEqual([['Planned spending', '$8,000.00', '100%']]);
    expect(rows()[0][2]).toBe('60.0%');

    show(three, { basis: 'none', perYear: null });
    expect(text()).toContain('because there is no income figure to hold it against.');
    expect(text()).not.toContain('Not planned');
  });

  it('puts all but the six largest in Other, and names a target of nothing under it', () => {
    show([
      ...Array.from({ length: 8 }, (_, i) => planned(i + 1, `Kind ${i + 1}`, 1000 - i * 100)),
      planned(9, 'Hobbies', 0),
    ]);
    // 400 + 300, and 10,000 - 5,200 not planned.
    expect(rows()[6]).toEqual(['Other, 2 categories', '$700.00', '7.0%']);
    expect(rows()[7]).toEqual(['Not planned', '$4,800.00', '48.0%']);
    expect(text()).toContain('A target of $0.00 is not a slice: Hobbies.');
    expect(text()).not.toContain('A fund counts');
    root().querySelector('button')!.click();
    fixture.detectChanges();
    expect(rows().slice(7, 9)).toEqual([
      ['Kind 7', '$400.00', '4.0%'],
      ['Kind 8', '$300.00', '3.0%'],
    ]);
  });

  it('loading, no plan and a failure are not an empty chart', () => {
    state.run(NEVER);
    fixture.detectChanges();
    expect(text()).toBe('');
    show([]);
    expect(text()).toBe('');
    show(three);
    state.run(throwError(() => new Error('down')));
    fixture.detectChanges();
    expect(root().querySelector('svg')).toBeNull();
    expect(text()).toContain('The plan could not be loaded, so there is no chart of it.');
  });
});
