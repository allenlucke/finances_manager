import { TestBed } from '@angular/core/testing';
import { By } from '@angular/platform-browser';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { Component, provideZonelessChangeDetection } from '@angular/core';
import { provideRouter } from '@angular/router';
import { today } from '../../core/money';
import { DueReminders } from '../reminders/due-reminders';
import { Assistant } from '../../core/assistant';
import { LookState } from './look-state';
import { DashboardPart, NeedsALookComponent } from './needs-a-look';
import { RemindersComponent } from './reminders';
import { answerAsked, asked as question } from '../../shared/ask-first.testing';

/** The card and the reminders that feed it, sharing one list as they do on the dashboard. */
@Component({
  imports: [NeedsALookComponent, RemindersComponent],
  providers: [LookState],
  template: `<app-needs-a-look (showPart)="asked.push($event)" /><app-reminders />`,
})
class BothComponent {
  readonly asked: DashboardPart[] = [];
}

/** The dashboard's list is the push's list; both are sentences, and a failure is never "nothing". */
describe('NeedsALookComponent', () => {
  let backend: HttpTestingController;
  let fixture: ReturnType<typeof TestBed.createComponent<BothComponent>>;

  const element = () => fixture.nativeElement as HTMLElement;
  const text = () => (element().textContent ?? '').replace(/\s+/g, ' ');
  const labelOf = (b: HTMLButtonElement) =>
    [...b.childNodes]
      .filter((n) => (n as Element).tagName !== 'MAT-ICON')
      .map((n) => n.textContent ?? '')
      .join('')
      .replace(/\s+/g, ' ')
      .trim();
  const button = (label: string) =>
    [...element().querySelectorAll('button')].find((b) => labelOf(b).startsWith(label));

  const reminderForm = () =>
    fixture.debugElement.query(By.directive(RemindersComponent)).componentInstance['form'];

  type Answer = { body: unknown; status?: number };
  function answerAll(overrides: Partial<Record<string, Answer>> = {}, connected = true) {
    // Asked once, when the card is made; a reload of the list does not ask again.
    backend
      .match('/api/v1/digest/settings')
      .forEach((r) => r.flush({ digestEnabled: true, notifierConfigured: connected }));
    const answers: Record<string, Answer> = {
      '/api/v1/digest/preview': { body: [] },
      '/api/v1/digest/hidden': { body: [] },
      '/api/v1/reminders': { body: [] },
      ...overrides,
    };
    for (const [path, answer] of Object.entries(answers)) {
      const pending = backend.match((r) => r.url === path);
      expect(pending.length, path).toBeGreaterThan(0);
      const status = answer.status ?? 200;
      for (const request of pending) {
        request.flush(answer.body as never, {
          status,
          statusText: status === 200 ? 'OK' : 'Error',
        });
      }
    }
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
    fixture = TestBed.createComponent(BothComponent);
    fixture.detectChanges();
    backend = TestBed.inject(HttpTestingController);
  });

  afterEach(() => backend.verify());

  it('lists what needs a look as sentences, with the severity in words and a place to go', () => {
    answerAll({
      '/api/v1/digest/preview': {
        body: [
          {
            kind: 'reconciliation',
            severity: 'high',
            text: 'Everyday checking: the statement ending Aug 7, 2026 disagrees with the ledger by $150.00',
            link: '/dashboard',
            key: 'reconciliation:4',
          },
          {
            kind: 'budget',
            severity: 'medium',
            text: 'Groceries is $60.00 over its $100.00 target this month',
            link: '/budget',
            key: 'budget:1:5',
          },
        ],
      },
    });
    fixture.detectChanges();

    expect(text()).toContain('disagrees with the ledger by $150.00');
    expect(text()).toContain('high');
    expect(text()).toContain('Groceries is $60.00 over');
    expect(element().querySelector('a[href="/budget"]')).not.toBeNull();
    expect(text()).not.toContain('Nothing needs a look');
  });

  const finding = (severity: string, n: number) => ({
    kind: 'stale',
    severity,
    text: `Example account ${n}: nothing imported`,
    link: '/import',
    key: `stale:${n}`,
  });
  const items = (within: string) =>
    [...element().querySelectorAll(`${within} li .text`)].map((e) => e.textContent);

  it('folds the low ones under their count only beside something that matters more', () => {
    const low = [2, 3, 4].map((n) => finding('low', n));
    answerAll({
      '/api/v1/digest/preview': { body: [low[0], finding('medium', 1), ...low.slice(1)] },
    });
    fixture.detectChanges();
    expect(items('app-needs-a-look .mat-mdc-card-content > .items')).toEqual([
      'Example account 1: nothing imported',
    ]);
    const fold = element().querySelector<HTMLDetailsElement>('details.lesser')!;
    expect(fold.open).toBe(false);
    expect(fold.querySelector('summary')?.textContent).toBe('3 more, all low');
    expect(items('details.lesser')).toEqual(low.map((i) => i.text));

    // Only low ones, or few of them, are read where they stand.
    for (const body of [low, [finding('high', 1), ...low.slice(1)]]) {
      fixture = TestBed.createComponent(BothComponent);
      fixture.detectChanges();
      answerAll({ '/api/v1/digest/preview': { body } });
      fixture.detectChanges();
      expect(element().querySelector('details.lesser')).toBeNull();
      expect(items('app-needs-a-look')).toHaveLength(3);
    }
  });

  it('an item about this screen opens its part, and does not link to the screen it is on', () => {
    const at = (kind: string, key: string) => ({
      kind,
      severity: 'high',
      text: `About ${key}`,
      link: '/dashboard',
      key,
    });
    answerAll({
      '/api/v1/digest/preview': {
        body: [at('reconciliation', 'reconciliation:4'), at('reminder', 'reminder:1')],
      },
    });
    fixture.detectChanges();
    expect(element().querySelector('a[href="/dashboard"]')).toBeNull();
    labelled('Go to the statements on this screen')!.click();
    labelled('Go to the reminders on this screen')!.click();
    expect(fixture.componentInstance.asked).toEqual(['statements', 'reminders']);
  });

  it("an item about one company goes to that company's page, and says so", () => {
    answerAll({
      '/api/v1/digest/preview': {
        body: [
          {
            kind: 'filing',
            severity: 'medium',
            text: 'AAPL filed an 8-K on Nov 2, 2026.',
            link: '/markets/AAPL',
            key: 'filing:1',
          },
        ],
      },
    });
    fixture.detectChanges();
    const link = element().querySelector('a[href="/markets/AAPL"]');
    expect(link?.getAttribute('aria-label') ?? link?.textContent).toContain('the page of AAPL');
  });

  it('the reminders are folded, and say how many wait and when the next is due', () => {
    const r = {
      title: 'Estimated taxes',
      notes: null,
      cadence: 'once',
      leadDays: 3,
      amount: null,
      active: true,
      lastDoneOn: null,
    };
    answerAll({
      '/api/v1/reminders': {
        body: [
          { ...r, id: 1, dueOn: '2199-02-01' },
          { ...r, id: 2, dueOn: '2199-01-06' },
          { ...r, id: 3, dueOn: '2020-01-01', active: false },
        ],
      },
    });
    fixture.detectChanges();
    const fold = () => element().querySelector<HTMLDetailsElement>('.reminders details')!;
    const summary = () => fold().querySelector('summary')!.textContent!.replace(/\s+/g, ' ').trim();
    expect(fold().open).toBe(false);
    expect(summary()).toBe('Reminders 2 waiting, the next due Jan 6, 2199');

    // A failure is not left where nobody would unfold it, and is not "none waiting".
    fixture = TestBed.createComponent(BothComponent);
    fixture.detectChanges();
    answerAll({ '/api/v1/reminders': { body: null, status: 500 } });
    fixture.detectChanges();
    expect(fold().open).toBe(true);
    expect(summary()).toBe('Reminders');
    expect(text()).toContain('Could not load reminders.');
  });

  it('a reminder is asked about before it is removed, and a kept one posts nothing', () => {
    const r = {
      id: 1,
      title: 'Estimated taxes',
      notes: null,
      cadence: 'quarterly',
      dueOn: '2199-01-06',
      leadDays: 3,
      amount: 120.5,
      active: true,
      lastDoneOn: null,
    };
    answerAll({
      '/api/v1/reminders': {
        body: [r, { ...r, id: 2, title: 'Old one', active: false, lastDoneOn: '2020-01-02' }],
      },
    });
    fixture.detectChanges();
    const bin = (title: string) =>
      element().querySelector<HTMLButtonElement>(
        `button[aria-label*="${title}"][aria-label*="emove"]`,
      )!;

    bin('Estimated taxes').click();
    expect(question()).toContain('Remove the reminder "Estimated taxes"?');
    expect(question()).toContain('for $120.50, next due Jan 6, 2199.');
    expect(question()).toContain('To answer for this time only, keep it and press Done.');
    answerAsked('keep');
    backend.expectNone((q) => q.method === 'DELETE');

    bin('Old one').click();
    expect(question()).toContain('It was done on Jan 2, 2020 for $120.50.');
    expect(question()).toContain('Only the record that it was done goes.');
    expect(question()).not.toContain('press Done');
    answerAsked('yes');
    backend.expectOne({ method: 'DELETE', url: '/api/v1/reminders/2' }).flush(null);
    answerAll();
  });

  it('says so when nothing needs a look, and a failed request is a sentence instead', () => {
    answerAll();
    fixture.detectChanges();
    expect(text()).toContain('Nothing needs a look');

    fixture = TestBed.createComponent(BothComponent);
    fixture.detectChanges();
    answerAll({ '/api/v1/digest/preview': { body: null, status: 500 } });
    fixture.detectChanges();
    expect(text()).toContain('Could not work out what needs a look');
    expect(text()).not.toContain('Nothing needs a look');
  });

  it('sending reports a channel that failed, in the channel’s own words', () => {
    answerAll();
    fixture.detectChanges();

    button('Send a brief now')!.click();
    backend.expectOne('/api/v1/digest/send').flush({
      id: 1,
      forDate: today(),
      ranAt: '2026-09-26T12:00:00Z',
      manual: true,
      items: 0,
      sent: false,
      deliveryError: 'ntfy answered 502',
      body: 'All quiet: nothing needs a look.',
    });
    fixture.detectChanges();

    backend.expectOne('/api/v1/briefs/unread').flush({ count: 1, newest: null });
    expect(element().querySelector('[role="alert"]')?.textContent).toContain(
      'Not sent: ntfy answered 502',
    );
  });

  it('offers to send a brief only when a channel is set up', () => {
    answerAll();
    fixture.detectChanges();
    expect(button('Send a brief now')).toBeDefined();
    expect(text()).toContain('The same list the briefs read');

    fixture = TestBed.createComponent(BothComponent);
    fixture.detectChanges();
    answerAll({}, false);
    fixture.detectChanges();
    expect(button('Send a brief now')).toBeUndefined();
    expect(text()).not.toContain('briefs');
    // The list itself does not depend on a channel.
    expect(text()).toContain('Nothing needs a look');
  });

  it('says so when it could not find out whether a channel is set up', () => {
    backend.expectOne('/api/v1/digest/settings').flush(null, { status: 500, statusText: 'Error' });
    answerAll();
    fixture.detectChanges();

    expect(button('Send a brief now')).toBeUndefined();
    expect(text()).toContain(
      'Could not check whether a notification channel is set up. Reload the page to try again.',
    );
  });

  it('adds a reminder with the amount as a string, and shows when it is due', () => {
    answerAll();
    fixture.detectChanges();
    reminderForm().setValue({
      title: 'Estimated taxes',
      dueOn: '2026-10-15',
      cadence: 'quarterly',
      leadDays: '5',
      amount: '1200',
    });
    fixture.detectChanges();

    button('Add')!.click();

    const request = backend.expectOne('/api/v1/reminders');
    expect(request.request.method).toBe('POST');
    expect(request.request.body).toEqual({
      title: 'Estimated taxes',
      notes: null,
      dueOn: '2026-10-15',
      cadence: 'quarterly',
      leadDays: 5,
      amount: '1200',
    });
    const saved = {
      id: 9,
      title: 'Estimated taxes',
      notes: null,
      dueOn: '2026-10-15',
      cadence: 'quarterly',
      leadDays: 5,
      amount: 1200,
      active: true,
      lastDoneOn: null,
    };
    request.flush(saved);
    answerAll({ '/api/v1/reminders': { body: [saved] } });
    fixture.detectChanges();

    expect(text()).toContain('Estimated taxes');
    expect(text()).toContain('$1,200.00');
    expect(text()).toContain('every quarter');
    expect(text()).toMatch(/due in \d+ days|due today|due tomorrow|overdue by/);
  });

  it('done on a reminder posts, and a finished one reads as done', () => {
    const r = {
      id: 3,
      title: 'Pay the card',
      notes: null,
      dueOn: '2026-09-01',
      cadence: 'once',
      leadDays: 3,
      amount: null,
      active: true,
      lastDoneOn: null,
    };
    answerAll({ '/api/v1/reminders': { body: [r] } });
    fixture.detectChanges();
    expect(text()).toContain('overdue by');

    button('Done')!.click();
    backend
      .expectOne('/api/v1/reminders/3/done')
      .flush({ ...r, active: false, lastDoneOn: '2026-09-26' });
    answerAll({
      '/api/v1/reminders': { body: [{ ...r, active: false, lastDoneOn: '2026-09-26' }] },
    });
    fixture.detectChanges();

    expect(text()).toContain('Pay the card: done on Sep 26, 2026');
    expect(button('Done')).toBeUndefined();
  });

  const groceries = {
    kind: 'budget',
    severity: 'medium',
    text: 'Groceries is $60.00 over its $100.00 target this month',
    link: '/budget',
    key: 'budget:1:5',
  };
  const hiddenGroceries = {
    ...groceries,
    note: 'Guests all week',
    hiddenBy: 'person',
    hiddenAt: '2026-12-25T15:00:00Z',
  };
  const labelled = (label: string) =>
    element().querySelector(`button[aria-label="${label}"]`) as HTMLButtonElement | null;
  /** The list and what is hidden, asked for again after an answer. */
  const again = (preview: unknown[], hidden: unknown[]) => {
    backend.expectOne('/api/v1/digest/preview').flush(preview);
    backend.expectOne('/api/v1/digest/hidden').flush(hidden);
    fixture.detectChanges();
  };

  it('hides an item with a note, counts it, shows who hid it and why, and brings it back', () => {
    answerAll({ '/api/v1/digest/preview': { body: [groceries] } });
    fixture.detectChanges();
    expect(text()).not.toContain('hidden');

    labelled('Seen, hide this: ' + groceries.text)!.click();
    fixture.detectChanges();
    (element().querySelector('app-hide-finding input') as HTMLInputElement).value =
      ' Guests all week ';
    button('Seen, hide this')!.click();
    const hide = backend.expectOne('/api/v1/digest/hidden');
    expect(hide.request.method).toBe('PUT');
    expect(hide.request.body).toEqual({
      key: 'budget:1:5',
      hidden: true,
      note: 'Guests all week',
    });
    hide.flush([hiddenGroceries]);
    again([], [hiddenGroceries]);

    expect(text()).toContain('Nothing else needs a look.');
    expect(text()).not.toContain('Groceries is $60.00 over');
    const toggle = button('1 hidden, show')!;
    expect(toggle.getAttribute('aria-expanded')).toBe('false');
    toggle.click();
    fixture.detectChanges();
    expect(toggle.getAttribute('aria-expanded')).toBe('true');
    expect(text()).toContain('Groceries is $60.00 over');
    expect(text()).toContain('Hidden by you on Dec 25, 2026: Guests all week');

    labelled('Bring back: ' + groceries.text)!.click();
    const back = backend.expectOne('/api/v1/digest/hidden');
    expect(back.request.body).toEqual({ key: 'budget:1:5', hidden: false, note: null });
    back.flush([]);
    again([groceries], []);
    expect(text()).toContain('Groceries is $60.00 over');
    expect(text()).not.toContain('1 hidden');
  });

  it('a refusal to hide is said beside the item, in the words the server used', () => {
    answerAll({ '/api/v1/digest/preview': { body: [groceries] } });
    fixture.detectChanges();
    labelled('Seen, hide this: ' + groceries.text)!.click();
    fixture.detectChanges();
    expect(element().querySelector('app-hide-finding [role="alert"]')).toBeNull();
    button('Seen, hide this')!.click();
    backend
      .expectOne('/api/v1/digest/hidden')
      .flush({ detail: 'That is no longer on the list.' }, { status: 422, statusText: 'No' });
    fixture.detectChanges();

    expect(element().querySelector('app-hide-finding [role="alert"]')?.textContent).toContain(
      'That is no longer on the list.',
    );
    expect(text()).toContain('Groceries is $60.00 over');
  });

  it('says so when what is hidden cannot be loaded, and never that nothing is', () => {
    answerAll({ '/api/v1/digest/hidden': { body: null, status: 500 } });
    fixture.detectChanges();

    expect(text()).toContain('Could not load what is hidden.');
  });

  it('says when a reminder that was put off comes back, and loads again when the dialog changed one', () => {
    const reminder = (id: number, title: string, snoozedUntil: string | null) => ({
      id,
      title,
      notes: null,
      dueOn: '2026-01-05',
      cadence: 'once',
      leadDays: 3,
      amount: null,
      active: true,
      lastDoneOn: null,
      snoozedUntil,
    });
    answerAll({
      '/api/v1/reminders': {
        body: [
          reminder(1, 'Put off', '2199-01-06'),
          reminder(2, 'Long back', '2026-01-06'),
          reminder(3, 'Never put off', null),
        ],
      },
    });
    fixture.detectChanges();
    const rows = [...element().querySelectorAll('.reminders li')].map((r) => r.textContent);
    expect(rows[0]).toContain('reminding you again Jan 6, 2199');
    expect(rows[1]).not.toContain('reminding you again');
    expect(rows[2]).not.toContain('reminding you again');

    TestBed.inject(DueReminders).changed.update((n) => n + 1);
    TestBed.tick();
    answerAll();
    fixture.detectChanges();
    expect(text()).toContain('No reminders yet.');
  });

  it('asks the assistant about one item, with its sentence typed and nothing sent', () => {
    answerAll({
      '/api/v1/digest/preview': {
        body: [
          {
            kind: 'budget',
            severity: 'medium',
            text: 'Groceries is $40.00 over its budget',
            link: '/budget',
            key: 'budget:3',
          },
        ],
      },
    });
    fixture.detectChanges();

    element()
      .querySelector<HTMLButtonElement>(
        '[aria-label="Ask about this: Groceries is $40.00 over its budget"]',
      )!
      .click();
    backend.match('/api/v1/assistant/status').forEach((r) => r.flush({ state: 'ready' }));

    const assistant = TestBed.inject(Assistant);
    expect(assistant.open()).toBe(true);
    expect(assistant.draft()).toContain('Groceries is $40.00 over its budget');
    expect(assistant.about()).toMatchObject({ kind: 'finding', id: 'budget:3' });
    backend.expectNone('/api/v1/assistant/ask');
    backend.match('/api/v1/auth/csrf').forEach((r) => r.flush({}));
  });
});
