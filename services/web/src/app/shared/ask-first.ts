import { DOCUMENT } from '@angular/common';
import { Component, Injectable, Injector, inject } from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { MatButtonModule } from '@angular/material/button';
import {
  MAT_DIALOG_DATA,
  MatDialog,
  MatDialogModule,
  MatDialogRef,
} from '@angular/material/dialog';
import { NavigationStart, Router } from '@angular/router';

/** What is about to go, said back before it does. */
export interface FirstQuestion {
  /** "Remove the tithing plan?" */
  title: string;
  /** What it is, with its figures, then what is lost and what is kept. One paragraph each. */
  says: string[];
  /** The button that does it, by its verb. Never "OK". */
  verb: string;
  /** The button that does not. */
  keep?: string;
}

/**
 * The one dialog that stands before anything is removed for good. The keyboard starts on the button
 * that changes nothing, and Escape or a click outside does the same.
 */
@Component({
  selector: 'app-ask-first-dialog',
  imports: [MatButtonModule, MatDialogModule],
  template: `
    <h2 mat-dialog-title>{{ question.title }}</h2>
    <mat-dialog-content id="ask-first-says">
      @for (line of question.says; track $index) {
        <p>{{ line }}</p>
      }
    </mat-dialog-content>
    <mat-dialog-actions align="end">
      <button mat-button class="keep" type="button" [mat-dialog-close]="false">
        {{ question.keep ?? 'Keep it' }}
      </button>
      <button mat-flat-button class="removes" type="button" [mat-dialog-close]="true">
        {{ question.verb }}
      </button>
    </mat-dialog-actions>
  `,
  styles: `
    p {
      margin: 0 0 12px;
      color: var(--mat-sys-on-surface);
      overflow-wrap: anywhere;
    }
    p:last-child {
      margin-bottom: 0;
    }
    mat-dialog-actions {
      gap: 8px;
    }
    .removes {
      --mat-button-filled-container-color: var(--mat-sys-error);
      --mat-button-filled-label-text-color: var(--mat-sys-on-error);
      --mat-button-filled-state-layer-color: var(--mat-sys-on-error);
    }
  `,
})
export class AskFirstDialog {
  protected readonly question = inject<FirstQuestion>(MAT_DIALOG_DATA);

  constructor() {
    // A session that ends leads to the sign-in screen, and what was being asked is not for there.
    const dialog = inject(MatDialogRef<AskFirstDialog, boolean>);
    inject(Router)
      .events.pipe(takeUntilDestroyed())
      .subscribe((event) => event instanceof NavigationStart && dialog.close(false));
  }
}

/** Asks before something is removed, and does it only on a yes. */
@Injectable({ providedIn: 'root' })
export class AskFirst {
  private readonly injector = inject(Injector);
  private readonly document = inject(DOCUMENT);

  ask(question: FirstQuestion, then: () => void): void {
    const asked: MatDialogRef<AskFirstDialog, boolean> = this.injector
      .get(MatDialog)
      .open(AskFirstDialog, {
        data: question,
        role: 'alertdialog',
        ariaDescribedBy: 'ask-first-says',
        width: '480px',
        maxWidth: 'calc(100vw - 24px)',
        autoFocus: '.keep',
        restoreFocus: this.cameFrom(),
      });
    // As soon as it is answered, not when the dialog has finished fading.
    asked.beforeClosed().subscribe((yes) => {
      if (yes) then();
    });
  }

  /** What has the keyboard, or the button of the menu it is in: the menu is gone by then. */
  private cameFrom(): HTMLElement | boolean {
    const from = this.document.activeElement as HTMLElement | null;
    if (!from?.closest('.mat-mdc-menu-panel')) return true;
    return (
      this.document.querySelector<HTMLElement>(
        '[aria-haspopup="menu"][aria-expanded="true"]:not(.mat-mdc-menu-item)',
      ) ?? true
    );
  }
}
