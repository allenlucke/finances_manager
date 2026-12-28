import { Component, computed, inject, input, output, signal } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatInputModule } from '@angular/material/input';
import { ApiClient } from '../../core/api';
import { HistoryGap } from '../../core/models';
import { shortDate } from '../../core/money';

/**
 * "Nothing happened then": the answer to days no history file covers, beside the note that names
 * them. Asked once before it is kept, because the app takes it as true from then on.
 */
@Component({
  selector: 'app-quiet-gap',
  imports: [MatButtonModule, MatFormFieldModule, MatInputModule],
  template: `
    @if (said()) {
      <p role="status">You said nothing happened then. It can be undone on the account's page.</p>
    } @else if (!open()) {
      <button mat-button type="button" (click)="open.set(true)" [attr.aria-label]="name()">
        Nothing happened then
      </button>
    } @else {
      <form (submit)="confirm(note.value); $event.preventDefault()">
        <p>
          Say that nothing happened in {{ gap().accountName }} from {{ shortDate(gap().from) }} to
          {{ shortDate(gap().to) }}? Only say this if the broker shows it.
        </p>
        <mat-form-field appearance="outline" subscriptSizing="dynamic">
          <mat-label>Note, if you want one</mat-label>
          <input matInput #note maxlength="300" placeholder="Where you saw it" />
        </mat-form-field>
        <button mat-stroked-button type="submit" [disabled]="busy()">Yes, it was quiet</button>
        <button mat-button type="button" (click)="open.set(false)">Cancel</button>
        @if (error(); as message) {
          <p class="state-error-inline" role="alert">{{ message }}</p>
        }
      </form>
    }
  `,
  styles: `
    :host {
      display: block;
    }
    button:first-child {
      margin-left: -12px;
    }
    form {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 8px;
      padding: 4px 0 8px;
    }
    mat-form-field {
      flex: 1 1 200px;
    }
    p {
      flex: 1 0 100%;
      margin: 4px 0;
    }
  `,
})
export class QuietGapComponent {
  private readonly api = inject(ApiClient);

  readonly gap = input.required<HistoryGap>();
  readonly changed = output<void>();

  protected readonly shortDate = shortDate;
  protected readonly open = signal(false);
  protected readonly busy = signal(false);
  protected readonly said = signal(false);
  protected readonly error = signal<string | null>(null);
  protected readonly name = computed(() => {
    const { accountName, from, to } = this.gap();
    return `Nothing happened then: ${accountName}, ${shortDate(from)} to ${shortDate(to)}`;
  });

  protected confirm(note: string): void {
    if (this.busy()) return;
    this.busy.set(true);
    const { accountId, from, to } = this.gap();
    this.api.confirmQuiet(accountId, from, to, note.trim() || null).subscribe({
      next: () => {
        this.busy.set(false);
        this.said.set(true);
        this.changed.emit();
      },
      error: (error: { error?: { detail?: string | null } | null }) => {
        this.busy.set(false);
        this.error.set(error?.error?.detail || 'Could not save that.');
      },
    });
  }
}
