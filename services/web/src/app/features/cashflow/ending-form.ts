import { Component, inject, input, output, signal } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { MatButtonToggleModule } from '@angular/material/button-toggle';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatInputModule } from '@angular/material/input';
import { ApiClient } from '../../core/api';
import { shortDate } from '../../core/money';
import { RecurringSeries } from '../../core/models';

/** "This one is ending": so many more, or nothing after a day (D-21). */
@Component({
  selector: 'app-ending-form',
  imports: [MatButtonModule, MatButtonToggleModule, MatFormFieldModule, MatInputModule],
  template: `
    <form (submit)="save(answer.value); $event.preventDefault()">
      <mat-button-toggle-group
        [value]="how()"
        (change)="how.set($event.value)"
        aria-label="How you know it is ending"
        hideSingleSelectionIndicator
      >
        <mat-button-toggle value="more">So many more</mat-button-toggle>
        <mat-button-toggle value="after">Until a day</mat-button-toggle>
      </mat-button-toggle-group>
      <mat-form-field appearance="outline" subscriptSizing="dynamic">
        <mat-label>{{ how() === 'more' ? 'How many more' : 'Last day to expect one' }}</mat-label>
        <input
          matInput
          #answer
          [type]="how() === 'more' ? 'number' : 'date'"
          [attr.min]="how() === 'more' ? 0 : series().lastDate"
          [attr.max]="how() === 'more' ? 60 : null"
        />
      </mat-form-field>
      <button mat-stroked-button type="submit" [disabled]="busy()">Save</button>
      <button mat-button type="button" (click)="closed.emit()">Cancel</button>
      <p class="muted">
        The last one on record is {{ shortDate(series().lastDate) }}.
        {{ how() === 'more' ? 'Count the ones after it; 0 means it has already stopped.' : '' }}
        When it ends it is not called missing, and you can undo this.
      </p>
      @if (error(); as message) {
        <p class="state-error-inline" role="alert">{{ message }}</p>
      }
    </form>
  `,
  styles: `
    form {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 8px 12px;
      padding: 8px 0;
      white-space: normal;
    }
    mat-form-field {
      width: 220px;
    }
    p {
      flex: 1 0 100%;
      margin: 0;
    }
  `,
})
export class EndingFormComponent {
  private readonly api = inject(ApiClient);

  readonly series = input.required<RecurringSeries>();
  readonly saved = output<void>();
  readonly closed = output<void>();

  protected readonly how = signal<'more' | 'after'>('more');
  protected readonly busy = signal(false);
  protected readonly error = signal<string | null>(null);
  protected readonly shortDate = shortDate;

  protected save(answer: string): void {
    if (this.busy()) return;
    const more = this.how() === 'more';
    if (more ? !/^\d{1,2}$/.test(answer) || Number(answer) > 60 : !answer) {
      this.error.set(more ? 'Give a whole number from 0 to 60.' : 'Choose a day.');
      return;
    }
    this.busy.set(true);
    this.api
      .setEnding(
        this.series().key,
        more ? { expectMore: Number(answer) } : { nothingAfter: answer },
      )
      .subscribe({
        next: () => this.saved.emit(),
        error: (error: { error?: { detail?: string | null } | null }) => {
          this.busy.set(false);
          this.error.set(error?.error?.detail || 'Could not save that.');
        },
      });
  }
}
