import { Component, inject } from '@angular/core';
import { MatCardModule } from '@angular/material/card';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { ApiClient } from '../../core/api';
import { InsiderPurchase, InsiderQuote, InsiderWatch } from '../../core/event-models';
import { LoadState } from '../../core/load-state';
import { money, shortMoment } from '../../core/money';

/**
 * Insider filings as they were seen, and what a buyer would have paid then (M13l). A record, folded away:
 * nothing was bought, and there is nothing here to press. Every sentence is the server's. A move has no
 * colour that says good or bad, and is never here without SPY's.
 */
@Component({
  selector: 'app-insider-watch-card',
  imports: [MatCardModule, MatProgressBarModule],
  templateUrl: './insider-watch-card.html',
  styleUrl: './insider-watch-card.scss',
})
export class InsiderWatchCard {
  private readonly api = inject(ApiClient);

  protected readonly report = new LoadState<InsiderWatch>(
    'Could not load the record of insider filings.',
  );
  protected readonly money = money;
  protected readonly shortMoment = shortMoment;
  protected readonly moments: { key: InsiderQuote['moment']; label: string }[] = [
    { key: 'sight', label: 'Ask when seen' },
    { key: 'minute_1', label: 'After 1 minute' },
    { key: 'minute_5', label: 'After 5 minutes' },
  ];

  constructor() {
    this.report.run(this.api.insiderWatch());
  }

  protected quote(of: InsiderPurchase, moment: InsiderQuote['moment']): InsiderQuote | null {
    return of.quotes.find((q) => q.moment === moment) ?? null;
  }

  protected move(pct: number | null): string {
    if (pct === null) return 'not known';
    return `${pct > 0 ? '+' : ''}${Number(pct).toFixed(2)}%`;
  }
}
