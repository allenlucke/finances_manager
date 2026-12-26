import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { provideNativeDateAdapter } from '@angular/material/core';
import { ActivatedRoute, convertToParamMap, provideRouter } from '@angular/router';
import { TransactionsComponent } from './transactions';

/** The accounts and categories requests, which used to have no error branch at all. */
describe('TransactionsComponent reference data', () => {
  let backend: HttpTestingController;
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
    backend = TestBed.inject(HttpTestingController);
  });

  afterEach(() => {
    // Asked for beside every ledger request; what it draws is read in the tests that are about it.
    backend.match((r) => r.url === '/api/v1/reports/spending-by-category');
    backend.verify();
  });

  it('a failed accounts request is an error on screen, not an install with no accounts', () => {
    backend.expectOne('/api/v1/accounts').flush(null, { status: 500, statusText: 'Error' });
    backend.expectOne('/api/v1/categories').flush([]);
    backend.expectOne('/api/v1/entities').flush([]);
    backend
      .expectOne((r) => r.url.startsWith('/api/v1/transactions'))
      .flush({ content: [], totalElements: 0, totalPages: 0, number: 0, size: 200 });
    fixture.detectChanges();

    const text = (fixture.nativeElement as HTMLElement).textContent ?? '';
    expect(text).toContain('Could not load accounts');
    expect(text).not.toContain('No accounts yet');
  });
});

describe('TransactionsComponent opened from an account', () => {
  it('asks for that account and that range, once', () => {
    TestBed.configureTestingModule({
      providers: [
        provideZonelessChangeDetection(),
        provideHttpClient(),
        provideHttpClientTesting(),
        provideNativeDateAdapter(),
        provideRouter([]),
        {
          provide: ActivatedRoute,
          useValue: {
            snapshot: {
              queryParamMap: convertToParamMap({
                accountId: '7',
                from: '2025-10-02',
                to: '2026-12-23',
              }),
            },
          },
        },
      ],
    });
    const fixture = TestBed.createComponent(TransactionsComponent);
    const backend = TestBed.inject(HttpTestingController);
    for (const path of ['accounts', 'categories', 'entities']) {
      backend.expectOne(`/api/v1/${path}`).flush([]);
    }

    const { params } = backend.expectOne((r) => r.url === '/api/v1/transactions').request;
    expect(params.get('accountId')).toBe('7');
    expect(params.get('from')).toBe('2025-10-02');
    expect(params.get('to')).toBe('2026-12-23');
    // The filter on screen says so too, or the ledger would look like all of it.
    const component = fixture.componentInstance as unknown as Record<string, any>;
    expect(component['filter'].value.accountId).toBe(7);
  });
});

describe('TransactionsComponent and where it went', () => {
  it('asks for spending with the ledger’s own dates, account and search, and draws it', () => {
    TestBed.configureTestingModule({
      providers: [
        provideZonelessChangeDetection(),
        provideHttpClient(),
        provideHttpClientTesting(),
        provideNativeDateAdapter(),
        provideRouter([]),
      ],
    });
    const fixture = TestBed.createComponent(TransactionsComponent);
    const backend = TestBed.inject(HttpTestingController);
    const component = fixture.componentInstance as unknown as Record<string, any>;
    const where = () =>
      ((fixture.nativeElement as HTMLElement).querySelector('.where')?.textContent ?? '').replace(
        /\s+/g,
        ' ',
      );
    for (const path of ['accounts', 'categories', 'entities']) {
      backend.expectOne(`/api/v1/${path}`).flush([]);
    }
    backend.match(() => true); // the first load, replaced below

    component['filter'].setValue(
      { accountId: 7, q: 'store', category: null },
      { emitEvent: false },
    );
    component['range'].setValue(
      { from: new Date(2026, 10, 1), to: new Date(2026, 10, 30) },
      { emitEvent: false },
    );
    component['reload']();
    const ledger = backend.expectOne((r) => r.url === '/api/v1/transactions');
    const spending = backend.expectOne((r) => r.url === '/api/v1/reports/spending-by-category');
    for (const name of ['from', 'to', 'accountId', 'q']) {
      expect(spending.request.params.get(name)).toBe(ledger.request.params.get(name));
    }
    expect(spending.request.params.get('from')).toBe('2026-11-01');
    ledger.flush({
      content: [
        {
          id: 1,
          accountId: 7,
          categoryId: 3,
          transactionDate: '2026-11-03',
          description: 'Big store',
          signedAmount: -40,
          amount: 40,
          transfer: false,
        },
      ],
      totalElements: 512,
      totalPages: 3,
      number: 0,
      size: 200,
    });
    spending.flush({
      from: '2026-11-01',
      to: '2026-11-30',
      accountId: 7,
      total: 900,
      charted: 900,
      heldForOthers: 0,
      categories: [{ categoryId: 3, name: 'Groceries', amount: 900, count: 512, position: 1 }],
    });
    fixture.detectChanges();
    expect(where()).toContain('Groceries$900.00100.0%');
    expect(where()).toContain('This covers all 512 transactions that match');
    expect(where()).toContain('Pick a category to list only its transactions.');
    expect(where()).not.toContain('Show every category');

    // Nothing matches: the ledger says so once, and there is no empty picture above it.
    component['reload']();
    backend
      .expectOne((r) => r.url === '/api/v1/transactions')
      .flush({ content: [], totalElements: 0, totalPages: 0, number: 0, size: 200 });
    backend.match((r) => r.url === '/api/v1/reports/spending-by-category');
    fixture.detectChanges();
    expect(where()).toBe('');
    backend.verify();
  });
});

