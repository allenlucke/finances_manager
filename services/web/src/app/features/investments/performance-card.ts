import { Component, computed, inject, signal } from '@angular/core';
import { MatButtonToggleModule } from '@angular/material/button-toggle';
import { MatCardModule } from '@angular/material/card';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { MatTableModule } from '@angular/material/table';
import { MatTooltipModule } from '@angular/material/tooltip';
import { RouterLink } from '@angular/router';
import { ApiClient } from '../../core/api';
import { LoadState } from '../../core/load-state';
import { Beside, BesidePeriodKey, Performance } from '../../core/models';
import { money, shortDate } from '../../core/money';
import { DaySeries, LinesChartComponent } from '../../shared/lines-chart';
import { rememberChoice, rememberedChoice } from '../../shared/tab-choice';

const KEY = 'investments.beside';
const PERIODS: { value: BesidePeriodKey }[] = [
  { value: 'since' },
  { value: 'year' },
  { value: '1y' },
  { value: '3y' },
  { value: '5y' },
];

/**
 * How the investments have done beside the index: the same money, put into SPY on the same days. Every
 * figure and every sentence with a figure in it is the server's (`PerformanceService`). Ours is blue and
 * SPY is grey, and being ahead or behind has no colour.
 */
@Component({
  selector: 'app-performance-card',
  imports: [
    LinesChartComponent,
    MatButtonToggleModule,
    MatCardModule,
    MatProgressBarModule,
    MatTableModule,
    MatTooltipModule,
    RouterLink,
  ],
  templateUrl: './performance-card.html',
  styleUrl: './performance-card.scss',
})
export class PerformanceCard {
  private readonly api = inject(ApiClient);

  protected readonly report = new LoadState<Performance>(
    'Could not load how the investments have done beside the index.',
  );
  protected readonly chosen = signal(rememberedChoice(KEY, PERIODS, 'since'));
  protected readonly period = computed(
    () => this.report.value()?.periods.find((p) => p.keys.includes(this.chosen())) ?? null,
  );
  protected readonly series = computed<DaySeries[]>(() => {
    const points = this.period()?.points ?? [];
    if (!points.length) return [];
    const line = (name: string, tone: 'in' | 'due', amount: 'worth' | 'index'): DaySeries => ({
      name,
      note: `from ${shortDate(points[0].asOf)}`,
      tone,
      points: points.map((p) => ({ asOf: p.asOf, amount: p[amount] })),
      stepped: false,
      marks: [],
    });
    return [line('These accounts', 'in', 'worth'), line('The same money in SPY', 'due', 'index')];
  });

  protected readonly money = money;
  protected readonly shortDate = shortDate;
  protected readonly columns = ['name', 'worth', 'index', 'difference', 'rate', 'indexRate'];
  /** What a rate here is, for the tooltip and for the words under the figures. */
  protected readonly weighted =
    'The one steady rate at which every dollar, growing from the day it went in, comes to what is ' +
    'there now. Money that went in last month counts for a month and not for years.';

  constructor() {
    this.report.run(this.api.performance());
  }

  protected choose(period: BesidePeriodKey): void {
    this.chosen.set(period);
    rememberChoice(KEY, period);
  }

  /** "8.5% a year", or "8.5% over 22 days" for less than one. */
  protected rate(of: number | null | undefined, beside: Beside | null): string {
    if (!beside || of === null || of === undefined) return '—';
    const days = Math.round((Date.parse(beside.to) - Date.parse(beside.from)) / 86_400_000);
    return `${of.toFixed(1)}% ${beside.yearly ? 'a year' : `over ${days} ${days === 1 ? 'day' : 'days'}`}`;
  }
}
