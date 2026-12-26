import { Injectable, Injector, effect, inject, signal } from '@angular/core';
import { toSignal } from '@angular/core/rxjs-interop';
import { NavigationEnd, Router } from '@angular/router';
import { filter, map } from 'rxjs';
import { ApiClient } from '../../core/api';
import { Auth } from '../../core/auth';
import { Reminder } from '../../core/models';
import { today } from '../../core/money';
import { isDue } from '../../core/reminders';

/** The day the dialog was last shown in this browser. A date, and nothing else, is kept. */
export const SHOWN_ON = 'finances.reminders-shown-on';

/**
 * Says once a day, in each browser, which reminders are due or overdue, when the app is opened.
 *
 * <p>Only for somebody signed in and on a page: never over the sign-in screen. With nothing due it
 * does nothing, and does not use up the day. A list that could not be loaded is left to the
 * dashboard, whose card says so, and is asked for again at the next page.
 */
@Injectable({ providedIn: 'root' })
export class DueReminders {
  private readonly api = inject(ApiClient);
  private readonly auth = inject(Auth);
  private readonly router = inject(Router);
  private readonly injector = inject(Injector);

  /** Goes up when the dialog changed a reminder, so a list on the page behind it loads again. */
  readonly changed = signal(0);

  private askedOn: string | null = null;
  private readonly page = toSignal(
    this.router.events.pipe(
      filter((event) => event instanceof NavigationEnd),
      map((event) => event.urlAfterRedirects),
    ),
    { initialValue: null },
  );

  constructor() {
    effect(() => {
      if (this.auth.state() !== 'signed-in') {
        this.askedOn = null;
        return;
      }
      const page = this.page();
      if (page !== null && !page.startsWith('/login')) this.ask();
    });
  }

  private ask(): void {
    const day = today();
    if (this.askedOn === day || shownOn() === day) return;
    this.askedOn = day;
    this.api.reminders().subscribe({
      next: (reminders) => {
        const due = reminders.filter((r) => isDue(r));
        if (due.length && this.auth.signedIn()) void this.show(due, day);
      },
      error: () => (this.askedOn = null),
    });
  }

  private async show(due: Reminder[], day: string): Promise<void> {
    // Loaded only on a day it is needed: the dialog is no part of what every visit downloads.
    const { openDueReminders } = await import('./due-reminders-dialog');
    if (!this.auth.signedIn()) return;
    openDueReminders(this.injector, due);
    remember(day);
  }
}

// A browser can refuse storage. Then the dialog comes once for each time the app is opened.
function shownOn(): string | null {
  try {
    return localStorage.getItem(SHOWN_ON);
  } catch {
    return null;
  }
}

function remember(day: string): void {
  try {
    localStorage.setItem(SHOWN_ON, day);
  } catch {
    // Nothing is lost but the once-a-day.
  }
}
