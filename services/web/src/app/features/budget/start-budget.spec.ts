import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { of } from 'rxjs';
import { LoadState } from '../../core/load-state';
import { LedgerEntity } from '../../core/models';
import { StartBudgetComponent, StartedBudget } from './start-budget';

/** A budget from what was spent: shown, changed, and saved only when asked. */
describe('StartBudgetComponent', () => {
  let backend: HttpTestingController;
  let fixture: ReturnType<typeof TestBed.createComponent<StartBudgetComponent>>;
  let saved: StartedBudget[];

  const root = () => fixture.nativeElement as HTMLElement;
  const text = () => (root().textContent ?? '').replace(/\s+/g, ' ');
  const button = (label: string) =>
    [...root().querySelectorAll('button')].find((b) => b.textContent?.trim() === label);
  const box = (name: string) =>
    root().querySelector<HTMLInputElement>(`input[aria-label$="ly budget for ${name}"]`)!;
  const per = (name: string) =>
    root().querySelector<HTMLSelectElement>(`[aria-label="Per month or per year, for ${name}"]`)!;
  const choose = (name: string, cadence: string) => {
    per(name).value = cadence;
    per(name).dispatchEvent(new Event('change'));
    fixture.detectChanges();
  };
  const fold = () => root().querySelector<HTMLButtonElement>('[aria-controls=nothing-spent]');
  const folded = () => root().querySelector<HTMLElement>('#nothing-spent')!;
  const type = (name: string, value: string) => {
    box(name).value = value;
    box(name).dispatchEvent(new Event('input'));
    fixture.detectChanges();
  };

  const row = (categoryId: number, name: string, amounts: number[], proposed: number | null) => ({
    categoryId,
    name,
    parentName: null as string | null,
    amounts,
    average: proposed,
    proposed,
    proposedYearly: proposed === null ? null : Math.round(proposed * 1200) / 100,
    proposedCadence: 'monthly',
    cadenceReason: null as string | null,
    currentTarget: null as number | null,
    currentCadence: null as string | null,
    currentBuildsUp: false,
    currentFrom: null as string | null,
  });
  const proposal = {
    months: 3,
    ledgerEntityId: 1,
    window: [
      { month: '2026-09-01', onRecord: false },
      { month: '2026-10-01', onRecord: true },
      { month: '2026-11-01', onRecord: true },
    ],
    countedMonths: 2,
    categories: [
      row(1, 'Groceries', [0, 400, 167.4], 283.7),
      { ...row(2, 'Electric', [0, 90, 110], 100), parentName: 'Utilities' },
      {
        ...row(3, 'Rent', [0, 1500, 1500], 1500),
        currentTarget: 1450,
        currentCadence: 'monthly',
        currentFrom: '2026-10-01',
      },
      { ...row(4, 'Travel', [0, 0, -80], null), average: -40 },
      row(5, 'Pets', [0, 0, 0], null),
    ],
    uncategorizedOut: 60,
    uncategorizedCount: 1,
    summary: 'Each amount is the average of 2 full months. The month under way is left out.',
  };

  beforeEach(() => {
    // The day of the month decides where it starts.
    vi.useFakeTimers({ toFake: ['Date'] });
    vi.setSystemTime(new Date(2026, 11, 10, 12));
    TestBed.configureTestingModule({
      providers: [
        provideZonelessChangeDetection(),
        provideHttpClient(),
        provideHttpClientTesting(),
      ],
    });
    fixture = TestBed.createComponent(StartBudgetComponent);
    backend = TestBed.inject(HttpTestingController);
    const entities = new LoadState<LedgerEntity[]>('Could not load the sets of books.');
    entities.run(of([{ id: 1, name: 'Household', kind: 'personal', active: true }]));
    fixture.componentRef.setInput('entities', entities);
    saved = [];
    fixture.componentInstance.saved.subscribe((count) => saved.push(count));
    fixture.detectChanges();
  });

  afterEach(() => {
    vi.useRealTimers();
    backend.verify();
  });

  const request = () => backend.expectOne((r) => r.url === '/api/v1/targets/proposal');
  const begin = (answer: unknown = proposal) => {
    button('Show my average month')!.click();
    request().flush(answer as never);
    fixture.detectChanges();
  };

  it('asks for nothing until it is opened', () => {
    expect(text()).toContain('Start from what you actually spent');
    expect(text()).toContain('nothing is saved until you say so');
    expect(button('Save this budget')).toBeUndefined();
  });

  it('shows each amount beside the months it came from, and leaves the rest blank', () => {
    begin();
    expect(text()).toContain('The month under way is left out.');
    expect(text()).toContain('1 transaction worth $60.00 in those months has no category yet');
    expect(box('Groceries').value).toBe('283.70');
    expect(text()).toContain(
      'Average $283.70 a month, which is $3,404.40 a year. By month: Oct $400.00,Nov $167.40.',
    );
    // A month nobody has records for is not a month of nothing.
    expect(text()).not.toContain('Sep $');
    expect(text()).toContain('Electric under Utilities');

    // One that has a target is not replaced unless something is typed.
    expect(box('Rent').value).toBe('');
    expect(text()).toContain(
      'Its target is $1,450.00 a month already. An amount here replaces it from Dec 10, 2026.',
    );
    expect(box('Travel').value).toBe('');
    expect(text()).toContain('Refunds came to as much as the spending');
    // 283.70 + 100.00.
    expect(text()).toContain('This sets 2 monthly targets, $383.70 a month in all');
  });

  it('saves what the boxes say, all at once, and only when asked', () => {
    begin();
    type('Groceries', '250');
    type('Electric', '');
    type('Pets', '20.50');
    expect(text()).toContain('This sets 2 monthly targets, $270.50 a month in all');
    backend.expectNone('/api/v1/targets/all');

    button('Save this budget')!.click();
    const save = backend.expectOne('/api/v1/targets/all');
    expect(save.request.body).toEqual({
      targets: [
        {
          categoryId: 1,
          ledgerEntityId: 1,
          amount: '250',
          cadence: 'monthly',
          effectiveFrom: '2026-12-10',
        },
        {
          categoryId: 5,
          ledgerEntityId: 1,
          amount: '20.50',
          cadence: 'monthly',
          effectiveFrom: '2026-12-10',
        },
      ],
    });
    save.flush([{ id: 1 }, { id: 2 }]);
    fixture.detectChanges();
    expect(saved).toEqual([{ count: 2, from: '2026-12-10' }]);
    expect(text()).not.toContain('Groceries');
  });

  it('folds away what had nothing spent, with its count, and opens it with its empty boxes', () => {
    const quiet = {
      ...row(6, 'Garden', [0, 0, 0], null),
      currentTarget: 30,
      currentFrom: '2026-10-01',
    };
    const others = [row(5, 'Pets', [0, 0, 0], null), row(7, 'Trade shows', [0, 0, 0], null)];
    begin({ ...proposal, categories: [...proposal.categories.slice(0, 4), quiet, ...others] });
    expect(fold()!.textContent).toContain('2 categories with nothing spent in these months');
    expect(fold()!.getAttribute('aria-expanded')).toBe('false');
    expect(folded().hidden).toBe(true);
    const inside = () => [...folded().querySelectorAll('.name')].map((n) => n.textContent);
    // One with a target already has something to say, and so has one that refunds brought to nothing.
    expect(inside()).toEqual(['Pets', 'Trade shows']);

    fold()!.click();
    fixture.detectChanges();
    expect(folded().hidden).toBe(false);
    expect(fold()!.getAttribute('aria-expanded')).toBe('true');
    expect(box('Pets').value).toBe('');
  });

  it('has nothing to unfold when every category was spent on, and never calls unknown nothing', () => {
    begin({ ...proposal, categories: proposal.categories.slice(0, 2) });
    expect(fold()).toBeNull();
    button('Close without saving')!.click();
    fixture.detectChanges();
    begin({ ...proposal, countedMonths: 0, categories: [row(5, 'Pets', [0, 0, 0], null)] });
    expect(fold()!.textContent).toContain('1 category with no full month to go on');
    expect(text()).not.toContain('nothing spent');
  });

  describe('per month or per year', () => {
    const lumpy = {
      ...row(8, 'Computer equipment', [0, 0, 1000], 83.33),
      proposedYearly: 1000,
      proposedCadence: 'yearly',
      cadenceReason: 'spent in 3 of 12 months',
    };
    const means =
      'For things bought now and then. It is measured over the calendar year, so one big month is not over budget.';

    it('starts by the year where it was bought now and then, and says why', () => {
      begin({ ...proposal, categories: [proposal.categories[0], lumpy] });
      expect(per('Computer equipment').value).toBe('yearly');
      expect(box('Computer equipment').value).toBe('1000.00');
      expect(text()).toContain('By the year, because it was spent in 3 of 12 months.');
      expect(text()).toContain('Average $83.33 a month, which is $1,000.00 a year');
      expect(text()).toContain(means);
      expect(per('Groceries').value).toBe('monthly');
      expect(text()).toContain(
        'This sets 1 monthly target, $283.70 a month in all, and 1 yearly target, $1,000.00 a year in all, starting today, Dec 10, 2026, and used for all of December 2026.',
      );
    });

    it('says nothing about years while every row is by the month', () => {
      begin();
      expect(per('Groceries').value).toBe('monthly');
      expect(text()).not.toContain(means);
      expect(text()).not.toContain('By the year');
    });

    it('switches the same money, leaves a typed amount alone, and saves what was chosen', () => {
      begin({ ...proposal, categories: [...proposal.categories.slice(0, 2), lumpy] });
      choose('Groceries', 'yearly');
      expect(box('Groceries').value).toBe('3404.40');
      choose('Groceries', 'monthly');
      expect(box('Groceries').value).toBe('283.70');
      choose('Computer equipment', 'monthly');
      expect(box('Computer equipment').value).toBe('83.33');
      choose('Computer equipment', 'yearly');
      type('Electric', '1300');
      choose('Electric', 'yearly');
      expect(box('Electric').value).toBe('1300');

      button('Save this budget')!.click();
      const save = backend.expectOne('/api/v1/targets/all');
      expect(save.request.body.targets).toEqual([
        {
          categoryId: 1,
          ledgerEntityId: 1,
          amount: '283.70',
          cadence: 'monthly',
          effectiveFrom: '2026-12-10',
        },
        {
          categoryId: 2,
          ledgerEntityId: 1,
          amount: '1300',
          cadence: 'yearly',
          effectiveFrom: '2026-12-10',
        },
        {
          categoryId: 8,
          ledgerEntityId: 1,
          amount: '1000.00',
          cadence: 'yearly',
          effectiveFrom: '2026-12-10',
        },
      ]);
      save.flush([{ id: 1 }, { id: 2 }, { id: 3 }]);
      fixture.detectChanges();
      expect(saved).toEqual([{ count: 3, from: '2026-12-10' }]);
    });
  });

  describe('the day it starts', () => {
    const startOn = (day: 'now' | 'next') => {
      const component = fixture.componentInstance as unknown as Record<string, any>;
      component['from'].set(component['starts']()[day]);
      fixture.detectChanges();
    };

    it('is today through the 20th, and the 1st of next month after it', () => {
      vi.setSystemTime(new Date(2026, 11, 20, 12));
      begin();
      expect(text()).toContain('starting today, Dec 20, 2026, and used for all of December 2026.');
      button('Close without saving')!.click();
      fixture.detectChanges();
      vi.setSystemTime(new Date(2026, 11, 21, 12));
      begin();
      expect(text()).toContain('a month in all, starting Jan 1, 2027. A blank box sets nothing.');
      expect(text()).not.toContain('today');
      startOn('now');
      expect(text()).toContain('starting today, Dec 21, 2026');
    });

    it('is sent with every amount, and a target not begun on that day is replaced', () => {
      vi.setSystemTime(new Date(2026, 11, 28, 12));
      const later = { currentTarget: 250, currentCadence: 'monthly', currentFrom: '2027-01-01' };
      begin({ ...proposal, categories: [{ ...proposal.categories[0], ...later }] });
      expect(box('Groceries').value).toBe('');
      expect(text()).toContain(
        'Its target is $250.00 a month from Jan 1, 2027. An amount here replaces it.',
      );
      type('Groceries', '300');
      button('Save this budget')!.click();
      const save = backend.expectOne('/api/v1/targets/all');
      expect(save.request.body.targets).toEqual([
        {
          categoryId: 1,
          ledgerEntityId: 1,
          amount: '300',
          cadence: 'monthly',
          effectiveFrom: '2027-01-01',
        },
      ]);
      save.flush([{ id: 1 }]);
      expect(saved).toEqual([{ count: 1, from: '2027-01-01' }]);
    });

    it('says a target that builds up goes on doing so by the year, and stops by the month', () => {
      const fund = {
        currentTarget: 5000,
        currentCadence: 'yearly',
        currentBuildsUp: true,
        currentFrom: '2020-01-01',
        proposedCadence: 'yearly',
      };
      begin({ ...proposal, categories: [{ ...proposal.categories[0], ...fund }] });
      expect(text()).toContain('Its target is $5,000.00 a year, building up already.');
      expect(text()).toContain('It goes on building up.');
      const per = root().querySelector<HTMLSelectElement>('.entry select')!;
      per.value = 'monthly';
      per.dispatchEvent(new Event('change'));
      fixture.detectChanges();
      expect(text()).toContain('By the month it stops building up.');
      expect(text()).not.toContain('It goes on building up.');
    });

    it('says when a later target is in the way, and what to do', () => {
      const later = (currentFrom: string) => ({ currentTarget: 250, currentFrom });
      begin({
        ...proposal,
        categories: [
          { ...proposal.categories[0], ...later('2027-01-01') },
          { ...proposal.categories[1], ...later('2027-03-01') },
        ],
      });
      expect(text()).toContain('from Jan 1, 2027. To change it here, start on that day.');
      expect(text()).toContain('from Mar 1, 2027. To change it, use its row in Categories.');
      expect(text()).not.toContain('An amount here replaces it');
      startOn('next');
      expect(text()).toContain('from Jan 1, 2027. An amount here replaces it.');
      expect(text()).toContain('from Mar 1, 2027. To change it, use its row in Categories.');
    });
  });

  it('says which amount cannot be read, and only then', () => {
    begin();
    expect(text()).not.toContain('needs an amount');
    type('Groceries', 'lots');
    expect(text()).toContain('Groceries needs an amount in dollars and cents');
    expect(button('Save this budget')!.disabled).toBe(true);
    type('Groceries', '300');
    expect(text()).not.toContain('needs an amount');
    expect(button('Save this budget')!.disabled).toBe(false);
  });

  it('takes a comma between thousands, in the total and in what is sent', () => {
    begin();
    for (const wrong of ['84,31', '1,2', '1,2000']) {
      type('Groceries', wrong);
      expect(text()).toContain('Groceries needs an amount in dollars and cents');
    }
    type('Groceries', '1,200');
    expect(text()).not.toContain('needs an amount');
    expect(text()).toMatch(/\$1,[23]\d\d\.\d\d a month in all/);
    button('Save this budget')!.click();
    const sent = backend.expectOne('/api/v1/targets/all').request.body.targets;
    expect(sent.find((t: { categoryId: number }) => t.categoryId === 1).amount).toBe('1200');
  });

  it('reads out a refusal and keeps what was typed', () => {
    begin();
    type('Groceries', '250');
    expect(text()).not.toContain('Nothing was saved.');
    button('Save this budget')!.click();
    backend
      .expectOne('/api/v1/targets/all')
      .flush(
        { detail: 'A target for Groceries already starts on or after Dec 1, 2026.' },
        { status: 409, statusText: 'Conflict' },
      );
    fixture.detectChanges();
    expect(root().querySelector('[role="alert"]')?.textContent).toContain(
      'A target for Groceries already starts on or after Dec 1, 2026. Nothing was saved.',
    );
    expect(box('Groceries').value).toBe('250');
    expect(saved).toEqual([]);
  });

  it('works it out again for another number of months', () => {
    begin();
    const component = fixture.componentInstance as unknown as Record<string, any>;
    component['setMonths'](12);
    fixture.detectChanges();
    // Three months' figures never sit under "12".
    expect(text()).not.toContain('Groceries');
    const again = request();
    expect(again.request.params.get('months')).toBe('12');
    again.flush({ ...proposal, months: 12 });
    fixture.detectChanges();
    expect(text()).toContain('Groceries');
  });

  it('a failure is not an empty budget', () => {
    button('Show my average month')!.click();
    request().flush(null, { status: 500, statusText: 'Error' });
    fixture.detectChanges();
    expect(text()).toContain('Could not work out your averages.');
    expect(text()).not.toContain('There are no expense categories yet');
    expect(text()).not.toContain('Every box is blank');
  });
});
