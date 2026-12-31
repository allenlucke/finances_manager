import { DestroyRef, Injectable, effect, inject, untracked } from '@angular/core';
import { toSignal } from '@angular/core/rxjs-interop';
import { NavigationEnd, Router } from '@angular/router';
import { filter, map, of } from 'rxjs';
import { ApiClient } from './api';
import { Auth } from './auth';
import { LoadState } from './load-state';
import { Unread } from './models';

const EVERY_MS = 5 * 60_000;
/** A tab nobody has touched for this long stops asking, or it would keep its session alive for ever. */
const IDLE_MS = 12 * 60 * 60_000;

/**
 * How many briefs and notifications nobody has read, and the newest of them: the mark in the navigation
 * and the line on the Dashboard. Asked for on each page, when the tab is come back to, and now and then.
 */
@Injectable({ providedIn: 'root' })
export class UnreadBriefs {
  private readonly api = inject(ApiClient);
  private readonly auth = inject(Auth);
  private readonly router = inject(Router);

  readonly state = new LoadState<Unread>('Could not count the unread briefs.');

  private usedAt = Date.now();
  private readonly page = toSignal(
    this.router.events.pipe(
      filter((event) => event instanceof NavigationEnd),
      map((event) => event.urlAfterRedirects),
    ),
    { initialValue: null },
  );

  constructor() {
    effect(() => {
      const signedIn = this.auth.state() === 'signed-in';
      const page = this.page();
      untracked(() => {
        if (!signedIn) this.state.clear();
        else if (page !== null && !page.startsWith('/login')) this.used();
      });
    });
    const timer = setInterval(() => {
      if (Date.now() - this.usedAt < IDLE_MS) this.ask();
    }, EVERY_MS);
    const back = () => {
      if (!document.hidden) this.used();
    };
    document.addEventListener('visibilitychange', back);
    inject(DestroyRef).onDestroy(() => {
      clearInterval(timer);
      document.removeEventListener('visibilitychange', back);
    });
  }

  load(): void {
    this.state.run(this.api.unreadBriefs());
  }

  /** What the server answered when something was read. A count asked for before it is not used. */
  now(unread: Unread): void {
    this.state.run(of(unread));
  }

  /** "3 unread", or that nobody knows. Null when there are none, and before the first answer. */
  words(): string | null {
    if (this.state.error()) return 'unread could not be counted';
    const count = this.state.value()?.count ?? 0;
    return count ? `${count} unread` : null;
  }

  /** The same, as it fits in the navigation. */
  mark(): string {
    const count = this.state.value()?.count ?? 0;
    return this.state.error() ? '?' : count > 99 ? '99+' : String(count);
  }

  private used(): void {
    this.usedAt = Date.now();
    this.ask();
  }

  private ask(): void {
    if (this.auth.signedIn() && !document.hidden) this.load();
  }
}
