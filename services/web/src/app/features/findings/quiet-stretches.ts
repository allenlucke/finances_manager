import { Component, inject, input, output, signal } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { ApiClient } from '../../core/api';
import { QuietStretch } from '../../core/models';
import { shortDate, shortMoment } from '../../core/money';

/** What was said about days no history file covers, with who, when and why, and the way back. */
@Component({
  selector: 'app-quiet-stretches',
  imports: [MatButtonModule],
  template: `
    @if (stretches().length) {
      <h3>Stretches you said were quiet</h3>
      @if (error(); as message) {
        <p class="state-error-inline" role="alert">{{ message }}</p>
      }
      <ul>
        @for (s of stretches(); track s.id) {
          <li>
            <div class="main">
              {{ shortDate(s.from) }} to {{ shortDate(s.to) }}
              <div class="muted small">
                Said by {{ s.saidBy === 'person' ? 'you' : 'the assistant' }} on
                {{ shortMoment(s.saidAt) }}{{ s.note ? ': ' + s.note : '' }}
              </div>
            </div>
            <button
              mat-button
              type="button"
              (click)="undo(s.id)"
              [attr.aria-label]="'Undo: ' + shortDate(s.from) + ' to ' + shortDate(s.to)"
            >
              Undo
            </button>
          </li>
        }
      </ul>
      <p class="muted small">
        No history file covers these days. Undo one and it is named as missing again.
      </p>
    }
  `,
  styles: `
    h3 {
      margin: 16px 0 4px;
      font: var(--mat-sys-title-small);
    }
    ul {
      list-style: none;
      margin: 0;
      padding: 0;
    }
    li {
      display: flex;
      align-items: center;
      gap: 8px;
      padding: 6px 0;
      border-bottom: 1px solid var(--mat-sys-outline-variant);
    }
    .main {
      flex: 1 1 auto;
      min-width: 0;
      overflow-wrap: anywhere;
    }
    li button {
      flex: 0 0 auto;
    }
    .small {
      font: var(--mat-sys-body-small);
    }
  `,
})
export class QuietStretchesComponent {
  private readonly api = inject(ApiClient);

  readonly stretches = input.required<QuietStretch[]>();
  readonly changed = output<void>();

  protected readonly error = signal<string | null>(null);
  protected readonly shortDate = shortDate;
  protected readonly shortMoment = shortMoment;

  protected undo(id: number): void {
    this.api.undoQuiet(id).subscribe({
      next: () => {
        this.error.set(null);
        this.changed.emit();
      },
      error: (error: { error?: { detail?: string | null } | null }) =>
        this.error.set(error?.error?.detail || 'Could not undo that.'),
    });
  }
}
