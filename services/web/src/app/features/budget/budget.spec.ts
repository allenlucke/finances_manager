import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { provideNativeDateAdapter } from '@angular/material/core';
import { MatSnackBar } from '@angular/material/snack-bar';
import { BudgetComponent } from './budget';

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

  afterEach(() => backend.verify());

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
});
