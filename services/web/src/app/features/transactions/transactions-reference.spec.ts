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

    component['filter'].setValue({ accountId: 7, q: 'store' }, { emitEvent: false });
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
