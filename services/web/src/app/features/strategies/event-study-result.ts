import { NgTemplateOutlet } from '@angular/common';
import { Component, computed, input } from '@angular/core';
import { MatTableModule } from '@angular/material/table';
import { MatTooltipModule } from '@angular/material/tooltip';
import { EventHorizon, EventMeasure, EventStats, EventStudy } from '../../core/event-models';
import { shortDate, shortMoment } from '../../core/money';
import { counted } from '../../core/words';
import { pct } from './figures';
import { ReturnBarsComponent, rangeOf } from './return-bars';
import { WORDS, WordsComponent } from './strategy-words';

interface MeasureRow {
  sessions: number;
  counted: number;
  measure: EventMeasure;
}

interface BarRow extends MeasureRow {
  value: number;
}

interface OwnRow {
  label: string;
  counted: number;
  stats: EventStats;
}

/**
 * One event study: what to doubt first, then the mean against the market at each horizon, then the same
 * figures in a table. A return is never shown without the market's, or without its count.
 */
@Component({
  selector: 'app-event-study-result',
  imports: [
    NgTemplateOutlet,
    MatTableModule,
    MatTooltipModule,
    ReturnBarsComponent,
    WordsComponent,
  ],
  templateUrl: './event-study-result.html',
  styleUrl: './event-study-result.scss',
})
export class EventStudyResultComponent {
  readonly study = input.required<EventStudy>();

  protected readonly columns = [
    'sessions',
    'excess',
    'counted',
    'median',
    'positive',
    'range',
    'share',
    'market',
    't',
  ];
  protected readonly ownColumns = ['label', 'mean', 'counted', 'median', 'positive', 'range'];
  protected readonly WORDS = WORDS;
  protected readonly pct = pct;
  protected readonly counted = counted;
  protected readonly shortDate = shortDate;
  protected readonly shortMoment = shortMoment;

  /** The two sides. In a study of the market itself both are SPY: after the events, and always. */
  protected readonly names = computed(() =>
    this.study().aboutMarket
      ? {
          share: 'SPY after the events',
          market: 'SPY over every stretch',
          against: "Against SPY's own average, from the close of day 0",
          zero: "SPY's average over every stretch as long, at zero",
          own: 'SPY after the events, and over every stretch',
          count: 'Counted',
          before:
            'This has the move on the day of the event as well. Nobody who waited to hear it could have bought at that price.',
        }
      : {
          share: 'The shares',
          market: 'SPY',
          against: 'Against the market, from the close of day 0',
          zero: 'the market, at zero',
          own: 'The shares and SPY on their own',
          count: 'Events',
          before:
            'This has the move the news made as well. Nobody who heard it could have bought at that price.',
        },
  );

  protected readonly fromDay0 = computed(() => this.rows((h) => h.fromDay0));
  protected readonly fromBefore = computed(() => this.rows((h) => h.fromBefore));
  protected readonly bars = computed<BarRow[]>(() =>
    this.fromDay0().map((row) => ({ ...row, value: row.measure.excess.mean })),
  );
  /** Both halves on one scale, so that a bar in one can be held against a bar in the other. */
  protected readonly halves = computed(() =>
    (this.study().split?.groups ?? []).map((group) => ({
      ...group,
      rows: group.after.flatMap(({ sessions, counted, fromDay0 }) =>
        fromDay0
          ? [{ sessions, counted, measure: fromDay0, value: fromDay0.excess.mean } as BarRow]
          : [],
      ),
    })),
  );
  protected readonly halvesRange = computed(() =>
    rangeOf(this.halves().flatMap((h) => h.rows.map((row) => row.value))),
  );
  protected readonly range = computed(() => rangeOf(this.bars().map((b) => b.value)));
  protected readonly parts = computed(() =>
    this.study().horizons.flatMap((h) =>
      h.earlier && h.later ? [{ sessions: h.sessions, earlier: h.earlier, later: h.later }] : [],
    ),
  );
  /** The shares' own returns and SPY's, from the close of day 0. */
  protected readonly own = computed<OwnRow[]>(() =>
    (['share', 'market'] as const).flatMap((of) =>
      this.fromDay0().map((row) => ({
        label: `${of === 'share' ? this.names().share : this.names().market}, ${this.after(row.sessions)}`,
        counted: of === 'market' ? (row.measure.stretches ?? row.counted) : row.counted,
        stats: row.measure[of],
      })),
    ),
  );

  protected after(sessions: number): string {
    return counted(sessions, 'session');
  }

  protected at(sessions: number[]): string {
    return sessions.length > 1
      ? `${sessions.slice(0, -1).join(', ')} and ${sessions.at(-1)} sessions`
      : this.after(sessions[0]);
  }

  private rows(of: (h: EventHorizon) => EventMeasure | null): MeasureRow[] {
    return this.study().horizons.flatMap((h) => {
      const measure = of(h);
      return measure ? [{ sessions: h.sessions, counted: h.counted, measure }] : [];
    });
  }
}
