import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { BriefsComponent, clockTime } from './briefs';

/** What was sent, when, and why not. The text is the server's, and it is text. */
describe('BriefsComponent', () => {
  let backend: HttpTestingController;
  let fixture: ReturnType<typeof TestBed.createComponent<BriefsComponent>>;

  const element = () => fixture.nativeElement as HTMLElement;
  const text = () => (element().textContent ?? '').replace(/\s+/g, ' ');
  const run = (more: object) => ({
    id: 1,
    forDate: '2026-06-02',
    ranAt: '2026-06-02T17:00:00Z',
    manual: false,
    slot: 2,
    slotTime: '12:00:00',
    items: 1,
    sent: true,
    deliveryError: null,
    body: 'x',
    ...more,
  });
  const answer = (runs: object[]) => {
    backend.expectOne((r) => r.url === '/api/v1/digest/runs').flush(runs);
    fixture.detectChanges();
  };

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        provideZonelessChangeDetection(),
        provideHttpClient(),
        provideHttpClientTesting(),
      ],
    });
    fixture = TestBed.createComponent(BriefsComponent);
    backend = TestBed.inject(HttpTestingController);
  });

  afterEach(() => backend.verify());

  it('says the hour the way the server does', () => {
    answer([]);
    expect(['00:05:00', '08:30:00', '12:00:00', '16:30'].map(clockTime)).toEqual([
      '12:05 AM',
      '8:30 AM',
      '12:00 PM',
      '4:30 PM',
    ]);
  });

  it('shows the latest in full and folds the earlier ones, each with what became of it', () => {
    answer([
      run({ id: 5, body: 'Needs a look:\n• New: Charge from <b>Example</b>' }),
      run({ id: 4, slot: 1, slotTime: '08:30:00', sent: false }),
      run({ id: 3, sent: false, deliveryError: 'Slack answered 500' }),
      run({ id: 2, manual: true, slot: null, slotTime: null, deliveryError: 'Slack answered 500' }),
      run({ id: 1, slot: 1, slotTime: null }),
    ]);

    // As text: a payee's name comes from outside.
    expect(element().querySelector('.said')!.textContent).toBe(
      'Needs a look:\n• New: Charge from <b>Example</b>',
    );
    expect(element().querySelector('.said b')).toBeNull();
    expect(element().querySelector('.when')!.textContent).toContain('the 12:00 PM brief · sent');
    expect(element().querySelector('.earlier summary')!.textContent).toBe('4 earlier');
    const earlier = [...element().querySelectorAll('.earlier .when')].map((e) => e.textContent);
    expect(earlier[0]).toContain('the 8:30 AM brief · not sent: nothing in it was new');
    expect(earlier[1]).toContain('not sent: Slack answered 500');
    expect(earlier[2]).toContain('asked for · sent, but Slack answered 500');
    expect(earlier[3]).toContain('the daily digest · sent');
    expect(text()).not.toContain('No brief has gone out yet');
  });

  it('none yet is said, and is not what a failure says', () => {
    answer([]);
    expect(text()).toContain('No brief has gone out yet');
    expect(element().querySelector('[role="alert"]')).toBeNull();

    fixture = TestBed.createComponent(BriefsComponent);
    backend
      .expectOne((r) => r.url === '/api/v1/digest/runs')
      .flush(null, { status: 500, statusText: 'Error' });
    fixture.detectChanges();
    expect(element().querySelector('[role="alert"]')?.textContent).toContain(
      'Could not load the briefs.',
    );
    expect(element().querySelector('details')!.open).toBe(true);
    expect(text()).not.toContain('No brief has gone out yet');
  });
});
