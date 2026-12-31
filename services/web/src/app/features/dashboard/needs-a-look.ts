import { NgTemplateOutlet } from '@angular/common';
import { Component, computed, inject, output, signal } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatIconModule } from '@angular/material/icon';
import { MatSnackBar } from '@angular/material/snack-bar';
import { MatTooltipModule } from '@angular/material/tooltip';
import { RouterLink } from '@angular/router';
import { ApiClient } from '../../core/api';
import { LoadState } from '../../core/load-state';
import { DigestItem, DigestSettings } from '../../core/models';
import { UnreadBriefs } from '../../core/unread-briefs';
import { AskAboutComponent } from '../../shared/ask-about';
import { HiddenListComponent } from '../findings/hidden-list';
import { HideFindingComponent } from '../findings/hide-finding';
import { LookState } from './look-state';

type Detail = { error?: { detail?: string | null } | null };

/** A part of the dashboard that is folded away until something leads to it. */
export type DashboardPart = 'statements' | 'reminders';

/** The most low ones listed beside something that matters more. Past it they fold under a count. */
const FEW = 2;

/**
 * What needs a look (M8, D-20).
 *
 * <p>The list here is the list the briefs read: same code on the server, same sentences.
 */
@Component({
  selector: 'app-needs-a-look',
  imports: [
    NgTemplateOutlet,
    RouterLink,
    MatCardModule,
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
  private readonly snackBar = inject(MatSnackBar);
  private readonly unread = inject(UnreadBriefs);
  protected readonly look = inject(LookState);

  /** An item about something on this same screen: a link to the screen would go nowhere. */
  readonly showPart = output<DashboardPart>();

  protected readonly settings = new LoadState<DigestSettings>(
    'Could not check whether a notification channel is set up.',
  );
  /** Nothing offers to send a brief until the server says there is somewhere to send it. */
  protected readonly canSend = computed(() => this.settings.value()?.notifierConfigured ?? false);
  protected readonly sending = signal(false);
  protected readonly notice = signal<string | null>(null);

  /** The low ones, when there are many and something else matters more. In the server's order. */
  protected readonly folded = computed(() => {
    const items = this.look.items.value() ?? [];
    const low = items.filter((item) => item.severity === 'low');
    return low.length > FEW && low.length < items.length ? low : [];
  });
  protected readonly listed = computed(() =>
    (this.look.items.value() ?? []).filter((item) => !this.folded().includes(item)),
  );

  constructor() {
    this.settings.run(this.api.digestSettings());
    this.look.load();
  }

  protected send(): void {
    if (this.sending()) return;
    this.sending.set(true);
    this.api.sendDigest().subscribe({
      next: (run) => {
        this.sending.set(false);
        this.notice.set(
          run.deliveryError ? `${run.sent ? 'Sent, but' : 'Not sent:'} ${run.deliveryError}` : null,
        );
        if (run.sent) this.snackBar.open('Sent a brief.', undefined, { duration: 5000 });
        else if (run.noChannel)
          this.snackBar.open('Kept on the Briefs page. No channel is set up.', undefined, {
            duration: 5000,
          });
        this.unread.load();
      },
      error: (error: Detail) => {
        this.sending.set(false);
        this.notice.set(error?.error?.detail || 'Could not send a brief.');
      },
    });
  }

  protected here(item: DigestItem): DashboardPart | null {
    if (item.link !== '/dashboard') return null;
    return item.kind === 'reconciliation'
      ? 'statements'
      : item.kind === 'reminder'
        ? 'reminders'
        : null;
  }

  /** The screen a link goes to, by name, for the link's accessible label. */
  protected screenName(link: string): string {
    const names: Record<string, string> = {
      '/dashboard': 'Dashboard',
      '/import': 'Import',
      '/budget': 'Budget',
      '/investments': 'Investments',
      '/markets': 'Markets',
      '/cashflow': 'Cash flow',
      '/strategies': 'Strategies',
      '/transactions': 'Transactions',
      '/tithing': 'Tithing',
      '/new-files': 'New files',
    };
    // A symbol's own page, which an item about one company goes to.
    const symbol = link.match(/^\/markets\/(.+)$/)?.[1];
    return names[link] ?? (symbol ? `the page of ${symbol}` : link);
  }
}
