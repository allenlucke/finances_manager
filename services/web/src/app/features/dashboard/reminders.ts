import { Component, computed, effect, inject, model, signal, untracked } from '@angular/core';
import { FormBuilder, FormGroupDirective, ReactiveFormsModule, Validators } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatSelectModule } from '@angular/material/select';
import { MatSnackBar } from '@angular/material/snack-bar';
import { MatTooltipModule } from '@angular/material/tooltip';
import { ApiClient } from '../../core/api';
import { clearAfterSave } from '../../core/forms';
import { LoadState } from '../../core/load-state';
import { Reminder, ReminderCadence } from '../../core/models';
import { money, shortDate, today } from '../../core/money';
import { doneWords, isPutOff, whenDue } from '../../core/reminders';
import { AskFirst } from '../../shared/ask-first';
import { DueReminders } from '../reminders/due-reminders';
import { LookState } from './look-state';

type Detail = { error?: { detail?: string | null } | null };

/**
 * The reminders behind some of what needs a look, folded away until asked for. Done on a recurring
 * one moves it to its next occurrence. Any change here can change that list, so it is asked again.
 */
@Component({
  selector: 'app-reminders',
  imports: [
    ReactiveFormsModule,
    MatButtonModule,
    MatCardModule,
    MatFormFieldModule,
    MatIconModule,
    MatInputModule,
    MatSelectModule,
    MatTooltipModule,
  ],
  templateUrl: './reminders.html',
  styleUrl: './reminders.scss',
})
export class RemindersComponent {
  private readonly api = inject(ApiClient);
  private readonly forms = inject(FormBuilder);
  private readonly snackBar = inject(MatSnackBar);
  private readonly look = inject(LookState);
  private readonly askFirst = inject(AskFirst);

  readonly open = model(false);

  protected readonly reminders = new LoadState<Reminder[]>('Could not load reminders.');
  protected readonly busy = signal(false);
  protected readonly notice = signal<string | null>(null);
  protected readonly money = money;
  protected readonly shortDate = shortDate;

  protected readonly cadences: { value: ReminderCadence; label: string }[] = [
    { value: 'once', label: 'once' },
    { value: 'weekly', label: 'every week' },
    { value: 'monthly', label: 'every month' },
    { value: 'quarterly', label: 'every quarter' },
    { value: 'yearly', label: 'every year' },
  ];

  protected readonly form = this.forms.nonNullable.group({
    title: ['', [Validators.required, Validators.maxLength(120)]],
    dueOn: [today(), Validators.required],
    cadence: ['once' as ReminderCadence, Validators.required],
    leadDays: ['3', [Validators.required, Validators.pattern(/^\d{1,2}$/)]],
    amount: ['', Validators.pattern(/^\d+(\.\d{1,2})?$/)],
  });

  protected readonly active = computed(() =>
    (this.reminders.value() ?? []).filter((r) => r.active),
  );
  protected readonly done = computed(() => (this.reminders.value() ?? []).filter((r) => !r.active));

  /** Beside the title while it is folded. Nothing until it is known. */
  protected readonly waiting = computed(() => {
    if (this.reminders.value() === null || this.reminders.error()) return '';
    const next = this.active()
      .map((r) => r.dueOn)
      .sort()[0];
    return next
      ? `${this.active().length} waiting, the next due ${shortDate(next)}`
      : 'none waiting';
  });

  constructor() {
    this.reminders.run(this.api.reminders());
    // The dialog of what is due can answer for a reminder that is on this list.
    const due = inject(DueReminders);
    let seen = due.changed();
    effect(() => {
      if (due.changed() !== seen) {
        seen = due.changed();
        untracked(() => this.reload());
      }
    });
  }

  protected reload(): void {
    this.look.load();
    this.reminders.run(this.api.reminders());
  }

  protected add(directive?: FormGroupDirective): void {
    if (this.form.invalid || this.busy()) return;
    const v = this.form.getRawValue();
    this.busy.set(true);
    this.api
      .addReminder({
        title: v.title.trim(),
        notes: null,
        dueOn: v.dueOn,
        cadence: v.cadence,
        leadDays: Number(v.leadDays),
        amount: v.amount || null,
      })
      .subscribe({
        next: () => {
          this.busy.set(false);
          this.notice.set(null);
          clearAfterSave(this.form, directive, {
            title: '',
            dueOn: today(),
            cadence: v.cadence,
            leadDays: v.leadDays,
            amount: '',
          });
          this.reload();
        },
        error: (error: Detail) => {
          this.busy.set(false);
          this.notice.set(error?.error?.detail || 'Could not add the reminder.');
        },
      });
  }

  protected complete(reminder: Reminder): void {
    this.api.completeReminder(reminder.id).subscribe({
      next: (after) => {
        this.reload();
        this.snackBar.open(doneWords(after), undefined, { duration: 4000 });
      },
      error: () => this.notice.set('Could not mark that done.'),
    });
  }

  protected askToRemove(r: Reminder): void {
    const amount = r.amount === null ? '' : ` for ${money(r.amount)}`;
    this.askFirst.ask(
      {
        title: `Remove the reminder "${r.title}"?`,
        says: r.active
          ? [
              `${r.cadence === 'once' ? 'Once' : `It comes ${this.cadenceLabel(r.cadence)}`}${amount}, next due ${shortDate(r.dueOn)}.`,
              'You will not be told about it again. This cannot be undone.' +
                (r.cadence === 'once'
                  ? ''
                  : ' To answer for this time only, keep it and press Done.'),
            ]
          : [
              `It was done${r.lastDoneOn ? ` on ${shortDate(r.lastDoneOn)}` : ''}${amount}.`,
              'Only the record that it was done goes. This cannot be undone.',
            ],
        verb: 'Remove the reminder',
      },
      () => this.remove(r),
    );
  }

  private remove(reminder: Reminder): void {
    this.api.deleteReminder(reminder.id).subscribe({
      next: () => this.reload(),
      error: () => this.notice.set('Could not remove that reminder.'),
    });
  }

  protected readonly when = whenDue;
  protected readonly isPutOff = isPutOff;

  protected cadenceLabel(value: ReminderCadence): string {
    return this.cadences.find((c) => c.value === value)?.label ?? value;
  }

  protected dueClass(reminder: Reminder): string {
    return reminder.dueOn < today() ? 'overdue' : '';
  }
}
