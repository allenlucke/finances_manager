import { Component, computed, input, signal } from '@angular/core';
import { money, shortDate } from '../core/money';
import {
  Tone,
  apart,
  axisLabels,
  dateTicks,
  daysBetween,
  hostWidth,
  scale,
  stepTo,
} from './chart-scale';

export interface DaySeries {
  name: string;
  /** Said after the name in the legend, as "from Dec 22, 2026". */
  note: string;
  tone: Tone;
  points: { asOf: string; amount: number }[];
  /** A figure that holds until the next one, so it is drawn level and then up or down. */
  stepped: boolean;
  /** Days that have a ring on the line. */
  marks: string[];
}

const TOP = 18;
const RIGHT = 14;
const CHAR = 6;
/** The least two lines can end apart for both to be named there. */
const NAME_ROOM = 18;

/**
 * A few lines over days on one dollar axis, each from the day it is known: a legend, the name at the
 * end of each where there is room, the figures of the day under the pointer or the arrow keys, and a
 * table of them all. For one line with marks to name, {@link TimeChartComponent}.
 */
@Component({
  selector: 'app-lines-chart',
  templateUrl: './lines-chart.html',
  styleUrl: './lines-chart.scss',
})
export class LinesChartComponent {
  /** What is drawn, for the drawing's accessible name. */
  readonly label = input.required<string>();
  readonly series = input.required<DaySeries[]>();
  readonly from = input.required<string>();
  readonly to = input.required<string>();
  readonly height = input(200);

  protected readonly width = hostWidth();
  protected readonly active = signal<string | null>(null);
  protected readonly money = money;
  protected readonly shortDate = shortDate;
  protected readonly right = RIGHT;
  protected readonly top = TOP;
  protected readonly bottom = computed(() => TOP + this.height() - 30);
  protected readonly tall = computed(() => this.bottom() + 22);

  /** Every day any line has a figure for, oldest first. */
  protected readonly days = computed(() =>
    [...new Set(this.series().flatMap((s) => s.points.map((p) => p.asOf)))].sort(),
  );
  private readonly axis = computed(() =>
    // With what is owned above and what is owed below, zero is the line that parts them.
    scale([0, ...this.series().flatMap((s) => s.points.map((p) => p.amount))], false),
  );
  private readonly labels = computed(() => axisLabels(this.axis().ticks));
  protected readonly left = computed(
    () => Math.max(...this.labels().map((l) => l.length)) * (CHAR + 0.5) + 10,
  );
  protected readonly rows = computed(() =>
    this.axis().ticks.map((tick, i) => ({
      y: this.y(tick),
      label: this.labels()[i],
      zero: tick === 0,
    })),
  );
  protected readonly dates = computed(() => {
    const most = Math.max(2, Math.floor((this.width() - this.left() - RIGHT) / 56));
    const ticks = dateTicks(this.from(), this.to(), most).map((t) => {
      const x = this.x(t.day);
      const long = t.label.length * CHAR;
      const anchor =
        x + long / 2 > this.width() ? 'end' : x - long / 2 < this.left() - 8 ? 'start' : 'middle';
      const from = x - { start: 0, middle: long / 2, end: long }[anchor];
      return { ...t, x, anchor, from, to: from + long };
    });
    return apart(ticks);
  });

  protected readonly lines = computed(() => {
    const drawn = this.series()
      .filter((s) => s.points.length)
      .map((s) => {
        const dots = s.points.map((p) => ({ ...p, x: this.x(p.asOf), y: this.y(p.amount) }));
        const path = dots.map((d, i) =>
          s.stepped && i > 0 ? `${d.x},${dots[i - 1].y} ${d.x},${d.y}` : `${d.x},${d.y}`,
        );
        return {
          name: s.name,
          tone: s.tone,
          path: path.join(' '),
          rings: dots.filter((d) => s.marks.includes(d.asOf)),
          end: dots[dots.length - 1],
        };
      });
    const named = drawn.every((a) =>
      drawn.every((b) => a === b || Math.abs(a.end.y - b.end.y) >= NAME_ROOM),
    );
    return drawn.map((line) => ({
      ...line,
      named: named && line.name.length * CHAR < this.width() / 2,
    }));
  });

  protected readonly pointed = computed(() => {
    const day = this.active();
    if (day === null || !this.days().includes(day)) return null;
    return { day, x: this.x(day), figures: this.on(day) };
  });
  protected readonly newestFirst = computed(() =>
    [...this.days()].reverse().map((day) => ({ day, figures: this.on(day) })),
  );

  protected point(event: PointerEvent): void {
    const box = (event.currentTarget as Element).getBoundingClientRect();
    const x = event.clientX - box.left;
    const far = (day: string) => Math.abs(this.x(day) - x);
    this.active.set(this.days().reduce((a, b) => (far(b) < far(a) ? b : a)));
  }

  protected key(event: KeyboardEvent): void {
    if (event.key === 'Escape') {
      this.active.set(null);
      return;
    }
    const day = this.active();
    const to = stepTo(
      event.key,
      day === null ? null : this.days().indexOf(day),
      this.days().length,
    );
    if (to !== null) {
      event.preventDefault();
      this.active.set(this.days()[to]);
    }
  }

  protected said(figure: { name: string; amount: number | null }): string {
    return `${figure.name}: ${figure.amount === null ? 'not known' : money(figure.amount)}`;
  }

  private readonly byDay = computed(() =>
    this.series().map((s) => ({
      name: s.name,
      tone: s.tone,
      amounts: new Map(s.points.map((p) => [p.asOf, p.amount])),
    })),
  );

  private on(day: string) {
    return this.byDay().map(({ name, tone, amounts }) => {
      const amount = amounts.get(day) ?? null;
      return { name, tone, amount, y: amount === null ? null : this.y(amount) };
    });
  }

  private x(day: string): number {
    const room = this.width() - this.left() - RIGHT;
    const days = daysBetween(this.from(), this.to());
    return round(this.left() + (days === 0 ? room : (daysBetween(this.from(), day) / days) * room));
  }

  private y(amount: number): number {
    const { low, high } = this.axis();
    return round(this.bottom() - ((amount - low) / (high - low)) * (this.bottom() - TOP));
  }
}

function round(n: number): number {
  return Math.round(n * 100) / 100;
}
