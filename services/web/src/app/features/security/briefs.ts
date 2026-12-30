import { Component, computed, inject, signal } from '@angular/core';
import { MatCardModule } from '@angular/material/card';
import { ApiClient } from '../../core/api';
import { LoadState } from '../../core/load-state';
import { DigestRun } from '../../core/models';
import { shortMoment } from '../../core/money';

/** "12:00 PM" of "12:00:00", as the server words it in a brief's title. */
export function clockTime(at: string): string {
  const [hour, minute] = at.split(':');
  const h = Number(hour);
  return `${h % 12 || 12}:${minute} ${h < 12 ? 'AM' : 'PM'}`;
}

/** The latest brief and the earlier ones: when, which, whether it was sent, and what it said (D-20). */
@Component({
  selector: 'app-briefs',
  imports: [MatCardModule],
  templateUrl: './briefs.html',
  styleUrl: './briefs.scss',
})
export class BriefsComponent {
  private readonly api = inject(ApiClient);

  protected readonly runs = new LoadState<DigestRun[]>('Could not load the briefs.');
  protected readonly open = signal(false);
  protected readonly latest = computed(() => this.runs.value()?.[0] ?? null);
  protected readonly earlier = computed(() => this.runs.value()?.slice(1) ?? []);
  protected readonly shortMoment = shortMoment;

  constructor() {
    this.load();
  }

  load(): void {
    this.runs.run(this.api.digestRuns(30));
  }

  protected which(run: DigestRun): string {
    if (run.slotTime) return `the ${clockTime(run.slotTime)} brief`;
    // From before there were three.
    return run.manual ? 'asked for' : 'the daily digest';
  }

  protected how(run: DigestRun): string {
    if (run.sent) return run.deliveryError ? `sent, but ${run.deliveryError}` : 'sent';
    return `not sent: ${run.deliveryError ?? 'nothing in it was new'}`;
  }
}
