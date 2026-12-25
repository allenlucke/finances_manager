import { Component, inject, input, output, signal } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatInputModule } from '@angular/material/input';
import { MatTooltipModule } from '@angular/material/tooltip';
import { ApiClient } from '../../core/api';

/**
 * "Seen, hide this": the answer to one thing the app found, with an optional note (D-20).
 *
 * <p>The server decides how long it stays hidden, because it decides what counts as the same
 * finding. The host takes no space of its own, so in a wrapping row the button sits with the
 * others and the note gets a line to itself.
 */
@Component({
  selector: 'app-hide-finding',
  imports: [MatButtonModule, MatFormFieldModule, MatInputModule, MatTooltipModule],
  template: `
    @if (!open()) {
      <button
        mat-button
        type="button"
        (click)="open.set(true)"
        [attr.aria-label]="'Seen, hide this: ' + what()"
        matTooltip="Take it off this list. It comes back if it changes."
      >
        Hide
      </button>
    } @else {
      <form (submit)="hide(note.value); $event.preventDefault()">
        <mat-form-field appearance="outline" subscriptSizing="dynamic">
          <mat-label>Note, if you want one</mat-label>
          <input matInput #note maxlength="300" placeholder="Why it is fine" />
        </mat-form-field>
        <button mat-stroked-button type="submit" [disabled]="busy()">Seen, hide this</button>
        <button mat-button type="button" (click)="open.set(false)">Cancel</button>
        @if (error(); as message) {
          <p class="state-error-inline" role="alert">{{ message }}</p>
        }
      </form>
    }
  `,
  styles: `
    :host {
      display: contents;
    }
    form {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 8px;
      flex: 1 0 100%;
      padding: 4px 0;
    }
    mat-form-field {
      flex: 1 1 200px;
    }
    p {
      flex: 1 0 100%;
      margin: 0;
    }
  `,
})
export class HideFindingComponent {
  private readonly api = inject(ApiClient);

  readonly key = input.required<string>();
  /** The finding's own sentence, for the button's accessible name. */
  readonly what = input.required<string>();
  readonly changed = output<void>();

  protected readonly open = signal(false);
  protected readonly busy = signal(false);
  protected readonly error = signal<string | null>(null);

  protected hide(note: string): void {
    if (this.busy()) return;
    this.busy.set(true);
    this.api.setHidden(this.key(), true, note.trim() || null).subscribe({
      next: () => {
        this.busy.set(false);
        this.open.set(false);
        this.changed.emit();
      },
      error: (error: { error?: { detail?: string | null } | null }) => {
        this.busy.set(false);
        this.error.set(error?.error?.detail || 'Could not hide that.');
      },
    });
  }
}
