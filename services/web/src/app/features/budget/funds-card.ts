import { Component, input } from '@angular/core';
import { MatCardModule } from '@angular/material/card';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { LoadState } from '../../core/load-state';
import { Funds } from '../../core/models';
import { money, shortDate } from '../../core/money';

/**
 * The yearly targets that build up from year to year, and how each stands. Every figure is the
 * server's (`FundService`). With no fund there is no card.
 */
@Component({
  selector: 'app-funds-card',
  imports: [MatCardModule, MatProgressBarModule],
  templateUrl: './funds-card.html',
  styleUrl: './funds-card.scss',
  // Its margin goes with it, or an absent card is a gap.
  host: { '[hidden]': 'absent()' },
})
export class FundsCardComponent {
  readonly funds = input.required<LoadState<Funds>>();
  /** The household's own books, which need no naming. */
  readonly household = input<number | null>(null);

  protected readonly money = money;
  protected readonly shortDate = shortDate;

  protected absent(): boolean {
    return this.funds().error() === null && this.funds().value()?.funds.length === 0;
  }
}
