import {
  Component,
  ElementRef,
  Injector,
  afterNextRender,
  computed,
  effect,
  inject,
  signal,
  untracked,
} from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { FormBuilder, FormGroupDirective, ReactiveFormsModule, Validators } from '@angular/forms';
import { clearAfterSave } from '../../core/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatSelectModule } from '@angular/material/select';
import { MatSnackBar } from '@angular/material/snack-bar';
import { MatTooltipModule } from '@angular/material/tooltip';
import { ActivatedRoute, RouterLink } from '@angular/router';
import { ApiClient } from '../../core/api';
import { counted } from '../../core/words';
import { LoadState } from '../../core/load-state';
import { money, shortDate, today } from '../../core/money';
import {
  DigestItem,
  DigestSettings,
  HiddenItem,
  Reminder,
  ReminderCadence,
} from '../../core/models';
import { doneWords, isPutOff, whenDue } from '../../core/reminders';
import { DueReminders } from '../reminders/due-reminders';
import { HiddenListComponent } from '../findings/hidden-list';
import { HideFindingComponent } from '../findings/hide-finding';
import { AskAboutComponent } from '../../shared/ask-about';

type Detail = { error?: { detail?: string | null } | null };

/**
 * What needs a look, and the reminders that feed it (M8, D-20).
 *
 * <p>The list here is the list the daily push sends: same code on the server, same sentences.
 * A reminder is a dated thing the person asked to be told about; done on a recurring one moves
 * it to its next occurrence.
 */
@Component({
  selector: 'app-needs-a-look',
  imports: [
    ReactiveFormsModule,
    RouterLink,
    MatCardModule,
    MatFormFieldModule,
    MatInputModule,
    MatSelectModule,
    MatButtonModule,
    MatIconModule,
    MatTooltipModule,
    HiddenListComponent,
    HideFindingComponent,
    AskAboutComponent,
  ],
  templateUrl: './needs-a-look.html',
  styleUrl: './needs-a-look.scss',
})
export class NeedsALookComponent {
  private readonly api = inject(ApiClient);
  private readonly forms = inject(FormBuilder);
  private readonly snackBar = inject(MatSnackBar);
  private readonly injector = inject(Injector);
  private readonly host = inject<ElementRef<HTMLElement>>(ElementRef).nativeElement;

  protected readonly items = new LoadState<DigestItem[]>('Could not work out what needs a look.');
  protected readonly hidden = new LoadState<HiddenItem[]>('Could not load what is hidden.');
  protected readonly reminders = new LoadState<Reminder[]>('Could not load reminders.');
  protected readonly settings = new LoadState<DigestSettings>(
    'Could not check whether a phone is connected.',
  );
  /** Nothing offers to send to a phone until the server says there is one to send to. */
  protected readonly phoneConnected = computed(
    () => this.settings.value()?.notifierConfigured ?? false,
  );
  protected readonly sending = signal(false);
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

  constructor() {
    this.settings.run(this.api.digestSettings());
    this.reload();
    // The dialog of what is due can answer for a reminder that is on this list.
    const due = inject(DueReminders);
    let seen = due.changed();
    effect(() => {
      if (due.changed() !== seen) {
        seen = due.changed();
        untracked(() => this.reload());
      }
    });
    // "Open" in that dialog leads here.
    inject(ActivatedRoute)
      .fragment.pipe(takeUntilDestroyed())
      .subscribe((fragment) => fragment === 'reminders' && this.showReminders());
  }

  private showReminders(): void {
    afterNextRender(
      () => this.host.querySelector('.reminders')?.scrollIntoView?.({ block: 'start' }),
      { injector: this.injector },
    );
  }

  protected reload(): void {
    this.reloadItems();
    this.reminders.run(this.api.reminders());
  }

  protected reloadItems(): void {
    this.items.run(this.api.digestPreview());
    this.hidden.run(this.api.hiddenItems());
  }

  protected send(): void {
    if (this.sending()) return;
    this.sending.set(true);
    this.api.sendDigest().subscribe({
      next: (run) => {
        this.sending.set(false);
        this.notice.set(run.sent ? null : `Not sent: ${run.deliveryError}`);
        if (run.sent) {
          this.snackBar.open(
            run.items === 0
              ? 'Sent: all quiet.'
              : `Sent ${counted(run.items, 'thing')} to your phone.`,
            undefined,
            { duration: 5000 },
          );
        }
      },
      error: (error: Detail) => {
        this.sending.set(false);
        this.notice.set(error?.error?.detail || 'Could not send the digest.');
      },
    });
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

  protected remove(reminder: Reminder): void {
    this.api.deleteReminder(reminder.id).subscribe({
      next: () => this.reload(),
      error: () => this.notice.set('Could not remove that reminder.'),
    });
  }

  /** The screen a link goes to, by name, for the link's accessible label. */
  protected screenName(link: string): string {
    const names: Record<string, string> = {
      '/dashboard': 'Dashboard',
      '/import': 'Import',
      '/budget': 'Budget',
      '/markets': 'Markets',
      '/cashflow': 'Cash flow',
      '/strategies': 'Strategies',
      '/transactions': 'Transactions',
      '/tithing': 'Tithing',
      '/new-files': 'New files',
    };
    return names[link] ?? link;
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