describe('TransactionsComponent and one category', () => {
  function open(query: Record<string, string>) {
    TestBed.configureTestingModule({
      providers: [
        provideZonelessChangeDetection(),
        provideHttpClient(),
        provideHttpClientTesting(),
        provideNativeDateAdapter(),
        provideRouter([]),
        {
          provide: ActivatedRoute,
          useValue: { snapshot: { queryParamMap: convertToParamMap(query) } },
        },
      ],
    });
    const fixture = TestBed.createComponent(TransactionsComponent);
    const backend = TestBed.inject(HttpTestingController);
    backend.expectOne('/api/v1/accounts').flush([]);
    backend.expectOne('/api/v1/entities').flush([]);
    backend
      .expectOne('/api/v1/categories')
      .flush([{ id: 3, name: 'Groceries', kind: 'expense', parentId: null, active: true }]);
    /** The ledger and its picture, which are always asked for the same thing. */
    const answer = () => {
      const ledger = backend.expectOne((r) => r.url === '/api/v1/transactions');
      const picture = backend.expectOne((r) => r.url === '/api/v1/reports/spending-by-category');
      for (const name of ['from', 'to', 'categoryId', 'uncategorized']) {
        expect(picture.request.params.get(name)).toBe(ledger.request.params.get(name));
      }
      ledger.flush({
        content: [
          {
            id: 1,
            accountId: 7,
            categoryId: 3,
            transactionDate: '2026-11-03',
            description: 'Big store',
            signedAmount: -40,
            amount: 40,
            transfer: false,
          },
        ],
        totalElements: 1,
        totalPages: 1,
        number: 0,
        size: 200,
      });
      picture.flush({
        from: '2026-11-01',
        to: '2026-11-30',
        accountId: null,
        total: 40,
        charted: 40,
        heldForOthers: 0,
        categories: [{ categoryId: 3, name: 'Groceries', amount: 40, count: 1, position: 1 }],
      });
      fixture.detectChanges();
      return ledger.request.params;
    };
    const root = fixture.nativeElement as HTMLElement;
    // A select shows its choice a moment after it is given one.
    const filterText = async () => {
      await fixture.whenStable();
      fixture.detectChanges();
      return [...root.querySelectorAll('.filters mat-form-field')]
        .map((f) => f.textContent?.replace(/\s+/g, ' ').trim())
        .find((t) => t?.startsWith('In category'));
    };
    const button = (words: string) =>
      [...root.querySelectorAll<HTMLButtonElement>('.where button')].find((b) =>
        b.textContent?.includes(words),
      );
    return { answer, filterText, button };
  }

  it('opens on the category and month the dashboard sent it, says so, and can show the rest', async () => {
    const { answer, filterText, button } = open({
      categoryId: '3',
      from: '2026-11-01',
      to: '2026-11-30',
    });
    const asked = answer();
    expect(asked.get('categoryId')).toBe('3');
    expect(asked.get('from')).toBe('2026-11-01');
    expect(asked.get('to')).toBe('2026-11-30');
    expect(await filterText()).toContain('Groceries');

    button('Show every category')!.click();
    await new Promise((resolve) => setTimeout(resolve, 300));
    expect(answer().has('categoryId')).toBe(false);
    expect(await filterText()).toContain('Every category');
    expect(button('Show every category')).toBeUndefined();

    // And a name in the picture's table narrows it again.
    button('Groceries')!.click();
    await new Promise((resolve) => setTimeout(resolve, 300));
    expect(answer().get('categoryId')).toBe('3');
  });

  it('can be sent to what has no category, and ignores a category that is not a number', async () => {
    const { answer, filterText } = open({ uncategorized: 'true' });
    const asked = answer();
    expect(asked.get('uncategorized')).toBe('true');
    expect(asked.has('categoryId')).toBe(false);
    expect(await filterText()).toContain('Uncategorized');

    TestBed.resetTestingModule();
    const nonsense = open({ categoryId: 'x' }).answer();
    expect(nonsense.has('categoryId')).toBe(false);
    expect(nonsense.has('uncategorized')).toBe(false);
  });
});
