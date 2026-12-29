import { Component, ElementRef, computed, input, signal, viewChild } from '@angular/core';
import { money, monthLabel } from '../core/money';
import { Tone, axisLabels, hostWidth, monthTicks, scale, stepTo } from './chart-scale';

export interface ColumnSeries {
  name: string;
  tone: Tone;
}

/** A month and its figure in each series, in their order. */
export interface ColumnMonth {
  month: string;
  values: number[];
  /** The month under way: drawn fainter and said to be "so far". */
  partial?: boolean;
  /** What it is held against, drawn as a line across its columns. Null or left out for none. */
  mark?: number | null;
  /** What the column is, where it is not a calendar month, and the same short enough for the axis. */
  name?: string;
  tick?: string;
  /** More to say of it when it is pointed at, a line each. */
  details?: string[];
  /** Its figure is not the one the others have, so it is an outline and has a name of its own. */
  hollow?: boolean;
}

const TOP = 8;
const BAR = 24;
const GAP = 2;
const FOOT = 22;

/**
 * Money by month, a column a series. The dollar axis stays where it is while the months scroll, and
 * a chart wider than a phone opens on the newest. Pointing at a month, or walking to it with the
 * arrow keys, says every figure in it.
 */
@Component({
  selector: 'app-column-chart',
  templateUrl: './column-chart.html',
  styleUrl: './column-chart.scss',
})
export class ColumnChartComponent {
  readonly label = input.required<string>();
  readonly series = input.required<ColumnSeries[]>();
  /** Oldest first. */
  readonly months = input.required<ColumnMonth[]>();
  readonly height = input(200);
  /** Off where the screen has a table of the same figures already. */
  readonly table = input(true);

  /** What a line across a month is: "Monthly targets". Needed where any month has one. */
  readonly markName = input('');
  /** What a hollow column is. Needed where any month is one. */
  readonly hollowName = input('');

  /** What one column is: the head of the table, and what the arrow keys walk. */
  readonly unit = input('Month');
  /** What makes a column fainter. */
  readonly partialName = input('the month so far');
  /** Every column in view, however narrow. For a stretch that is read whole and starts now. */
  readonly fit = input(false);

  protected readonly active = signal<number | null>(null);
  protected readonly tipX = signal(0);
  protected readonly money = money;
  protected readonly foot = FOOT;
  private readonly drawing = viewChild.required<ElementRef<SVGElement>>('drawing');
  private readonly plot = viewChild.required<ElementRef<HTMLElement>>('plot');
  private readonly host = hostWidth();

  private readonly axis = computed(() =>
    scale([0, ...this.months().flatMap((m) => [...m.values, m.mark ?? 0])], true),
  );
  private readonly labels = computed(() => axisLabels(this.axis().ticks));
  protected readonly left = computed(
    () => Math.max(...this.labels().map((l) => l.length)) * 6.5 + 8,
  );
  protected readonly slot = computed(() => {
    const least = this.fit() ? 0 : this.series().length * 14 + 14;
    const room = this.host() - this.left();
    const share = (room - 4) / this.months().length;
    // Wider than the screen: whole months fill it, or the oldest in view is cut and reads as a
    // month with one of its figures missing.
    if (share < least) return room / Math.max(1, Math.floor(room / least));
    return Math.max(least, Math.min(share, this.series().length * (BAR + GAP) + 48));
  });
  protected readonly wide = computed(() => this.slot() * this.months().length);
  protected readonly bottom = computed(() => this.height() - FOOT);
  protected readonly zero = computed(() => this.y(0));
  protected readonly rows = computed(() =>
    this.axis().ticks.map((tick, i) => ({
      y: this.y(tick),
      label: this.labels()[i],
      zero: tick === 0,
    })),
  );
  protected readonly anyPartial = computed(() => this.months().some((m) => m.partial));

