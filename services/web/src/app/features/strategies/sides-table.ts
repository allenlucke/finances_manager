import { Component, input } from '@angular/core';
import { MatTooltipModule } from '@angular/material/tooltip';
import { WORDS } from './strategy-words';

/** One side of a comparison: the rule, or what it has to beat. */
export interface Side {
  label: string;
  returnPct: number | string | null;
  /** The largest fall from a high, as a positive number. Null when it was not measured. */
  dropPct: number | string | null;
  /** The share of days it held any shares. */
  inPct: number | string | null;
}

/**
 * Every side of one test, a line each: what it returned, how far it fell, and how much of the time
 * it was in. A return is never here without the other sides under it.
 */
@Component({
  selector: 'app-sides-table',
  imports: [MatTooltipModule],
  template: `
    <table class="plain">
      <thead>
        <tr>
          <th>Side</th>
          <th class="amount">Return</th>
          <th class="amount" tabindex="0" [matTooltip]="words.drawdown.means">Largest drop</th>
          <th class="amount">Days in</th>
        </tr>
      </thead>
      <tbody>
        @for (side of sides(); track side.label) {
          <tr>
            <td>{{ side.label }}</td>
            <td class="amount">{{ signed(side.returnPct) }}</td>
            <td class="amount">
              {{ side.dropPct === null ? '—' : signed(-side.dropPct) }}
            </td>
            <td class="amount">{{ side.inPct === null ? '—' : whole(side.inPct) }}</td>
          </tr>
        }
      </tbody>
    </table>
  `,
  styles: `
    table {
      width: 100%;
      border-collapse: collapse;
    }
    th,
    td {
      padding: 6px 8px;
      border-bottom: 1px solid var(--mat-sys-outline-variant);
      text-align: left;
      vertical-align: bottom;
    }
    .amount {
      text-align: right;
    }
    @media (max-width: 700px) {
      table {
        font-size: 0.75rem;
      }
      th,
      td {
        padding: 6px 2px;
      }
    }
  `,
})
export class SidesTableComponent {
  protected readonly words = WORDS;
  readonly sides = input.required<Side[]>();

  protected signed(value: number | string | null): string {
    if (value === null) return '—';
    const n = Number(value);
    return `${n > 0 ? '+' : ''}${n.toFixed(2)}%`;
  }

  protected whole(value: number | string): string {
    return `${Number(value).toFixed(0)}%`;
  }
}
