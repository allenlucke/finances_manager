import { NgTemplateOutlet } from '@angular/common';
import { Component, computed, effect, inject, input, output } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { MatTooltipModule } from '@angular/material/tooltip';
import { ApiClient } from '../../core/api';
import { LoadState } from '../../core/load-state';
import { StudyPooled, StudySummary, capital, heldAgainst, heldBy } from '../../core/study-models';
import { counted } from '../../core/words';
import { Side, SidesTableComponent } from './sides-table';
import { WORDS, WordsComponent, asKept } from './strategy-words';
import { LEADS_FROM, SymbolLeadsComponent, points } from './symbol-leads';
import { SliceRow, SliceTableComponent, finePct } from './slice-table';

const pooledRow = (p: StudyPooled): SliceRow => ({
  label: p.label,
  trades: p.trades,
  gross: p.avgGrossPct,
  cost: p.avgCostPct,
  net: p.avgNetPct,
  everyDay: p.everyDayAvgNetPct,
  returns: null,
});

/** One study's symbols side by side, or its one portfolio, with what to doubt above the numbers. */
@Component({
  selector: 'app-study-comparison',
  imports: [
    MatButtonModule,
    MatIconModule,
    MatTooltipModule,
    NgTemplateOutlet,
    SidesTableComponent,
    SliceTableComponent,
    SymbolLeadsComponent,
    WordsComponent,
  ],
  templateUrl: './study-comparison.html',
  styleUrl: './study-comparison.scss',
})
export class StudyComparisonComponent {
  protected readonly words = WORDS;
  protected readonly asKept = asKept;
  private readonly api = inject(ApiClient);

  /** Any run of the study. */
  readonly runId = input.required<number>();
  /** The list it ran on, in words. Null for the default one. */
  readonly listName = input<string | null>(null);
  /** Open one symbol's result. */
  readonly opened = output<number>();

  protected readonly summary = new LoadState<StudySummary>('Could not compare the symbols.');
  protected readonly parts = computed(() => {
    const s = this.summary.value();
    return s ? [s.whole, s.inSample, s.outOfSample].filter((p) => p !== null).map(pooledRow) : [];
  });
  /**
   * A portfolio's comparison: what it has to beat, which for a list is all of it held equally, and
   * SPY where that is another thing.
   */
  protected readonly sides = computed<Side[]>(() => {
    const p = this.summary.value()?.portfolio;
    if (!p) return [];
    const name = p.held ? 'The rule' : capital(heldBy(p));
    const out: Side[] = [
      {
        label: `${name}, after costs`,
        returnPct: p.returnPct,
        dropPct: p.maxDrawdownPct,
        inPct: this.summary.value()?.whole.exposurePct ?? null,
      },
      {
        label: `${name}, before costs`,
        returnPct: p.returnBeforeCostsPct,
        dropPct: null,
        inPct: null,
      },
      {
        label: capital(heldAgainst(p)),
        returnPct: p.wholeListReturnPct,
        dropPct: p.wholeListMaxDrawdownPct,
        inPct: 100,
      },
    ];
    if (p.marketReturnPct !== null) {
      out.push({
        label: 'SPY',
        returnPct: p.marketReturnPct,
        dropPct: p.marketMaxDrawdownPct,
        inPct: 100,
      });
    }
    return out;
  });
  protected readonly years = computed(() => this.summary.value()?.years.map(pooledRow) ?? []);
  protected readonly readings = computed(() => this.summary.value()?.readings.map(pooledRow) ?? []);
  protected readonly returns = computed(() =>
    (this.summary.value()?.symbols ?? []).map((row) => ({
      symbol: row.symbol,
      rule: row.totalReturnPct,
      holding: row.benchmarkReturnPct,
    })),
  );
  protected readonly points = points;
  protected readonly leadsFrom = LEADS_FROM;
  protected readonly finePct = finePct;
  protected readonly heldBy = heldBy;
  protected readonly counted = counted;

  constructor() {
    effect(() => this.summary.run(this.api.studySummary(this.runId())));
  }

  /** A drop is shown as the loss it was. */
  protected drop(value: number | null | undefined): string {
    return value == null ? '—' : `${(-value).toFixed(1)}%`;
  }
}