  protected readonly anyMark = computed(() => this.months().some((m) => (m.mark ?? null) !== null));
  protected readonly allHollow = computed(() => this.months().every((m) => m.hollow));
  protected readonly anyHollow = computed(() => this.months().some((m) => m.hollow));
  /** The series' own name, or in a hollow month what that column is. */
  protected readonly nameIn = (series: ColumnSeries, hollow: boolean) =>
    hollow ? this.hollowName() : series.name;

  protected readonly columns = computed(() => {
    const names = monthTicks(this.months().map((m) => m.month));
    const count = this.series().length;
    const slot = this.slot();
    const bar = Math.min(BAR, (slot - (this.fit() ? 6 : 12)) / count - GAP);
    const longest = Math.max(...this.months().map((m) => m.tick?.length ?? 0));
    const every = Math.ceil((longest * 6 + 8) / slot);
    const group = count * bar + (count - 1) * GAP;
    return this.months().map((m, i) => ({
      month: m.month,
      name: m.name ?? monthLabel(m.month) + (m.partial ? ' so far' : ''),
      tick: m.tick === undefined ? names[i] : i % every === 0 ? m.tick : '',
      tickX:
        m.tick === undefined ? (i + 0.5) * slot : inside((i + 0.5) * slot, m.tick, this.wide()),
      details: m.details ?? [],
      x: i * slot,
      middle: (i + 0.5) * slot,
      partial: m.partial ?? false,
      hollow: m.hollow ?? false,
      values: m.values,
      mark: m.mark ?? null,
      markY: this.y(m.mark ?? 0),
      markHalf: Math.min(group / 2 + 7, slot / 2 - 3),
      bars: m.values.map((value, s) => ({
        tone: this.series()[s].tone,
        path: column(
          i * slot + (slot - group) / 2 + s * (bar + GAP),
          bar,
          this.zero(),
          this.y(value),
        ),
      })),
    }));
  });
  protected readonly newestFirst = computed(() => [...this.columns()].reverse());
  protected readonly pointed = computed(() => {
    const at = this.active();
    return at === null ? null : (this.columns()[at] ?? null);
  });

  protected point(at: number | null): void {
    this.active.set(at);
    if (at === null) return;
    // Where the month is on the screen now, which depends on how far it has been scrolled.
    const moved =
      this.drawing().nativeElement.getBoundingClientRect().left -
      this.plot().nativeElement.getBoundingClientRect().left;
    this.tipX.set(moved + this.columns()[at].middle);
  }

  protected key(event: KeyboardEvent): void {
    if (event.key === 'Escape') {
      this.point(null);
      return;
    }
    const to = stepTo(event.key, this.active(), this.months().length);
    if (to !== null) {
      event.preventDefault();
      this.drawing().nativeElement.querySelectorAll('.hit')[to]?.scrollIntoView?.({
        block: 'nearest',
        inline: 'nearest',
      });
      this.point(to);
    }
  }

  private y(value: number): number {
    const { low, high } = this.axis();
    return this.bottom() - ((value - low) / (high - low)) * (this.bottom() - TOP);
  }
}

/** Where a name goes so that a narrow column at either end does not cut it. */
function inside(middle: number, name: string, wide: number): number {
  const half = name.length * 3 + 2;
  return Math.min(Math.max(middle, half), wide - half);
}

/** A bar from the zero line: square there, rounded at the end that says how much. */
function column(x: number, width: number, zero: number, y: number): string {
  const tall = Math.abs(y - zero);
  if (tall === 0) return '';
  const end = tall < 1 ? zero + Math.sign(y - zero) : y;
  const r = Math.min(4, width / 2, Math.abs(end - zero)) * Math.sign(zero - end);
  const [a, b] = [x, x + width].map((n) => n.toFixed(2));
  const [inner, outer] = [end + r, end].map((n) => n.toFixed(2));
  const c = Math.abs(r);
  return (
    `M${a},${zero.toFixed(2)}V${inner}Q${a},${outer} ${(x + c).toFixed(2)},${outer}` +
    `H${(x + width - c).toFixed(2)}Q${b},${outer} ${b},${inner}V${zero.toFixed(2)}Z`
  );
}
