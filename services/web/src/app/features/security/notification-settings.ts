import { Component, computed, inject, output, signal } from '@angular/core';
import { FormArray, FormBuilder, ReactiveFormsModule, Validators } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatInputModule } from '@angular/material/input';
import { MatSlideToggleModule } from '@angular/material/slide-toggle';
import { MatSnackBar } from '@angular/material/snack-bar';
import { ApiClient } from '../../core/api';
import { LoadState } from '../../core/load-state';
import { DigestRun, DigestSettings } from '../../core/models';

type Detail = { error?: { detail?: string | null } | null };

const AT = /^([01]\d|2[0-3]):[0-5]\d$/;

/** When the briefs go out, what may interrupt between them, and what counts as stale (D-20). */
@Component({
  selector: 'app-notification-settings',
  imports: [
    ReactiveFormsModule,
    MatCardModule,
    MatFormFieldModule,
    MatInputModule,
    MatSlideToggleModule,
    MatButtonModule,
  ],
  templateUrl: './notification-settings.html',
  styleUrl: './notification-settings.scss',
})
export class NotificationSettingsComponent {
  private readonly api = inject(ApiClient);
  private readonly forms = inject(FormBuilder);
  private readonly snackBar = inject(MatSnackBar);

  /** A brief went out from here, so the list of them has one more. */
  readonly sent = output<DigestRun>();

  protected readonly settings = new LoadState<DigestSettings>(
    'Could not load the notification settings.',
  );
  protected readonly open = signal(false);
  protected readonly saving = signal(false);
  protected readonly sending = signal(false);
  protected readonly notice = signal<string | null>(null);

  protected readonly names = ['First brief', 'Second brief', 'Third brief'];

  protected readonly form = this.forms.nonNullable.group({
    digestEnabled: [true],
    briefs: new FormArray(['08:30', '12:00', '16:30'].map((at, i) => this.brief(i + 1, at))),
    staleAfterDays: ['35', [Validators.required, Validators.pattern(/^\d{1,3}$/)]],
    draftWaitHours: ['24', [Validators.required, Validators.pattern(/^\d{1,3}$/)]],
    quietWhenEmpty: [true],
    alertCap: ['3', [Validators.required, Validators.pattern(/^\d{1,2}$/)]],
  });

  /** "ntfy and Slack": the ones that are set up. */
  protected readonly setUp = computed(() =>
    (this.settings.value()?.channels ?? [])
      .filter((c) => c.configured)
      .map((c) => c.name)
      .join(' and '),
  );

  constructor() {
    this.settings.run(this.api.digestSettings(), (s) =>
      this.form.reset({
        digestEnabled: s.digestEnabled,
        briefs: s.briefs.map((b) => ({ ...b, at: b.at.slice(0, 5) })),
        staleAfterDays: String(s.staleAfterDays),
        draftWaitHours: String(s.draftWaitHours),
        quietWhenEmpty: s.quietWhenEmpty,
        alertCap: String(s.alertCap),
      }),
    );
  }

  private brief(slot: number, at: string) {
    return this.forms.nonNullable.group({
      slot: [slot],
      at: [at, [Validators.required, Validators.pattern(AT)]],
      on: [true],
    });
  }

  protected save(): void {
    if (this.form.invalid || this.saving()) return;
    const v = this.form.getRawValue();
    this.saving.set(true);
    this.api
      .saveDigestSettings({
        digestEnabled: v.digestEnabled,
        briefs: v.briefs,
        staleAfterDays: Number(v.staleAfterDays),
        draftWaitHours: Number(v.draftWaitHours),
        quietWhenEmpty: v.quietWhenEmpty,
        alertCap: Number(v.alertCap),
      })
      .subscribe({
        next: () => {
          this.saving.set(false);
          this.notice.set(null);
          this.snackBar.open('Saved.', undefined, { duration: 3000 });
        },
        error: (error: Detail) => {
          this.saving.set(false);
          this.notice.set(error?.error?.detail || 'Could not save the settings.');
        },
      });
  }

  /** A brief, now, as a test of the channels. It says in words what did not get through. */
  protected sendTest(): void {
    if (this.sending()) return;
    this.sending.set(true);
    this.api.sendDigest().subscribe({
      next: (run) => {
        this.sending.set(false);
        this.notice.set(
          run.deliveryError ? `${run.sent ? 'Sent, but' : 'Not sent:'} ${run.deliveryError}` : null,
        );
        if (run.sent) this.snackBar.open('Sent a brief.', undefined, { duration: 5000 });
        this.sent.emit(run);
      },
      error: (error: Detail) => {
        this.sending.set(false);
        this.notice.set(error?.error?.detail || 'Could not send a brief.');
      },
    });
  }
}
