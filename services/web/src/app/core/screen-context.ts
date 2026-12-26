import { DestroyRef, Injectable, inject } from '@angular/core';
import { Router } from '@angular/router';
import { AskContext } from './assistant-models';

type Filters = Record<string, string | number | null | undefined>;

/**
 * What the person is looking at, for a question that says "this" or "here" (D-27).
 *
 * <p>The page and its title come from the router. A screen with filters calls {@link describe} once and
 * is asked for them only when a question is sent.
 */
@Injectable({ providedIn: 'root' })
export class ScreenContext {
  private readonly router = inject(Router);
  private filters: (() => Filters) | null = null;

  /** Call from a screen's constructor. Forgotten when the screen goes. */
  describe(filters: () => Filters): void {
    this.filters = filters;
    inject(DestroyRef).onDestroy(() => {
      if (this.filters === filters) this.filters = null;
    });
  }

  route(): string {
    return this.router.url.split(/[?#]/)[0];
  }

  now(): AskContext {
    const filters: Record<string, string> = {};
    for (const [name, value] of Object.entries(this.filters?.() ?? {})) {
      if (value !== null && value !== undefined && value !== '') filters[name] = String(value);
    }
    return {
      route: this.route(),
      screen: this.title(),
      ...(Object.keys(filters).length ? { filters } : {}),
    };
  }

  private title(): string {
    let at = this.router.routerState.snapshot.root;
    while (at.firstChild) at = at.firstChild;
    return (at.title ?? 'Finances').split(' · ')[0];
  }
}
