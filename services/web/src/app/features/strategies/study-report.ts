import { Component, computed, input } from '@angular/core';
import { StudyReport, StudySlice } from '../../core/study-models';
import { SliceRow, SliceTableComponent } from './slice-table';

const row = (s: StudySlice): SliceRow => ({
  label: s.label,
  trades: s.trades,
  gross: s.avg_gross_pct,
  cost: s.avg_cost_pct,
  net: s.avg_net_pct,
  everyDay: s.every_day_avg_net_pct,
  returns: { total: s.total_return_pct, hold: s.benchmark_return_pct },
});

/** What a study adds to one symbol's result: the edge beside its cost, by part and by year. */
@Component({
  selector: 'app-study-report',
  imports: [SliceTableComponent],
  template: `
    <h3>The average trade, beside what it cost</h3>
    <p class="muted">
      {{ study().rule }} Slippage of {{ study().slippage_bps }} bps is taken on every fill.
      @if (study().whole.every_day_trades !== null) {
        "Every morning" is the same trade every day with no signal, after costs.
      }
    </p>
    <app-slice-table heading="Period" [rows]="parts()" />

    <h3>By year</h3>
    <app-slice-table heading="Year" [rows]="years()" />

    @if (readings().length) {
      <h3>Every reading of the rule</h3>
      <p class="muted">
        Over the same days. The best of four looks better than it is, so check it on the held out
        part before believing it.
      </p>
      <app-slice-table heading="Reading" [rows]="readings()" />
    }

    <h3>What every day was</h3>
    <ul>
      @for (d of study().days; track d.label) {
        <li>{{ d.label }}: {{ d.days }}</li>
      }
    </ul>

    <h3>How the prices were handled</h3>
    <ul>
      @for (line of study().handling; track line) {
        <li>{{ line }}</li>
      }
    </ul>
  `,
  styles: `
    h3 {
      font: var(--mat-sys-title-medium);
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
  readonly study = input.required<StudyReport>();
  protected readonly parts = computed(() =>
    [this.study().whole, this.study().in_sample, this.study().out_of_sample]
      .filter((s) => s !== null)
      .map(row),
  );
  protected readonly years = computed(() => this.study().years.map(row));
  protected readonly readings = computed(() => this.study().readings.map(row));
}
