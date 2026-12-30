import { Component, computed, input, signal } from '@angular/core';
import { money, shortDate } from '../core/money';
import {
  Tone,
  apart,
  axisLabels,
  percentLabels,
  dateTicks,
  daysBetween,
  hostWidth,
  scale,
  stepTo,
} from './chart-scale';

export interface TimePoint {
  asOf: string;
  amount: number;
}

/** Something to point at on one day, named beside a line down to it. */
export interface TimeMarker {
  asOf: string;
  label: string;
  /** The same in fewer words, for where the label has no room, as on a phone. */
  short?: string;
  /** How much it matters: when there is no room for every name, the largest are named. */
  weight: number;
}

/** A mark, and the row its name is in above the plot; null when there was no room for the name. */
interface Placed extends TimeMarker {
  x: number;
  lane: number | null;
  anchor: 'start' | 'end';
}

/** Room for a name: a row, the line down from it at `x`, and the side of that line it is on. */
interface Spot {
  label: string;
  lane: number;
  x: number;
  from: number;
  to: number;
  anchor: 'start' | 'end';
}

const RIGHT = 14;
const LANE = 16;
const LANES = 3;
const CHAR = 6;

/**
 * Money, or a percent, over days: one line on one axis, with the day under the pointer or the arrow keys
 * named with its figure, and a table of the same figures.
 *
 * <p>Points are placed by date, not by position. The stretch from `lighterFrom`, or from the start,
 * to `solidFrom` is drawn lighter
 * and dashed: it is a line of something less complete, and the screen says what in words.
 */
@Component({
  selector: 'app-time-chart',
  templateUrl: './time-chart.html',
  styleUrl: './time-chart.scss',
})
export class TimeChartComponent {
  /** What is drawn, for the drawing's accessible name. */
  readonly label = input.required<string>();
  readonly points = input.required<TimePoint[]>();
  /** What the figure is, in the tooltip and at the head of the table's column. */
  readonly valueName = input('Balance');
  readonly tone = input<Tone>('in');
  readonly height = input(200);
  /** A figure that holds until the next one: a slope between two would be values nobody gave. */
  readonly stepped = input(false);
  readonly solidFrom = input<string | null>(null);
  /** The first day of the lighter stretch, when what is before that is complete as well. */
  readonly lighterFrom = input<string | null>(null);
  readonly markers = input<TimeMarker[]>([]);
  /** The ends of the time axis, where it is shared with another chart. */
  readonly from = input<string | null>(null);
  readonly to = input<string | null>(null);
  /** More to say of a day, a sentence a line. */
  readonly details = input<(asOf: string) => string[]>(() => []);
  /** Where something it is held against ended, a grey mark at the right. Its path is not known. */
  readonly endOf = input<number | null>(null);
  /** Off where the screen has a table of the same figures already. */
  readonly table = input(true);
  /** The figures are percents and not dollars. */
  readonly percent = input(false);

  protected readonly width = hostWidth();
  protected readonly active = signal<number | null>(null);
  protected readonly said = (n: number) => (this.percent() ? `${n.toFixed(1)}%` : money(n));
  protected readonly shortDate = shortDate;
  protected readonly right = RIGHT;

  private readonly axis = computed(() =>
    scale(
      [...this.points().map((p) => p.amount), this.endOf()].filter((n) => n !== null),
      false,
    ),
  );
  private readonly labels = computed(() =>
    this.percent() ? percentLabels(this.axis().ticks) : axisLabels(this.axis().ticks),
  );
  protected readonly left = computed(
    () => Math.max(...this.labels().map((l) => l.length)) * (CHAR + 0.5) + 10,
  );
  private readonly begins = computed(() => this.from() ?? this.points()[0].asOf);
  private readonly ends = computed(() => this.to() ?? this.points().at(-1)!.asOf);

  protected readonly placed = computed<Placed[]>(() => this.place());
  protected readonly top = computed(() => {
    const lanes = this.placed().map((m) => (m.lane === null ? 0 : m.lane + 1));
    return 8 + Math.max(0, ...lanes) * LANE;
  });
  protected readonly bottom = computed(() => this.top() + this.height() - 30);
  protected readonly tall = computed(() => this.bottom() + 22);

  protected readonly rows = computed(() =>
    this.axis().ticks.map((tick, i) => ({
      y: this.y(tick),
      label: this.labels()[i],
      zero: tick === 0,
    })),
  );
  protected readonly days = computed(() => {
    const room = this.width() - this.left() - RIGHT;
    const most = Math.max(2, Math.floor(room / 56));
    const ticks = dateTicks(this.begins(), this.ends(), most)
      .map((t) => ({ ...t, x: this.x(t.day) }))
      .map((t) => {
        const long = t.label.length * CHAR;
        const half = long / 2;
        const anchor =
          t.x + half > this.width() ? 'end' : t.x - half < this.left() - 8 ? 'start' : 'middle';
        const from = t.x - { start: 0, middle: half, end: long }[anchor];
        return { ...t, anchor, from, to: from + long };
      });
    return apart(ticks);
  });

