import { Component, inject, input } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { MatTooltipModule } from '@angular/material/tooltip';
import { Assistant } from '../core/assistant';
import { AskKind } from '../core/assistant-models';

/** "Ask about this": opens the assistant with a question about one thing typed and ready to edit. */
@Component({
  selector: 'app-ask-about',
  imports: [MatButtonModule, MatIconModule, MatTooltipModule],
  template: `
    <button
      mat-icon-button
      type="button"
      (click)="assistant.askAbout(kind(), id(), what())"
      [attr.aria-label]="'Ask about this: ' + what()"
      matTooltip="Ask about this"
    >
      <mat-icon aria-hidden="true" fontSet="material-symbols-outlined">chat</mat-icon>
    </button>
  `,
  styles: `
    /* No box of its own, so the button lines up with the buttons beside it. */
    :host {
      display: contents;
    }

    button {
      vertical-align: middle;
    }

    /* The size and the grey of the buttons it stands among in the ledger, on a desk and a phone. */
    :host(.in-ledger) {
      button {
        --mat-icon-button-state-layer-size: 32px;
        width: 32px;
        height: 32px;
        padding: 6px;
        color: var(--mat-sys-on-surface-variant);
      }

      mat-icon {
        width: 20px;
        height: 20px;
        font-size: 20px;
      }
    }

    @media (max-width: 700px) {
      :host(.in-ledger) button {
        --mat-icon-button-state-layer-size: 36px;
        width: 36px;
        height: 40px;
        padding: 10px 8px;
      }
    }
  `,
})
export class AskAboutComponent {
  protected readonly assistant = inject(Assistant);

  readonly kind = input.required<AskKind>();
  readonly id = input.required<string | number>();
  /** The thing in words, as the screen says it. */
  readonly what = input.required<string>();
}
