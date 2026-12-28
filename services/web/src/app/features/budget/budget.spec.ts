import { BreakpointObserver } from '@angular/cdk/layout';
import { of } from 'rxjs';
import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { provideNativeDateAdapter } from '@angular/material/core';
import { MatSnackBar } from '@angular/material/snack-bar';
import { firstOfThisMonth } from '../../core/money';
import { BudgetComponent } from './budget';

/** What a row says when its target is not a yearly one. */
const noYear = {
  targetCadence: null,
  yearTarget: null,
  yearSpent: null,
  yearRemaining: null,
  yearCarriedIn: null,
};
/** What is said when no target builds up. */
const noFunds = { on: '2026-12-28', funds: [], sentence: 'No target builds up from year to year.' };

describe('BudgetComponent', () => {
  let backend: HttpTestingController;
  let component: Record<string, any>;
  let fixture: ReturnType<typeof TestBed.createComponent<BudgetComponent>>;

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        provideZonelessChangeDetection(),
        provideHttpClient(),
        provideHttpClientTesting(),
        provideNativeDateAdapter(),
      ],
    });
    fixture = TestBed.createComponent(BudgetComponent);
    component = fixture.componentInstance as unknown as Record<string, any>;
    backend = TestBed.inject(HttpTestingController);
  });

  // The plan has its own spec, and here only the tests about it answer for it.
  const plans = () => backend.match((r) => r.url === '/api/v1/targets/plan');
  // Its card has its own spec too.
  const funds = () => backend.match((r) => r.url === '/api/v1/targets/funds');
  afterEach(() => {
    plans();
    funds();
    backend.verify();
  });

  const text = () => (fixture.nativeElement as HTMLElement).textContent ?? '';

  it('reports income in its own words, never as spending', () => {
    // The view flips sign so that "spent" is positive, which makes a paycheque arrive negative;
    // unfiltered it read Spent -$3,000.00 / Remaining $6,000.00. Income has its own table.
    backend.expectOne('/api/v1/entities').flush([]);
    backend.expectOne('/api/v1/categories').flush([]);
    backend.expectOne('/api/v1/targets').flush([]);
    backend
      .expectOne((r) => r.url.startsWith('/api/v1/reports/spend-vs-target'))
      .flush([
        {
          month: '2026-08-01',
          categoryId: 2,
          categoryName: 'Salary',
          categoryKind: 'income',
          ledgerEntityId: 1,
          netAmount: -3000,
          targetAmount: 3000,
          remaining: 6000,
          transactionCount: 1,
          ...noYear,
        },
      ]);
    fixture.detectChanges();

    expect(text()).toContain('Income by month');
    expect(text()).toContain('Received');
    expect(text()).toContain('$3,000.00');
    expect(text()).not.toContain('-$3,000.00');
    expect(text()).not.toContain('$6,000.00');
  });

  it("names the books of a row that is not the household's, and only of that one", () => {
    // Two sets of books can each have a "Pay", and the list showed the same word twice.
    backend.expectOne('/api/v1/entities').flush([
      { id: 1, name: 'Personal', kind: 'personal', active: true },
      { id: 2, name: 'Example Studio', kind: 'business', active: true },
    ]);
    backend.expectOne('/api/v1/categories').flush([]);
    backend.expectOne('/api/v1/targets').flush([]);
    const pay = {
      month: '2026-08-01',
      categoryName: 'Pay',
      categoryKind: 'income',
      targetAmount: null,
      remaining: null,
      transactionCount: 1,
      ...noYear,
    };
    backend
      .expectOne((r) => r.url.startsWith('/api/v1/reports/spend-vs-target'))
      .flush([
        { ...pay, categoryId: 2, ledgerEntityId: 1, netAmount: -3000 },
        { ...pay, categoryId: 9, ledgerEntityId: 2, netAmount: -1200 },
      ]);
    fixture.detectChanges();

    const names = [...(fixture.nativeElement as HTMLElement).querySelectorAll('td.cell-main')].map(
      (cell) => cell.textContent?.replace(/\s+/g, ' ').trim(),
    );
    expect(names).toEqual(['Pay', 'Pay · Example Studio']);
  });

  it('with nothing to choose from, Set target is disabled and the empty states say so', () => {
    backend.expectOne('/api/v1/entities').flush([]);
    backend.expectOne('/api/v1/categories').flush([]);
    backend.expectOne('/api/v1/targets').flush([]);
    backend.expectOne((r) => r.url.startsWith('/api/v1/reports/spend-vs-target')).flush([]);
    fixture.detectChanges();

    const buttons = [...(fixture.nativeElement as HTMLElement).querySelectorAll('button')];
    const setTarget = buttons.find((b) => b.textContent?.includes('Set target'));
    expect(setTarget?.disabled).toBe(true);
    expect(text()).toContain('No targets set');
    expect(text()).toContain('No categories yet');
    expect(text()).toContain('so add a category first');
    expect(text()).not.toContain('Could not load the sets of books');
  });

  it('says why there is no set of books to choose when they could not be loaded', () => {
    backend.expectOne('/api/v1/entities').flush(null, { status: 500, statusText: 'Error' });
    backend
      .expectOne('/api/v1/categories')
      .flush([{ id: 1, name: 'Groceries', kind: 'expense', parentId: null, active: true }]);
    backend.expectOne('/api/v1/targets').flush([]);
    backend.expectOne((r) => r.url.startsWith('/api/v1/reports/spend-vs-target')).flush([]);
    fixture.detectChanges();

    const alert = (fixture.nativeElement as HTMLElement).querySelector('[role=alert]');
    expect(alert?.textContent).toContain('Could not load the sets of books.');
    expect(text()).not.toContain('so add a category first');
  });

  it('a failed spending request is a sentence, not "nothing categorized yet"', () => {
    backend.expectOne('/api/v1/entities').flush([]);
    backend.expectOne('/api/v1/categories').flush([]);
    backend.expectOne('/api/v1/targets').flush([]);
    backend
      .expectOne((r) => r.url.startsWith('/api/v1/reports/spend-vs-target'))
      .flush(null, { status: 500, statusText: 'Error' });
    fixture.detectChanges();

    expect(text()).toContain('Could not load spending history');
    expect(text()).not.toContain('Nothing categorized yet');
  });

  it('keeps income out of the spending table', () => {
    // The view flips sign so that "spent" is positive, which makes a paycheque arrive negative.
    // Unfiltered, it rendered Spent -$3,000.00 / Remaining $6,000.00 under "Spending by month".
    backend.expectOne('/api/v1/entities').flush([]);
    backend.expectOne('/api/v1/categories').flush([]);
    backend.expectOne('/api/v1/targets').flush([]);
    backend
      .expectOne((r) => r.url.startsWith('/api/v1/reports/spend-vs-target'))
      .flush([
        {
          month: '2026-08-01',
          categoryId: 1,
          categoryName: 'Groceries',
          categoryKind: 'expense',
          ledgerEntityId: 1,
          netAmount: 150,
          targetAmount: 400,
          remaining: 250,
          transactionCount: 3,
          ...noYear,
        },
        {
          month: '2026-08-01',
          categoryId: 2,
          categoryName: 'Salary',
          categoryKind: 'income',
          ledgerEntityId: 1,
          netAmount: -3000,
          targetAmount: 3000,
          remaining: 6000,
          transactionCount: 1,
          ...noYear,
        },
      ]);

    expect(component['recentSpend']().map((r: { categoryName: string }) => r.categoryName)).toEqual(
      ['Groceries'],
    );
    expect(
      component['recentIncome']().map((r: { categoryName: string }) => r.categoryName),
    ).toEqual(['Salary']);
    fixture.detectChanges();
    const bars = [
      ...(fixture.nativeElement as HTMLElement).querySelectorAll('app-category-bars li'),
    ].map((b) => b.textContent?.replace(/\s+/g, ' ').trim());
    expect(bars).toEqual(['Groceries $150.00 of $400.00']);
  });

  it('shows one month of spending at a time, the newest first, and another when chosen', () => {
    // Every month in one table was thousands of pixels of rows; this month was lost in it.
    const row = (month: string, name: string, amount: number) => ({
      month,
      categoryId: name.length,
      categoryName: name,
      categoryKind: 'expense',
      ledgerEntityId: 1,
      netAmount: amount,
      targetAmount: null,
      remaining: null,
      transactionCount: 1,
      ...noYear,
    });
    backend.expectOne('/api/v1/entities').flush([]);
    backend.expectOne('/api/v1/categories').flush([]);
    backend.expectOne('/api/v1/targets').flush([]);
    backend
      .expectOne((r) => r.url.startsWith('/api/v1/reports/spend-vs-target'))
      .flush([row('2026-07-01', 'Fuel', 41.5), row('2026-08-01', 'Groceries', 152.25)]);
    fixture.detectChanges();

    expect(text()).toContain('$152.25');
    expect(text()).not.toContain('$41.50');

    component['historyMonth'].set('2026-07-01');
    fixture.detectChanges();

    expect(text()).toContain('$41.50');
    expect(text()).not.toContain('$152.25');
  });

  it('sends the chosen start date and cadence rather than a hidden first-of-month', () => {
    backend
      .expectOne('/api/v1/entities')
      .flush([{ id: 1, name: 'Personal', kind: 'personal', active: true }]);
    backend
      .expectOne('/api/v1/categories')
      .flush([{ id: 5, name: 'Groceries', kind: 'expense', parentId: null, active: true }]);
    backend.expectOne('/api/v1/targets').flush([]);
    backend.expectOne((r) => r.url.startsWith('/api/v1/reports/spend-vs-target')).flush([]);

    component['targetForm'].setValue({
      categoryId: 5,
      ledgerEntityId: 1,
      amount: '1200',
      cadence: 'yearly',
      carriesForward: false,
      effectiveFrom: new Date(2026, 7, 15),
    });
    component['setTarget']();

    const request = backend.expectOne('/api/v1/targets');
    expect(request.request.body).toMatchObject({
      cadence: 'yearly',
      effectiveFrom: '2026-08-15',
      amount: '1200',
    });
    request.flush({ id: 1 });
    backend.match(() => true).forEach((r) => r.flush([]));
  });

  const category = (
    id: number,
    name: string,
    parentId: number | null = null,
    kind = 'expense',
  ) => ({
    id,
    name,
    kind,
    parentId,
    active: true,
  });
  /** Answers the screen's four requests, with these categories. */
  const load = (categories: unknown[]) => {
    backend.expectOne('/api/v1/categories').flush(categories);
    backend.expectOne('/api/v1/targets').flush([]);
    backend.expectOne((r) => r.url.startsWith('/api/v1/reports/spend-vs-target')).flush([]);
    fixture.detectChanges();
  };
  const labelled = <T extends HTMLElement>(label: string) =>
    (fixture.nativeElement as HTMLElement).querySelector<T>(`[aria-label="${label}"]`);
  const button = (label: string) =>
    [...(fixture.nativeElement as HTMLElement).querySelectorAll('button')].find(
      (b) => b.textContent?.trim() === label,
    );
  const options = (label: string) =>
    [...labelled<HTMLSelectElement>(label)!.options].map((o) => o.text.trim());
  const household = [
    category(1, 'Clothing'),
    category(2, 'Electric', 4),
    category(3, 'Pay', null, 'income'),
    category(4, 'Utilities'),
    category(5, 'Water', 4),
  ];

  it('lists each category under its parent, indented, and leaves none out', () => {
    backend.expectOne('/api/v1/entities').flush([]);
    load([...household, category(6, 'Stray', 99)]);

    const cells = [
      ...(fixture.nativeElement as HTMLElement).querySelectorAll<HTMLElement>('td.mat-column-name'),
    ];
    const read = cells.map((c) => (c.textContent ?? '').replace(/\s+/g, ' ').trim());
    expect(read).toEqual([
      'Clothing',
      expect.stringMatching(/^Stray under/),
      'Utilities',
      'Electric under Utilities',
      'Water under Utilities',
      'Pay',
    ]);
    expect(cells[3].classList).toContain('child');
    expect(cells[2].classList).not.toContain('child');
    // Nothing is being edited, so nothing of the editor is on the screen.
    expect(text()).not.toContain('Save category');
    expect(text()).not.toContain('Top level');
  });

  it('renames and moves in one request, offering only parents the server would take', () => {
    backend.expectOne('/api/v1/entities').flush([]);
    load(household);
    labelled('Edit Clothing')?.click();
    fixture.detectChanges();
    // Not itself, not the income category, not a category that is already under another.
    expect(options('Put Clothing under')).toEqual(['Top level', 'Under Utilities']);

    const name = labelled<HTMLInputElement>('New name for Clothing')!;
    name.value = ' Gas ';
    name.dispatchEvent(new Event('input'));
    const parent = labelled<HTMLSelectElement>('Put Clothing under')!;
    parent.value = '4';
    parent.dispatchEvent(new Event('change'));
    fixture.detectChanges();
    button('Save category')?.click();

    const request = backend.expectOne('/api/v1/categories/1');
    expect(request.request.method).toBe('PUT');
    expect(request.request.body).toEqual({ name: 'Gas', parentId: 4 });
    request.flush(category(1, 'Gas', 4));
    load([category(1, 'Gas', 4), ...household.slice(1)]);
    expect(text()).toContain('Gas');
    expect(text()).not.toContain('Clothing');
    expect(text()).not.toContain('Save category');
  });

  it('takes a category out from under its parent, and says why one with children stays', () => {
    backend.expectOne('/api/v1/entities').flush([]);
    load(household);
    labelled('Edit Utilities')?.click();
    fixture.detectChanges();
    expect(text()).toContain('It has categories under it, so it stays at the top level.');
    expect(labelled('Put Utilities under')).toBeNull();

    labelled('Edit Electric')?.click();
    fixture.detectChanges();
    expect(text()).not.toContain('It has categories under it');
    const parent = labelled<HTMLSelectElement>('Put Electric under')!;
    expect(parent.value).toBe('4');
    parent.value = '';
    parent.dispatchEvent(new Event('change'));
    button('Save category')?.click();
    const request = backend.expectOne('/api/v1/categories/2');
    expect(request.request.body).toEqual({ topLevel: true });
    request.flush(category(2, 'Electric'));
    load(household);
  });

  it('asks for a name, and reads out a refusal without losing what was typed', () => {
    const open = vi.spyOn(TestBed.inject(MatSnackBar), 'open');
    backend.expectOne('/api/v1/entities').flush([]);
    load(household);
    labelled('Edit Clothing')?.click();
    fixture.detectChanges();
    expect(text()).not.toContain('A category needs a name.');

    const name = labelled<HTMLInputElement>('New name for Clothing')!;
    name.value = ' ';
    name.dispatchEvent(new Event('input'));
    fixture.detectChanges();
    expect(text()).toContain('A category needs a name.');
    expect(button('Save category')?.disabled).toBe(true);

    name.value = 'Utilities';
    name.dispatchEvent(new Event('input'));
    fixture.detectChanges();
    expect(text()).not.toContain('A category needs a name.');
    button('Save category')?.click();
    const detail = 'There is already a category called "Utilities" at the top level.';
    backend
      .expectOne('/api/v1/categories/1')
      .flush({ detail }, { status: 409, statusText: 'Conflict' });
    fixture.detectChanges();
    expect(open).toHaveBeenCalledWith(detail, undefined, { duration: 6000 });
    expect(labelled<HTMLInputElement>('New name for Clothing')!.value).toBe('Utilities');
  });

  describe('a target typed on its own row', () => {
    const month = firstOfThisMonth();
    const next = '2199-01-01';
    const element = () => fixture.nativeElement as HTMLElement;
    const words = (e: Element | null | undefined) => e?.textContent?.replace(/\s+/g, ' ').trim();
    const cell = (table: string, column: string, name: string) => {
      const card = [...element().querySelectorAll('mat-card')].find(
        (c) => words(c.querySelector('h2')) === table,
      )!;
      const row = [...card.querySelectorAll('tr.mat-mdc-row')].find((r) =>
        words(r.querySelector('td'))?.startsWith(name),
      )!;
      return row.querySelector<HTMLElement>(`td.mat-column-${column}`)!;
    };
    const figure = (c: HTMLElement) => c.querySelector<HTMLButtonElement>('button.figure')!;
    const box = (c: HTMLElement) => c.querySelector<HTMLInputElement>('input');
    const press = (c: HTMLElement, key: string) => {
      box(c)!.dispatchEvent(new KeyboardEvent('keydown', { key, bubbles: true }));
      fixture.detectChanges();
    };
    const type = (c: HTMLElement, text: string) => {
      if (!box(c)) {
        figure(c).click();
        fixture.detectChanges();
      }
      box(c)!.value = text;
      box(c)!.dispatchEvent(new Event('input'));
      fixture.detectChanges();
    };
    const spent = (
      categoryId: number,
      categoryName: string,
      targetAmount: number | null,
      more: object = {},
    ) => ({
      month,
      categoryId,
      categoryName,
      categoryKind: 'expense',
      ledgerEntityId: 1,
      netAmount: 100,
      targetAmount,
      remaining: targetAmount === null ? null : targetAmount - 100,
      transactionCount: 1,
      ...noYear,
      ...more,
    });
    const target = (categoryId: number, amount: number, more: object = {}) => ({
      id: categoryId * 10,
      categoryId,
      ledgerEntityId: 1,
      amount,
      cadence: 'monthly',
      carriesForward: false,
      effectiveFrom: month,
      effectiveTo: null,
      note: null,
      ...more,
    });
    const income = { categoryKind: 'income', netAmount: -3000 };
    const answer = (targets: unknown[], spend: unknown[]) => {
      backend
        .expectOne('/api/v1/categories')
        .flush([category(1, 'Clothing'), category(2, 'Fuel'), category(3, 'Pay', null, 'income')]);
      backend.expectOne('/api/v1/targets').flush(targets);
      backend.expectOne((r) => r.url.startsWith('/api/v1/reports/spend-vs-target')).flush(spend);
      funds().forEach((request) => request.flush(noFunds));
      fixture.detectChanges();
    };
    const start = (
      targets: unknown[] = [target(1, 400)],
      spend: unknown[] = [
        spent(1, 'Clothing', 400),
        spent(2, 'Fuel', null),
        spent(3, 'Pay', null, income),
      ],
    ) => {
      backend.expectOne('/api/v1/entities').flush([
        { id: 2, name: 'Example Studio', kind: 'business', active: true },
        { id: 1, name: 'Personal', kind: 'personal', active: true },
      ]);
      answer(targets, spend);
    };

    it('saves on Enter, and every table shows the new figure', () => {
      start();
      const row = cell('Categories', 'target', 'Clothing');
      expect(words(figure(row))).toContain('$400.00');
      figure(row).click();
      fixture.detectChanges();
      expect(box(row)!.value).toBe('400.00');
      type(row, ' 450.5 ');
      press(row, 'Enter');

      const request = backend.expectOne('/api/v1/targets/this-month');
      expect(request.request.method).toBe('PUT');
      expect(request.request.body).toEqual({
        categoryId: 1,
        ledgerEntityId: 1,
        amount: '450.5',
        cadence: 'monthly',
      });
      request.flush(target(1, 450.5));
      answer(
        [target(1, 450.5)],
        [spent(1, 'Clothing', 450.5), spent(2, 'Fuel', null), spent(3, 'Pay', null, income)],
      );
      expect(box(row)).toBeNull();
      expect(words(cell('Categories', 'target', 'Clothing'))).toContain('$450.50');
      expect(words(cell('Spending by month', 'target', 'Clothing'))).toContain('$450.50');
      expect(words(cell('Spending by month', 'remaining', 'Clothing'))).toBe('$350.50');
      expect(words(cell('Targets in effect', 'amount', 'Clothing'))).toContain('$450.50');
      expect(text()).not.toContain('$400.00');
    });

    it('posts nothing on Escape, on Cancel, or when the figure was not changed', () => {
      start();
      const row = cell('Categories', 'target', 'Clothing');
      type(row, '999');
      press(row, 'Escape');
      expect(box(row)).toBeNull();
      type(row, '999');
      button('Cancel')?.click();
      fixture.detectChanges();
      expect(box(row)).toBeNull();
      figure(row).click();
      fixture.detectChanges();
      expect(box(row)!.value).toBe('400.00');
      press(row, 'Enter');
      expect(box(row)).toBeNull();
      expect(words(row)).toContain('$400.00');
      // afterEach: verify() fails on any request nobody expected.
    });

    it('refuses what is not dollars and cents, beside the box, and posts nothing', () => {
      start();
      const row = cell('Spending by month', 'target', 'Fuel');
      expect(words(figure(row))).toMatch(/^Set/);
      const sentence = 'Type an amount in dollars and cents, like 250 or 1200.00.';
      for (const wrong of ['abc', '-5', '12.345', '84,31', '1,2', '1,2000']) {
        type(row, wrong);
        expect(words(row)).not.toContain(sentence);
        press(row, 'Enter');
        expect(words(row.querySelector('[role=alert]'))).toBe(sentence);
      }
    });

    it('takes a comma between thousands, and sends the amount without it', () => {
      start();
      const row = cell('Categories', 'target', 'Fuel');
      type(row, '1,200.50');
      press(row, 'Enter');
      const request = backend.expectOne('/api/v1/targets/this-month');
      expect(request.request.body.amount).toBe('1200.50');
      request.flush(target(2, 1200.5));
      answer([], []);
    });

    /** Answers the save, and gives the screen its new rows. */
    const saveLater = (body: object) => {
      const request = backend.expectOne('/api/v1/targets');
      expect(request.request.method).toBe('POST');
      expect(request.request.body).toEqual({ ledgerEntityId: 1, effectiveFrom: next, ...body });
      return request;
    };

    it('changes a target that starts later on its own day, when none is in effect', () => {
      const open = vi.spyOn(TestBed.inject(MatSnackBar), 'open');
      const others = [
        target(1, 400),
        target(2, 470, { id: 21, effectiveFrom: '2199-06-01', cadence: 'yearly' }),
        target(3, 90, { ledgerEntityId: 2, effectiveFrom: next }),
      ];
      const spend = [spent(1, 'Clothing', 400), spent(2, 'Fuel', null)];
      start([...others, target(2, 450, { effectiveFrom: next, effectiveTo: '2199-06-01' })], spend);
      const row = cell('Categories', 'target', 'Fuel');
      expect(words(figure(row))).toMatch(/^\$450\.00 a month ?from Jan 1, 2199/);
      expect(figure(row).getAttribute('aria-label')).toBe(
        '$450.00 a month from Jan 1, 2199, change or remove this target for Fuel',
      );
      expect(words(cell('Spending by month', 'target', 'Fuel'))).toContain('from Jan 1, 2199');
      expect(words(cell('Categories', 'target', 'Clothing'))).not.toContain('from');
      // The other books' is not this row's.
      expect(words(figure(cell('Categories', 'target', 'Pay')))).toMatch(/^Set/);

      figure(row).click();
      fixture.detectChanges();
      expect(box(row)!.value).toBe('450.00');
      expect(box(row)!.getAttribute('aria-label')).toBe(
        'Monthly target for Fuel from Jan 1, 2199, in dollars',
      );
      expect(words(row)).toContain(
        'This is the target from Jan 1, 2199. Nothing changes before then. Empty it and save to remove it.',
      );
      expect(words(row)).not.toContain('Empty it and save to have no target.');
      press(row, 'Enter');
      expect(box(row)).toBeNull();
      // Not changed, so nothing was sent. Now it is.
      plans();
      type(row, '500');
      press(row, 'Enter');
      saveLater({ categoryId: 2, amount: '500', cadence: 'monthly' }).flush(target(2, 500));
      answer([...others, target(2, 500, { effectiveFrom: next })], spend);
      expect(open).toHaveBeenCalledWith('Fuel: $500.00 a month from Jan 1, 2199.', undefined, {
        duration: 3500,
      });
      expect(words(cell('Categories', 'target', 'Fuel'))).toContain('$500.00');
      expect(text()).not.toContain('$450.00');
      // The plan was added up again without a reload.
      expect(plans().length).toBe(1);
    });

    it('removes a target not begun when the box is emptied, and says why when it cannot', () => {
      const open = vi.spyOn(TestBed.inject(MatSnackBar), 'open');
      start([target(2, 450, { effectiveFrom: next })], [spent(2, 'Fuel', null)]);
      const row = cell('Categories', 'target', 'Fuel');
      type(row, '');
      press(row, 'Enter');
      const detail =
        'The target for Fuel began on Jan 1, 2199. Only a target that has not begun can be removed.';
      let request = backend.expectOne('/api/v1/targets/20');
      expect(request.request.method).toBe('DELETE');
      request.flush({ detail }, { status: 409, statusText: 'Conflict' });
      fixture.detectChanges();
      expect(words(row.querySelector('[role=alert]'))).toBe(detail);

      plans();
      press(row, 'Enter');
      request = backend.expectOne('/api/v1/targets/20');
      request.flush(null);
      answer([], [spent(2, 'Fuel', null)]);
      expect(open).toHaveBeenCalledWith(
        'Fuel: the target from Jan 1, 2199 is removed.',
        undefined,
        { duration: 3500 },
      );
      expect(words(figure(cell('Categories', 'target', 'Fuel')))).toMatch(/^Set/);
      expect(plans().length).toBe(1);
    });

    it('can still set one for this month alone, ahead of the later one', () => {
      start([target(2, 450, { effectiveFrom: next })], [spent(2, 'Fuel', null)]);
      const row = cell('Categories', 'target', 'Fuel');
      figure(row).click();
      fixture.detectChanges();
      button('Set one for this month instead')!.click();
      fixture.detectChanges();
      expect(box(row)!.value).toBe('');
      expect(button('Set one for this month instead')).toBeUndefined();
      expect(words(row)).toContain(
        'An amount here runs from this month until Jan 1, 2199. Then $450.00 a month starts, and ' +
          'this does not change it.',
      );
      type(row, '60');
      press(row, 'Enter');
      const request = backend.expectOne('/api/v1/targets/this-month');
      expect(request.request.body).toMatchObject({ categoryId: 2, amount: '60' });
      request.flush(target(2, 60));
      answer([], []);
    });

    it('with one in effect and one to come, changes each by its own button', () => {
      const open = vi.spyOn(TestBed.inject(MatSnackBar), 'open');
      const both = [
        target(1, 400, { effectiveTo: next }),
        target(1, 90, { id: 11, effectiveFrom: next, cadence: 'weekly' }),
      ];
      start(both, [spent(1, 'Clothing', 400)]);
      const row = cell('Categories', 'target', 'Clothing');
      const then = () => row.querySelector<HTMLButtonElement>('button.then')!;
      expect(words(figure(row))).toMatch(/^\$400\.00 a month/);
      expect(words(then())).toMatch(/^Then \$90\.00 a week from Jan 1, 2199/);
      figure(row).click();
      fixture.detectChanges();
      expect(box(row)!.value).toBe('400.00');
      press(row, 'Escape');

      then().click();
      fixture.detectChanges();
      expect(box(row)!.value).toBe('90.00');
      const per = row.querySelector('select')!;
      expect([...per.options].map((o) => o.text.trim())).toEqual(['a month', 'a year', 'a week']);
      expect(per.value).toBe('weekly');
      expect(words(row)).toContain(
        'Empty it and save to remove it, and the one in effect now carries on.',
      );
      expect(button('Set one for this month instead')).toBeUndefined();
      type(row, '95');
      press(row, 'Enter');
      saveLater({ categoryId: 1, amount: '95', cadence: 'weekly' }).flush(target(1, 95));
      answer(both, [spent(1, 'Clothing', 400)]);

      then().click();
      fixture.detectChanges();
      type(row, '');
      press(row, 'Enter');
      backend.expectOne('/api/v1/targets/11').flush(null);
      answer([target(1, 400)], [spent(1, 'Clothing', 400)]);
      expect(open).toHaveBeenLastCalledWith(
        'Clothing: the target from Jan 1, 2199 is removed. ' +
          'The one before it, $400.00 a month, carries on.',
        undefined,
        { duration: 6000 },
      );
      expect(then()).toBeNull();
    });

    it('changes one still to start in the list of targets, whatever its books', () => {
      start([target(3, 90, { ledgerEntityId: 2, effectiveFrom: next }), target(1, 400)], []);
      const card = element().querySelector('mat-card.targets')!;
      const [now, later] = [...card.querySelectorAll<HTMLElement>('td.mat-column-amount')];
      expect(figure(now)).toBeNull();
      // The heading over it says the day.
      expect(words(figure(later))).toMatch(/^\$90\.00 a month ?edit$/);
      expect(figure(later).getAttribute('aria-label')).toBe(
        '$90.00 a month from Jan 1, 2199, change or remove this expected amount for Pay',
      );
      figure(later).click();
      fixture.detectChanges();
      expect(words(later)).toContain('This is the expected amount from Jan 1, 2199.');
      expect(button('Set one for this month instead')).toBeUndefined();
      type(later, '95');
      press(later, 'Enter');
      saveLater({ categoryId: 3, ledgerEntityId: 2, amount: '95', cadence: 'monthly' }).flush(
        target(3, 95),
      );
      answer([], []);
    });

    it('says the form replaced one not begun, and reads out the refusal as the server wrote it', () => {
      const open = vi.spyOn(TestBed.inject(MatSnackBar), 'open');
      start([target(2, 450, { effectiveFrom: next })], []);
      const fill = (day: Date) => {
        component['targetForm'].setValue({
          categoryId: 2,
          ledgerEntityId: 1,
          amount: '25',
          cadence: 'weekly',
          carriesForward: false,
          effectiveFrom: day,
        });
        component['setTarget']();
      };
      fill(new Date(2199, 0, 1));
      saveLater({ categoryId: 2, amount: '25', cadence: 'weekly' }).flush(target(2, 25));
      answer([target(2, 25, { effectiveFrom: next, cadence: 'weekly' })], []);
      expect(open).toHaveBeenLastCalledWith(
        'Target set. It replaces the one that was to start Jan 1, 2199.',
        undefined,
        { duration: 3500 },
      );
      fill(new Date(2198, 0, 1));
      const detail = 'A target for Fuel already starts on Jan 1, 2199.';
      backend
        .expectOne('/api/v1/targets')
        .flush({ detail }, { status: 409, statusText: 'Conflict' });
      expect(open).toHaveBeenLastCalledWith(detail, undefined, { duration: 6000 });
    });

    it('says the day a whole budget starts, and adds the plan up again', () => {
      const open = vi.spyOn(TestBed.inject(MatSnackBar), 'open');
      start();
      plans();
      component['started']({ count: 25, from: next });
      answer([], []);
      expect(open).toHaveBeenCalledWith('25 targets set from Jan 1, 2199.', undefined, {
        duration: 3500,
      });
      expect(plans().length).toBe(1);
    });

    it('lists the targets still to start under the day they do, not as in effect', () => {
      start([target(1, 400), target(2, 450, { effectiveFrom: next })], []);
      const card = element().querySelector('mat-card.targets')!;
      const tables = [...card.querySelectorAll('table')];
      expect(tables.map((t) => words(t.querySelector('tbody')))).toEqual([
        expect.stringMatching(/^Clothing/),
        expect.stringMatching(/^Fuel/),
      ]);
      expect([...card.querySelectorAll('h3')].map(words)).toEqual(['Starting Jan 1, 2199']);
      expect(words(tables[1])).not.toContain('Since');
      expect(words(card)).not.toContain('None is in effect today.');
    });

    it('says none is in effect when every target is still to start', () => {
      start([target(2, 450, { effectiveFrom: next })], []);
      const card = element().querySelector('mat-card.targets')!;
      expect(words(card)).toMatch(/None is in effect today\. ?Starting Jan 1, 2199/);
      expect(words(card)).not.toContain('No targets set');
      expect(card.querySelectorAll('table').length).toBe(1);
    });

    it('does not offer Set in silence when the later targets could not be loaded', () => {
      backend
        .expectOne('/api/v1/entities')
        .flush([{ id: 1, name: 'Personal', kind: 'personal', active: true }]);
      backend.expectOne('/api/v1/categories').flush([category(1, 'Clothing')]);
      backend.expectOne('/api/v1/targets').flush(null, { status: 500, statusText: 'Error' });
      backend.expectOne((r) => r.url.startsWith('/api/v1/reports/spend-vs-target')).flush([]);
      fixture.detectChanges();
      expect(text()).toContain('Could not load the targets that start later');
    });

    it('adds the plan up again after a target is saved, and for another day when asked', () => {
      start();
      expect(plans().map((r) => r.request.params.get('on'))).toEqual([null]);
      const row = cell('Categories', 'target', 'Fuel');
      type(row, '55');
      press(row, 'Enter');
      backend.expectOne('/api/v1/targets/this-month').flush(target(2, 55));
      answer([], []);
      expect(plans().length).toBe(1);
      component['showPlan'](next);
      fixture.detectChanges();
      expect(text()).toContain('Adding up the plan.');
      expect(plans().map((r) => r.request.params.get('on'))).toEqual([next]);
    });

    it('says why the server refused, keeps what was typed, and the old figure stays', () => {
      start();
      const row = cell('Categories', 'target', 'Clothing');
      type(row, '500');
      button('Save')?.click();
      const detail = 'The change violates a data rule. Nothing was saved.';
      backend
        .expectOne('/api/v1/targets/this-month')
        .flush({ detail }, { status: 409, statusText: 'Conflict' });
      fixture.detectChanges();
      expect(words(row.querySelector('[role=alert]'))).toBe(detail);
      expect(box(row)!.value).toBe('500');
      press(row, 'Enter');
      backend
        .expectOne('/api/v1/targets/this-month')
        .flush(null, { status: 502, statusText: 'Bad gateway' });
      fixture.detectChanges();
      expect(words(row.querySelector('[role=alert]'))).toBe(
        'Could not save the target. Nothing was changed.',
      );
      press(row, 'Escape');
      expect(words(row)).toContain('$400.00');
      expect(words(row)).not.toContain('Could not save');
    });

    it('ends a target when the box is emptied, and says one set for later still starts', () => {
      const open = vi.spyOn(TestBed.inject(MatSnackBar), 'open');
      start([
        target(1, 400, { effectiveTo: next }),
        target(1, 600, { id: 11, effectiveFrom: next }),
      ]);
      const row = cell('Categories', 'target', 'Clothing');
      type(row, '');
      expect(words(row)).toContain('Empty it and save to have no target.');
      press(row, 'Enter');
      const request = backend.expectOne((r) => r.url === '/api/v1/targets/this-month');
      expect(request.request.method).toBe('DELETE');
      expect(request.request.params.toString()).toBe('categoryId=1&ledgerEntityId=1');
      request.flush(null);
      answer([], [spent(1, 'Clothing', null)]);
      expect(open).toHaveBeenCalledWith(
        'Clothing has no target from this month on. Spending is still tracked. ' +
          'The one set to start Jan 1, 2199 still does.',
        undefined,
        { duration: 6000 },
      );
      expect(words(figure(cell('Categories', 'target', 'Clothing')))).toMatch(/^Set/);
    });

    it("edits the household's on the category's row and the row's own books below", () => {
      start(
        [
          target(1, 300, { cadence: 'quarterly', effectiveFrom: '2020-01-01' }),
          target(1, 70, { id: 12, ledgerEntityId: 2 }),
        ],
        [spent(1, 'Clothing', 70, { ledgerEntityId: 2 }), spent(1, 'Clothing', 100)],
      );
      const row = cell('Categories', 'target', 'Clothing');
      expect(words(row)).toContain('$100.00');
      expect(words(row)).not.toContain('Example Studio');
      figure(row).click();
      fixture.detectChanges();
      expect(words(row)).toContain(
        'This one is for Personal. Example Studio has its own, which this does not change. ' +
          'It was set as $300.00 a quarter, and is shown by the month. A new amount here replaces it.',
      );
      press(row, 'Escape');

      const theirs = cell('Spending by month', 'target', 'Clothing · Example Studio');
      type(theirs, '80');
      press(theirs, 'Enter');
      const request = backend.expectOne('/api/v1/targets/this-month');
      expect(request.request.body).toEqual({
        categoryId: 1,
        ledgerEntityId: 2,
        amount: '80',
        cadence: 'monthly',
      });
      request.flush(target(1, 80, { ledgerEntityId: 2 }));
      answer([], []);
    });

    describe('by the year', () => {
      const yearly = (target: number, soFar: number, more: object = {}) => ({
        targetCadence: 'yearly',
        yearTarget: target,
        yearSpent: soFar,
        yearRemaining: target - soFar,
        yearCarriedIn: null,
        ...more,
      });
      const means = 'It is measured over the calendar year, so one big month is not over budget.';
      const choice = (c: HTMLElement) => c.querySelector<HTMLSelectElement>('select')!;
      const choose = (c: HTMLElement, per: string) => {
        choice(c).value = per;
        choice(c).dispatchEvent(new Event('change'));
        fixture.detectChanges();
      };
      const thisYear = [
        spent(1, 'Clothing', null, { netAmount: 1100, ...yearly(4800, 1115) }),
        spent(2, 'Fuel', 80),
      ];

      it('says how the year stands, and nothing over or under for the month', () => {
        start([target(1, 4800, { cadence: 'yearly' }), target(2, 80)], thisYear);
        const left = cell('Spending by month', 'remaining', 'Clothing');
        expect(words(left)).toBe('$1,115.00 of $4,800.00 this year, $3,685.00 left');
        expect(left.className).not.toMatch(/over|negative|positive|cell-none/);
        // Not "Left $1,115.00 of" on a phone.
        expect(left.hasAttribute('data-label')).toBe(false);
        expect(words(cell('Spending by month', 'spent', 'Clothing'))).toBe('$1,100.00');
        expect(words(cell('Spending by month', 'target', 'Clothing'))).toContain(
          '$4,800.00 a year',
        );
        expect(words(cell('Categories', 'target', 'Clothing'))).toContain('$4,800.00 a year');
        expect(words(cell('Targets in effect', 'amount', 'Clothing'))).toBe('$4,800.00 a year');
        // A twelfth of it is said nowhere, and the bar is held against nothing.
        expect(text()).not.toContain('$400.00');
        const bar = [...element().querySelectorAll('app-category-bars li')].map(words);
        expect(bar[0]).toBe('Clothing $1,100.00');
        // The monthly one beside it is still judged by the month.
        const fuel = cell('Spending by month', 'remaining', 'Fuel');
        expect(words(fuel)).toBe('-$20.00');
        expect(fuel.getAttribute('data-label')).toBe('Left');
      });

      it('is a caution, not a failure, once the year is over it', () => {
        start([], [spent(1, 'Clothing', null, yearly(1000, 1185, { month: '2020-07-01' }))]);
        const over = cell('Spending by month', 'remaining', 'Clothing');
        expect(words(over)).toBe('$1,185.00 of $1,000.00 in 2020, $185.00 over');
        expect(over.classList).toContain('over');
        expect(over.className).not.toContain('negative');
        expect(words(cell('Spending by month', 'target', 'Clothing'))).toBe('$1,000.00 a year');
      });

      it('says what came in of a yearly amount expected, with nothing left or over', () => {
        start(
          [],
          [
            spent(3, 'Pay', null, {
              ...income,
              ...yearly(60000, -10000, { yearRemaining: null }),
            }),
          ],
        );
        const expected = words(cell('Income by month', 'expected', 'Pay'));
        expect(expected).toContain('$60,000.00 a year');
        expect(expected).toMatch(/\$10,000\.00 of \$60,000\.00 this year$/);
      });

      it('edits a yearly target by the year, and it stays yearly', () => {
        const open = vi.spyOn(TestBed.inject(MatSnackBar), 'open');
        start([target(1, 4800, { cadence: 'yearly' })], thisYear);
        const row = cell('Categories', 'target', 'Clothing');
        figure(row).click();
        fixture.detectChanges();
        expect(box(row)!.value).toBe('4800.00');
        expect(box(row)!.getAttribute('aria-label')).toBe('Yearly target for Clothing, in dollars');
        expect(choice(row).selectedOptions[0].text).toBe('a year');
        expect(words(row)).toContain(means);
        type(row, '5000');
        press(row, 'Enter');
        const request = backend.expectOne('/api/v1/targets/this-month');
        expect(request.request.body).toEqual({
          categoryId: 1,
          ledgerEntityId: 1,
          amount: '5000',
          cadence: 'yearly',
          carriesForward: false,
        });
        request.flush(target(1, 5000, { cadence: 'yearly' }));
        answer([], []);
        expect(open).toHaveBeenCalledWith(
          'Clothing: $5,000.00 a year, from this month on.',
          undefined,
          { duration: 3500 },
        );
      });

      const fundMeans = 'What is not spent in a year is still there the next';
      const fundEnds = 'It stops building up from then on';
      const tick = (c: HTMLElement) => c.querySelector<HTMLInputElement>('input[type=checkbox]');
      /** 5,000 for the year and 3,500 carried in, less 6,000. */
      const fund = yearly(5000, 6000, { yearRemaining: 2500, yearCarriedIn: 3500 });

      it('reads a fund by what is left with what earlier years left, and only a fund', () => {
        start(
          [target(1, 5000, { cadence: 'yearly', carriesForward: true }), target(2, 80)],
          [spent(1, 'Clothing', null, fund), spent(2, 'Fuel', 80)],
        );
        const left = cell('Spending by month', 'remaining', 'Clothing');
        expect(words(left)).toBe(
          `$2,500.00 left in the fund: $5,000.00 for ${month.slice(0, 4)}, $3,500.00 carried in, $6,000.00 spent`,
        );
        expect(left.classList).not.toContain('over');
        expect(words(cell('Categories', 'target', 'Clothing'))).toMatch(/a year ?builds up/);
        expect(words(cell('Categories', 'target', 'Fuel'))).not.toContain('builds up');
        expect(words(cell('Targets in effect', 'amount', 'Clothing'))).toBe(
          '$5,000.00 a year, building up',
        );
      });

      it('says a fund is overdrawn in the colour of a caution', () => {
        const row = yearly(1000, 900, { yearRemaining: -100, yearCarriedIn: -200 });
        start([], [spent(1, 'Clothing', null, { ...row, month: '2020-07-01' })]);
        const over = cell('Spending by month', 'remaining', 'Clothing');
        expect(words(over)).toBe(
          'Fund overdrawn by $100.00: $1,000.00 for 2020, $200.00 overdrawn before, $900.00 spent',
        );
        expect(over.classList).toContain('over');
        expect(over.className).not.toContain('negative');
        expect(words(cell('Spending by month', 'target', 'Clothing'))).toBe(
          '$1,000.00 a year, building up',
        );
      });

      it('offers building up for a year only, and says which year is the first', () => {
        start();
        const row = cell('Categories', 'target', 'Clothing');
        figure(row).click();
        fixture.detectChanges();
        expect(tick(row)).toBeNull();
        choose(row, 'yearly');
        expect(tick(row)!.checked).toBe(false);
        expect(words(row)).not.toContain(fundMeans);
        tick(row)!.click();
        fixture.detectChanges();
        expect(words(row)).toContain(fundMeans);
        expect(words(row)).toContain(
          `Its first year is ${month.slice(0, 4)}: the whole amount, less everything spent since January 1`,
        );
        expect(words(row)).not.toContain(fundEnds);
        type(row, '5000');
        press(row, 'Enter');
        const request = backend.expectOne('/api/v1/targets/this-month');
        expect(request.request.body).toMatchObject({ cadence: 'yearly', carriesForward: true });
        request.flush(target(1, 5000, { cadence: 'yearly', carriesForward: true }));
        answer([], []);

        const pay = cell('Categories', 'target', 'Pay');
        figure(pay).click();
        fixture.detectChanges();
        choose(pay, 'yearly');
        expect(tick(pay)).toBeNull();
      });

      it('keeps a fund when its amount is changed, and says what turning it off does', () => {
        const open = vi.spyOn(TestBed.inject(MatSnackBar), 'open');
        const targets = [target(1, 5000, { cadence: 'yearly', carriesForward: true })];
        start(targets, [spent(1, 'Clothing', null, fund)]);
        const row = cell('Categories', 'target', 'Clothing');
        type(row, '5500');
        expect(tick(row)!.checked).toBe(true);
        expect(words(row)).not.toContain('Its first year is');
        expect(words(row)).toContain('What has built up ends with it.');
        press(row, 'Enter');
        let request = backend.expectOne('/api/v1/targets/this-month');
        expect(request.request.body).toMatchObject({ amount: '5500', carriesForward: true });
        request.flush(targets[0]);
        answer(targets, [spent(1, 'Clothing', null, fund)]);
        expect(open).toHaveBeenCalledWith(
          'Clothing: $5,500.00 a year, building up, from this month on.',
          undefined,
          { duration: 3500 },
        );

        // Turned off and nothing else changed, it is still a change.
        figure(row).click();
        fixture.detectChanges();
        expect(words(row)).not.toContain(fundEnds);
        tick(row)!.click();
        fixture.detectChanges();
        expect(words(row)).toContain(fundEnds);
        press(row, 'Enter');
        request = backend.expectOne('/api/v1/targets/this-month');
        expect(request.request.body).toMatchObject({ amount: '5000.00', carriesForward: false });
        request.flush(targets[0]);
        answer([], []);
      });

      it('changes a fund still to start on its own day, and keeps it one', () => {
        start(
          [target(2, 5000, { cadence: 'yearly', carriesForward: true, effectiveFrom: next })],
          [spent(2, 'Fuel', null)],
        );
        const row = cell('Categories', 'target', 'Fuel');
        expect(words(row)).toMatch(/\$5,000\.00 a year ?from Jan 1, 2199 ?builds up/);
        type(row, '4000');
        expect(tick(row)!.checked).toBe(true);
        press(row, 'Enter');
        const request = backend.expectOne('/api/v1/targets');
        expect(request.request.body).toMatchObject({
          amount: '4000',
          carriesForward: true,
          effectiveFrom: next,
        });
        request.flush(target(2, 4000));
        answer([], []);
      });

      it('starts a fund on a later day from the form, and the tick outlives a change of day', () => {
        start([target(1, 900, { cadence: 'yearly', carriesForward: true })], []);
        const form = element().querySelector<HTMLElement>('#unusual-target')!;
        const ticked = () => form.querySelector<HTMLInputElement>('input[type=checkbox]');
        const fill = (value: object) => {
          component['targetForm'].patchValue(value);
          fixture.changeDetectorRef.markForCheck();
          fixture.detectChanges();
        };
        fill({ categoryId: 2, amount: '5000' });
        expect(ticked()).toBeNull();
        fill({ cadence: 'yearly' });
        expect(ticked()!.checked).toBe(false);
        ticked()!.click();
        fill({ effectiveFrom: new Date(2199, 0, 1) });
        expect(ticked()!.checked).toBe(true);
        expect(words(form)).toContain('Its first year is 2199: the whole amount');
        expect(words(form)).not.toContain(fundEnds);

        // The one there already builds up, so its box says so before anybody looks.
        fill({ categoryId: 1 });
        expect(ticked()!.checked).toBe(true);
        expect(words(form)).not.toContain('Its first year is');
        ticked()!.click();
        fill({});
        expect(words(form)).toContain(fundEnds);

        fill({ categoryId: 2 });
        ticked()!.click();
        component['setTarget']();
        const request = backend.expectOne('/api/v1/targets');
        expect(request.request.body).toMatchObject({
          categoryId: 2,
          amount: '5000',
          cadence: 'yearly',
          carriesForward: true,
          effectiveFrom: next,
        });
        request.flush(target(2, 5000));
        answer([], []);
      });

      it('switches a monthly one to a year, and says the amount was for a month', () => {
        start();
        const row = cell('Categories', 'target', 'Clothing');
        const check = 'That amount was for a month. Check it before you save.';
        figure(row).click();
        fixture.detectChanges();
        expect(choice(row).selectedOptions[0].text).toBe('a month');
        expect(words(row)).not.toContain(means);
        expect(words(row)).not.toContain(check);
        choose(row, 'yearly');
        expect(words(row)).toContain(means);
        expect(words(row)).toContain(check);
        type(row, '4800');
        expect(words(row)).not.toContain(check);
        press(row, 'Enter');
        const request = backend.expectOne('/api/v1/targets/this-month');
        expect(request.request.body).toMatchObject({ amount: '4800', cadence: 'yearly' });
        request.flush(target(1, 4800, { cadence: 'yearly' }));
        answer([], []);
      });

      it('sends a change of period alone, and nothing for a period chosen beside no amount', () => {
        start([target(1, 4800, { cadence: 'yearly' })], thisYear);
        const row = cell('Categories', 'target', 'Clothing');
        figure(row).click();
        fixture.detectChanges();
        choose(row, 'monthly');
        press(row, 'Enter');
        const request = backend.expectOne('/api/v1/targets/this-month');
        expect(request.request.body).toMatchObject({ amount: '4800.00', cadence: 'monthly' });
        request.flush(target(1, 4800));
        answer([], []);

        const unset = cell('Categories', 'target', 'Fuel');
        figure(unset).click();
        fixture.detectChanges();
        choose(unset, 'yearly');
        press(unset, 'Enter');
        expect(box(unset)).toBeNull();
        // afterEach: verify() fails on any request nobody expected.
      });
    });

    it('sets what is expected on an income row, in its own words', () => {
      start();
      const row = cell('Income by month', 'expected', 'Pay');
      expect(figure(row).getAttribute('aria-label')).toBe('Set the expected amount for Pay');
      type(row, '3000');
      press(row, 'Enter');
      const request = backend.expectOne('/api/v1/targets/this-month');
      expect(request.request.body).toEqual({
        categoryId: 3,
        ledgerEntityId: 1,
        amount: '3000',
        cadence: 'monthly',
      });
      request.flush(target(3, 3000));
      answer([target(3, 3000)], [spent(3, 'Pay', 3000, income)]);
      expect(words(cell('Income by month', 'expected', 'Pay'))).toContain('$3,000.00');
      expect(words(cell('Categories', 'target', 'Pay'))).toContain('$3,000.00');
    });

    it('only reads the target of a finished month, and says where to change it', () => {
      start([target(1, 400)], [spent(1, 'Clothing', 400, { month: '2020-01-01' })]);
      const row = cell('Spending by month', 'target', 'Clothing');
      expect(words(row)).toBe('$400.00 a month');
      expect(figure(row)).toBeNull();
      expect(text()).toContain('A finished month keeps the target it had.');
    });

    it('keeps a box open on one row while another is saved', () => {
      start();
      const clothing = cell('Categories', 'target', 'Clothing');
      const fuel = cell('Categories', 'target', 'Fuel');
      type(clothing, '10');
      type(fuel, '55');
      press(clothing, 'Enter');
      backend.expectOne('/api/v1/targets/this-month').flush(target(1, 10));
      answer([target(1, 10)], [spent(1, 'Clothing', 10), spent(2, 'Fuel', null)]);
      expect(box(cell('Categories', 'target', 'Fuel'))!.value).toBe('55');
    });

    it('says the targets could not be loaded rather than offering to set them', () => {
      backend
        .expectOne('/api/v1/entities')
        .flush([{ id: 1, name: 'Personal', kind: 'personal', active: true }]);
      backend.expectOne('/api/v1/categories').flush([category(1, 'Clothing')]);
      backend.expectOne('/api/v1/targets').flush([]);
      backend
        .expectOne((r) => r.url.startsWith('/api/v1/reports/spend-vs-target'))
        .flush(null, { status: 500, statusText: 'Error' });
      fixture.detectChanges();
      expect(text()).toContain('Could not load the targets, so none are shown here.');
      expect(figure(cell('Categories', 'target', 'Clothing'))).toBeNull();
    });

    it('folds the form for unusual targets away until it is asked for', () => {
      start();
      expect(text()).not.toContain('Could not load the targets');
      const fold = element().querySelector<HTMLDetailsElement>('#unusual-target')!;
      expect(fold.open).toBe(false);
      expect(words(fold.querySelector('summary'))).toBe(
        'A weekly or quarterly target, or a later start',
      );
      expect(fold.querySelector('form')).not.toBeNull();
      fold.querySelector('summary')!.click();
      expect(fold.open).toBe(true);
    });

    const sections = () => [...element().querySelectorAll('h2')].map(words);
    const fold = (title: string) =>
      [...element().querySelectorAll('details')].find(
        (d) => words(d.querySelector('summary')) === title,
      )!;
    const startTitle = 'Start from what you actually spent';

    it('reads from whether it adds up, to the month, to the categories, and folds the rest', () => {
      start();
      expect(sections()).toEqual([
        'Does the plan add up?',
        'Spending by month',
        'Income by month',
        'Categories',
        startTitle,
        'Targets in effect',
        'Add a category',
        'A weekly or quarterly target, or a later start',
      ]);
      for (const title of sections().slice(4)) {
        expect(fold(title!).open, title).toBe(false);
      }
    });

    it('opens with starting from what was spent when there is no target, and stays put while used', () => {
      start([]);
      expect(sections().slice(0, 2)).toEqual([startTitle, 'Does the plan add up?']);
      expect(fold(startTitle).open).toBe(true);
      expect(sections().filter((title) => title === startTitle).length).toBe(1);

      // One target typed on a row must not move it, and lose what has been typed into it.
      const row = cell('Categories', 'target', 'Fuel');
      type(row, '55');
      press(row, 'Enter');
      backend.expectOne('/api/v1/targets/this-month').flush(target(2, 55));
      answer([target(2, 55)], []);
      expect(sections()[0]).toBe(startTitle);

      component['started']({ count: 1, from: month });
      answer([target(2, 55)], []);
      expect(sections()[0]).toBe('Does the plan add up?');
      expect(fold(startTitle).open).toBe(false);
    });

    it('folds the bars on a phone, where the rows under them say the same, and not on a desk', () => {
      start();
      const bars = () => element().querySelector('app-category-bars')!;
      expect(bars().closest('details')).toBeNull();

      vi.spyOn(TestBed.inject(BreakpointObserver), 'observe').mockReturnValue(
        of({ matches: true, breakpoints: {} }),
      );
      fixture = TestBed.createComponent(BudgetComponent);
      start();
      expect(bars().closest('details')!.open).toBe(false);
      expect(words(bars().closest('details')!.querySelector('summary'))).toBe('Show it as bars');
      expect(words(cell('Spending by month', 'spent', 'Clothing'))).toBe('$100.00');
    });

    it('says spending and income once each over their categories, not on every row', () => {
      start();
      const card = element().querySelector('mat-card.categories')!;
      expect([...card.querySelectorAll('h3')].map(words)).toEqual(['Spending', 'Income']);
      expect(words(card)).not.toMatch(/expense|\bincome\b/);
      const heads = [...card.querySelectorAll('th.mat-column-target')].map(words);
      expect(new Set(heads)).toEqual(new Set(['Target', 'Expected']));
    });

    it('never parts a category from the ones under it when the list is in two halves', () => {
      backend.expectOne('/api/v1/entities').flush([]);
      load(household);
      const halves = [...element().querySelectorAll('.halves')[0].children].map((half) =>
        [...half.querySelectorAll('td.mat-column-name')].map((c) => words(c)),
      );
      expect(halves).toEqual([
        ['Clothing'],
        ['Utilities', 'Electric under Utilities', 'Water under Utilities'],
      ]);
    });

    it('is a caution, not a failure, over a monthly target too', () => {
      start([target(1, 80)], [spent(1, 'Clothing', 80), spent(2, 'Fuel', 160)]);
      const over = cell('Spending by month', 'remaining', 'Clothing');
      expect(words(over)).toBe('-$20.00');
      expect(over.classList).toContain('over');
      expect(over.className).not.toContain('negative');
      const under = cell('Spending by month', 'remaining', 'Fuel');
      expect(words(under)).toBe('$60.00');
      expect(under.classList).not.toContain('over');
    });

    it('unfolds what could not be loaded, so the failure is not behind a closed heading', () => {
      backend.expectOne('/api/v1/entities').flush([]);
      backend.expectOne('/api/v1/categories').flush([]);
      backend.expectOne('/api/v1/targets').flush(null, { status: 500, statusText: 'Error' });
      backend.expectOne((r) => r.url.startsWith('/api/v1/reports/spend-vs-target')).flush([]);
      fixture.detectChanges();
      expect(fold('Targets in effect').open).toBe(true);
      expect(words(fold('Targets in effect'))).toContain('Could not load targets.');
      // Not knowing is not having none.
      expect(sections()[0]).toBe('Does the plan add up?');
    });
  });
});
