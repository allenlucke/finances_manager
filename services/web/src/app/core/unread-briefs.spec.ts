import { provideZonelessChangeDetection, signal } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { Router, provideRouter } from '@angular/router';
import { Component } from '@angular/core';
import { Auth, AuthState } from './auth';
import { UnreadBriefs } from './unread-briefs';

@Component({ template: '' })
class Blank {}

describe('UnreadBriefs', () => {
  const state = signal<AuthState>('anonymous');
  let backend: HttpTestingController;
  let unread: UnreadBriefs;
  const asked = () => backend.match('/api/v1/briefs/unread');
  const go = async (url: string) => {
    await TestBed.inject(Router).navigateByUrl(url);
    TestBed.tick();
  };

  beforeEach(() => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval', 'Date'] });
    state.set('anonymous');
    TestBed.configureTestingModule({
      providers: [
        provideZonelessChangeDetection(),
        provideHttpClient(),
        provideHttpClientTesting(),
        provideRouter([{ path: '**', component: Blank }]),
        { provide: Auth, useValue: { state, signedIn: () => state() === 'signed-in' } },
      ],
    });
    unread = TestBed.inject(UnreadBriefs);
    backend = TestBed.inject(HttpTestingController);
  });

  afterEach(() => {
    backend.verify();
    vi.useRealTimers();
  });

  it('asks on each page and every five minutes, only for somebody signed in, and stops when left alone', async () => {
    await go('/login');
    vi.advanceTimersByTime(5 * 60_000);
    expect(asked().length).toBe(0);

    state.set('signed-in');
    await go('/dashboard');
    asked().at(-1)!.flush({ count: 3, newest: null });
    expect(unread.words()).toBe('3 unread');
    await go('/budget');
    expect(asked().length).toBe(1);
    vi.advanceTimersByTime(5 * 60_000);
    expect(asked().length).toBe(1);

    // Fourteen days without anybody is what ends a session; a tab that keeps asking would prevent it.
    vi.advanceTimersByTime(12 * 60 * 60_000);
    asked();
    vi.advanceTimersByTime(24 * 60 * 60_000);
    expect(asked().length).toBe(0);

    state.set('anonymous');
    TestBed.tick();
    expect(unread.words()).toBeNull();
  });

  it('none is no mark, many is 99+, and one that could not be counted is not none', () => {
    const answer = (count: number | null) => {
      unread.load();
      backend
        .expectOne('/api/v1/briefs/unread')
        .flush(
          count === null ? null : { count, newest: null },
          count === null ? { status: 500, statusText: 'Error' } : undefined,
        );
    };
    answer(0);
    expect(unread.words()).toBeNull();
    answer(120);
    expect([unread.mark(), unread.words()]).toEqual(['99+', '120 unread']);
    answer(null);
    expect([unread.mark(), unread.words()]).toEqual(['?', 'unread could not be counted']);
  });
});
