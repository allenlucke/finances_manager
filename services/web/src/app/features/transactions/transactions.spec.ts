import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { provideNativeDateAdapter } from '@angular/material/core';
import { MatSnackBar } from '@angular/material/snack-bar';
import { provideRouter } from '@angular/router';
import { Subject } from 'rxjs';
import { TransactionsComponent } from './transactions';

describe('TransactionsComponent', () => {
  let backend: HttpTestingController;
  let component: Record<string, any>;
  let snackBar: MatSnackBar;
  let fixture: ReturnType<typeof TestBed.createComponent<TransactionsComponent>>;

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        provideZonelessChangeDetection(),
        provideHttpClient(),
        provideHttpClientTesting(),
        provideNativeDateAdapter(),
        provideRouter([]),
      ],
    });
    fixture = TestBed.createComponent(TransactionsComponent);
    component = fixture.componentInstance as unknown as Record<string, any>;
    backend = TestBed.inject(HttpTestingController);
    snackBar = TestBed.inject(MatSnackBar);
    backend.expectOne('/api/v1/accounts').flush([]);
    backend.expectOne('/api/v1/categories').flush([]);
    backend.expectOne('/api/v1/entities').flush([]);
    backend
      .expectOne((r) => r.url.startsWith('/api/v1/transactions'))
      .flush({ content: [], totalElements: 0, totalPages: 0, number: 0, size: 200 });
  });

  /** What the menu of one row offers, in its own words, without the names of the icons. */
  const offers = (description: string): Map<string, HTMLButtonElement> => {
    (
      (fixture.nativeElement as HTMLElement).querySelector(
        `button[aria-label="More for ${description}"]`,
      ) as HTMLButtonElement
    ).click();
    fixture.detectChanges();
    const panels = document.querySelectorAll('.mat-mdc-menu-panel');
    return new Map(
      [...panels[panels.length - 1].querySelectorAll<HTMLButtonElement>('button')].map((b) => {
        const words = b.cloneNode(true) as HTMLElement;
        words.querySelector('mat-icon')?.remove();
        return [words.textContent!.replace(/\s+/g, ' ').trim(), b];
      }),
    );
  };
  const choose = (description: string, action: string) => {
    offers(description).get(action)!.click();
    fixture.detectChanges();
  };

  afterEach(() => {
    // Asked for beside every ledger request; what it draws is read in the tests that are about it.
    backend.match((r) => r.url === '/api/v1/reports/spending-by-category');
    backend.verify();
  });

  it('a cleared date does not throw, request, or blank the ledger', () => {
    // Regression: isoDate(null) threw inside the valueChanges subscription, tearing it down for
    // good and leaving the loading bar running until a page refresh.
    component['range'].setValue({ from: null, to: new Date() }, { emitEvent: false });

    expect(() => component['reload']()).not.toThrow();
    expect(component['rangeError']()).toContain('real date');
    backend.expectNone((r) => r.url.startsWith('/api/v1/transactions'));
  });

  it('a range that ends before it starts is refused rather than sent', () => {
    component['range'].setValue(
      { from: new Date(2026, 7, 31), to: new Date(2026, 7, 1) },
      { emitEvent: false },
    );
    component['reload']();
    expect(component['rangeError']()).toContain('ends before it starts');
    backend.expectNone((r) => r.url.startsWith('/api/v1/transactions'));
  });

  it('says how many rows were left out when the page is full', () => {
    component['range'].setValue(
      { from: new Date(2026, 0, 1), to: new Date(2026, 11, 31) },
      { emitEvent: false },
    );
    component['reload']();
    backend
      .expectOne((r) => r.url.startsWith('/api/v1/transactions'))
      .flush({
        content: [{ id: 1 }],
        totalElements: 450,
        totalPages: 3,
        number: 0,
        size: 200,
      });
    expect(component['truncated']()).toBe(true);
    expect(component['total']()).toBe(450);
  });

  it('a refused recategorization reloads so the row stops showing the refused category', () => {
    const row = { id: 9, description: 'x', transfer: true };
    component['recategorize'](row, 3);
    backend
      .expectOne('/api/v1/transactions/9/category')
      .flush(null, { status: 422, statusText: 'Unprocessable' });
    // The reload is the assertion: before, the one-way-bound select kept the refused value.
    backend
      .expectOne((r) => r.url.startsWith('/api/v1/transactions'))
      .flush({ content: [], totalElements: 0, totalPages: 0, number: 0, size: 200 });
  });

  it('labels the other account by where the money went, following the direction', () => {
    // The server records the chosen direction on the Account field's account and the opposite
    // on the other. "Moved to" with "Money in" selected therefore named the account the money
    // came FROM, and a transfer entered that way moved both balances the wrong way — net worth
    // unchanged, nothing visibly broken. The label is read from the DOM, not the signal: a
    // label nobody renders is not a label.
    component['adding'].set(true);
    component['form'].patchValue({ transfer: true });
    fixture.detectChanges();
    const screen = fixture.nativeElement as HTMLElement;

    expect(screen.textContent).toContain('Moved to');
    expect(screen.textContent).not.toContain('Moved from');

    component['form'].controls.direction.setValue('credit');
    fixture.detectChanges();

    expect(screen.textContent).toContain('Moved from');
    expect(screen.textContent).not.toContain('Moved to');
  });

  it('with no accounts, Add is disabled and the screen says why', () => {
    // `Validators.required` treats a number as present, zero included, so the form used to be
    // valid with nothing to choose from: Add was enabled and the server answered 400 to an id
    // of 0, reported as "Could not save the transaction".
    fixture.detectChanges();
    const screen = fixture.nativeElement as HTMLElement;
    // Said before the form is asked for: with no account there is no use in opening it.
    expect(screen.textContent).toContain('No accounts yet');

    component['adding'].set(true);
    fixture.detectChanges();
    expect(component['form'].invalid).toBe(true);
    const add = screen.querySelector<HTMLButtonElement>('button[type="submit"]');
    expect(add?.disabled).toBe(true);
    expect(screen.textContent).toContain('No accounts yet');
  });

  it('an empty ledger says what to do next, and a search that found nothing says that instead', () => {
    fixture.detectChanges();
    const text = () =>
      ((fixture.nativeElement as HTMLElement).textContent ?? '').replace(/\s+/g, ' ');
    expect(text()).toContain('0 transactions in this range');
    expect(text()).toContain('Add a transaction above, or bring in a statement');
    expect(text()).not.toContain('clear the search');

    component['filter'].setValue(
      { accountId: null, q: 'coffee', category: null },
      { emitEvent: false },
    );
    component['reload']();
    backend
      .expectOne((r) => r.url.startsWith('/api/v1/transactions'))
      .flush({ content: [], totalElements: 0, totalPages: 0, number: 0, size: 200 });
    fixture.detectChanges();
    expect(text()).toContain('Try every account, or clear the search.');
    expect(text()).not.toContain('bring in a statement');

    component['filter'].patchValue({ q: '', category: 4 }, { emitEvent: false });
    component['reload']();
    const one = backend.expectOne((r) => r.url.startsWith('/api/v1/transactions'));
    expect(one.request.params.get('categoryId')).toBe('4');
    one.flush({ content: [], totalElements: 0, totalPages: 0, number: 0, size: 200 });
    fixture.detectChanges();
    expect(text()).toContain('Try every account and every category, or clear the search.');
  });

  it('says so when the sets of books could not be loaded', () => {
    fixture.detectChanges();
    const alerts = () =>
      [...(fixture.nativeElement as HTMLElement).querySelectorAll('[role=alert]')]
        .map((a) => a.textContent)
        .join(' ');
    expect(alerts()).not.toContain('Could not load the sets of books.');

    component['entities'].error.set('Could not load the sets of books.');
    fixture.detectChanges();
    expect(alerts()).toContain('Could not load the sets of books.');
  });

  it('opens the deleted list with a way back for each row, and a failure is not an empty list', () => {
    fixture.detectChanges();
    const screen = fixture.nativeElement as HTMLElement;
    const toggle = () => {
      const fold = screen.querySelector<HTMLDetailsElement>('.deleted details')!;
      fold.open = !fold.open;
      fold.dispatchEvent(new Event('toggle'));
      fixture.detectChanges();
    };
    const row = {
      id: 4,
      accountId: 1,
      transactionDate: '2026-12-15',
      signedAmount: -32.5,
      description: 'Typed twice',
    };
    toggle();
    backend.expectOne((r) => r.url === '/api/v1/transactions/deleted').flush([row]);
    fixture.detectChanges();
    const list = screen.querySelector('.deleted')!;
    expect(list.textContent).toContain('Typed twice');
    expect(list.textContent).toContain('Dec 15, 2026');
    expect(list.textContent).toContain('-$32.50');
    expect(list.querySelector('.mat-column-actions button')?.textContent).toContain('Restore');

    toggle();
    toggle();
    backend
      .expectOne((r) => r.url === '/api/v1/transactions/deleted')
      .flush(null, { status: 500, statusText: 'Error' });
    fixture.detectChanges();
    expect(list.textContent).toContain('Could not load deleted transactions.');
    expect(list.textContent).not.toContain('Nothing has been deleted');
  });

  it('offers "Not a transfer" on a single-sided transfer, and not on a leg of a two-sided one', () => {
    component['range'].setValue(
      { from: new Date(2026, 7, 1), to: new Date(2026, 7, 31) },
      { emitEvent: false },
    );
    component['reload']();
    const row = {
      accountId: 1,
      categoryId: null,
      transactionDate: '2026-08-14',
      amount: 50,
      direction: 'debit',
      signedAmount: -50,
      merchant: null,
      transfer: true,
      transferAccountId: null,
      source: 'file_import',
    };
    backend
      .expectOne((r) => r.url.startsWith('/api/v1/transactions'))
      .flush({
        content: [
          { ...row, id: 1, description: 'ZELLE TRANSFER TO PLUMBER JOE', transferGroupId: null },
          { ...row, id: 2, description: 'To savings', transferGroupId: 'g-1' },
        ],
        totalElements: 2,
        totalPages: 1,
        number: 0,
        size: 200,
      });
    fixture.detectChanges();
    expect(offers('To savings').has('Not a transfer')).toBe(false);
    expect(offers('To savings').has('Remove both sides')).toBe(true);
    choose('ZELLE TRANSFER TO PLUMBER JOE', 'Not a transfer');
    const request = backend.expectOne('/api/v1/transactions/1/transfer');
    expect(request.request.method).toBe('PUT');
    expect(request.request.body).toEqual({ transfer: false });
    request.flush({ ...row, id: 1, transfer: false });
    backend
      .expectOne((r) => r.url.startsWith('/api/v1/transactions'))
      .flush({ content: [], totalElements: 0, totalPages: 0, number: 0, size: 200 });
  });

  it('deleting offers an undo that restores', () => {
    const action = new Subject<void>();
    const open = vi
      .spyOn(snackBar, 'open')
      .mockReturnValue({ onAction: () => action.asObservable() } as never);
    const row = { id: 4, description: 'KROGER', transferGroupId: null };

    component['remove'](row);
    backend
      .expectOne('/api/v1/transactions/4')
      .flush(null, { status: 204, statusText: 'No Content' });
    backend
      .expectOne((r) => r.url.startsWith('/api/v1/transactions'))
      .flush({ content: [], totalElements: 0, totalPages: 0, number: 0, size: 200 });
    expect(open).toHaveBeenCalledWith('Transaction removed', 'Undo', expect.anything());

    action.next();
    backend.expectOne('/api/v1/transactions/4/restore').flush([{ id: 4 }]);
    backend
      .expectOne((r) => r.url.startsWith('/api/v1/transactions'))
      .flush({ content: [], totalElements: 0, totalPages: 0, number: 0, size: 200 });
  });

  const waiting = {
    id: 7,
    accountId: 1,
    categoryId: null,
    transactionDate: '2026-08-14',
    amount: 300,
    direction: 'debit',
    signedAmount: -300,
    description: 'Withdrawal',
    merchant: null,
    transfer: false,
    transferAccountId: null,
    transferGroupId: null,
    source: 'file_import',
    note: null,
    setAside: false,
  };
  const showRows = (content: unknown[]) => {
    component['range'].setValue(
      { from: new Date(2026, 7, 1), to: new Date(2026, 7, 31) },
      { emitEvent: false },
    );
    component['reload']();
    backend
      .expectOne((r) => r.url.startsWith('/api/v1/transactions'))
      .flush({ content, totalElements: content.length, totalPages: 1, number: 0, size: 200 });
    fixture.detectChanges();
  };
  const screenText = () =>
    ((fixture.nativeElement as HTMLElement).textContent ?? '').replace(/\s+/g, ' ');
  const button = (label: string) =>
    [...(fixture.nativeElement as HTMLElement).querySelectorAll('button')].find(
      (b) => b.textContent?.trim() === label,
    );

  const labelled = (label: string) =>
    (fixture.nativeElement as HTMLElement).querySelector<HTMLButtonElement>(
      `button[aria-label="${label}"]`,
    );

  it('shows a note and the set-aside mark where there is one, and neither where there is not', () => {
    showRows([
      { ...waiting, note: 'Cash for the fence', setAside: true },
      { ...waiting, id: 8, description: 'Coffee' },
    ]);

    expect(screenText()).toContain('Note: Cash for the fence');
    expect(screenText().match(/set aside/g)).toHaveLength(1);
    expect(screenText().match(/Note:/g)).toHaveLength(1);
    expect(offers('Withdrawal').has('Edit the note')).toBe(true);
    expect(offers('Coffee').has('Add a note, or set aside')).toBe(true);
  });

  it('saves a note and the set-aside choice for a row still waiting for a category', () => {
    showRows([waiting]);
    choose('Withdrawal', 'Add a note, or set aside');
    expect(screenText()).toContain('Set aside to come back to');

    component['noteDraft'].set('Asked the credit union');
    component['asideDraft'].set(true);
    button('Save note')?.click();

    const request = backend.expectOne('/api/v1/transactions/7/note');
    expect(request.request.method).toBe('PUT');
    expect(request.request.body).toEqual({ note: 'Asked the credit union', setAside: true });
    request.flush({ ...waiting, note: 'Asked the credit union', setAside: true });
    backend
      .expectOne((r) => r.url.startsWith('/api/v1/transactions'))
      .flush({ content: [], totalElements: 0, totalPages: 0, number: 0, size: 200 });
    fixture.detectChanges();
    expect(screenText()).not.toContain('Save note');
  });

  it('never asks to set aside a row that already has a category, and reads out a refusal', () => {
    const open = vi.spyOn(snackBar, 'open');
    showRows([{ ...waiting, categoryId: 3 }]);
    choose('Withdrawal', 'Add a note');
    expect(screenText()).not.toContain('Set aside to come back to');

    component['noteDraft'].set('x'.repeat(501));
    button('Save note')?.click();
    const request = backend.expectOne('/api/v1/transactions/7/note');
    expect(request.request.body).toEqual({ note: 'x'.repeat(501) });
    request.flush(
      { detail: 'A note is at most 500 characters.' },
      { status: 422, statusText: 'Unprocessable' },
    );
    fixture.detectChanges();

    expect(open).toHaveBeenCalledWith('A note is at most 500 characters.', undefined, {
      duration: 5000,
    });
    // The editor stays open with what was typed: a refused save is not a lost note.
    expect(screenText()).toContain('Save note');
  });

  const labelledAny = (label: string) =>
    (fixture.nativeElement as HTMLElement).querySelector(`[aria-label="${label}"]`);
  const cats = [
    { id: 3, name: 'Groceries', kind: 'expense' },
    { id: 4, name: 'Clothing', kind: 'expense' },
    { id: 5, name: 'Household', kind: 'expense' },
  ];
  const store = { ...waiting, description: 'Big store', categoryId: 3, amount: 212.4 };

  it('shows the parts of a split row and what its own category keeps, and nothing on a plain row', () => {
    component['categories'].value.set(cats);
    showRows([
      {
        ...store,
        remainder: 137.4,
        splits: [
          { id: 1, categoryId: 4, amount: 45, note: null },
          { id: 2, categoryId: 5, amount: 30, note: null },
        ],
      },
      { ...store, id: 8, description: 'Market', splits: [], remainder: 212.4 },
      { ...waiting, id: 9 },
    ]);

    expect(screenText()).toContain(
      'Split: Clothing $45.00, Household $30.00, Groceries keeps $137.40',
    );
    expect(screenText().match(/Split:/g)).toHaveLength(1);
    expect(offers('Big store').has('Change the split')).toBe(true);
    expect(offers('Market').has('Split across categories')).toBe(true);
    // A row still waiting for a category has nothing to take parts out of.
    expect([...offers('Withdrawal').keys()].join()).not.toContain('plit');
  });

  it('says what the row keeps while parts are typed, and sends them as text', () => {
    component['categories'].value.set(cats);
    showRows([{ ...store, splits: [], remainder: 212.4 }]);
    choose('Big store', 'Split across categories');
    component['setPart'](0, { categoryId: 4, amount: '45.00' });
    component['addPart']();
    component['setPart'](1, { categoryId: 5, amount: '30' });
    fixture.detectChanges();
    expect(screenText()).toContain('Groceries keeps $137.40.');
    expect(screenText()).not.toContain('Choose a category');

    button('Save split')?.click();
    const request = backend.expectOne('/api/v1/transactions/7/split');
    expect(request.request.method).toBe('PUT');
    expect(request.request.body).toEqual({
      parts: [
        { categoryId: 4, amount: '45.00' },
        { categoryId: 5, amount: '30' },
      ],
    });
    request.flush(store);
    backend
      .expectOne((r) => r.url.startsWith('/api/v1/transactions'))
      .flush({ content: [], totalElements: 0, totalPages: 0, number: 0, size: 200 });
    fixture.detectChanges();
    expect(screenText()).not.toContain('Save split');
  });

  it('says a part is unfinished only once a field was left or a save was tried', () => {
    component['categories'].value.set(cats);
    showRows([{ ...store, splits: [], remainder: 212.4 }]);
    const NAME = 'Choose a category for each part.';
    const AMOUNT = 'Each part needs an amount in dollars and cents, above zero.';
    const editor = () => (fixture.nativeElement as HTMLElement).querySelector('.split-editor')!;
    const leave = (field: string) => {
      editor().querySelector(field)!.dispatchEvent(new Event('blur'));
      fixture.detectChanges();
    };
    choose('Big store', 'Split across categories');
    expect(editor().querySelector('[role="alert"]')).toBeNull();
    expect(screenText()).not.toContain(NAME);
    expect(button('Save split')?.disabled).toBe(false);

    // Tried: it says so, and nothing was sent.
    button('Save split')?.click();
    fixture.detectChanges();
    expect(editor().querySelector('[role="alert"]')?.textContent).toContain(NAME);
    backend.expectNone('/api/v1/transactions/7/split');

    // Opened again, it has forgotten that. Leaving the category says so; the amount is not reached yet.
    choose('Big store', 'Split across categories');
    expect(editor().querySelector('[role="alert"]')).toBeNull();
    leave('.part-category');
    expect(screenText()).toContain(NAME);
    component['setPart'](0, { categoryId: 4 });
    fixture.detectChanges();
    expect(editor().querySelector('[role="alert"]')).toBeNull();
    leave('.part-amount');
    expect(screenText()).toContain(AMOUNT);

    // Taken away, it takes what was said of it along.
    component['addPart']();
    component['removePart'](0);
    fixture.detectChanges();
    expect(editor().querySelector('[role="alert"]')).toBeNull();
  });

  it('refuses parts that leave nothing, name a category twice, or are not money, before anything is sent', () => {
    component['categories'].value.set(cats);
    showRows([{ ...store, splits: [], remainder: 212.4 }]);
    choose('Big store', 'Split across categories');

    component['setPart'](0, { categoryId: 4, amount: '212.40' });
    fixture.detectChanges();
    expect(screenText()).toContain(
      'The parts must leave something for Groceries. To move all of it, change the category instead.',
    );

    component['setPart'](0, { amount: '10.00' });
    component['addPart']();
    component['setPart'](1, { categoryId: 4, amount: '5.00' });
    fixture.detectChanges();
    expect(screenText()).toContain('Clothing is listed twice.');

    component['setPart'](1, { categoryId: 5, amount: 'five' });
    fixture.detectChanges();
    expect(screenText()).toContain('Each part needs an amount in dollars and cents, above zero.');
    expect(button('Save split')?.disabled).toBe(true);
    component['saveSplit']({ ...store });
    backend.expectNone('/api/v1/transactions/7/split');
  });

  it('opens on the parts a row already has, undoes a split with no parts, and reads out a refusal', async () => {
    const open = vi.spyOn(snackBar, 'open');
    component['categories'].value.set(cats);
    showRows([
      { ...store, remainder: 167.4, splits: [{ id: 1, categoryId: 4, amount: 45, note: null }] },
    ]);
    choose('Big store', 'Change the split');
    expect(component['splitDraft']()).toEqual([
      { categoryId: 4, amount: '45.00', ledgerEntityId: null },
    ]);

    labelled('Remove part 1')?.dispatchEvent(new Event('mouseenter'));
    await vi.waitFor(() =>
      expect(document.querySelector('.mat-mdc-tooltip')?.textContent).toContain(
        "Drop this part. Its amount goes back to the row's own category.",
      ),
    );
    labelled('Remove part 1')?.click();
    fixture.detectChanges();
    expect(screenText()).toContain('No parts: all of it is Groceries.');
    button('Save split')?.click();
    const request = backend.expectOne('/api/v1/transactions/7/split');
    expect(request.request.body).toEqual({ parts: [] });
    request.flush(
      { detail: 'A transfer is not spending, so there is nothing in it to split.' },
      { status: 422, statusText: 'Unprocessable' },
    );
    fixture.detectChanges();
    expect(open).toHaveBeenCalledWith(
      'A transfer is not spending, so there is nothing in it to split.',
      undefined,
      { duration: 6000 },
    );
    expect(screenText()).toContain('Save split');
  });

  it("books a part to another set of books, says so on the row, and never sends the row's own books", () => {
    component['categories'].value.set(cats);
    component['entities'].value.set([
      { id: 1, name: 'Personal', kind: 'personal' },
      { id: 2, name: 'The Shop', kind: 'business' },
    ]);
    const drawn = { ...store, description: 'Cash', amount: 2500, ledgerEntityId: 1 };
    showRows([
      {
        ...drawn,
        remainder: 500,
        splits: [{ id: 1, categoryId: 4, amount: 2000, note: null, ledgerEntityId: 2 }],
      },
    ]);
    expect(screenText()).toContain(
      'Split: Clothing $2,000.00 in The Shop, Groceries keeps $500.00',
    );

    choose('Cash', 'Change the split');
    expect(labelledAny('Books for part 1')).toBeTruthy();
    // The row's own category is allowed for a part in other books, and only there.
    component['setPart'](0, { categoryId: 3 });
    fixture.detectChanges();
    expect(screenText()).not.toContain('is not listed as a part');
    component['addPart']();
    component['setPart'](1, { categoryId: 5, amount: '100.00', ledgerEntityId: 1 });
    fixture.detectChanges();
    button('Save split')?.click();
    const request = backend.expectOne('/api/v1/transactions/7/split');
    expect(request.request.body).toEqual({
      parts: [
        { categoryId: 3, amount: '2000.00', ledgerEntityId: 2 },
        { categoryId: 5, amount: '100.00' },
      ],
    });
    request.flush(drawn);
    backend
      .expectOne((r) => r.url.startsWith('/api/v1/transactions'))
      .flush({ content: [], totalElements: 0, totalPages: 0, number: 0, size: 200 });
  });

  it("says whose books a row is in only when they are not its account's, until asked to change them", () => {
    component['accounts'].value.set([{ id: 1, name: 'Everyday checking', ledgerEntityId: 1 }]);
    component['entities'].value.set([
      { id: 1, name: 'Personal', kind: 'personal' },
      { id: 2, name: 'The Shop', kind: 'business' },
    ]);
    showRows([
      { ...waiting, id: 7, accountId: 1, description: 'Fuel', ledgerEntityId: 1 },
      { ...waiting, id: 8, accountId: 1, description: 'Labels', ledgerEntityId: 2 },
    ]);
    // Each row's picker is named for its row: Material drops a name given as a plain attribute.
    expect(labelledAny('Category for Fuel')?.getAttribute('role')).toBe('combobox');
    expect(labelledAny('Books for Fuel')).toBeFalsy();
    expect(labelledAny('Books for Labels')).toBeTruthy();
    // Nothing to ask for when it is already showing.
    expect(offers('Labels').has('Count it in another set of books')).toBe(false);

    choose('Fuel', 'Count it in another set of books');
    expect(labelledAny('Books for Fuel')).toBeTruthy();

    component['setBooks'](component['rows']()[0], 2);
    const request = backend.expectOne('/api/v1/transactions/7/books');
    expect(request.request.body).toEqual({ ledgerEntityId: 2 });
    request.flush({});
    expect(component['booksRow']()).toBeNull();
    backend
      .expectOne((r) => r.url.startsWith('/api/v1/transactions'))
      .flush({ content: [], totalElements: 0, totalPages: 0, number: 0, size: 200 });
  });

  it('opens on the ledger, and the entry form comes and goes from its own button', () => {
    fixture.detectChanges();
    const screen = fixture.nativeElement as HTMLElement;
    const button = screen.querySelector<HTMLButtonElement>('.page-head button')!;
    expect(screen.querySelector('form.entry-form')).toBeNull();
    expect(button.textContent).toContain('Add a transaction');
    expect(button.getAttribute('aria-expanded')).toBe('false');

    button.click();
    fixture.detectChanges();
    expect(screen.querySelector('form.entry-form')).not.toBeNull();
    expect(button.textContent).toContain('Close the form');
    expect(button.getAttribute('aria-expanded')).toBe('true');

    button.click();
    fixture.detectChanges();
    expect(screen.querySelector('form.entry-form')).toBeNull();
  });

  it('a row added leaves the form emptied, and nothing in it red for being empty', () => {
    component['adding'].set(true);
    fixture.detectChanges();
    const entry = (fixture.nativeElement as HTMLElement).querySelector<HTMLFormElement>(
      'form.entry-form',
    )!;
    component['form'].patchValue({ accountId: 1, amount: '12.50', description: 'Coffee' });
    fixture.detectChanges();
    entry.dispatchEvent(new Event('submit'));

    const request = backend.expectOne('/api/v1/transactions');
    expect(request.request.method).toBe('POST');
    expect(request.request.body.amount).toBe('12.50');
    request.flush([{ ...waiting, id: 9 }]);
    backend
      .expectOne((r) => r.url.startsWith('/api/v1/transactions'))
      .flush({ content: [], totalElements: 0, totalPages: 0, number: 0, size: 200 });
    fixture.detectChanges();

    expect(component['form'].value.amount).toBe('');
    expect(component['form'].value.description).toBe('');
    // The account stays, for the next row from the same statement.
    expect(component['form'].value.accountId).toBe(1);
    expect(entry.querySelector('.mat-form-field-invalid')).toBeNull();
  });

  it('marks a row as a transfer from its menu', () => {
    showRows([{ ...waiting, id: 7, description: 'To savings' }]);
    choose('To savings', "It's a transfer, not spending");
    const request = backend.expectOne('/api/v1/transactions/7/transfer');
    expect(request.request.body).toEqual({ transfer: true });
    request.flush({});
    backend
      .expectOne((r) => r.url.startsWith('/api/v1/transactions'))
      .flush({ content: [], totalElements: 0, totalPages: 0, number: 0, size: 200 });
  });

  const typed = { ...waiting, description: 'Lunch', source: 'manual', amount: 48.3 };
  const type = (label: string, value: string) => {
    const input = labelledAny(label) as HTMLInputElement;
    input.value = value;
    input.dispatchEvent(new Event('input'));
    fixture.detectChanges();
  };

  it('has one button to a row, and every action is in its menu by name', () => {
    component['entities'].value.set([
      { id: 1, name: 'Personal', kind: 'personal' },
      { id: 2, name: 'The Shop', kind: 'business' },
    ]);
    showRows([{ ...typed, categoryId: 3 }]);
    const row = (fixture.nativeElement as HTMLElement).querySelector('.ledger tbody tr')!;
    expect(row.querySelectorAll('button')).toHaveLength(1);
    expect(row.querySelector('[aria-label="Category for Lunch"]')).toBeTruthy();
    expect([...offers('Lunch').keys()]).toEqual([
      'Split across categories',
      'Add a note',
      "It's a transfer, not spending",
      'Count it in another set of books',
      'Correct the date, amount or description',
      'Ask about this',
      'Remove',
    ]);
  });

  it('writes money out with its minus and no red, which is for a failure, and money in in green', () => {
    showRows([typed, { ...typed, id: 8, description: 'Refund', signedAmount: 12 }]);
    const [out, back] = [
      ...(fixture.nativeElement as HTMLElement).querySelectorAll('.ledger td.mat-column-amount'),
    ];
    expect(out.textContent).toContain('-$300.00');
    expect(out.className).not.toContain('amount--');
    expect(back.classList).toContain('amount--positive');
  });

  it('puts the keyboard in the editor a menu opened, and back on the row after it', async () => {
    document.body.append(fixture.nativeElement);
    showRows([typed]);
    choose('Lunch', 'Add a note, or set aside');
    await fixture.whenStable();
    expect(document.activeElement).toBe(labelledAny('Note for Lunch'));
    button('Cancel')!.click();
    await fixture.whenStable();
    expect(document.activeElement).toBe(labelled('More for Lunch'));
  });

  it('a row that is removed leaves the keyboard on the one that took its place', async () => {
    document.body.append(fixture.nativeElement);
    const [a, b, c] = [
      typed,
      { ...typed, id: 8, description: 'Fuel' },
      { ...typed, id: 9, description: 'Tea' },
    ];
    showRows([a, b, c]);
    choose('Fuel', 'Remove');
    backend
      .expectOne('/api/v1/transactions/8')
      .flush(null, { status: 204, statusText: 'No Content' });
    backend
      .expectOne((r) => r.url.startsWith('/api/v1/transactions'))
      .flush({ content: [a, c], totalElements: 2, totalPages: 1, number: 0, size: 200 });
    await fixture.whenStable();
    expect(document.activeElement).toBe(labelled('More for Tea'));
  });

  it('offers a correction on a hand-entered row, never on an imported one or a two-sided transfer', () => {
    showRows([
      typed,
      { ...waiting, id: 8, description: 'Fuel' },
      { ...typed, id: 9, description: 'To savings', transfer: true, transferGroupId: 'g-1' },
    ]);

    const correct = 'Correct the date, amount or description';
    expect(offers('Lunch').has(correct)).toBe(true);
    expect(offers('Fuel').has(correct)).toBe(false);
    expect(offers('To savings').has(correct)).toBe(false);
    // Closed, the editor adds nothing to the row.
    expect(screenText()).not.toContain('Save correction');
  });

  it('opens on what the row says and sends only what was changed, the amount as text', () => {
    showRows([typed]);
    choose('Lunch', 'Correct the date, amount or description');
    expect((labelledAny('Date of Lunch') as HTMLInputElement).value).toBe('2026-08-14');
    expect((labelledAny('Amount of Lunch') as HTMLInputElement).value).toBe('48.30');
    expect((labelledAny('Description of Lunch') as HTMLInputElement).value).toBe('Lunch');

    type('Amount of Lunch', '84.30');
    button('Save correction')?.click();
    const request = backend.expectOne('/api/v1/transactions/7');
    expect(request.request.method).toBe('PUT');
    expect(request.request.body).toEqual({ amount: '84.30' });
    request.flush({ ...typed, amount: 84.3 });
    backend
      .expectOne((r) => r.url.startsWith('/api/v1/transactions'))
      .flush({ content: [], totalElements: 0, totalPages: 0, number: 0, size: 200 });
    fixture.detectChanges();
    expect(screenText()).not.toContain('Save correction');
  });

  it('says what is wrong with a correction before anything is sent, and sends nothing for no change', () => {
    showRows([typed]);
    choose('Lunch', 'Correct the date, amount or description');
    expect(screenText()).not.toContain('A transaction needs');

    type('Amount of Lunch', '0.00');
    expect(screenText()).toContain('A transaction needs an amount above zero.');
    expect(button('Save correction')?.disabled).toBe(true);
    type('Amount of Lunch', '48.30');
    type('Description of Lunch', '  ');
    expect(screenText()).toContain('A transaction needs a description.');
    type('Description of Lunch', 'Lunch');
    type('Date of Lunch', '');
    expect(screenText()).toContain('Choose a real date.');
    type('Date of Lunch', '2026-08-14');
    expect(screenText()).not.toContain('Choose a real date.');

    button('Save correction')?.click();
    fixture.detectChanges();
    backend.expectNone('/api/v1/transactions/7');
    expect(screenText()).not.toContain('Save correction');
  });

  it('reads out a refused correction and keeps what was typed', () => {
    const open = vi.spyOn(snackBar, 'open');
    showRows([typed]);
    choose('Lunch', 'Correct the date, amount or description');
    type('Date of Lunch', '2026-08-13');
    button('Save correction')?.click();
    const request = backend.expectOne('/api/v1/transactions/7');
    expect(request.request.body).toEqual({ transactionDate: '2026-08-13' });
    const detail = 'An identical transaction is already recorded for that day.';
    request.flush({ detail }, { status: 409, statusText: 'Conflict' });
    fixture.detectChanges();

    expect(open).toHaveBeenCalledWith(detail, undefined, { duration: 6000 });
    expect((labelledAny('Date of Lunch') as HTMLInputElement).value).toBe('2026-08-13');
  });
});
