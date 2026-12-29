import { Component, computed, input } from '@angular/core';
import { MatTooltipModule } from '@angular/material/tooltip';
import { WORDS } from './strategy-words';
import { toneClass } from '../../core/money';

/** One line of a study table: average move per trade, what it cost, and what was left. */
export interface SliceRow {
  label: string;
  trades: number;
  gross: number | string | null;
  cost: number | string | null;
  net: number | string | null;
  everyDay: number | string | null;
  /** Both or neither: a return is never shown without buy and hold beside it. */
  returns: { total: number | string; hold: number | string; market?: number | string } | null;
}

/** To a thousandth of a percent: an edge this size cannot be seen at two decimals. */
export function finePct(value: number | string | null | undefined): string {
  if (value === null || value === undefined || value === '') return '—';
  const n = Number(value);
  if (Number.isNaN(n)) return '—';
  return `${n > 0 ? '+' : ''}${n.toFixed(3)}%`;
}

function wholePct(value: number | string): string {
  const n = Number(value);
  return `${n > 0 ? '+' : ''}${n.toFixed(2)}%`;
}

function tone(value: number | string | null): string {
  return value === null ? '' : toneClass(Number(value));
}

@Component({
  selector: 'app-slice-table',
  imports: [MatTooltipModule],
  template: `
    <div class="table-scroll">
      <table class="plain">
        <thead>
          <tr>
            <th>{{ heading() }}</th>
            <th class="amount">Trades</th>
            <th class="amount" tabindex="0" [matTooltip]="words.move.means">Move</th>
            <th class="amount" tabindex="0" [matTooltip]="words.cost.means">Cost</th>
            <th class="amount" tabindex="0" [matTooltip]="words.afterCosts.means">After costs</th>
            @if (hasEveryDay()) {
              <th class="amount">Every morning</th>
            }
            @if (hasReturns()) {
              <th class="amount wide">Total</th>
              <th class="amount wide">{{ holdLabel() }}</th>
            }
            @if (hasMarket()) {
              <th class="amount wide">SPY</th>
            }
          </tr>
        </thead>
        <tbody>
          @for (row of rows(); track row.label) {
            <tr>
              <td>{{ row.label }}</td>
              <td class="amount">{{ row.trades }}</td>
              <td class="amount">{{ finePct(row.gross) }}</td>
              <td class="amount">{{ row.cost === null ? '—' : finePct(-row.cost) }}</td>
              <td class="amount" [class]="tone(row.net)">{{ finePct(row.net) }}</td>
              @if (hasEveryDay()) {
                <td class="amount">{{ finePct(row.everyDay) }}</td>
              }
              @if (hasReturns()) {
                <td class="amount wide">{{ row.returns ? wholePct(row.returns.total) : '—' }}</td>
                <td class="amount wide">{{ row.returns ? wholePct(row.returns.hold) : '—' }}</td>
              }
              @if (hasMarket()) {
                <td class="amount wide">
                  {{ row.returns?.market === undefined ? '—' : wholePct(row.returns!.market!) }}
                </td>
              }
            </tr>
          }
        </tbody>
      </table>
    </div>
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
      .wide {
        display: none;
      }
    }
  `,
})
export class SliceTableComponent {
  protected readonly words = WORDS;
  readonly heading = input('');
  readonly holdLabel = input('Buy and hold');
  readonly rows = input.required<SliceRow[]>();
  protected readonly hasEveryDay = computed(() => this.rows().some((r) => r.everyDay !== null));
  protected readonly hasReturns = computed(() => this.rows().some((r) => r.returns !== null));
  protected readonly hasMarket = computed(() =>
    this.rows().some((r) => r.returns?.market !== undefined),
  );
  protected readonly finePct = finePct;
  protected readonly wholePct = wholePct;
  protected readonly tone = tone;
}
