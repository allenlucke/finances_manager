import { provideZonelessChangeDetection } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideRouter } from '@angular/router';
import { UnreadBriefs } from '../../core/unread-briefs';
import { UnreadLineComponent } from './unread-line';

describe('UnreadLineComponent', () => {
  it('says the newest unread one, nothing when there is none, and a failure as one', () => {
    TestBed.configureTestingModule({
      providers: [
        provideZonelessChangeDetection(),
        provideHttpClient(),
        provideHttpClientTesting(),
        provideRouter([]),
      ],
    });
    const fixture = TestBed.createComponent(UnreadLineComponent);
    const backend = TestBed.inject(HttpTestingController);
    const element = fixture.nativeElement as HTMLElement;
    const text = () => (element.textContent ?? '').replace(/\s+/g, ' ').trim();
    const answer = (body: object | null) => {
      TestBed.inject(UnreadBriefs).load();
      backend
        .expectOne('/api/v1/briefs/unread')
        .flush(body, body ? undefined : { status: 500, statusText: 'Error' });
      fixture.detectChanges();
    };
    fixture.detectChanges();
    expect(text()).toBe('');

    const newest = {
      key: 'brief:3',
      kind: 'brief',
      at: new Date(2026, 5, 2, 12).toISOString(),
      slot: 2,
      manual: false,
      body: 'Needs a look:\n• New: <b>One</b>\n• New: Two\n• New: Three',
    };
    answer({ count: 3, newest });
    expect(text()).toBe(
      'Second brief Jun 2, 2026, 12:00 PM, unreadNeeds a look: • New: <b>One</b> • New: Two' +
        'Read all 3 unread on the Briefs page',
    );
    expect(element.querySelector('a')?.getAttribute('href')).toBe('/briefs');
    answer({ count: 1, newest });
    expect(text()).toContain('Read it on the Briefs page');

    answer({ count: 0, newest: null });
    expect(text()).toBe('');

    answer(null);
    expect(element.querySelector('[role="alert"]')?.textContent).toBe(
      'Could not count the unread briefs. Reload the page to try again.',
    );
    backend.verify();
  });
});
