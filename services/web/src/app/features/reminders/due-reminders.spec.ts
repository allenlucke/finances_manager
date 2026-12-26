import { Component, provideZonelessChangeDetection, signal } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { MatDialog } from '@angular/material/dialog';
import { Router, provideRouter } from '@angular/router';
import { Auth, AuthState } from '../../core/auth';
import { today } from '../../core/money';
import { addDays } from '../../shared/chart-scale';
import { DueReminders, SHOWN_ON } from './due-reminders';

@Component({ template: '' })
class Blank {}

/** Once a day, only when something is due, never over the sign-in screen. */
describe('DueReminders', () => {
  const state = signal<AuthState>('signed-in');
  let backend: HttpTestingController;
  let router: Router;
  const day = today();

  const reminder = (id: number, title: string, dueOn: string, more = {}) => ({
    id,
    title,
    notes: null,
    dueOn,
    cadence: 'monthly',
    leadDays: 3,
    amount: null,
    active: true,
    lastDoneOn: null,
    snoozedUntil: null,
    ...more,
  });
  const due = [
    reminder(1, 'Pay the card', addDays(day, -2), { amount: 240 }),
    reminder(2, 'Renew the permit', day),
  ];
  const notDue = [
    reminder(3, 'Next week', addDays(day, 7)),
    reminder(4, 'Put off', addDays(day, -1), { snoozedUntil: addDays(day, 1) }),
    reminder(5, 'Finished', addDays(day, -1), { active: false }),
  ];

  const dialog = () => document.querySelector('mat-dialog-container');
  const words = () => (dialog()?.textContent ?? '').replace(/\s+/g, ' ');
  const button = (label: string) =>
    dialog()!.querySelector<HTMLButtonElement>(`button[aria-label="${label}"]`)!;
  const settle = async () => {
    for (let i = 0; i < 5; i++) {
      await new Promise((resolve) => setTimeout(resolve));
      TestBed.tick();
    }
  };
  async function open(url: string, answer?: unknown[]) {
    TestBed.inject(DueReminders);
    await router.navigateByUrl(url);
    TestBed.tick();
    if (answer) {
      backend.expectOne('/api/v1/reminders').flush(answer);
      // The dialog is a file of its own, loaded only now.
      if (answer.some((r) => due.includes(r as never))) {
        await vi.waitFor(() => {
          TestBed.tick();
          expect(dialog()).not.toBeNull();
        });
      }
      await settle();
    }
  }

  beforeEach(() => {
    localStorage.clear();
    state.set('signed-in');
    TestBed.configureTestingModule({
      providers: [
        provideZonelessChangeDetection(),
        provideHttpClient(),
        provideHttpClientTesting(),
        provideRouter([{ path: '**', component: Blank }]),
        { provide: Auth, useValue: { state, signedIn: () => state() === 'signed-in' } },
      ],
    });
    backend = TestBed.inject(HttpTestingController);
    router = TestBed.inject(Router);
  });

  afterEach(async () => {
    TestBed.inject(MatDialog).closeAll();
    await settle();
    document.querySelectorAll('.cdk-overlay-container').forEach((e) => (e.innerHTML = ''));
    backend.verify();
  });

  it('lists what is due today or overdue, and nothing else, and keeps only the day', async () => {
    await open('/dashboard', [...due, ...notDue]);

    expect(words()).toContain('Pay the card · $240.00');
    expect(words()).toContain('overdue by 2 days');
    expect(words()).toContain('Renew the permit');
    expect(words()).toContain('due today');
    for (const other of notDue) expect(words()).not.toContain(other.title);
    expect(localStorage.length).toBe(1);
    expect(localStorage.getItem(SHOWN_ON)).toBe(day);
  });

  it('does not come up, or use up the day, when nothing is due', async () => {
    await open('/dashboard', notDue);
    expect(dialog()).toBeNull();
    expect(localStorage.getItem(SHOWN_ON)).toBeNull();
    // Going to another page does not ask again.
    await router.navigateByUrl('/budget');
    TestBed.tick();
  });

  it('asks for nothing the second time in a day, and does the day after', async () => {
    localStorage.setItem(SHOWN_ON, day);
    await open('/dashboard');
    backend.expectNone('/api/v1/reminders');

    localStorage.setItem(SHOWN_ON, addDays(day, -1));
    await router.navigateByUrl('/budget');
    TestBed.tick();
    backend.expectOne('/api/v1/reminders').flush([]);
  });

  it('asks for nothing on the sign-in screen or without a session', async () => {
    await open('/login');
    state.set('anonymous');
    await router.navigateByUrl('/dashboard');
    TestBed.tick();
    backend.expectNone('/api/v1/reminders');
  });

  it('a list that could not be loaded is asked for again at the next page', async () => {
    await open('/dashboard');
    backend.expectOne('/api/v1/reminders').flush(null, { status: 500, statusText: 'Error' });
    await router.navigateByUrl('/budget');
    TestBed.tick();
    backend.expectOne('/api/v1/reminders').flush([]);
    expect(dialog()).toBeNull();
  });

  it('Done and Remind me tomorrow each take one off, and the last one closes it', async () => {
    await open('/dashboard', due);
    button('Done: Pay the card').click();
    backend
      .expectOne('/api/v1/reminders/1/done')
      .flush({ ...due[0], dueOn: addDays(day, 28), lastDoneOn: day });
    await settle();
    expect(words()).not.toContain('Pay the card');
    expect(words()).toContain('Renew the permit');
    expect(TestBed.inject(DueReminders).changed()).toBe(1);

    button('Remind me tomorrow: Renew the permit').click();
    backend
      .expectOne('/api/v1/reminders/2/snooze')
      .flush({ ...due[1], snoozedUntil: addDays(day, 1) });
    await vi.waitFor(() => {
      TestBed.tick();
      expect(dialog()).toBeNull();
    });
    expect(TestBed.inject(DueReminders).changed()).toBe(2);
  });

  it('a refusal is read out and the reminder stays', async () => {
    await open('/dashboard', due);
    button('Done: Pay the card').click();
    backend.expectOne('/api/v1/reminders/1/done').flush(null, { status: 500, statusText: 'Error' });
    await settle();
    expect(dialog()!.querySelector('[role="alert"]')?.textContent).toContain(
      'Could not mark that done. Nothing was changed.',
    );
    expect(words()).toContain('Pay the card');
  });

  it('Open goes to the reminders on the dashboard', async () => {
    await open('/budget', due);
    button('Open: Pay the card').click();
    await vi.waitFor(() => expect(router.url).toBe('/dashboard#reminders'));
  });

  it('goes away with the session', async () => {
    await open('/dashboard', due);
    state.set('anonymous');
    await vi.waitFor(() => {
      TestBed.tick();
      expect(dialog()).toBeNull();
    });
  });
});
