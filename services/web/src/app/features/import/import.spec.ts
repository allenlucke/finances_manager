import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { provideRouter } from '@angular/router';
import { ImportResult } from '../../core/models';
import { ImportComponent, failureMessage } from './import';

/**
 * The import screen is where the parser's explanations finally reach a person. They were counted
 * into a log line and dropped for two weeks, so the assertions here read the DOM: a note nobody
 * renders is not a note.
 */
describe('failureMessage', () => {
  it('shows the reason the API wrote, whatever status carried it', () => {
    // "Unknown account" arrives as a 400 and used to be replaced by the fallback.
    expect(failureMessage({ status: 400, error: { detail: 'Unknown account' } })).toBe(
      'Unknown account',
    );
    expect(
      failureMessage({
        status: 422,
        error: { detail: 'The columns of this CSV are not ones that can be read here.' },
      }),
    ).toContain('The columns of this CSV are not ones');
  });

  it('never claims nothing was saved for a status it cannot interpret', () => {
    // A gateway timeout mid-import has no body, and by then the batch may have committed.
    for (const status of [0, 502, 504, undefined]) {
      const message = failureMessage({ status });
      expect(message, `status ${status}`).not.toContain('Nothing was saved');
      expect(message, `status ${status}`).toContain('import history');
    }
  });

  it('has a plain sentence for a refusal that carried no reason', () => {
    expect(failureMessage({ status: 422 })).toContain('could not be read');
    expect(failureMessage({ status: 422, error: { detail: '  ' } })).toContain('could not be read');
  });
});

