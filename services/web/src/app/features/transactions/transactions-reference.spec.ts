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

  afterEach(() => backend.verify());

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