  protected readonly dots = computed(() =>
    this.points().map((p) => ({ ...p, x: this.x(p.asOf), y: this.y(p.amount) })),
  );
  private readonly solid = computed(() => {
    const from = this.solidFrom();
    return from === null ? 0 : this.points().findIndex((p) => p.asOf >= from);
  });
  /** Where the lighter part begins: the last point before anything is missing. */
  private readonly thins = computed(() => {
    const from = this.lighterFrom();
    if (from === null || this.solid() === 0) return 0;
    return Math.max(0, this.points().findIndex((p) => p.asOf >= from) - 1);
  });
  protected readonly early = computed(() =>
    this.thins() > 0 ? this.path(this.dots().slice(0, this.thins() + 1)) : '',
  );
  /** The complete part, and the lighter part that runs up to its first point. */
  protected readonly line = computed(() => {
    const at = this.solid();
    return at < 0 ? '' : this.path(this.dots().slice(at));
  });
  protected readonly lighter = computed(() => {
    const at = this.solid();
    return at === 0 ? '' : this.path(this.dots().slice(this.thins(), at < 0 ? undefined : at + 1));
  });
  /** Filled only down to a zero that is on the axis: a fill to anywhere else overstates it. */
  protected readonly area = computed(() => {
    const { low, high } = this.axis();
    const dots = this.dots();
    if (low > 0 || high < 0 || dots.length < 2) return '';
    const zero = this.y(0);
    return `${dots[0].x},${zero} ${this.path(dots)} ${dots.at(-1)!.x},${zero}`;
  });

  protected readonly pointed = computed(() => {
    const at = this.active();
    const dot = at === null ? undefined : this.dots()[at];
    return dot ? { ...dot, details: this.details()(dot.asOf) } : null;
  });
  protected readonly otherEnd = computed(() => {
    const amount = this.endOf();
    return amount === null ? null : { x: this.x(this.ends()), y: this.y(amount) };
  });
  protected readonly newestFirst = computed(() => [...this.points()].reverse());

  protected point(event: PointerEvent): void {
    const box = (event.currentTarget as Element).getBoundingClientRect();
    const x = event.clientX - box.left;
    let nearest = 0;
    this.dots().forEach((dot, i) => {
      if (Math.abs(dot.x - x) < Math.abs(this.dots()[nearest].x - x)) nearest = i;
    });
    this.active.set(nearest);
  }

  protected key(event: KeyboardEvent): void {
    if (event.key === 'Escape') {
      this.active.set(null);
      return;
    }
    const to = stepTo(event.key, this.active(), this.points().length);
    if (to !== null) {
      event.preventDefault();
      this.active.set(to);
    }
  }

  /** Point to point, or level until the next one and then straight up or down to it. */
  private path(dots: { x: number; y: number }[]): string {
    return dots
      .map((d, i) =>
        this.stepped() && i > 0 ? `${d.x},${dots[i - 1].y} ${d.x},${d.y}` : `${d.x},${d.y}`,
      )
      .join(' ');
  }

  private x(day: string): number {
    const room = this.width() - this.left() - RIGHT;
    const days = daysBetween(this.begins(), this.ends());
    return round(
      days === 0
        ? this.left() + room
        : this.left() + (daysBetween(this.begins(), day) / days) * room,
    );
  }

  private y(amount: number): number {
    const { low, high } = this.axis();
    return round(this.bottom() - ((amount - low) / (high - low)) * (this.bottom() - this.top()));
  }

  /**
   * Names the marks there is room for, the largest first, in up to three rows: never over another
   * name, never across the line down from one, never off the drawing. Filled from the top row and
   * from the bottom one, whichever names more. The rest are rings alone, and their day says who.
   */
  private place(): Placed[] {
    const shown = this.markers()
      .filter((m) => m.asOf >= this.begins() && m.asOf <= this.ends())
      .map((m) => ({ ...m, x: this.x(m.asOf) }));
    const down = Array.from({ length: LANES }, (_, lane) => lane);
    const [first, second] = [down, [...down].reverse()].map((lanes) => this.fit(shown, lanes));
    const best = second.size > first.size ? second : first;
    const top = Math.min(...[...best.values()].map((spot) => spot.lane));
    return shown.map((m) => {
      const spot = best.get(m.asOf);
      return {
        ...m,
        label: spot?.label ?? m.label,
        lane: spot ? spot.lane - top : null,
        anchor: spot?.anchor ?? 'start',
      };
    });
  }

  private fit(marks: (TimeMarker & { x: number })[], lanes: number[]): Map<string, Spot> {
    const taken = new Map<string, Spot>();
    for (const { asOf, x, label, short } of [...marks].sort((a, b) => b.weight - a.weight)) {
      const spot = [label, short ?? label]
        .flatMap((text) => lanes.map((lane) => ({ text, lane, long: text.length * CHAR + 8 })))
        .flatMap(({ text, lane, long }): Spot[] => [
          { label: text, lane, x, from: x, to: x + long, anchor: 'start' },
          { label: text, lane, x, from: x - long, to: x, anchor: 'end' },
        ])
        .find(
          (s) =>
            s.from >= 0 && s.to <= this.width() && [...taken.values()].every((t) => clear(s, t)),
        );
      if (spot) taken.set(asOf, spot);
    }
    return taken;
  }

  /** Where on the line a mark sits: the point of its day, or the first one after it. */
  protected markY(asOf: string): number {
    return (this.dots().find((d) => d.asOf >= asOf) ?? this.dots().at(-1)!).y;
  }

  protected laneY(lane: number): number {
    return 12 + lane * LANE;
  }
}

/** Two names do not touch, and the line down from the higher one misses the lower. */
function clear(a: Spot, b: Spot): boolean {
  if (a.lane === b.lane) return a.to < b.from || a.from > b.to;
  const [higher, lower] = a.lane < b.lane ? [a, b] : [b, a];
  return higher.x < lower.from - 2 || higher.x > lower.to + 2;
}

function round(n: number): number {
  return Math.round(n * 100) / 100;
}