describe('ImportComponent', () => {
  let backend: HttpTestingController;
  let component: Record<string, any>;
  let fixture: ReturnType<typeof TestBed.createComponent<ImportComponent>>;

  const applied: ImportResult = {
    id: 1,
    accountId: 1,
    filename: 'statement.csv',
    status: 'applied',
    rowCount: 3,
    appliedCount: 2,
    duplicateCount: 0,
    autoCategorized: 0,
    suggested: 0,
    transfersMarked: 0,
    error: null,
    startedAt: '2026-09-12T00:00:00Z',
    completedAt: '2026-09-12T00:00:01Z',
    unlinkedAccounts: [],
    warnings: [],
    gaps: [],
    sharesOnly: false,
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
    fixture = TestBed.createComponent(ImportComponent);
    component = fixture.componentInstance as unknown as Record<string, any>;
    backend = TestBed.inject(HttpTestingController);
    backend.match('/api/v1/accounts').forEach((r) => r.flush([]));
    backend.match('/api/v1/categories').forEach((r) => r.flush([]));
    backend.match('/api/v1/entities').forEach((r) => r.flush([]));
    backend.match('/api/v1/imports').forEach((r) => r.flush([]));
    backend
      .match((r) => r.url.startsWith('/api/v1/transactions'))
      .forEach((r) =>
        r.flush({ content: [], totalElements: 0, totalPages: 0, number: 0, size: 100 }),
      );
  });

  afterEach(() => backend.verify());

  it('offers PDF statements, and says when to use one', () => {
    fixture.detectChanges();

    const page = fixture.nativeElement as HTMLElement;
    const picker = page.querySelector('input[aria-label="Statement file"]') as HTMLInputElement;
    expect(picker.accept.split(',')).toEqual(expect.arrayContaining(['.pdf', 'application/pdf']));
    expect(page.textContent).toContain('CSV, OFX, QFX or PDF.');
    expect(page.textContent?.replace(/\s+/g, ' ')).toContain(
      'a month brought in both ways is counted twice',
    );
    // A positions file is only ever a CSV.
    const positions = page.querySelector('input[aria-label="Positions file"]') as HTMLInputElement;
    expect(positions.accept).not.toContain('pdf');
  });

  const tiles = () =>
    [...(fixture.nativeElement as HTMLElement).querySelectorAll('.outcome .strip > div')].map((d) =>
      d.textContent?.replace(/\s+/g, ' ').trim(),
    );
  /** Opens the ⋮ of the row described so, and gives what it offers. */
  const menuFor = (description: string) => {
    (fixture.nativeElement as HTMLElement)
      .querySelector<HTMLButtonElement>(`button[aria-label="More for ${description}"]`)!
      .click();
    fixture.detectChanges();
    return [...document.querySelectorAll<HTMLButtonElement>('.mat-mdc-menu-panel button')];
  };
  const said = (e: Element) => e.querySelector('.mat-mdc-menu-item-text')?.textContent ?? '';

  it('renders every note the parser wrote about the file, as text', () => {
    component['lastResult'].set({
      ...applied,
      warnings: [
        "line 3: 'nope' cannot be read as a date.",
        'File was not UTF-8; read as Windows-1252.',
      ],
    });
    fixture.detectChanges();

    const text = (fixture.nativeElement as HTMLElement).textContent ?? '';
    expect(text).toContain('2 notes from reading the file');
    expect(text).toContain("line 3: 'nope' cannot be read as a date.");
    expect(text).toContain('Windows-1252');
    expect(tiles()[2]).toBe('Notes2');
    expect(
      (fixture.nativeElement as HTMLElement).querySelector('.outcome .strip .warn'),
    ).not.toBeNull();
  });

  it('offers to say nothing happened beside a note that names a gap, and beside no other', () => {
    const note = 'No history file for Old plan covers Mar 15, 2023 to Apr 3, 2023.';
    const gap = {
      accountId: 7,
      accountName: 'Old plan',
      from: '2023-03-15',
      to: '2023-04-03',
      note,
    };
    component['lastResult'].set({ ...applied, warnings: [note, 'line 9: Empty'], gaps: [gap] });
    fixture.detectChanges();
    const items = [...(fixture.nativeElement as HTMLElement).querySelectorAll('.warnings li')];
    const buttons = items.map((li) => li.querySelector('button')?.textContent?.trim());
    expect(buttons).toEqual(['Nothing happened then', undefined]);

    items[0].querySelector('button')!.click();
    fixture.detectChanges();
    items[0].querySelector('form')!.dispatchEvent(new Event('submit', { cancelable: true }));
    backend.expectOne('/api/v1/quiet-stretches').flush({ id: 1 });
    fixture.detectChanges();
    expect(items[0].textContent).toContain('You said nothing happened then.');
    expect(items[0].querySelector('button')).toBeNull();
  });

  it('says nothing about notes when there were none', () => {
    component['lastResult'].set(applied);
    fixture.detectChanges();

    const text = (fixture.nativeElement as HTMLElement).textContent ?? '';
    expect(text).toContain('3 rows read');
    expect(tiles()).toEqual(['Added2', 'Already here0', 'Notes0']);
    expect(
      (fixture.nativeElement as HTMLElement).querySelector('.outcome .strip .warn'),
    ).toBeNull();
    expect(text).not.toMatch(/notes? from reading the file/);
  });

  it('describes a positions result in its own words, never as duplicates', () => {
    component['lastKind'].set('positions');
    component['lastResult'].set({ ...applied, rowCount: 9, appliedCount: 0, duplicateCount: 9 });
    fixture.detectChanges();

    const text = (fixture.nativeElement as HTMLElement).textContent ?? '';
    expect(tiles()).toEqual(['New holdings0', 'Updated9', 'Notes0']);
    expect(text).toContain('9 positions read.');
    expect(text).not.toContain('Already here');
  });

  const submit = () =>
    (fixture.nativeElement as HTMLElement).querySelector(
      'button[type="submit"]',
    ) as HTMLButtonElement;
  const whyNot = () =>
    (fixture.nativeElement as HTMLElement).querySelector('#import-not-ready')?.textContent?.trim();
  const aFile = () => new File(['Date,Description,Amount\n'], 'x.csv');

  it('chooses no account for the person, and says beside the button what is missing', () => {
    component['accounts'].value.set([
      { id: 4, name: 'Everyday checking', mask: '1234' },
      { id: 5, name: 'Card', mask: null },
    ]);
    fixture.detectChanges();

    expect(component['form'].getRawValue().accountId).toBeNull();
    expect(submit().disabled).toBe(true);
    expect(whyNot()).toBe('Choose an account and a file.');
    expect(submit().getAttribute('aria-describedby')).toBe('import-not-ready');

    component['file'].set(aFile());
    fixture.detectChanges();
    expect(whyNot()).toBe('Choose the account this file is for.');
    // Nor by pressing Enter in the form.
    component['upload']();
    backend.expectNone('/api/v1/imports');

    component['form'].patchValue({ accountId: 4 });
    fixture.detectChanges();
    expect(submit().disabled).toBe(false);
    expect(whyNot()).toBe('');

    component['file'].set(null);
    fixture.detectChanges();
    expect(whyNot()).toBe('Choose a file.');
  });

  it('sends the account that was chosen, and shows why the server refused it', () => {
    const said =
      'This file says it is for an account ending in 5678, and Everyday checking ends in 1234.';
    fixture.detectChanges();
    component['file'].set(aFile());
    component['form'].patchValue({ accountId: 4 });
    component['upload']();

    const request = backend.expectOne('/api/v1/imports');
    expect((request.request.body as FormData).get('accountId')).toBe('4');
    request.flush({ detail: said }, { status: 422, statusText: 'Unprocessable' });
    backend.match(() => true).forEach((r) => r.flush([]));
    fixture.detectChanges();

    expect(document.body.textContent).toContain(said);
    // Both stay as they were, so putting it right is one choice and one press.
    expect(component['file']()).not.toBeNull();
    expect(submit().disabled).toBe(false);
  });

  const sharesOnlyBox = () =>
    (fixture.nativeElement as HTMLElement).querySelector(
      'mat-checkbox input[type="checkbox"]',
    ) as HTMLInputElement;

  it('offers shares only, off, with what it does said beside it', () => {
    fixture.detectChanges();

    expect(sharesOnlyBox().checked).toBe(false);
    const box = (fixture.nativeElement as HTMLElement).querySelector('.shares-only')!;
    expect(box.textContent?.replace(/\s+/g, ' ').trim()).toBe(
      "Shares only For a history that lists shares, when this account's money is already here " +
        'from another file: its shares and prices are kept, and no transactions are added.',
    );
    expect(sharesOnlyBox().getAttribute('aria-describedby')).toContain('shares-only-hint');

    // And a file that is not one says nothing of it to the server.
    component['file'].set(aFile());
    component['form'].controls.accountId.setValue(4);
    component['upload']();
    const request = backend.expectOne('/api/v1/imports');
    expect((request.request.body as FormData).has('sharesOnly')).toBe(false);
    request.flush(applied);
    backend.match(() => true).forEach((r) => r.flush([]));
  });

  it('sends shares only when ticked, says what was not added, and is off for the next file', () => {
    const said =
      "Shares and prices were recorded. No transactions were added, because this account's money " +
      'is already here from another file.';
    fixture.detectChanges();
    sharesOnlyBox().click();
    fixture.detectChanges();
    component['file'].set(aFile());
    component['form'].controls.accountId.setValue(4);
    component['upload']();

    const request = backend.expectOne('/api/v1/imports');
    expect((request.request.body as FormData).get('sharesOnly')).toBe('true');
    request.flush({
      ...applied,
      rowCount: 8,
      appliedCount: 0,
      sharesOnly: true,
      warnings: [said],
    });
    backend.match(() => true).forEach((r) => r.flush([]));
    fixture.detectChanges();

    const text = (fixture.nativeElement as HTMLElement).textContent?.replace(/\s+/g, ' ') ?? '';
    expect(text).toContain('8 rows read for shares and prices. No transactions were added.');
    expect(text).toContain(said);
    expect(text).not.toContain('already present');
    expect(document.body.textContent).not.toContain('Nothing new.');
    expect(sharesOnlyBox().checked).toBe(false);
  });

  it('keeps the reason a file was refused beside the form until another is chosen', () => {
    fixture.detectChanges();
    const alert = () =>
      (fixture.nativeElement as HTMLElement).querySelector('.statement [role="alert"]');
    expect(alert()).toBeNull();
    component['file'].set(aFile());
    component['form'].controls.accountId.setValue(4);
    component['upload']();
    backend
      .expectOne('/api/v1/imports')
      .flush(
        { detail: 'The columns of this CSV are not ones that can be read here.' },
        { status: 422, statusText: 'No' },
      );
    backend.match(() => true).forEach((r) => r.flush([]));
    fixture.detectChanges();
    expect(alert()?.textContent).toContain(
      'The columns of this CSV are not ones that can be read here.',
    );
    // Once, and with nothing beside it that looks like a result.
    expect(
      document.body.textContent?.match(
        /The columns of this CSV are not ones that can be read here\./g,
      ),
    ).toHaveLength(1);
    expect((fixture.nativeElement as HTMLElement).querySelector('.outcome')).toBeNull();
    expect(past().open).toBe(false);

    component['chooseFile']({ target: { files: [aFile()] } } as never);
    fixture.detectChanges();
    expect(alert()).toBeNull();
  });

  it('with no reason given it opens the history it sends the person to', () => {
    fixture.detectChanges();
    component['file'].set(aFile());
    component['form'].controls.accountId.setValue(4);
    component['upload']();
    backend.expectOne('/api/v1/imports').flush(null, { status: 502, statusText: 'Bad' });
    backend.match(() => true).forEach((r) => r.flush([]));
    fixture.detectChanges();
    expect(words(fixture.nativeElement)).toContain('Check the import history below');
    expect(past().open).toBe(true);
  });

  const past = () =>
    (fixture.nativeElement as HTMLElement).querySelector<HTMLDetailsElement>('.past details')!;

  it('folds the past, counts what failed on it, and opens it when it could not be loaded', () => {
    component['batches'].value.set([applied, { ...applied, id: 2, status: 'failed' }]);
    fixture.detectChanges();
    expect(past().open).toBe(false);
    expect(words(past().querySelector('summary'))).toBe('Import history (2) 1 failed');
    component['batches'].value.set([applied]);
    component['batches'].error.set('Could not load import history.');
    fixture.detectChanges();
    expect(past().open).toBe(true);
    expect(words(past().querySelector('summary'))).not.toContain('failed');
  });

  it('says what a PDF costs as soon as one is chosen', () => {
    fixture.detectChanges();
    const special = (fixture.nativeElement as HTMLElement).querySelector<HTMLDetailsElement>(
      '.special',
    )!;
    expect(special.open).toBe(false);
    expect(special.querySelector('.caution')).toBeNull();
    component['file'].set(new File([''], 'March.PDF'));
    fixture.detectChanges();
    expect(special.open).toBe(true);
    expect(words(special.querySelector('.caution'))).toContain('is counted twice');
  });

  it('leaves the box ticked when the server refused the file', () => {
    fixture.detectChanges();
    sharesOnlyBox().click();
    fixture.detectChanges();
    component['file'].set(aFile());
    component['form'].controls.accountId.setValue(4);
    component['upload']();
    backend
      .expectOne('/api/v1/imports')
      .flush({ detail: 'This file lists no shares' }, { status: 422, statusText: 'No' });
    backend.match(() => true).forEach((r) => r.flush([]));
    fixture.detectChanges();
    expect(document.body.textContent).toContain('This file lists no shares');
    expect(sharesOnlyBox().checked).toBe(true);
  });

  it('sends no account at all when the file is to say', () => {
    // An id of 0 for "none" was a 400 the person could not read; an export that names its own
    // accounts, and the first import into an empty install, both have none to give.
    component['file'].set(aFile());
    component['form'].patchValue({ accountId: 'file' });
    component['upload']();

    const request = backend.expectOne('/api/v1/imports');
    expect((request.request.body as FormData).has('accountId')).toBe(false);
    request.flush({ ...applied, unlinkedAccounts: [] });
    backend.match(() => true).forEach((r) => r.flush([]));
  });

  it('a failed accounts request is a sentence, not an empty select', () => {
    // Reset the flushed-in-beforeEach state by creating a fresh component whose accounts fail.
    const failing = TestBed.createComponent(ImportComponent);
    backend
      .match('/api/v1/accounts')
      .forEach((r) => r.flush(null, { status: 500, statusText: 'Error' }));
    backend.match('/api/v1/categories').forEach((r) => r.flush([]));
    backend.match('/api/v1/entities').forEach((r) => r.flush([]));
    backend.match('/api/v1/imports').forEach((r) => r.flush([]));
    backend
      .match((r) => r.url.startsWith('/api/v1/transactions'))
      .forEach((r) =>
        r.flush({ content: [], totalElements: 0, totalPages: 0, number: 0, size: 100 }),
      );
    failing.detectChanges();

    expect((failing.nativeElement as HTMLElement).textContent).toContain('Could not load accounts');
    // The way out is said once. The template used to add its own "Reload" after the sentence.
    expect((failing.nativeElement as HTMLElement).textContent?.match(/reload/gi)).toHaveLength(1);
  });

  it("shows the file's own word for a row waiting in the review queue", () => {
    // A "Return" beside a credit says which category to refund; the API kept the hint and threw
    // the word away until V9.
    component['reviewPage'].value.set({
      content: [
        {
          id: 1,
          accountId: 1,
          categoryId: null,
          transactionDate: '2026-08-07',
          amount: 12,
          direction: 'credit',
          signedAmount: 12,
          description: 'KROGER #4521',
          merchant: 'KROGER',
          transfer: false,
          transferAccountId: null,
          transferGroupId: null,
          source: 'file_import',
          sourceType: 'Return',
        },
        {
          id: 2,
          accountId: 1,
          categoryId: null,
          transactionDate: '2026-08-08',
          amount: 5,
          direction: 'debit',
          signedAmount: -5,
          description: 'COFFEE',
          merchant: 'COFFEE',
          transfer: false,
          transferAccountId: null,
          transferGroupId: null,
          source: 'manual',
          sourceType: null,
        },
      ],
      totalElements: 2,
      totalPages: 1,
      number: 0,
      size: 100,
    });
    fixture.detectChanges();

    const text = (fixture.nativeElement as HTMLElement).textContent ?? '';
    expect(text).toContain('file says Return');
    expect(text.match(/file says/g)).toHaveLength(1);
  });

  it('keeps the notes with the import in the history', () => {
    component['batches'].value.set([
      { ...applied, warnings: ['line 9: the amount is empty. This row was left out.'] },
    ]);
    fixture.detectChanges();

    const text = (fixture.nativeElement as HTMLElement).textContent ?? '';
    expect(text).toContain('1 note from the parser');
    expect(text).toContain('line 9: the amount is empty. This row was left out.');
  });

  const page = (rows: unknown[]) => ({
    content: rows,
    totalElements: rows.length,
    totalPages: 1,
    number: 0,
    size: 100,
  });
  const reviewRow = (suggestion: unknown) => ({
    id: 7,
    accountId: 1,
    categoryId: null,
    transactionDate: '2026-08-07',
    amount: 22.99,
    direction: 'debit',
    signedAmount: -22.99,
    description: 'NETFLIX.COM',
    merchant: 'NETFLIX.COM',
    transfer: false,
    transferAccountId: null,
    transferGroupId: null,
    source: 'file_import',
    sourceType: null,
    suggestion: suggestion,
  });

  it('shows a suggestion in words and accepts it with one click', () => {
    component['reviewPage'].value.set(
      page([
        reviewRow({
          categoryId: 5,
          categoryName: 'Subscriptions',
          suggestedName: 'Subscriptions',
          confidence: 0.9,
          method: 'rule',
          rationale: 'merchant rule: NETFLIX',
        }),
      ]),
    );
    fixture.detectChanges();

    const text = (fixture.nativeElement as HTMLElement).textContent ?? '';
    expect(text).toContain('Suggested: Subscriptions (90%, a rule)');
    expect(text).toContain('merchant rule: NETFLIX');
    const accept = [...(fixture.nativeElement as HTMLElement).querySelectorAll('button')].find(
      (b) => b.textContent?.includes('Accept'),
    )!;
    accept.click();

    const request = backend.expectOne('/api/v1/transactions/7/category');
    expect(request.request.method).toBe('PUT');
    expect(request.request.body).toEqual({ categoryId: 5 });
    request.flush({});
    backend.match(() => true).forEach((r) => r.flush([]));
  });

  it('offers to create a category a rule named that the person does not have', () => {
    component['reviewPage'].value.set(
      page([
        reviewRow({
          categoryId: null,
          categoryName: null,
          suggestedName: 'Subscriptions',
          confidence: 0.9,
          method: 'rule',
          rationale: null,
        }),
      ]),
    );
    fixture.detectChanges();

    const create = [...(fixture.nativeElement as HTMLElement).querySelectorAll('button')].find(
      (b) => b.textContent?.includes('Create "Subscriptions" and apply'),
    )!;
    expect(create).toBeDefined();
    create.click();

    const created = backend.expectOne('/api/v1/categories');
    expect(created.request.body).toEqual({ name: 'Subscriptions', kind: 'expense' });
    created.flush({ id: 9, name: 'Subscriptions', kind: 'expense', active: true });
    const applied = backend.expectOne('/api/v1/transactions/7/category');
    expect(applied.request.body).toEqual({ categoryId: 9 });
    applied.flush({});
    backend.match(() => true).forEach((r) => r.flush([]));
  });

  it('asking for suggestions posts, and the outcome is said in a sentence', () => {
    fixture.detectChanges();
    const button = [...(fixture.nativeElement as HTMLElement).querySelectorAll('button')].find(
      (b) => b.textContent?.includes('Suggest categories'),
    )!;
    button.click();

    const request = backend.expectOne('/api/v1/transactions/suggest');
    expect(request.request.method).toBe('POST');
    request.flush({ considered: 4, suggested: 3, applied: 2, notes: [] });
    backend.match(() => true).forEach((r) => r.flush([]));
    fixture.detectChanges();

    expect(document.body.textContent).toContain(
      '2 of 4 categorized automatically, 1 with a suggestion to review.',
    );
  });

  it('says how the suggestions have done, with the denominator', () => {
    component['stats'].value.set({
      open: 1,
      applied: 3,
      accepted: 1,
      corrected: 1,
      rejected: 0,
      byRule: 4,
      bySimilarity: 1,
      precisionPct: 80,
    });
    fixture.detectChanges();

    const text = (fixture.nativeElement as HTMLElement).textContent ?? '';
    expect(text).toContain('3 applied automatically, 1 accepted, 1 corrected');
    expect(text).toContain('80% right of 5 judged');
  });

  it('a row has its category and one menu, and the menu says it is a transfer', () => {
    component['reviewPage'].value.set(page([reviewRow(null)]));
    fixture.detectChanges();
    const row = (fixture.nativeElement as HTMLElement).querySelector('[data-row="7"]')!;
    expect(row.querySelectorAll('button')).toHaveLength(1);
    expect(row.querySelector('mat-select')?.getAttribute('aria-label')).toBe(
      'Category for NETFLIX.COM',
    );
    const items = menuFor('NETFLIX.COM');
    expect(items.map((i) => said(i).trim())).toEqual([
      "It's a transfer, not spending",
      'Set aside for later',
    ]);
    items[0].click();
    const request = backend.expectOne('/api/v1/transactions/7/transfer');
    expect(request.request.body).toEqual({ transfer: true });
    request.flush({});
    backend.match(() => true).forEach((r) => r.flush([]));
  });

  it('a suggested transfer can be accepted or refused', () => {
    component['reviewPage'].value.set(
      page([
        reviewRow({
          categoryId: null,
          categoryName: null,
          suggestedName: null,
          confidence: 0.85,
          method: 'rule',
          rationale: 'Same amount, opposite direction, on Card on 2026-08-08',
          transfer: true,
        }),
      ]),
    );
    fixture.detectChanges();
    const element = fixture.nativeElement as HTMLElement;
    expect(element.textContent).toContain('Suggested: a transfer between your accounts');
    expect(element.textContent).toContain('Same amount, opposite direction');
    (
      element.querySelector(
        'button[aria-label="Accept transfer for NETFLIX.COM"]',
      ) as HTMLButtonElement
    ).click();
    const request = backend.expectOne('/api/v1/transactions/7/transfer');
    expect(request.request.body).toEqual({ transfer: true });
    request.flush({});
    backend.match(() => true).forEach((r) => r.flush([]));
  });

  it('marks a set-aside row, counts it in the heading, and can bring it back', () => {
    const row = {
      id: 1,
      accountId: 1,
      categoryId: null,
      transactionDate: '2026-08-07',
      amount: 300,
      direction: 'debit',
      signedAmount: -300,
      description: 'Withdrawal',
      merchant: null,
      transfer: false,
      transferAccountId: null,
      transferGroupId: null,
      source: 'file_import',
      sourceType: null,
    };
    component['reviewPage'].value.set({
      content: [
        { ...row, id: 2, description: 'COFFEE' },
        { ...row, note: 'Asked the credit union', setAside: true },
      ],
      totalElements: 2,
      totalPages: 1,
      number: 0,
      size: 100,
    });
    fixture.detectChanges();

    const text = () =>
      ((fixture.nativeElement as HTMLElement).textContent ?? '').replace(/\s+/g, ' ');
    expect(text()).toContain('1 set aside for later, shown last');
    expect(text()).toContain('Note: Asked the credit union');
    const back = menuFor('Withdrawal').find((b) => said(b).includes('Bring back'));
    expect(back).toBeDefined();
    back!.click();
    const request = backend.expectOne('/api/v1/transactions/1/note');
    expect(request.request.body).toEqual({ setAside: false });
    request.flush({ ...row, setAside: false });
    backend.match('/api/v1/imports').forEach((r) => r.flush([]));
    backend
      .match((r) => r.url.startsWith('/api/v1/transactions'))
      .forEach((r) =>
        r.flush({
          content: [{ ...row, id: 2, description: 'COFFEE' }, row],
          totalElements: 2,
          totalPages: 1,
          number: 0,
          size: 100,
        }),
      );
    fixture.detectChanges();

    expect(text()).not.toContain('set aside for later');
  });

  it('a new account is told what each list is for, with no score of nothing', () => {
    const text = () =>
      ((fixture.nativeElement as HTMLElement).textContent ?? '').replace(/\s+/g, ' ');
    const score = (applied: number) => ({
      applied,
      accepted: 0,
      corrected: 0,
      waiting: 0,
      precisionPct: null,
    });
    component['stats'].value.set(score(0));
    fixture.detectChanges();
    expect(text()).toContain('No imports yet. Each file you bring in is listed here');
    expect(text()).toContain('Nothing waiting. Imported transactions that need a category');
    expect(text()).not.toContain('So far:');

    component['stats'].value.set(score(3));
    fixture.detectChanges();
    expect(text()).toContain('So far: 3 applied automatically');

    component['stats'].value.set(null);
    component['stats'].error.set('Could not load how the suggestions have done.');
    fixture.detectChanges();
    expect(text()).toContain('Could not load how the suggestions have done.');
    expect(text()).not.toContain('So far:');
  });

  const rowsOf = (selector: string) =>
    (fixture.nativeElement as HTMLElement).querySelectorAll(`${selector} tr.mat-mdc-row`).length;
  const toggleOf = (list: string) =>
    (fixture.nativeElement as HTMLElement).querySelector(
      `button[aria-controls="${list}"]`,
    ) as HTMLButtonElement | null;
  const words = (e: Element | null) => (e?.textContent ?? '').replace(/\s+/g, ' ').trim();

  it('shows the newest five imports, says how many there are, and opens the rest', () => {
    component['batches'].value.set(
      Array.from({ length: 8 }, (_, i) => ({
        ...applied,
        id: 100 - i,
        filename: `file-${i}.csv`,
        status: i === 6 ? 'failed' : 'applied',
      })),
    );
    fixture.detectChanges();

    expect(words(fixture.nativeElement)).toContain('Import history (8)');
    expect(rowsOf('#import-history')).toBe(5);
    expect(words(fixture.nativeElement)).not.toContain('file-6.csv');
    const toggle = toggleOf('import-history')!;
    // A failure out of sight is said on the button that would show it.
    expect(words(toggle)).toContain('Show 3 older imports (1 failed)');
    expect(toggle.getAttribute('aria-expanded')).toBe('false');

    toggle.click();
    fixture.detectChanges();
    expect(rowsOf('#import-history')).toBe(8);
    expect(toggle.getAttribute('aria-expanded')).toBe('true');
    expect(words(toggle)).toContain('Show only the newest 5');

    component['batches'].value.set([applied]);
    fixture.detectChanges();
    expect(toggleOf('import-history')).toBeNull();
  });

  it('a number an account here used to have cannot be created again, and the reason is shown', async () => {
    component['entities'].value.set([{ id: 1, name: 'Home', kind: 'personal', active: true }]);
    component['lastResult'].set({
      ...applied,
      unlinkedAccounts: [{ key: 'k', mask: '5678', name: 'Old card', transactionCount: 2 }],
    });
    const created = component['createAndRetry']();
    const detail = '5678 is an earlier number of Travel card, so Old card cannot end in it.';
    backend
      .expectOne((r) => r.method === 'POST' && r.url === '/api/v1/accounts')
      .flush({ detail }, { status: 422, statusText: 'Unprocessable' });
    await created;
    fixture.detectChanges();
    expect(document.body.textContent).toContain(detail);
    expect(document.body.textContent).not.toContain('Could not create those accounts');
  });

  it('shows the first ten rows waiting for a category, with the whole count in the heading', () => {
    component['reviewPage'].value.set({
      ...page(Array.from({ length: 12 }, (_, i) => ({ ...reviewRow(null), id: i + 1 }))),
      totalElements: 130,
    });
    fixture.detectChanges();

    expect(words(fixture.nativeElement)).toContain('Needs a category (130)');
    expect(words(fixture.nativeElement)).toContain('The first 12 of 130 are here.');
    expect(rowsOf('#review-list')).toBe(10);
    const toggle = toggleOf('review-list')!;
    expect(words(toggle)).toContain('Show 2 more');
    toggle.click();
    fixture.detectChanges();
    expect(rowsOf('#review-list')).toBe(12);
  });
});
