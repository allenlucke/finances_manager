import { TestBed } from '@angular/core/testing';

/** What the dialog on the screen asks, as one line, or null when nothing is being asked. */
export function asked(): string | null {
  TestBed.tick();
  const dialog = [...document.querySelectorAll('app-ask-first-dialog')].at(-1);
  if (!dialog) return null;
  return [...dialog.querySelectorAll('h2, p, button')]
    .map((part) => (part.textContent ?? '').replace(/\s+/g, ' ').trim())
    .join(' ');
}

/** Presses the button that changes nothing, or the one that does what was asked. */
export function answerAsked(which: 'keep' | 'yes'): void {
  TestBed.tick();
  const dialog = [...document.querySelectorAll('app-ask-first-dialog')].at(-1);
  const found = dialog?.querySelector<HTMLButtonElement>(which === 'keep' ? '.keep' : '.removes');
  if (!found) throw new Error('Nothing is being asked.');
  found.click();
  // A dialog that is fading out is no longer asking.
  dialog!.remove();
}
