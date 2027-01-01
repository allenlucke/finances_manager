import { provideZonelessChangeDetection } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideRouter } from '@angular/router';
import { BriefEntry } from '../../core/models';
import { UnreadBriefs } from '../../core/unread-briefs';
import { clockTime } from './brief-words';
import { BriefsComponent } from './briefs';

/** Every brief and notification in one place. What a person reads in each state is read off the screen. */
describe('BriefsComponent', () => {
  let backend: HttpTestingController;
  let fixture: ReturnType<typeof TestBed.createComponent<BriefsComponent>>;

  const element = () => fixture.nativeElement as HTMLElement;
  const words = (e: Element | null | undefined) =>
    (e?.textContent ?? '').replace(/\s+/g, ' ').trim();
  const text = () => words(element());
  const tile = (i: number) => words(element().querySelectorAll('.strip > div')[i]);
  const button = (name: string) =>
    [...element().querySelectorAll('button')].find((b) => words(b) === name);
  const alerts = () => [...element().querySelectorAll('[role="alert"]')].map(words);

  /** On this browser's clock, so the day and the hour do not depend on where the tests run. */
  const at = (day: number, hour: number, minute = 0) =>
    new Date(2026, 5, day, hour, minute).toISOString();
  const entry = (more: Partial<BriefEntry>): BriefEntry => ({
    key: 'brief:1',
    kind: 'brief',
    at: at(2, 8, 30),
    slot: 1,
    slotTime: '08:30:00',
    manual: false,
    symbol: null,
    body: 'Needs a look:\n• One thing',
    outcome: 'kept_here',
    deliveredTo: null,
    deliveryError: null,
    briefedAt: null,
    unread: true,
    names: [],
    ...more,
  });
  const feed = (entries: BriefEntry[], more: object = {}) => ({
    entries,
    total: entries.length,
    unread: entries.filter((e) => e.unread).length,
    newestBriefAt: entries.find((e) => e.kind === 'brief')?.at ?? null,
    more: false,
    ...more,
  });
  const settings = (slack: boolean, more: object = {}) => ({
    digestEnabled: true,
    briefs: [
      { slot: 1, at: '08:30:00', on: true },
      { slot: 2, at: '12:00:00', on: false },
      { slot: 3, at: '16:30:00', on: true },
    ],
    notifierConfigured: slack,
    channels: [
      { name: 'ntfy', configured: false },
      { name: 'Slack', configured: slack },
    ],
    ...more,
  });

  function answer(body: object | null, said: object | null = settings(false)): void {
    const fail = { status: 500, statusText: 'Error' };
    const list = backend.expectOne('/api/v1/briefs');
    if (body) list.flush(body);
    else list.flush(null, fail);
    const where = backend.expectOne('/api/v1/digest/settings');
    if (said) where.flush(said);
    else where.flush(null, fail);
    fixture.detectChanges();
  }
  /** jsdom sends no toggle event when a fold is opened. */
  function open(details: Element): void {
    (details as HTMLDetailsElement).open = true;
    details.dispatchEvent(new Event('toggle'));
    fixture.detectChanges();
  }

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        provideZonelessChangeDetection(),
        provideHttpClient(),
        provideHttpClientTesting(),
        provideRouter([]),
      ],
    });
    fixture = TestBed.createComponent(BriefsComponent);
    backend = TestBed.inject(HttpTestingController);
    fixture.detectChanges();
  });

  afterEach(() => backend.verify());

  it('says the hour the way the server does', () => {
    answer(feed([]));
    expect(['00:05:00', '08:30:00', '12:00:00', '16:30'].map(clockTime)).toEqual([
      '12:05 AM',
      '8:30 AM',
      '12:00 PM',
      '4:30 PM',
    ]);
  });

  it('loading, nothing yet and a failure are three different things', () => {
    const empty = 'Nothing has been written yet.';
    expect(text()).toContain('Loading the briefs.');
    expect(text()).not.toContain(empty);
    expect(tile(0)).toBe('Unread—');

    answer(feed([]));
    expect(text()).toContain(empty);
    expect(text()).not.toContain('Loading the briefs.');
    expect(tile(0)).toBe('Unread0');
    expect(tile(1)).toBe('Newest briefNone yet');
    expect(button('Mark all read')).toBeUndefined();
    expect(alerts()).toEqual([]);

    fixture = TestBed.createComponent(BriefsComponent);
    fixture.detectChanges();
    answer(null, null);
    expect(alerts()).toEqual([
      'Could not load when and where briefs go. Reload the page to try again.',
      'Could not load the briefs. Reload the page to try again.',
    ]);
    expect(text()).not.toContain(empty);
    expect(text()).not.toContain('None yet');
    expect(text()).not.toContain('Kept here only');
    expect(tile(0)).toBe('Unread—');
  });

  it('an unusual move with no channel set up is kept here, unread, and not said as a failure', () => {
    answer(
      feed([
        entry({
          key: 'move:1',
          kind: 'move',
          at: at(3, 10),
          symbol: 'MSFT',
          body: 'MSFT fell 6.2% today. In the 200 sessions kept, no day moved more.',
        }),
      ]),
    );

    const row = element().querySelector('.entry')!;
    expect(words(row.querySelector('.kind'))).toBe('Unusual move');
    expect(words(row.querySelector('.became'))).toBe('Kept here. No channel is set up.');
    expect(row.querySelector('.failed')).toBeNull();
    expect(words(row)).not.toContain('Not sent');
    expect(row.classList.contains('unread') || row.querySelector('.unread') !== null).toBe(true);
  });

  it('is one list by day, newest first, and each says what it is and what became of it', () => {
    answer(
      feed([
        entry({
          key: 'move:1',
          kind: 'move',
          at: at(3, 10),
          symbol: 'MSFT',
          body: 'MSFT moved',
          outcome: 'failed',
          deliveryError: 'Slack answered 500',
        }),
        entry({
          key: 'alert:2',
          kind: 'alert',
          at: at(3, 9),
          symbol: 'AAPL',
          body: 'AAPL is above 190: 195',
          outcome: 'held',
        }),
        entry({
          key: 'brief:4',
          at: at(2, 16, 30),
          slot: 3,
          outcome: 'sent',
          deliveredTo: 'Slack',
        }),
        entry({
          key: 'brief:3',
          at: at(2, 13),
          slot: null,
          slotTime: null,
          manual: true,
          outcome: 'sent',
          deliveryError: 'Slack answered 500; ntfy took it',
        }),
        entry({
          key: 'brief:2',
          at: at(2, 8, 30),
          body: 'Needs a look:\n• New: Charge from <b>Example</b>',
        }),
        entry({ key: 'brief:1', at: at(1, 7, 30), slot: null, outcome: 'sent', unread: false }),
      ]),
    );

    expect([...element().querySelectorAll('h3')].map(words)).toEqual([
      'Jun 3, 2026',
      'Jun 2, 2026',
      'Jun 1, 2026',
    ]);
    const rows = [...element().querySelectorAll('.entry')];
    expect(
      rows.map((r) => `${words(r.querySelector('.time'))} ${words(r.querySelector('.kind'))}`),
    ).toEqual([
      '10:00 AM Unusual move',
      '9:00 AM Price alert',
      '4:30 PM Third brief',
      '1:00 PM Brief sent by hand',
      '8:30 AM First brief',
      '7:30 AM Daily digest',
    ]);
    expect(rows.map((r) => words(r.querySelector('.became')))).toEqual([
      'Not sent: Slack answered 500',
      "Past the day's limit for alerts, so it was not sent on its own. The next brief has it.",
      'Sent to Slack.',
      'Sent, but not by every channel: Slack answered 500; ntfy took it',
      'Kept here. No channel is set up.',
      'Sent.',
    ]);
    // Red is for what was tried and failed. No channel is neither red nor a caution.
    expect(rows.map((r) => r.querySelector('.failed') !== null)).toEqual([
      true,
      false,
      false,
      true,
      false,
      false,
    ]);
    expect(rows.map((r) => r.querySelector('.tag') !== null)).toEqual([
      true,
      true,
      true,
      true,
      true,
      false,
    ]);
    // As text: a payee's name comes from outside.
    expect([...rows[4].querySelectorAll('.said p')].map((p) => p.textContent)).toEqual([
      'Needs a look:',
      '• New: Charge from <b>Example</b>',
    ]);
    expect(element().querySelector('.said b')).toBeNull();
    expect(rows[1].querySelector('a')?.getAttribute('href')).toBe('/markets/AAPL');
    expect(rows[2].querySelector('a')).toBeNull();
    expect(text()).toContain('That is all 6.');
    expect(button('Show older')).toBeUndefined();
  });

  it('a text that has only tickers is followed by what they are called, and one that has the names is not', () => {
    const bond = { symbol: 'XYZ', name: 'Example <b>Bond</b> ETF' };
    answer(
      feed([
        entry({
          key: 'brief:3',
          body: '• XYZ +3.00%\n• AAPL +2.00%',
          names: [bond, { symbol: 'AAPL', name: 'Apple' }],
        }),
        entry({ key: 'brief:2', body: '• AAPL (Apple) +2.00%' }),
        entry({
          key: 'brief:1',
          outcome: 'nothing_new',
          unread: false,
          body: 'XYZ moved',
          names: [bond],
        }),
      ]),
    );

    const entries = element().querySelectorAll('.entry');
    // Words from a price source are shown as they are, and never read as a page.
    expect(words(entries[0].querySelector('.names'))).toBe(
      'XYZ is Example <b>Bond</b> ETF · AAPL is Apple',
    );
    expect(element().querySelector('.names b')).toBeNull();
    expect(words(entries[0].querySelector('.said'))).toBe('• XYZ +3.00%• AAPL +2.00%');
    expect(entries[1].querySelector('.names')).toBeNull();
    expect(words(entries[1])).not.toContain('AAPL is');
    expect(words(element().querySelector('.quiet .names'))).toBe('XYZ is Example <b>Bond</b> ETF');
  });

  it('briefs with nothing new are folded under their count, and one with news stands between them', () => {
    const quiet = {
      outcome: 'nothing_new' as const,
      unread: false,
      body: 'Nothing new since the last brief.',
    };
    answer(
      feed([
        entry({ key: 'brief:4', at: at(2, 16, 30), slot: 3, ...quiet }),
        entry({ key: 'brief:3', at: at(2, 12), slot: 2, ...quiet }),
        entry({ key: 'brief:2', at: at(2, 8, 30) }),
        entry({ key: 'brief:1', at: at(1, 16, 30), slot: 3, ...quiet }),
      ]),
    );

    expect([...element().querySelectorAll('.quiet summary')].map(words)).toEqual([
      '2 briefs with nothing new, kept and not sent',
      '1 brief with nothing new, kept and not sent',
    ]);
    expect(
      [...element().querySelectorAll('.quiet')[0].querySelectorAll('.when')].map(words),
    ).toEqual(['4:30 PM · Third brief', '12:00 PM · Second brief']);
    expect(element().querySelectorAll('.entry').length).toBe(1);
    expect(element().querySelector('.quiet .tag')).toBeNull();
    expect(tile(0)).toContain('Unread1');
  });

  it('says where briefs go, and that nobody is reached is not a failure', () => {
    answer(feed([entry({})]));
    expect(tile(1)).toBe('Newest briefJun 2, 2026, 8:30 AM');
    expect(tile(2)).toBe(
      'Where they goKept here only No channel is set up, so nothing is sent to a phone. Every brief is on this page.',
    );
    expect(alerts()).toEqual([]);
    expect(words(element().querySelector('.times summary'))).toBe(
      'When a brief is written 8:30 AM, 4:30 PM',
    );

    fixture = TestBed.createComponent(BriefsComponent);
    fixture.detectChanges();
    answer(feed([entry({})]), settings(true, { digestEnabled: false }));
    expect(tile(2)).toBe('Where they goSlack Each one is kept here too.');
    expect(text()).toContain('Briefs are turned off, so no new one is written on its own.');
    expect(text()).not.toContain('Kept here only');
  });

  it('opening the page reads nothing; opening one reads that one, once', () => {
    answer(feed([entry({ key: 'brief:2', at: at(2, 12) }), entry({})]));
    expect(tile(0)).toBe('Unread2One is read once you open it.');

    const row = element().querySelectorAll('.entry')[1];
    open(row);
    const asked = backend.expectOne('/api/v1/briefs/brief%3A1/read');
    expect(asked.request.method).toBe('PUT');
    // Not said to be read before the server has it.
    expect(row.querySelector('.tag')).not.toBeNull();
    asked.flush({ count: 1, newest: entry({ key: 'brief:2', at: at(2, 12) }) });
    fixture.detectChanges();

    expect(row.querySelector('.tag')).toBeNull();
    expect(element().querySelectorAll('.entry .tag').length).toBe(1);
    expect(tile(0)).toContain('Unread1');
    expect(TestBed.inject(UnreadBriefs).words()).toBe('1 unread');
    open(row);
  });

  it('one that could not be marked still counts, and says so', () => {
    answer(feed([entry({})]));
    open(element().querySelector('.entry')!);
    backend
      .expectOne('/api/v1/briefs/brief%3A1/read')
      .flush(null, { status: 500, statusText: 'Error' });
    fixture.detectChanges();
    expect(alerts()).toEqual(['Could not mark that one read. It still counts as unread.']);
    expect(element().querySelector('.entry .tag')).not.toBeNull();
  });

  it('mark all read goes up to the newest one on the screen, and what came in since is offered', () => {
    answer(feed([entry({ key: 'brief:2', at: at(2, 12) }), entry({})]));
    expect(text()).not.toContain('Something new came in.');

    button('Mark all read')!.click();
    const asked = backend.expectOne('/api/v1/briefs/read-through');
    expect(asked.request.method).toBe('POST');
    expect(asked.request.body).toEqual({ key: 'brief:2' });
    const later = entry({ key: 'alert:9', kind: 'alert', at: at(2, 13), symbol: 'AAPL' });
    asked.flush({ count: 1, newest: later });
    fixture.detectChanges();

    expect(element().querySelector('.entry .tag')).toBeNull();
    expect(text()).toContain('Something new came in.');
    button('Show it')!.click();
    backend.expectOne('/api/v1/briefs').flush(feed([later]));
    fixture.detectChanges();
    expect(text()).not.toContain('Something new came in.');
    expect(text()).toContain('Price alert');
  });

  it('marking all that fails changes nothing and says so', () => {
    answer(feed([entry({})]));
    button('Mark all read')!.click();
    backend
      .expectOne('/api/v1/briefs/read-through')
      .flush(null, { status: 500, statusText: 'Error' });
    fixture.detectChanges();
    expect(alerts()).toEqual(['Could not mark them read. Nothing was changed.']);
    expect(element().querySelector('.entry .tag')).not.toBeNull();
    expect(button('Mark all read')!.disabled).toBe(false);
  });

  it('says how many there are in all, and brings the older ones after the last one shown', () => {
    answer(feed([entry({ key: 'brief:3', at: at(2, 12) })], { total: 3, unread: 3, more: true }));
    expect(text()).toContain('Showing the newest 1 of 3.');
    // Counted over all of them, not the page.
    expect(tile(0)).toContain('Unread3');

    button('Show older')!.click();
    backend
      .expectOne('/api/v1/briefs?before=brief:3')
      .flush(null, { status: 500, statusText: 'Error' });
    fixture.detectChanges();
    expect(alerts()).toEqual(['Could not load the older ones. Reload the page to try again.']);
    expect(element().querySelectorAll('.entry').length).toBe(1);

    button('Show older')!.click();
    backend
      .expectOne('/api/v1/briefs?before=brief:3')
      .flush(
        feed([entry({ key: 'brief:2' }), entry({ key: 'brief:1', at: at(1, 8) })], { total: 3 }),
      );
    fixture.detectChanges();
    expect(element().querySelectorAll('.entry').length).toBe(3);
    expect(alerts()).toEqual([]);
    expect(text()).toContain('That is all 3.');
    expect(button('Show older')).toBeUndefined();
  });
});
