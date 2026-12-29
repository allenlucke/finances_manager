import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { provideNativeDateAdapter } from '@angular/material/core';
import { MatSnackBar } from '@angular/material/snack-bar';
import { firstOfThisMonth, isoDate, monthLabel } from '../../core/money';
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

/** The 1st of a month so many before this one. */
const monthsAgo = (n: number) =>
  isoDate(new Date(new Date().getFullYear(), new Date().getMonth() - n, 1))!;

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
    // unfiltered it read Spent -$3,000.00 / Remaining $6,000.00. Income has its own group.
    backend.expectOne('/api/v1/entities').flush([]);
    backend.expectOne('/api/v1/categories').flush([]);
    backend.expectOne('/api/v1/targets').flush([]);
    backend
      .expectOne((r) => r.url.startsWith('/api/v1/reports/spend-vs-target'))
      .flush([
        {
          month: monthsAgo(1),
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

    const named = (fixture.nativeElement as HTMLElement).querySelector('.by-month section.income');
    expect(named?.textContent).toContain('Income');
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
      month: monthsAgo(1),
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

    const page = fixture.nativeElement as HTMLElement;
    const read = (e: Element | null) => e?.textContent?.replace(/\s+/g, ' ').trim();
    expect(read(page.querySelector('.by-month .mine section.income td.mat-column-received'))).toBe(
      '$3,000.00',
    );
    const [others] = [...page.querySelectorAll('.by-month details.other-books')];
    expect(read(others.querySelector('summary'))).toBe(
      'Example Studio $0.00 spent, $1,200.00 received',
    );
    expect(read(others.querySelector('td.mat-column-name'))).toBe('Pay');
    expect(read(page.querySelector('.by-month .mine'))).not.toContain('Example Studio');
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

  it('keeps income out of the spending groups', () => {
    // The view flips sign so that "spent" is positive, which makes a paycheque arrive negative.
    // Unfiltered, it rendered Spent -$3,000.00 / Remaining $6,000.00 under "Spending by month".
    backend.expectOne('/api/v1/entities').flush([]);
    backend.expectOne('/api/v1/categories').flush([]);
    backend.expectOne('/api/v1/targets').flush([]);
    backend
      .expectOne((r) => r.url.startsWith('/api/v1/reports/spend-vs-target'))
      .flush([
        {
          month: monthsAgo(1),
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
          month: monthsAgo(1),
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
    const names = (group: string) =>
      [
        ...(fixture.nativeElement as HTMLElement).querySelectorAll(
          `.by-month .${group} td.mat-column-name`,
        ),
      ].map((cell) => cell.textContent?.trim());
    expect(names('monthly')).toEqual(['Groceries']);
    expect(names('income')).toEqual(['Salary']);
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
      .flush([row(monthsAgo(2), 'Fuel', 41.5), row(monthsAgo(1), 'Groceries', 152.25)]);
    fixture.detectChanges();

    const shown = () =>
      (fixture.nativeElement as HTMLElement).querySelector('.shown-month')!.textContent!;
    expect(shown()).toContain('$152.25');
    expect(shown()).not.toContain('$41.50');

    const pick = [
      ...(fixture.nativeElement as HTMLElement).querySelectorAll<HTMLElement>('button.pick'),
    ].find((b) => b.textContent?.trim() === monthLabel(monthsAgo(2)))!;
    expect(pick.getAttribute('aria-pressed')).toBe('false');
    pick.click();
    fixture.detectChanges();

    expect(pick.getAttribute('aria-pressed')).toBe('true');
    expect(shown()).toContain('$41.50');
    expect(shown()).not.toContain('$152.25');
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
  /** Opens a row's menu and presses one thing in it, as a person does. */
  const choose = (name: string, what: string) => {
    labelled<HTMLButtonElement>(`More for ${name}`)!.click();
    fixture.detectChanges();
    const items = [
      ...document.querySelectorAll<HTMLElement>('.mat-mdc-menu-panel [mat-menu-item]'),
    ];
    items
      .filter((item) => item.textContent?.includes(what))
      .at(-1)!
      .click();
    fixture.detectChanges();
  };
  const household = [
    category(1, 'Clothing'),
    category(2, 'Electric', 4),
    category(3, 'Pay', null, 'income'),
    category(4, 'Utilities'),
    category(5, 'Water', 4),
  ];

  it('lists each category after its parent, says which that is, and leaves none out', () => {
    backend.expectOne('/api/v1/entities').flush([]);
    load([...household, category(6, 'Stray', 99)]);

    const cells = [
      ...(fixture.nativeElement as HTMLElement).querySelectorAll<HTMLElement>('td.mat-column-name'),
    ];
    const read = cells.map((c) => (c.textContent ?? '').replace(/\s+/g, ' ').trim());
    expect(read).toEqual([
      'Clothing',
      'Stray',
      'Utilities',
      'Electric under Utilities',
      'Water under Utilities',
      'Pay',
    ]);
    // Nothing is being edited, so nothing of the editor is on the screen.
    expect(text()).not.toContain('Save category');
    expect(text()).not.toContain('Top level');
  });

  it('renames and moves in one request, offering only parents the server would take', () => {
    backend.expectOne('/api/v1/entities').flush([]);
    load(household);
    choose('Clothing', 'Rename or move');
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
    choose('Utilities', 'Rename or move');
    expect(text()).toContain('It has categories under it, so it stays at the top level.');
    expect(labelled('Put Utilities under')).toBeNull();

    choose('Electric', 'Rename or move');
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
    choose('Clothing', 'Rename or move');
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
    const places: Record<string, string> = {
      'Your budget': 'mat-card.categories',
      'The month': '.by-month app-budget-table.mine',
      'The other books': '.by-month .other-books',
    };
    const cell = (table: string, column: string, name: string) => {
      const row = [...element().querySelectorAll(`${places[table]} tr.mat-mdc-row`)].find((r) =>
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
      const row = cell('Your budget', 'target', 'Clothing');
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
      expect(words(cell('Your budget', 'target', 'Clothing'))).toContain('$450.50');
      expect(words(cell('The month', 'target', 'Clothing'))).toContain('$450.50');
      expect(words(cell('The month', 'left', 'Clothing'))).toBe('$350.50 left');
      expect(text()).not.toContain('$400.00');
    });

    it('posts nothing on Escape, on Cancel, or when the figure was not changed', () => {
      start();
      const row = cell('Your budget', 'target', 'Clothing');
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
      const row = cell('The month', 'target', 'Fuel');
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
      const row = cell('Your budget', 'target', 'Fuel');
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
      const row = cell('Your budget', 'target', 'Fuel');
      expect(words(figure(row))).toMatch(/^\$450\.00 a month ?from Jan 1, 2199/);
      expect(figure(row).getAttribute('aria-label')).toBe(
        '$450.00 a month from Jan 1, 2199, change or remove this target for Fuel',
      );
      expect(words(cell('The month', 'target', 'Fuel'))).toContain('from Jan 1, 2199');
      expect(words(cell('Your budget', 'target', 'Clothing'))).not.toContain('from');
      // The other books' is not this row's.
      expect(words(element().querySelector('mat-card.categories'))).not.toContain('Pay');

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
      expect(words(cell('Your budget', 'target', 'Fuel'))).toContain('$500.00');
      expect(text()).not.toContain('$450.00');
      // The plan was added up again without a reload.
      expect(plans().length).toBe(1);
    });

    it('removes a target not begun when the box is emptied, and says why when it cannot', () => {
      const open = vi.spyOn(TestBed.inject(MatSnackBar), 'open');
      start([target(2, 450, { effectiveFrom: next })], [spent(2, 'Fuel', null)]);
      const row = cell('Your budget', 'target', 'Fuel');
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
      expect(words(figure(cell('Your budget', 'target', 'Fuel')))).toMatch(/^Set/);
      expect(plans().length).toBe(1);
    });

    it('can still set one for this month alone, ahead of the later one', () => {
      start([target(2, 450, { effectiveFrom: next })], [spent(2, 'Fuel', null)]);
      const row = cell('Your budget', 'target', 'Fuel');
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
      const row = cell('Your budget', 'target', 'Clothing');
      const then = () => row.querySelector<HTMLButtonElement>('button.then')!;
      expect(words(figure(row))).toMatch(/^\$400\.00/);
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
      const [later] = [...card.querySelectorAll<HTMLElement>('td.mat-column-amount')];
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
      const others = target(1, 70, { id: 12, ledgerEntityId: 2 });
      start([target(1, 400), others, target(2, 450, { effectiveFrom: next })], []);
      const card = element().querySelector('mat-card.targets')!;
      const tables = [...card.querySelectorAll('table')];
      expect(tables.map((t) => words(t.querySelector('tbody')))).toEqual([
        expect.stringMatching(/^Clothing Example Studio \$70\.00/),
        expect.stringMatching(/^Fuel/),
      ]);
      // The household's own is in the budget above, and not a second time here.
      expect(words(card)).not.toContain('$400.00');
      expect([...card.querySelectorAll('h3')].map(words)).toEqual([
        'In effect in other books',
        'Starting Jan 1, 2199',
      ]);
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
      const row = cell('Your budget', 'target', 'Fuel');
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
      const row = cell('Your budget', 'target', 'Clothing');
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
      const row = cell('Your budget', 'target', 'Clothing');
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
      expect(words(figure(cell('Your budget', 'target', 'Clothing')))).toMatch(/^Set/);
    });

    it("edits the household's on the category's row and the row's own books below", () => {
      start(
        [
          target(1, 300, { cadence: 'quarterly', effectiveFrom: '2020-01-01' }),
          target(1, 70, { id: 12, ledgerEntityId: 2 }),
        ],
        [spent(1, 'Clothing', 70, { ledgerEntityId: 2 }), spent(1, 'Clothing', 100)],
      );
      const row = cell('Your budget', 'target', 'Clothing');
      expect(words(row)).toContain('$100.00');
      expect(words(row)).not.toContain('Example Studio');
      figure(row).click();
      fixture.detectChanges();
      expect(words(row)).toContain(
        'This one is for Personal. Example Studio has its own, which this does not change. ' +
          'It was set as $300.00 a quarter, and is shown by the month. A new amount here replaces it.',
      );
      press(row, 'Escape');

      const theirs = cell('The other books', 'target', 'Clothing');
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
        const left = cell('The month', 'left', 'Clothing');
        expect(words(left)).toBe('$3,685.00 left');
        expect(left.className).not.toMatch(/over|negative|positive|cell-none/);
        // The year's own figures, each in its column, and the month's nowhere among them.
        expect(words(cell('The month', 'spent', 'Clothing'))).toBe('$1,115.00');
        expect(words(cell('The month', 'target', 'Clothing'))).toContain('$4,800.00');
        expect(text()).not.toContain('$1,100.00');
        const row = cell('Your budget', 'target', 'Clothing');
        expect(row.closest('section')!.classList).toContain('yearly');
        expect(figure(row).getAttribute('aria-label')).toContain('$4,800.00 a year');
        expect(words(cell('Your budget', 'spent', 'Clothing'))).toBe('$1,115.00');
        expect(words(cell('Your budget', 'left', 'Clothing'))).toBe('$3,685.00 left');
        // A twelfth of it is said nowhere, and no bar is drawn against one.
        expect(text()).not.toContain('$400.00');
        // The monthly one beside it is still judged by the month.
        const fuel = cell('The month', 'left', 'Fuel');
        expect(words(fuel)).toBe('$20.00 over');
      });

      it('is a caution, not a failure, once the year is over it', () => {
        start([], [spent(1, 'Clothing', null, yearly(1000, 1185, { month: monthsAgo(1) }))]);
        const over = cell('The month', 'left', 'Clothing');
        expect(words(over)).toBe('$185.00 over');
        expect(words(cell('The month', 'spent', 'Clothing'))).toBe('$1,185.00');
        expect(over.classList).toContain('over');
        expect(over.className).not.toContain('negative');
        expect(words(cell('The month', 'target', 'Clothing'))).toBe('$1,000.00');
        expect(words(element().querySelector('.by-month section.yearly .sum'))).toContain(
          `$185.00 over of $1,000.00 for ${monthsAgo(1).slice(0, 4)}, at the end of`,
        );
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
        const expected = words(cell('The month', 'target', 'Pay'));
        expect(expected).toContain('$60,000.00');
        expect(words(cell('The month', 'received', 'Pay'))).toBe('$10,000.00 this year');
      });

      it('edits a yearly target by the year, and it stays yearly', () => {
        const open = vi.spyOn(TestBed.inject(MatSnackBar), 'open');
        start([target(1, 4800, { cadence: 'yearly' })], thisYear);
        const row = cell('Your budget', 'target', 'Clothing');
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
        const left = cell('The month', 'left', 'Clothing');
        expect(words(left)).toBe('$2,500.00 left');
        expect(words(cell('The month', 'carried', 'Clothing'))).toBe('$3,500.00');
        expect(words(cell('The month', 'spent', 'Clothing'))).toBe('$6,000.00');
        expect(left.classList).not.toContain('over');
        const built = figure(cell('Your budget', 'target', 'Clothing'));
        expect(built.closest('section')!.classList).toContain('funds');
        expect(built.getAttribute('aria-label')).toContain('a year, building up');
        const fuel = figure(cell('Your budget', 'target', 'Fuel'));
        expect(fuel.closest('section')!.classList).toContain('monthly');
        expect(fuel.getAttribute('aria-label')).not.toContain('building up');
      });

      it('says a fund is overdrawn in the colour of a caution', () => {
        const row = yearly(1000, 900, { yearRemaining: -100, yearCarriedIn: -200 });
        start([], [spent(1, 'Clothing', null, { ...row, month: monthsAgo(1) })]);
        const over = cell('The month', 'left', 'Clothing');
        expect(words(over)).toBe('$100.00 over');
        expect(words(cell('The month', 'carried', 'Clothing'))).toBe('-$200.00');
        expect(words(cell('The month', 'name', 'Clothing'))).toBe('Clothing Overdrawn by $100.00.');
        expect(over.classList).toContain('over');
        expect(over.className).not.toContain('negative');
        expect(words(cell('The month', 'target', 'Clothing'))).toBe('$1,000.00');
      });

      it('offers building up for a year only, and says which year is the first', () => {
        start();
        const row = cell('Your budget', 'target', 'Clothing');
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
        answer([], [spent(3, 'Pay', null, income)]);

        const pay = cell('Your budget', 'target', 'Pay');
        figure(pay).click();
        fixture.detectChanges();
        choose(pay, 'yearly');
        expect(tick(pay)).toBeNull();
      });

      it('keeps a fund when its amount is changed, and says what turning it off does', () => {
        const open = vi.spyOn(TestBed.inject(MatSnackBar), 'open');
        const targets = [target(1, 5000, { cadence: 'yearly', carriesForward: true })];
        start(targets, [spent(1, 'Clothing', null, fund)]);
        const row = cell('Your budget', 'target', 'Clothing');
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
        const row = cell('Your budget', 'target', 'Fuel');
        // The day and the kind are said once, over it, and on the button for who cannot see that.
        expect(words(figure(row))).toMatch(/^\$5,000\.00 ?edit$/);
        expect(row.closest('section')!.classList).toContain('funds');
        expect(figure(row).getAttribute('aria-label')).toContain(
          '$5,000.00 a year, building up from Jan 1, 2199',
        );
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
        const row = cell('Your budget', 'target', 'Clothing');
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
        const row = cell('Your budget', 'target', 'Clothing');
        figure(row).click();
        fixture.detectChanges();
        choose(row, 'monthly');
        press(row, 'Enter');
        const request = backend.expectOne('/api/v1/targets/this-month');
        expect(request.request.body).toMatchObject({ amount: '4800.00', cadence: 'monthly' });
        request.flush(target(1, 4800));
        answer([], [spent(2, 'Fuel', null)]);

        const unset = cell('Your budget', 'target', 'Fuel');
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
      const row = cell('The month', 'target', 'Pay');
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
      expect(words(cell('The month', 'target', 'Pay'))).toContain('$3,000.00');
      expect(words(cell('Your budget', 'target', 'Pay'))).toContain('$3,000.00');
    });

    it('only reads the target of a finished month, and says where to change it', () => {
      start([target(1, 400)], [spent(1, 'Clothing', 400, { month: monthsAgo(1) })]);
      const row = cell('The month', 'target', 'Clothing');
      expect(words(row)).toBe('$400.00');
      expect(figure(row)).toBeNull();
      expect(text()).toContain('A finished month keeps the target it had.');
    });

    it('keeps a box open on one row while another is saved', () => {
      start();
      const clothing = cell('Your budget', 'target', 'Clothing');
      const fuel = cell('Your budget', 'target', 'Fuel');
      type(clothing, '10');
      type(fuel, '55');
      press(clothing, 'Enter');
      backend.expectOne('/api/v1/targets/this-month').flush(target(1, 10));
      answer([target(1, 10)], [spent(1, 'Clothing', 10), spent(2, 'Fuel', null)]);
      expect(box(cell('Your budget', 'target', 'Fuel'))!.value).toBe('55');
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
      expect(words(cell('Your budget', 'name', 'Clothing'))).toBe('Clothing');
      expect(cell('Your budget', 'target', 'Clothing')).toBeNull();
      // Not knowing is not having none.
      expect([...element().querySelectorAll('.categories h3')].map(words)).toEqual(['Categories']);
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

    it('reads from whether it adds up, to the budget, and folds the rest', () => {
      start();
      expect(sections()).toEqual([
        'Does the plan add up?',
        'Your budget',
        'Month by month',
        'One category against its target',
        startTitle,
        'Add a category',
        'A weekly or quarterly target, or a later start',
        'Targets that have ended or start later',
      ]);
      for (const title of sections().slice(2)) {
        expect(fold(title!).open, title).toBe(false);
      }
    });

    it('opens with starting from what was spent when there is no target, and stays put while used', () => {
      start([]);
      expect(sections().slice(0, 2)).toEqual([startTitle, 'Does the plan add up?']);
      expect(fold(startTitle).open).toBe(true);
      expect(sections().filter((title) => title === startTitle).length).toBe(1);

      // One target typed on a row must not move it, and lose what has been typed into it.
      const row = cell('Your budget', 'target', 'Fuel');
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

    const headings = () =>
      [...element().querySelectorAll('.categories .group-head')].map((head) => words(head));
    const group = (key: string) => element().querySelector<HTMLElement>(`section.${key}`)!;
    const budgetNames = (within: Element) =>
      [...within.querySelectorAll('td.mat-column-name')].map(words);
    const yearly = { cadence: 'yearly' };
    const notJudged = 'Nothing is judged until';

    it('before it begins, says so once and shows only the targets, by their kind', () => {
      const from = { effectiveFrom: next };
      start(
        [
          target(1, 400, from),
          target(2, 5000, { ...from, ...yearly, carriesForward: true }),
          target(3, 3000, from),
        ],
        [],
      );
      // The plan over it says the day, so this says it only when that could not be loaded.
      expect(text()).not.toContain(notJudged);
      plans().forEach((r) => r.flush(null, { status: 500, statusText: 'Error' }));
      fixture.detectChanges();
      expect(words(element().querySelector('.not-begun'))).toBe(
        'Nothing is judged until it starts on Jan 1, 2199.',
      );
      expect(headings()).toEqual([
        'Every month $400.00 a month',
        'Funds that build up $5,000.00 a year',
        'Income $3,000.00 expected a month',
      ]);
      // No column of zeros and dashes for what nothing is held against yet.
      const table = element().querySelector('mat-card.categories')!;
      expect(table.querySelector('.mat-column-spent, .mat-column-left, .bar')).toBeNull();
      expect(words(table)).not.toContain('—');
      expect(words(group('monthly'))).not.toContain('from Jan 1, 2199');
      expect(words(group('funds'))).toContain(
        'It has not begun. Its first year is 2199, and nothing before that counts.',
      );
    });

    it('says so of the first when the rest start later, and leaves those out of the total', () => {
      start(
        [target(1, 400, { effectiveFrom: next }), target(2, 60, { effectiveFrom: '2199-06-01' })],
        [],
      );
      plans().forEach((r) => r.flush(null, { status: 500, statusText: 'Error' }));
      fixture.detectChanges();
      expect(words(element().querySelector('.not-begun'))).toContain(
        'Nothing is judged until the first of it starts on Jan 1, 2199.',
      );
      expect(headings()[0]).toBe('Every month $400.00 a month');
      expect(words(group('monthly'))).toContain('Not in the total, because it starts later: Fuel.');
      expect(words(cell('Your budget', 'target', 'Fuel'))).toContain('from Jun 1, 2199');
    });

    it('never adds a target by the week to a month of the others, and names it', () => {
      const from = { effectiveFrom: next };
      start([target(1, 400, from), target(2, 25, { ...from, cadence: 'weekly' })], []);
      expect(headings()[0]).toBe('Every month $400.00 a month');
      expect(words(group('monthly'))).toContain(
        'Not in the total, because it is not set by the month: Fuel.',
      );
      expect(words(cell('Your budget', 'target', 'Fuel'))).toContain('$25.00 a week');
    });

    it('once in effect, gives each kind its own heading with what is left of it', () => {
      const year = {
        targetCadence: 'yearly',
        yearTarget: 1000,
        yearSpent: 1185,
        yearRemaining: -185,
      };
      start(
        [target(1, 80), target(2, 1000, yearly), target(3, 3000)],
        [
          spent(1, 'Clothing', 120.1, { netAmount: 100.05, remaining: 20.05 }),
          spent(2, 'Fuel', null, year),
          spent(3, 'Pay', 3000, income),
        ],
      );
      expect(text()).not.toContain(notJudged);
      const name = new Date().toLocaleString('en-US', { month: 'long' });
      expect(headings()).toEqual([
        `Every month $20.05 left of $120.10 for ${name}`,
        `Over the year $185.00 over of $1,000.00 for ${month.slice(0, 4)}`,
        'Income $3,000.00 expected a month',
      ]);
      expect(group('monthly').querySelector('.over')).toBeNull();
      expect(group('yearly').querySelector('.sum.over')).not.toBeNull();
      expect(words(cell('Your budget', 'left', 'Fuel'))).toBe('$185.00 over');
      expect(cell('Your budget', 'left', 'Fuel').classList).toContain('over');
      expect(words(cell('Your budget', 'received', 'Pay'))).toBe('$3,000.00');
      expect(words(element().querySelector('mat-card.categories'))).not.toContain('Not begun');
    });

    it('keeps the figure that matters on the first line of a phone, and labels the rest', () => {
      start([target(1, 400)], [spent(1, 'Clothing', 400)]);
      const left = cell('Your budget', 'left', 'Clothing');
      expect(left.classList).toContain('cell-figure');
      expect(words(left)).toBe('$300.00 left');
      expect(cell('Your budget', 'spent', 'Clothing').getAttribute('data-label')).toBe('Spent');
      const figureCell = cell('Your budget', 'target', 'Clothing');
      expect(figureCell.getAttribute('data-label')).toBe('Target');
      for (const kept of [left, figureCell, cell('Your budget', 'spent', 'Clothing')]) {
        expect(kept.className).not.toMatch(/cell-(wide|none)/);
      }
    });

    it('before it begins, the target is the figure on the first line', () => {
      start([target(1, 400, { effectiveFrom: next })], []);
      const only = cell('Your budget', 'target', 'Clothing');
      expect(only.classList).toContain('cell-figure');
      expect(words(only)).toContain('$400.00');
      expect(only.hasAttribute('data-label')).toBe(false);
    });

    const notPlanned = (monthsOnRecord = 12) => ({
      targetCount: 0,
      monthsOnRecord,
      later: null,
      spending: { perYear: 0, categories: [] },
      notPlanned: {
        total: 245,
        categories: [
          { categoryId: 4, name: 'Vet', spent: 200 },
          { categoryId: 2, name: 'Fuel', spent: 45 },
        ],
      },
    });
    const withVet = () => {
      backend
        .expectOne('/api/v1/entities')
        .flush([{ id: 1, name: 'Personal', kind: 'personal', active: true }]);
      backend
        .expectOne('/api/v1/categories')
        .flush([
          category(1, 'Clothing'),
          category(2, 'Fuel'),
          category(4, 'Vet'),
          category(5, 'Toys'),
        ]);
      backend.expectOne('/api/v1/targets').flush([target(1, 400)]);
      backend
        .expectOne((r) => r.url.startsWith('/api/v1/reports/spend-vs-target'))
        .flush([
          spent(1, 'Clothing', 400),
          spent(2, 'Fuel', null, { month: monthsAgo(3) }),
          spent(4, 'Vet', null, { month: monthsAgo(3) }),
          // This month only, which is in no full month.
          spent(5, 'Toys', null),
        ]);
      fixture.detectChanges();
    };
    const rest = () => element().querySelector<HTMLDetailsElement>('details.no-target')!;

    it('folds the categories with no target under their count and total, largest first', () => {
      withVet();
      // The plan has not answered, so there is a count and no total.
      expect(words(rest().querySelector('summary'))).toBe('No target 3 categories');
      plans().forEach((request) => request.flush(notPlanned()));
      fixture.detectChanges();
      expect(rest().open).toBe(false);
      expect(words(rest().querySelector('summary'))).toBe(
        'No target 2 categories, $245.00 in the last 12 full months',
      );
      expect(budgetNames(rest())).toEqual(['Vet', 'Fuel', 'Toys']);
      expect(words(cell('Your budget', 'lately', 'Vet'))).toBe('$200.00');
      expect(words(rest())).toContain(
        "1 more that came to nothing in the household's books in the last 12 full months",
      );
    });

    it('does not call a shorter record twelve months', () => {
      withVet();
      plans().forEach((request) => request.flush(notPlanned(5)));
      fixture.detectChanges();
      expect(words(rest().querySelector('summary'))).toBe(
        'No target 2 categories, $245.00 in the 5 full months on record',
      );
    });

    it('opens the categories with no target when there is no target at all', () => {
      start([]);
      expect(rest().open).toBe(true);
    });

    describe('funds', () => {
      // 3,500 + 5,000 - 6,000 = 2,500.
      const vehicles = {
        categoryId: 1,
        name: 'Clothing',
        ledgerEntityId: 1,
        books: 'Personal',
        perYear: 5000,
        since: '2027-01-01',
        begun: true,
        year: 2028,
        carriedIn: 3500,
        added: 5000,
        spent: 6000,
        left: 2500,
        sentence: '',
      };
      const sentence =
        'This is a plan and not an account. The money itself is wherever the household keeps its cash.';
      const standing = (more: object = {}) =>
        spent(1, 'Clothing', null, {
          targetCadence: 'yearly',
          yearTarget: 5000,
          yearSpent: 6000,
          yearRemaining: 2500,
          yearCarriedIn: 3500,
          ...more,
        });
      const targets = [target(1, 5000, { ...yearly, carriesForward: true })];
      const open = (rows: unknown[], ...list: object[]) => {
        backend.expectOne('/api/v1/entities').flush([
          { id: 2, name: 'Example Studio', kind: 'business', active: true },
          { id: 1, name: 'Personal', kind: 'personal', active: true },
        ]);
        backend.expectOne('/api/v1/categories').flush([category(1, 'Clothing')]);
        backend.expectOne('/api/v1/targets').flush(targets);
        backend.expectOne((r) => r.url.startsWith('/api/v1/reports/spend-vs-target')).flush(rows);
        funds().forEach((request) => request.flush({ on: '2028-06-30', funds: list, sentence }));
        fixture.detectChanges();
      };
      const read = (name: string) =>
        ['carried', 'spent', 'left'].map((column) => words(cell('Your budget', column, name)));

      it('shows what was carried in, spent and left, and says once it is not an account', () => {
        open([standing()], vehicles);
        expect(read('Clothing')).toEqual(['$3,500.00', '$6,000.00', '$2,500.00 left']);
        expect(words(cell('Your budget', 'name', 'Clothing'))).toBe(
          'Clothing Building up since Jan 1, 2027',
        );
        expect(headings()).toEqual([
          `Funds that build up $2,500.00 left with $5,000.00 added for ${month.slice(0, 4)}`,
        ]);
        expect(words(group('funds'))).toContain(
          "What a year does not use is still there the next, with the new year's amount on top.",
        );
        expect(text().split(sentence).length).toBe(2);
        expect(text()).not.toContain('Overdrawn');
      });

      it('says an overdrawn one is, as a caution, and what next year does about it', () => {
        open([standing({ yearRemaining: -500, yearCarriedIn: -200 })], vehicles);
        expect(read('Clothing')).toEqual(['-$200.00', '$6,000.00', '$500.00 over']);
        const name = cell('Your budget', 'name', 'Clothing');
        expect(words(name.querySelector('.over'))).toBe(
          "Overdrawn by $500.00. Next year's amount goes to that first.",
        );
        expect(element().querySelector('.categories [role=alert]')).toBeNull();
      });

      it("names the books of one that is not the household's, and only reads it", () => {
        const theirs = { ...vehicles, ledgerEntityId: 2, books: 'Example Studio', categoryId: 9 };
        open([standing()], vehicles, { ...theirs, name: 'Kiln' });
        expect(words(cell('Your budget', 'name', 'Kiln'))).toContain('Kiln · Example Studio');
        expect(figure(cell('Your budget', 'target', 'Kiln'))).toBeNull();
        expect(words(cell('Your budget', 'target', 'Kiln'))).toBe('$5,000.00');
        expect(words(cell('Your budget', 'name', 'Clothing'))).not.toContain('Personal');
      });

      it('has no heading when no target builds up, and says when they could not be loaded', () => {
        start();
        expect(text()).not.toContain('Funds that build up');
        component['reload']();
        funds().forEach((r) => r.flush(null, { status: 500, statusText: 'Error' }));
        answer([target(1, 400)], [spent(1, 'Clothing', 400)]);
        expect(words(element().querySelector('.categories [role=alert]'))).toBe(
          'Could not load the funds that build up. Reload the page to try again.',
        );
      });
    });

    describe('which categories are listed', () => {
      const card = () => element().querySelector('mat-card.categories')!;
      const idle = () => element().querySelector<HTMLElement>('mat-card.not-listed');
      const theirs = { ledgerEntityId: 2 };

      it("leaves out another set of books' category, and keeps it where a target can be set", () => {
        start(
          [target(1, 400), target(2, 90, theirs)],
          [
            spent(1, 'Clothing', 400),
            spent(2, 'Fuel', 90, theirs),
            spent(3, 'Pay', null, { ...income, ...theirs }),
          ],
        );
        expect(budgetNames(card())).toEqual(['Clothing']);
        expect(headings().join()).not.toContain('Income');
        expect(words(idle()!.querySelector('summary'))).toBe(
          'Categories not listed above 2 categories',
        );
        expect(budgetNames(idle()!)).toEqual(['Fuel', 'Pay']);

        // Set there, it joins the budget, and the keyboard goes with it.
        const row = idle()!.querySelector<HTMLElement>('tr[data-category="3"]')!;
        type(row, '3000');
        press(row, 'Enter');
        const request = backend.expectOne('/api/v1/targets/this-month');
        expect(request.request.body).toMatchObject({ categoryId: 3, ledgerEntityId: 1 });
        request.flush(target(3, 3000));
        answer([target(1, 400), target(3, 3000)], [spent(1, 'Clothing', 400)]);
        expect(budgetNames(card())).toEqual(['Clothing', 'Pay']);
        expect(budgetNames(idle()!)).toEqual(['Fuel']);
      });

      it('lists one with a target or money here: in effect, to come, ended, or a year ago', () => {
        const listed = (targets: unknown[], rows: unknown[]) => {
          start(targets, rows);
          const names = budgetNames(card());
          fixture = TestBed.createComponent(BudgetComponent);
          component = fixture.componentInstance as unknown as Record<string, any>;
          return names;
        };
        const old = '2001-01-01';
        expect(listed([target(2, 90, { effectiveFrom: next })], [])).toEqual(['Fuel']);
        const ended = { effectiveFrom: old, effectiveTo: monthsAgo(3) };
        expect(listed([target(2, 90, ended)], [])).toEqual(['Fuel']);
        expect(listed([target(2, 90, { ...ended, effectiveTo: '2002-01-01' })], [])).toEqual([]);
        expect(listed([], [spent(2, 'Fuel', null, { month: monthsAgo(12) })])).toEqual(['Fuel']);
        start([], [spent(2, 'Fuel', null, { month: monthsAgo(13) })]);
        expect(budgetNames(card())).toEqual([]);
        expect(words(card())).toContain('No category has a target or any money');
      });

      it('leaves none out when the later targets are not known', () => {
        backend
          .expectOne('/api/v1/entities')
          .flush([{ id: 1, name: 'Personal', kind: 'personal', active: true }]);
        backend.expectOne('/api/v1/categories').flush([category(1, 'Clothing')]);
        backend.expectOne('/api/v1/targets').flush(null, { status: 500, statusText: 'Error' });
        backend
          .expectOne((r) => r.url.startsWith('/api/v1/reports/spend-vs-target'))
          .flush([spent(2, 'Fuel', null)]);
        fixture.detectChanges();
        expect(budgetNames(card())).toEqual(['Clothing']);
        expect(idle()).toBeNull();
      });

      it('asks for the 12 full months before this one, and shows a new category at once', () => {
        backend.expectOne('/api/v1/entities').flush([]);
        backend.expectOne('/api/v1/categories').flush([]);
        backend.expectOne('/api/v1/targets').flush([]);
        const request = backend.expectOne((r) =>
          r.url.startsWith('/api/v1/reports/spend-vs-target'),
        );
        expect(request.request.params.get('from')).toBe(monthsAgo(12));
        request.flush([]);
        expect(component['idleOpen']()).toBe(false);
        component['categoryForm'].setValue({ name: 'Boat', kind: 'expense' });
        component['addCategory']();
        backend.expectOne('/api/v1/categories').flush(category(7, 'Boat'));
        backend.match(() => true).forEach((r) => r.flush([]));
        expect(component['idleOpen']()).toBe(true);
      });
    });

    describe('after a target is set', () => {
      beforeEach(() => document.body.append(element()));
      afterEach(() => element().remove());
      const set = async (row: HTMLElement, amount: string) => {
        type(row, amount);
        press(row, 'Enter');
        backend.expectOne((r) => r.url === '/api/v1/targets/this-month').flush(target(2, 55));
        await fixture.whenStable();
      };
      const planned = async () => {
        plans().forEach((request) => request.flush(notPlanned()));
        await fixture.whenStable();
      };
      const rows = [spent(1, 'Clothing', 400), spent(2, 'Fuel', null)];

      it('the keyboard is on the row in its new group', async () => {
        start([target(1, 400)], rows);
        await set(cell('Your budget', 'target', 'Fuel'), '55');
        answer([target(1, 400), target(2, 55)], [rows[0], spent(2, 'Fuel', 55)]);
        await planned();
        const now = figure(cell('Your budget', 'target', 'Fuel'));
        expect(now.closest('section')!.classList).toContain('monthly');
        expect(document.activeElement).toBe(now);
      });

      it('the keyboard is on the fold when the row went into a closed one', async () => {
        start([target(2, 55), target(1, 400)], [rows[0], spent(2, 'Fuel', 55)]);
        await set(cell('Your budget', 'target', 'Fuel'), '');
        answer([target(1, 400)], rows);
        await planned();
        expect(words(document.activeElement)).toMatch(/^No target 1 category/);
      });

      it('the keyboard stays with a row the plan moves once more', async () => {
        start([target(2, 55), target(1, 400)], [rows[0], spent(2, 'Fuel', 55)]);
        component['noTargetOpen'].set(true);
        await set(cell('Your budget', 'target', 'Fuel'), '');
        answer([target(1, 400)], rows);
        await fixture.whenStable();
        await planned();
        const fuel = cell('Your budget', 'lately', 'Fuel');
        expect(words(fuel)).toBe('$45.00');
        expect(document.activeElement).toBe(figure(cell('Your budget', 'target', 'Fuel')));
      });

      it('somebody who has gone on to something else is left there', async () => {
        start([target(1, 400)], rows);
        await set(cell('Your budget', 'target', 'Fuel'), '55');
        const elsewhere = element().querySelector<HTMLElement>('#unusual-target summary')!;
        elsewhere.tabIndex = 0;
        elsewhere.focus();
        answer([target(1, 400), target(2, 55)], [rows[0], spent(2, 'Fuel', 55)]);
        await planned();
        expect(document.activeElement).toBe(elsewhere);
      });
    });

    it('says the day a target took effect once its box is open, and nothing with none', () => {
      start([target(1, 400, { effectiveFrom: '2020-03-01' })]);
      const row = cell('Your budget', 'target', 'Clothing');
      const said = 'In effect since Mar 1, 2020.';
      expect(words(row)).not.toContain(said);
      figure(row).click();
      fixture.detectChanges();
      expect(words(row)).toContain(said);
      const fuel = cell('Your budget', 'target', 'Fuel');
      figure(fuel).click();
      fixture.detectChanges();
      expect(words(fuel)).not.toContain('In effect since');
    });

    describe('month by month', () => {
      const at = (n: number, more: object = {}) => ({ month: monthsAgo(n), ...more });
      const card = () => element().querySelector('mat-card.by-month')!;
      const line = (n: number) =>
        [...card().querySelectorAll('.months tr.mat-mdc-row')].find((r) =>
          words(r)!.startsWith(monthLabel(monthsAgo(n))),
        )!;
      const pick = (n: number) => {
        line(n).querySelector<HTMLElement>('button.pick')!.click();
        fixture.detectChanges();
      };
      // Two finished months, 300 and 500 against 400, and this one with 100 so far.
      const three = [
        spent(1, 'Clothing', 400, at(2, { netAmount: 300, remaining: 100 })),
        spent(1, 'Clothing', 400, at(1, { netAmount: 500, remaining: -100 })),
        spent(2, 'Fuel', null, at(1, { netAmount: 40 })),
        spent(3, 'Pay', null, at(1, income)),
        spent(1, 'Clothing', 400),
      ];

      it('has a line for each, and leaves the one under way out of the average', () => {
        start([target(1, 400)], three);
        const read = (n: number) =>
          [...line(n).querySelectorAll('td')].map(words).filter((cell) => cell !== '');
        expect(read(2).slice(1)).toEqual([
          '$400.00',
          '$300.00',
          '$100.00 left',
          '$300.00',
          '$0.00',
        ]);
        expect(read(1).slice(1)).toEqual([
          '$400.00',
          '$500.00',
          '$100.00 over',
          '$540.00',
          '$3,000.00',
        ]);
        expect(line(1).querySelector('td.over')).not.toBeNull();
        expect(read(0)[0]).toBe(`${monthLabel(month)} so far`);
        expect(line(0).classList).toContain('under-way');
        expect(line(1).classList).not.toContain('under-way');
        expect(words(line(1))).not.toContain('so far');
        // (300 + 540) / 2 = 420, and this month's 100 is not a third.
        expect(words(card().querySelector('.how-it-went'))).toBe(
          '1 of the 2 finished months with monthly targets kept within them. ' +
            'An average finished month: $420.00 spent, $1,500.00 received.',
        );
        expect(words(card())).toContain(
          `${monthLabel(month)} is not over, so it is in no average.`,
        );
      });

      it('shows the last finished month in the groups of the budget, with nothing to press', () => {
        start([target(1, 400)], three);
        const shown = card().querySelector('.shown-month')!;
        expect(words(shown.querySelector('h3'))).toBe(monthLabel(monthsAgo(1)));
        const name = monthLabel(monthsAgo(1)).split(' ')[0];
        expect([...shown.querySelectorAll('.group-head')].map(words)).toEqual([
          `Every month $100.00 over of $400.00 for ${name}`,
          'Income',
        ]);
        expect(words(shown.querySelector('.no-target summary'))).toBe(
          `No target 1 category, $40.00 in ${monthLabel(monthsAgo(1))}`,
        );
        expect(shown.querySelector('button.figure, button.more')).toBeNull();
        expect(words(shown)).toContain('A finished month keeps the target it had.');

        pick(0);
        expect(words(shown.querySelector('h3'))).toBe(monthLabel(month));
        expect(shown.querySelector('button.figure')).not.toBeNull();
        expect(words(shown)).not.toContain('A finished month keeps the target it had.');
      });

      it('before any target there are no columns about them, and the month is not folded away', () => {
        start([target(1, 400, { effectiveFrom: next })], [spent(1, 'Clothing', null, at(1))]);
        const heads = () => [...card().querySelectorAll('.months th')].map(words);
        expect(heads()).toEqual(['Month', 'All spending', 'Received']);
        expect(words(card())).not.toContain('kept within them');
        const fold = card().querySelector<HTMLDetailsElement>('.no-target')!;
        expect(fold.open).toBe(true);
        expect(words(fold)).toContain('Clothing $100.00');
      });

      it('draws no bar for a row that came to nothing, and folds one with no target', () => {
        start(
          [target(1, 400)],
          [
            spent(1, 'Clothing', 400, at(1, { netAmount: 0, remaining: 400 })),
            spent(2, 'Fuel', null, at(1, { netAmount: 0 })),
          ],
        );
        const shown = card().querySelector('.shown-month')!;
        expect(words(cell('The month', 'left', 'Clothing'))).toBe('$400.00 left');
        expect(shown.querySelector('.bar')).toBeNull();
        expect(shown.querySelector<HTMLDetailsElement>('.no-target')!.open).toBe(false);
        expect(words(shown.querySelector('.no-target'))).toContain('Fuel');
      });

      it('says how far into a year its figures go, and goes to the month beside it', () => {
        const year = {
          targetCadence: 'yearly',
          yearTarget: 900,
          yearSpent: 90,
          yearRemaining: 810,
        };
        start(
          [],
          [spent(1, 'Clothing', null, at(1, year)), spent(1, 'Clothing', null, at(2, year))],
        );
        const shown = card().querySelector('.shown-month')!;
        const past = monthLabel(monthsAgo(1)).split(' ')[0];
        expect(words(shown.querySelector('.yearly .sum'))).toBe(
          `$810.00 left of $900.00 for ${monthsAgo(1).slice(0, 4)}, at the end of ${past}`,
        );
        labelled<HTMLButtonElement>('The month before')!.click();
        fixture.detectChanges();
        expect(words(shown.querySelector('h3'))).toBe(monthLabel(monthsAgo(2)));
        expect(labelled<HTMLButtonElement>('The month before')!.disabled).toBe(true);
        expect(labelled<HTMLButtonElement>('The month after')!.disabled).toBe(false);
      });

      it('shows six months, and the earlier ones when asked', () => {
        start([], [spent(1, 'Clothing', null, at(8))]);
        const lines = () => card().querySelectorAll('.months tr.mat-mdc-row').length;
        expect(lines()).toBe(6);
        button('Show 3 earlier months')!.click();
        fixture.detectChanges();
        expect(lines()).toBe(9);
        expect(words(card())).not.toContain('earlier month');
      });
    });

    describe('planned against spent', () => {
      const at = (n: number, more: object = {}) => ({ month: monthsAgo(n), ...more });
      const card = () => element().querySelector('mat-card.by-month')!;
      const spending = () => backend.match((r) => r.url === '/api/v1/reports/spending-by-category');
      const unfold = (within: Element) => {
        const details = within.querySelector('details')!;
        details.open = true;
        details.dispatchEvent(new Event('toggle'));
        fixture.detectChanges();
      };
      /** Every figure of a chart, a month at a time, as it is read out. */
      const readOut = (chart: Element) =>
        [...chart.querySelectorAll('.hit')].map((hit) => {
          hit.dispatchEvent(new Event('pointerenter'));
          fixture.detectChanges();
          return words(chart.querySelector('[aria-live]'));
        });
      const pickOne = (name: string) => {
        const one = element().querySelector<HTMLElement>('app-budget-category')!;
        one.querySelector<HTMLElement>('.mat-mdc-select-trigger')!.click();
        fixture.detectChanges();
        [...document.querySelectorAll<HTMLElement>('mat-option')]
          .find((o) => words(o) === name)!
          .click();
        fixture.detectChanges();
        return one;
      };
      // No target, then 400, then 500 from last month: 300 of 400, 450 of 500, and 100 so far.
      const four = [
        spent(1, 'Clothing', null, at(3, { netAmount: 250 })),
        spent(2, 'Fuel', null, at(3, { netAmount: 40 })),
        spent(1, 'Clothing', 400, at(2, { netAmount: 450, remaining: -50 })),
        spent(2, 'Fuel', null, at(2, { netAmount: 60 })),
        spent(1, 'Clothing', 500, at(1, { netAmount: 450, remaining: 50 })),
        spent(1, 'Clothing', 500),
        // Another set of books is no part of the household's.
        spent(1, 'Clothing', 999, at(1, { ledgerEntityId: 2, netAmount: 777 })),
      ];

      it('draws each month beside the targets it had, and all spending where it had none', () => {
        start([target(1, 500)], four);
        expect(readOut(card().querySelector('app-column-chart')!)).toEqual([
          `${monthLabel(monthsAgo(3))}: All spending, no target $290.00.`,
          `${monthLabel(monthsAgo(2))}: Spent against monthly targets $450.00. Monthly targets $400.00.`,
          `${monthLabel(monthsAgo(1))}: Spent against monthly targets $450.00. Monthly targets $500.00.`,
          `${monthLabel(month)} so far: Spent against monthly targets $100.00. Monthly targets $500.00.`,
        ]);
        expect(card().querySelectorAll('app-column-chart g.partial')).toHaveLength(1);
        expect(words(card().querySelector('.since'))).toBe(
          `There is a monthly plan to compare with from ${monthLabel(monthsAgo(2))}. ` +
            'A month without monthly targets shows all its spending, as an outline.',
        );
      });

      it('says nothing of that when every month has them', () => {
        start([target(1, 400)], [spent(1, 'Clothing', 400, at(1)), spent(1, 'Clothing', 400)]);
        expect(card().querySelector('.since')).toBeNull();
      });

      it('says there is nothing to compare with yet, and the day the plan starts', () => {
        start([target(1, 400, { effectiveFrom: next })], [spent(1, 'Clothing', null, at(1))]);
        expect(words(card().querySelector('.since'))).toContain(
          'there is nothing to compare them with yet',
        );
        expect(words(card().querySelector('.since'))).toContain(
          'The first monthly target starts on Jan 1, 2199.',
        );
        expect(card().querySelector('line.mark')).toBeNull();
        expect(words(card().querySelector('.legend'))).toBe(
          'All spending, no targetFainter: the month so far',
        );
      });

      it('one category is judged by the target each month had', () => {
        start([target(1, 500)], four);
        const one = element().querySelector('app-budget-category')!;
        expect(words(one)).toContain('Pick a category to see each month');
        expect(one.querySelector('svg.axis')).toBeNull();
        pickOne('Clothing');
        expect(readOut(one.querySelector('.each-month')!)).toEqual([
          `${monthLabel(monthsAgo(3))}: Spent, no target $250.00.`,
          `${monthLabel(monthsAgo(2))}: Spent in the month $450.00. Target for the month $400.00.`,
          `${monthLabel(monthsAgo(1))}: Spent in the month $450.00. Target for the month $500.00.`,
          `${monthLabel(month)} so far: Spent in the month $100.00. Target for the month $500.00.`,
        ]);
        // (250 + 450 + 450) / 3, without this month.
        expect(words(one.querySelector('.said'))).toBe(
          'Within its monthly target in 1 of 2 finished months. It came to $383.33 in an average finished month.',
        );
        expect(one.querySelector('.by-year')).toBeNull();
        const table = [...one.querySelectorAll('tr.mat-mdc-row')].map((r) =>
          [...r.querySelectorAll('td')].map(words),
        );
        expect(table[2]).toEqual([
          monthLabel(monthsAgo(2)),
          '$450.00',
          '$400.00 a month',
          '$450.00',
          '$50.00 over',
        ]);
        expect(table[3]).toEqual([monthLabel(monthsAgo(3)), '$250.00', 'None', '', 'No target']);
      });

      it('holds a yearly target against the year so far, and never against a month', () => {
        const year = (yearSpent: number, more: object = {}) => ({
          targetCadence: 'yearly',
          yearTarget: 1200,
          yearSpent,
          yearRemaining: 1500 - yearSpent,
          yearCarriedIn: 300,
          ...more,
        });
        start(
          [target(1, 1200, { cadence: 'yearly', carriesForward: true })],
          [
            spent(1, 'Clothing', null, at(2, { netAmount: 80 })),
            spent(1, 'Clothing', null, at(1, { netAmount: 500, ...year(580) })),
            spent(1, 'Clothing', null, year(680)),
          ],
        );
        const one = pickOne('Clothing');
        // 1,200 for the year and 300 carried in.
        expect(readOut(one.querySelector('.by-year')!)).toEqual([
          `${monthLabel(monthsAgo(1))}: Spent in the year so far $580.00. What the fund had $1,500.00.`,
          `${monthLabel(month)} so far: Spent in the year so far $680.00. What the fund had $1,500.00.`,
        ]);
        expect(readOut(one.querySelector('.each-month')!)).toEqual([
          `${monthLabel(monthsAgo(2))}: Spent, no target $80.00.`,
        ]);
        expect(words(one)).toContain('no month is held against it');
        expect(words(one)).toContain('$300.00 carried in');
        expect(words(one)).not.toContain('Within its monthly target');
        // Never a twelfth.
        expect(words(one)).not.toContain('$100.00 a month');
      });

      it('a failed request is said, and is not a category with nothing in it', () => {
        backend.expectOne('/api/v1/entities').flush([]);
        backend.expectOne('/api/v1/categories').flush([]);
        backend.expectOne('/api/v1/targets').flush([]);
        backend
          .expectOne((r) => r.url.startsWith('/api/v1/reports/spend-vs-target'))
          .flush(null, { status: 500, statusText: 'Error' });
        fixture.detectChanges();
        const one = element().querySelector('app-budget-category')!;
        expect(words(one.querySelector('[role=alert]'))).toContain('Could not load spending');
        expect(words(one)).not.toContain('there is none to pick');
      });

      it('asks where a month went once somebody looks, for that month and these books', () => {
        start([target(1, 500)], four);
        expect(spending()).toHaveLength(0);
        unfold(card());
        const [first] = spending();
        const last = monthsAgo(1);
        expect(first.request.params.get('from')).toBe(last);
        expect(first.request.params.get('to')).toBe(
          isoDate(new Date(new Date().getFullYear(), new Date().getMonth(), 0)),
        );
        expect(first.request.params.get('ledgerEntityId')).toBe('1');
        const report = (amount: number, categoryId: number | null) => ({
          total: amount,
          charted: amount,
          heldForOthers: 0,
          categories: [
            { categoryId, name: categoryId && 'Clothing', amount, count: 1, position: 1 },
          ],
        });
        first.flush(report(450, 1));
        fixture.detectChanges();
        const shown = card().querySelector('.shown-month')!;
        const donut = () => words(shown.querySelector('app-spending-donut'));
        expect(words(shown.querySelector('.went'))).toBe(`Where it went in ${monthLabel(last)}`);
        expect(donut()).toContain('Clothing$450.00100.0%');
        expect(donut()).not.toContain('Uncategorized');

        // This month is not over, and the last one's figures do not sit there while it loads.
        labelled<HTMLButtonElement>('The month after')!.click();
        fixture.detectChanges();
        expect(words(shown.querySelector('.went'))).toBe(
          `Where it went in ${monthLabel(month)}, so far`,
        );
        expect(donut()).not.toContain('$450.00');
        spending()[0].flush(report(30, null));
        fixture.detectChanges();
        expect(donut()).toContain('Uncategorized is in this chart and in no figure of the table');

        labelled<HTMLButtonElement>('The month before')!.click();
        fixture.detectChanges();
        spending()[0].flush(null, { status: 500, statusText: 'Error' });
        fixture.detectChanges();
        expect(donut()).toContain('Could not load where the money went.');
        expect(shown.querySelector('app-spending-donut svg')).toBeNull();
      });
    });

    it('says in plain words what the list of ended and later targets is', () => {
      start();
      const said = words(element().querySelector('mat-card.targets'));
      expect(said).toContain('Changing a target never rewrites the past');
      expect(said).toContain('each month is judged by the amount in effect then');
      expect(said).not.toContain('Optional: set one only where');
    });

    it('is loading until the targets have answered, and never says there are none', () => {
      backend
        .expectOne('/api/v1/entities')
        .flush([{ id: 1, name: 'Personal', kind: 'personal', active: true }]);
      backend.expectOne('/api/v1/categories').flush([category(1, 'Clothing')]);
      const waiting = backend.expectOne('/api/v1/targets');
      backend.expectOne((r) => r.url.startsWith('/api/v1/reports/spend-vs-target')).flush([]);
      fixture.detectChanges();
      expect(text()).toContain('Loading the budget.');
      expect(element().querySelector('details.no-target')).toBeNull();
      waiting.flush([target(1, 400, { effectiveFrom: next })]);
      fixture.detectChanges();
      expect(text()).not.toContain('Loading the budget.');
      expect(headings()).toEqual(['Every month $400.00 a month']);
    });

    it('is a caution, not a failure, over a monthly target too', () => {
      start([target(1, 80)], [spent(1, 'Clothing', 80), spent(2, 'Fuel', 160)]);
      const over = cell('The month', 'left', 'Clothing');
      expect(words(over)).toBe('$20.00 over');
      expect(over.classList).toContain('over');
      expect(over.className).not.toContain('negative');
      const under = cell('The month', 'left', 'Fuel');
      expect(words(under)).toBe('$60.00 left');
      expect(under.classList).not.toContain('over');
    });

    it('unfolds what could not be loaded, so the failure is not behind a closed heading', () => {
      backend.expectOne('/api/v1/entities').flush([]);
      backend.expectOne('/api/v1/categories').flush([]);
      backend.expectOne('/api/v1/targets').flush(null, { status: 500, statusText: 'Error' });
      backend.expectOne((r) => r.url.startsWith('/api/v1/reports/spend-vs-target')).flush([]);
      fixture.detectChanges();
      const title = 'Targets that have ended or start later';
      expect(fold(title).open).toBe(true);
      expect(words(fold(title))).toContain('Could not load targets.');
      // Not knowing is not having none.
      expect(sections()[0]).toBe('Does the plan add up?');
    });
  });
});
