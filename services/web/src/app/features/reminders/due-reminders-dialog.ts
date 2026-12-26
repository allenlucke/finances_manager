import { Component, Injector, effect, inject, signal } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import {
  MAT_DIALOG_DATA,
  MatDialog,
  MatDialogModule,
  MatDialogRef,
} from '@angular/material/dialog';
import { MatSnackBar } from '@angular/material/snack-bar';
import { Router } from '@angular/router';
import { Observable } from 'rxjs';
import { ApiClient } from '../../core/api';
import { Auth } from '../../core/auth';
import { Reminder } from '../../core/models';
import { money, shortDate } from '../../core/money';
import { doneWords, whenDue } from '../../core/reminders';
import { DueReminders } from './due-reminders';

export function openDueReminders(injector: Injector, due: Reminder[]): void {
  injector.get(MatDialog).open(DueRemindersDialog, {
    data: due,
    width: '520px',
    maxWidth: 'calc(100vw - 24px)',
    autoFocus: 'dialog',
  });
}

/** What is due or overdue, each with what can be done about it. Closing it changes nothing. */
@Component({
  selector: 'app-due-reminders-dialog',
  imports: [MatButtonModule, MatDialogModule],
  templateUrl: './due-reminders-dialog.html',
  styleUrl: './due-reminders-dialog.scss',
})
export class DueRemindersDialog {
  private readonly api = inject(ApiClient);
  private readonly dialog = inject(MatDialogRef<DueRemindersDialog>);
  private readonly service = inject(DueReminders);
  private readonly snackBar = inject(MatSnackBar);
  private readonly router = inject(Router);

  protected readonly due = signal<Reminder[]>(inject<Reminder[]>(MAT_DIALOG_DATA));
  /** The one being answered for. */
  protected readonly busy = signal<number | null>(null);
  protected readonly problem = signal<string | null>(null);
  protected readonly money = money;
  protected readonly shortDate = shortDate;
  protected readonly whenDue = whenDue;

  constructor() {
    const auth = inject(Auth);
    effect(() => {
      if (!auth.signedIn()) this.dialog.close();
    });
  }

  protected done(reminder: Reminder): void {
    this.answer(reminder, this.api.completeReminder(reminder.id), doneWords, 'mark that done');
  }

  protected tomorrow(reminder: Reminder): void {
    this.answer(
      reminder,
      this.api.snoozeReminder(reminder.id),
      (after) => `"${after.title}" comes back on ${shortDate(after.snoozedUntil)}.`,
      'put that off',
    );
  }

  /** To the reminders on the dashboard, where one can be changed or removed. */
  protected open(): void {
    this.dialog.close();
    void this.router.navigate(['/dashboard'], { fragment: 'reminders' });
  }

  private answer(
    reminder: Reminder,
    request: Observable<Reminder>,
    words: (after: Reminder) => string,
    what: string,
  ): void {
    if (this.busy() !== null) return;
    this.busy.set(reminder.id);
    this.problem.set(null);
    request.subscribe({
      next: (after) => {
        this.busy.set(null);
        this.service.changed.update((n) => n + 1);
        this.snackBar.open(words(after), undefined, { duration: 4000 });
        this.due.update((list) => list.filter((r) => r.id !== reminder.id));
        if (this.due().length === 0) this.dialog.close();
      },
      error: (error: { error?: { detail?: string | null } | null }) => {
        this.busy.set(null);
        this.problem.set(error?.error?.detail || `Could not ${what}. Nothing was changed.`);
      },
    });
  }
}
