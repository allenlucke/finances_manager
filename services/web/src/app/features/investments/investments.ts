import { Component, computed, inject, signal } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatIconModule } from '@angular/material/icon';
import { MatMenuModule } from '@angular/material/menu';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { MatTableModule } from '@angular/material/table';
import { RouterLink } from '@angular/router';
import { ApiClient } from '../../core/api';
import { LoadState } from '../../core/load-state';
import { HoldingKind, Portfolio, PortfolioHolding } from '../../core/models';
import { money, sumMoney } from '../../core/money';
import { categoryParts, DonutComponent } from '../../shared/donut';
import { PerformanceCard } from './performance-card';

const KINDS: Record<HoldingKind, string> = {
  equity: 'Company',
  etf: 'ETF',
  mutual_fund: 'Mutual fund',
  bond: 'Bond',
  crypto: 'Crypto',
  cash: 'Cash',
  unknown: 'Not known',
};

/**
 * The household's investments as a whole: what they come to, the mix, and what is worth less than was
 * paid for it. Every figure and every sentence with a figure in it is the server's (`PortfolioService`),
 * and every value is a positions file's own, never a quote.
 */
@Component({
  selector: 'app-investments',
  imports: [
    DonutComponent,
    MatButtonModule,
    MatCardModule,
    MatIconModule,
    MatMenuModule,
    MatProgressBarModule,
    MatTableModule,
    PerformanceCard,
    RouterLink,
  ],
  templateUrl: './investments.html',
  styleUrl: './investments.scss',
})
export class InvestmentsComponent {
  private readonly api = inject(ApiClient);

  protected readonly report = new LoadState<Portfolio>('Could not load the investments.');
  /** An answer that was not taken. The figures are still right, so they stay. */
  protected readonly notice = signal<string | null>(null);

  protected readonly money = money;
  protected readonly columns = [
    'symbol',
    'kind',
    'value',
    'share',
    'taxable',
    'retirement',
    'menu',
  ];
  protected readonly belowColumns = ['symbol', 'value', 'cost', 'difference'];
  protected readonly sayable: { kind: HoldingKind; label: string }[] = [
    { kind: 'equity', label: 'It is a company' },
    { kind: 'etf', label: 'It is a fund (ETF)' },
    { kind: 'mutual_fund', label: 'It is a mutual fund' },
    { kind: 'bond', label: 'It is a bond' },
    { kind: 'crypto', label: 'It is crypto' },
  ];
  protected readonly byId = (_: number, h: PortfolioHolding) => h.securityId;

  private readonly above = computed(() =>
    (this.report.value()?.holdings ?? []).filter((h) => h.value > 0),
  );
  protected readonly parts = computed(() =>
    categoryParts(
      this.above().map((h) => ({
        categoryId: h.securityId,
        name: h.symbol,
        amount: h.value,
        position: null,
      })),
      'holding',
      'holdings',
    ),
  );
  protected readonly charted = computed(() => sumMoney(this.above().map((h) => h.value)));
  /** Margin that is owed, for one. There is no slice of less than nothing. */
  protected readonly anyBelowZero = computed(() =>
    (this.report.value()?.holdings ?? []).some((h) => h.value < 0),
  );
  private readonly tones = computed(
    () =>
      new Map(
        this.parts().flatMap((p) => [p, ...(p.within ?? [])].map((q) => [q.key, q.tone] as const)),
      ),
  );

  constructor() {
    this.report.run(this.api.portfolio());
  }

  /** The colour of its slice, from the donut the table is in. */
  protected swatch(h: PortfolioHolding): string {
    const tone = this.tones().get(`c${h.securityId}`);
    return tone ? `var(--${tone})` : 'transparent';
  }

  protected percent(share: number | null): string {
    return share === null ? '—' : `${share.toFixed(1)}%`;
  }

  protected kindName(h: PortfolioHolding): string {
    return KINDS[h.kind];
  }

  /** Whose word that is. */
  protected kindFrom(h: PortfolioHolding): string {
    if (h.kindFrom === 'source') return 'by the price source';
    if (h.kindFrom !== 'person') return '';
    return h.saidBy === 'assistant' ? 'the assistant said' : 'you said';
  }

  protected sentence(by: string | null): string {
    return by ? `${by[0].toUpperCase()}${by.slice(1)}.` : '';
  }

  protected say(h: PortfolioHolding, kind: HoldingKind): void {
    this.api.sayWhatItIs(h.securityId, kind).subscribe({
      next: (answer) => {
        this.notice.set(null);
        this.report.value.set(answer);
      },
      error: (error: { error?: { detail?: string | null } | null }) =>
        this.notice.set(
          error?.error?.detail || `What ${h.symbol} is could not be saved. Nothing was changed.`,
        ),
    });
  }
}
