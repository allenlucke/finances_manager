import { Component, computed, input } from '@angular/core';
import { StudyReport, StudySlice, capital, heldAgainst, heldBy } from '../../core/study-models';
import { shortDate } from '../../core/money';
import { counted } from '../../core/words';
import { Side, SidesTableComponent } from './sides-table';
import { asKept } from './strategy-words';
import { SliceRow, SliceTableComponent } from './slice-table';

const row = (s: StudySlice): SliceRow => ({
  label: s.label,
  trades: s.trades,
  gross: s.avg_gross_pct,
  cost: s.avg_cost_pct,
  net: s.avg_net_pct,
  everyDay: s.every_day_avg_net_pct,
  returns: {
    total: s.total_return_pct,
    hold: s.benchmark_return_pct,
    ...(s.spy_return_pct == null ? {} : { market: s.spy_return_pct }),
  },
});

/** What a study adds to one symbol's result: the edge beside its cost, by part and by year. */
@Component({
  selector: 'app-study-report',
  imports: [SidesTableComponent, SliceTableComponent],
  template: `
    @if (sides(); as sides) {
      <h4>Side by side</h4>
      <app-sides-table [sides]="sides" />
    }

    <h4>The average trade, beside what it cost</h4>
    <p class="muted">
      {{ study().rule }} Slippage of {{ study().slippage_bps }} bps is taken on every fill.
      @if (study().whole.every_day_trades !== null) {
        "Every morning" is the same trade every day with no signal, after costs.
      }
    </p>
    <app-slice-table heading="Period" [rows]="parts()" [holdLabel]="holdLabel()" />

    <h4>By year</h4>
    <app-slice-table heading="Year" [rows]="years()" [holdLabel]="holdLabel()" />

    @if (readings().length) {
      <h4>Every reading of the rule</h4>
      <p class="muted">
        Over the same days. The best of {{ readings().length }} looks better than it is, so check it
        on the held out part before believing it.
      </p>
      <app-slice-table heading="Reading" [rows]="readings()" />
    }

    @if (study().portfolio; as held) {
      <h4>What it held each month</h4>
      <details>
        <summary>
          {{ counted(held.picks.length, 'month') }}{{ held.held ? '' : ', best ranked first' }}
        </summary>
        <ul>
          @for (p of held.picks; track p.bought_on) {
            <li>{{ shortDate(p.bought_on) }}: {{ holdings(p) }}</li>
          }
        </ul>
      </details>
    }

    <h4>What every day was</h4>
    <ul>
      @for (d of study().days; track d.label) {
        <li>{{ d.label }}: {{ d.days }}</li>
      }
    </ul>

    <h4>How the prices were handled</h4>
    <ul>
      @for (line of study().handling; track line) {
        <li>{{ asKept(line) }}</li>
      }
    </ul>
  `,
  styles: `
    h4 {
      font: var(--mat-sys-title-small);
      margin: 16px 0 8px;
    }
    p {
      margin: 0 0 8px;
    }
    ul {
      margin: 0;
      padding-left: 20px;
    }
  `,
})
export class StudyReportComponent {
  protected readonly asKept = asKept;
  readonly study = input.required<StudyReport>();
  protected readonly parts = computed(() =>
    [this.study().whole, this.study().in_sample, this.study().out_of_sample]
      .filter((s) => s !== null)
      .map(row),
  );
  protected readonly counted = counted;
  protected readonly shortDate = shortDate;
  protected readonly holdLabel = computed(() => {
    const held = this.study().portfolio;
    return held ? capital(heldAgainst(held)) : 'Buy and hold';
  });
  /** One month's symbols, each with its share of the money where the parts were not equal. */
  protected holdings(month: { symbols: string[]; parts?: string[] | null }): string {
    return month.symbols
      .map((symbol, i) =>
        month.parts ? `${symbol} ${Number(month.parts[i]).toFixed(0)}%` : symbol,
      )
      .join(', ');
  }
  /** Null for a result kept from before the drops were measured. */
  protected readonly sides = computed<Side[] | null>(() => {
    const { whole, portfolio } = this.study();
    if (whole.max_drawdown_pct == null) return null;
    const name = portfolio && !portfolio.held ? capital(heldBy(portfolio)) : 'The rule';
    const out: Side[] = [
      {
        label: `${name}, after costs`,
        returnPct: whole.total_return_pct,
        dropPct: whole.max_drawdown_pct,
        inPct: whole.exposure_pct ?? null,
      },
      {
        label: `${name}, before costs`,
        returnPct: whole.total_gross_return_pct ?? null,
        dropPct: null,
        inPct: null,
      },
      {
        label: this.holdLabel(),
        returnPct: whole.benchmark_return_pct,
        dropPct: whole.benchmark_max_drawdown_pct ?? null,
        inPct: 100,
      },
    ];
    if (whole.spy_return_pct != null) {
      out.push({
        label: 'SPY',
        returnPct: whole.spy_return_pct,
        dropPct: whole.spy_max_drawdown_pct ?? null,
        inPct: 100,
      });
    }
    return out;
  });
  protected readonly years = computed(() => this.study().years.map(row));
  protected readonly readings = computed(() => this.study().readings.map(row));
}
