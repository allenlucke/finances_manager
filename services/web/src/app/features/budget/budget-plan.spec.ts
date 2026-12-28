import { provideZonelessChangeDetection } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { NEVER, of, throwError } from 'rxjs';
import { LoadState } from '../../core/load-state';
import { BudgetPlan } from '../../core/models';
import { BudgetPlanComponent } from './budget-plan';

/** Whether the plan adds up, as a person reads it. */
describe('BudgetPlanComponent', () => {
  let fixture: ReturnType<typeof TestBed.createComponent<BudgetPlanComponent>>;
  let state: LoadState<BudgetPlan>;
  let days: (string | null)[];

  const root = () => fixture.nativeElement as HTMLElement;
  const text = () => (root().textContent ?? '').replace(/\s+/g, ' ');
  const label = () => root().querySelectorAll('dt')[1].textContent?.trim();
  const button = (label: string) =>
    [...root().querySelectorAll('button')].find((b) => b.textContent?.trim() === label);

  // 500 x 12 + 1,800 = 7,800, against 60,000 in: 52,200.
  const plan: BudgetPlan = {
    ledgerEntityId: 1,
    on: '2027-01-01',
    when: 'No target is in effect today. This is the plan from Jan 1, 2027.',
    targetCount: 4,
    from: '2025-12-01',
    to: '2026-11-30',
    monthsOnRecord: 12,
    spending: {
      count: 4,
      perYear: 7800,
      parts: [],
      sentence:
        '$500.00 a month in 2 monthly targets, and $1,800.00 a year in 2 yearly ones: $7,800.00 a year.',
      setAside: null,
    },
    income: {
      basis: 'received',
      perYear: 60000,
      parts: [],
      received: 60000,
      notCounted: 0,
      sentence: 'This is what came in over the last 12 full months. No income has a target.',
    },
    difference: 52200,
    verdict: 'The plan leaves $52,200.00 a year unplanned.',
    notPlanned: {
      total: 245,
      categories: [
        { categoryId: 7, name: 'Vet', spent: 200 },
        { categoryId: 8, name: 'Clothing', spent: 45 },
      ],
      uncategorizedOut: 0,
      uncategorizedCount: 0,
      sentence: '2 categories have no target. It came to $245.00.',
    },
    later: null,
  };

  beforeEach(() => {
    TestBed.configureTestingModule({ providers: [provideZonelessChangeDetection()] });
    fixture = TestBed.createComponent(BudgetPlanComponent);
    state = new LoadState<BudgetPlan>('Could not add up the plan.');
    days = [];
    fixture.componentRef.setInput('plan', state);
    fixture.componentInstance.dayChange.subscribe((day) => days.push(day));
  });

  const show = (more: Partial<BudgetPlan> = {}) => {
    state.run(of({ ...plan, ...more }));
    fixture.detectChanges();
  };

  it('says how much of it is set aside in funds, and nothing where there are none', () => {
    show();
    expect(text()).not.toContain('set aside');
    const sentence =
      'Of that, $1,200.00 a year is set aside in 1 fund that builds up from year to year (Vehicles).';
    show({ spending: { ...plan.spending, setAside: { count: 1, perYear: 1200, sentence } } });
    expect(text()).toContain(sentence);
  });

  it('says what is planned, what came in, what is left, and from when', () => {
    show();
    expect(text()).toContain('This is the plan from Jan 1, 2027.');
    const figures = [...root().querySelectorAll('dl > div')].map((d) =>
      [...d.children].map((c) => c.textContent?.trim()),
    );
    expect(figures).toEqual([
      ['Planned spending', '$7,800.00 a year', plan.spending.sentence],
      ['What came in', '$60,000.00 a year', plan.income.sentence],
    ]);
    expect(text()).not.toContain('Expected income');
    expect(root().querySelector('.verdict')?.textContent?.trim()).toBe(plan.verdict);
    expect(root().querySelector('.warn')).toBeNull();
    expect(text()).not.toContain('There are no targets yet');
  });

  it('cautions, and does not fail, when more is planned than comes in', () => {
    show({ difference: -10, verdict: 'The plan is $10.00 a year more than comes in.' });
    expect(root().querySelector('.verdict.warn')?.textContent).toContain('$10.00 a year more');
    expect(root().querySelector('[role=alert]')).toBeNull();
  });

  it('names what the income figure is: a target, a rate, or nothing known', () => {
    show({ income: { ...plan.income, basis: 'targets' } });
    expect(label()).toBe('Expected income');
    show({ monthsOnRecord: 5 });
    expect(label()).toBe('What came in, as a yearly rate');
    show({ income: { ...plan.income, basis: 'none', perYear: null }, difference: null });
    expect(label()).toBe('Expected income');
    expect(text()).toContain('Not known');
    expect(text()).not.toContain('—');
  });

  it('folds the categories with no target under their count and total, largest first', () => {
    show();
    const list = root().querySelector<HTMLElement>('#not-planned')!;
    const fold = root().querySelector<HTMLButtonElement>('[aria-controls=not-planned]')!;
    expect(fold.textContent?.replace(/\s+/g, ' ')).toContain(
      '2 categories with no target, $245.00',
    );
    expect(list.hidden).toBe(true);
    fold.click();
    fixture.detectChanges();
    expect(list.hidden).toBe(false);
    expect([...list.querySelectorAll('li')].map((li) => li.textContent?.trim())).toEqual([
      expect.stringMatching(/^Vet\s*\$200\.00$/),
      expect.stringMatching(/^Clothing\s*\$45\.00$/),
    ]);
  });

  it('offers the plan from a later day, and the way back', () => {
    const sentence = '3 targets start later, the first on Feb 1, 2027. They are not in this plan.';
    show({ later: { count: 3, first: '2027-02-01', sentence } });
    expect(text()).toContain(sentence);
    expect(button('Show the earlier plan')).toBeUndefined();
    button('Show the plan from Feb 1, 2027')!.click();
    fixture.componentRef.setInput('day', '2027-02-01');
    fixture.detectChanges();
    button('Show the earlier plan')!.click();
    expect(days).toEqual(['2027-02-01', null]);
  });

  it('loading, failed and no targets are three different sentences', () => {
    state.run(NEVER);
    fixture.detectChanges();
    expect(text()).toContain('Adding up the plan.');
    expect(text()).not.toContain('no targets yet');

    state.run(throwError(() => new Error('down')));
    fixture.detectChanges();
    expect(root().querySelector('[role=alert]')?.textContent).toContain(
      'Could not add up the plan. Reload the page to try again.',
    );
    expect(text()).not.toContain('Adding up');
    expect(text()).not.toContain('no targets yet');

    show({ targetCount: 0, difference: null });
    expect(text()).toContain('There are no targets yet, so there is nothing to add up.');
    expect(text()).not.toContain('$');
    expect(root().querySelector('[role=alert]')).toBeNull();
  });
});
