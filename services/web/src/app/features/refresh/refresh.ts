import { Component, computed, inject, signal } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatIconModule } from '@angular/material/icon';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { MatTooltipModule } from '@angular/material/tooltip';
import { RouterLink } from '@angular/router';
import { ApiClient } from '../../core/api';
import { LoadState } from '../../core/load-state';
import { shortDate } from '../../core/money';
import { RefreshPlan } from '../../core/models';

/**
 * What to fetch next. Nothing here connects to a bank: it says which accounts are due, and holds
 * the request to paste into a browser assistant so that asking is one click.
 */
@Component({
  selector: 'app-refresh',
  imports: [
    MatCardModule,
    MatButtonModule,
    MatIconModule,
    MatTooltipModule,
    MatProgressBarModule,
    RouterLink,
  ],
  templateUrl: './refresh.html',
  styleUrl: './refresh.scss',
})
export class RefreshComponent {
  private readonly api = inject(ApiClient);

  protected readonly plan = new LoadState<RefreshPlan>('Could not work out what is due.');
  protected readonly shortDate = shortDate;
  /** What is due first, and otherwise in the order they came. */
  protected readonly accounts = computed(() =>
    [...(this.plan.value()?.accounts ?? [])].sort((a, b) => Number(b.due) - Number(a.due)),
  );
  /** Every account is in one of these, so they add up to the table. */
  protected readonly standing = computed(() => {
    const all = this.accounts();
    const due = all.filter((a) => a.due).length;
    const never = all.filter((a) => !a.due && a.lastChecked === null).length;
    return { due, never, current: all.length - due - never };
  });
  protected readonly requestOpen = signal(false);
  /** What the copy button last did, in words; null before it is pressed. */
  protected readonly copied = signal<string | null>(null);

  constructor() {
    this.plan.run(this.api.refreshPlan());
  }

  protected when(days: number | null): string {
    if (days === null) return 'never';
    if (days === 0) return 'today';
    return days === 1 ? 'yesterday' : `${days} days ago`;
  }

  protected copy(prompt: string): void {
    const clipboard = navigator.clipboard;
    if (!clipboard) {
      this.copyByHand();
      return;
    }
    clipboard.writeText(prompt).then(
      () => this.copied.set('Copied. Paste it into Cowork.'),
      () => this.copyByHand(),
    );
  }

  private copyByHand(): void {
    this.requestOpen.set(true);
    this.copied.set('This browser would not copy it. Select the text below and copy it by hand.');
  }
}
