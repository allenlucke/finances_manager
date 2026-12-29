import { Injector, afterNextRender } from '@angular/core';

/**
 * Moves the keyboard to something once it is on the screen. A menu gives focus back to its own
 * button as it closes, and a form that closes takes its focus with it, so whoever opened one says
 * where the keyboard goes next.
 */
export function focusOnce(
  injector: Injector,
  find: () => HTMLElement | null | undefined,
  options?: FocusOptions,
): void {
  afterNextRender(() => find()?.focus(options), { injector });
}
