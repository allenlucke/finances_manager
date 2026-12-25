import { Component, inject, input, output, signal } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { ApiClient } from '../../core/api';
import { shortDate } from '../../core/money';
import { HiddenAnswer } from '../../core/models';

/** One hidden finding, wherever it was hidden from. */
export interface HiddenLine extends HiddenAnswer {
  key: string;
  text: string;
}

/** "3 hidden, show": what was seen and hidden, with who, when and why, and the way back. */
@Component({
  selector: 'app-hidden-list',
  imports: [MatButtonModule],
  template: `
    @if (items().length) {
      <button
        mat-button
        class="toggle"
        type="button"
        (click)="open.set(!open())"
        [attr.aria-expanded]="open()"
      >
        {{ items().length }} hidden, {{ open() ? 'put away' : 'show' }}
      </button>
      @if (error(); as message) {
        <p class="state-error-inline" role="alert">{{ message }}</p>
      }
      @if (open()) {
        <ul>
          @for (item of items(); track item.key) {
            <li>
              <div class="main">
                {{ item.text }}
                <div class="muted small">
                  Hidden by {{ item.hiddenBy === 'person' ? 'you' : 'the assistant' }} on
                  {{ shortDate(item.hiddenAt) }}{{ item.note ? ': ' + item.note : '' }}
                </div>
              </div>
              <button
                mat-button
                type="button"
                (click)="bringBack(item.key)"
                [attr.aria-label]="'Bring back: ' + item.text"
              >
                Bring back
              </button>
            </li>
          }
        </ul>
        <p class="muted small">Each comes back by itself if it changes enough to matter.</p>
      }
    }
  `,
  styles: `
    .toggle {
      margin-left: -12px;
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
export class HiddenListComponent {
  private readonly api = inject(ApiClient);

  readonly items = input.required<HiddenLine[]>();
  readonly changed = output<void>();

  protected readonly open = signal(false);
  protected readonly error = signal<string | null>(null);
  protected readonly shortDate = shortDate;

  protected bringBack(key: string): void {
    this.api.setHidden(key, false, null).subscribe({
      next: () => {
        this.error.set(null);
        this.changed.emit();
      },
      error: (error: { error?: { detail?: string | null } | null }) =>
        this.error.set(error?.error?.detail || 'Could not bring that back.'),
    });
  }
}
