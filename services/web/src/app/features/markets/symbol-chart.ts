import {
  Component,
  DestroyRef,
  ElementRef,
  afterNextRender,
  computed,
  inject,
  input,
  linkedSignal,
  signal,
  viewChild,
} from '@angular/core';
import { shortDate } from '../../core/money';
import { LatestPrice, OwnedTrade, PricePoint } from '../../core/symbol-models';
import { counted } from '../../core/words';
import { priceOf, quoted } from './price-words';

const HEIGHT = 260;
const TOP = 12;
const BOTTOM = 26;
const RIGHT = 14;
/** The narrowest a labelled date can sit beside another. */
const DATE_ROOM = 96;

interface Mark {
  x: number;
  y: number;
  kind: 'buy' | 'sell';
}

/** Whole days since 1970, so a clock change is never a day short. */
function dayOf(iso: string): number {
  return Math.floor(Date.parse(iso.slice(0, 10)) / 86_400_000);
}

/** A trade's day is the one in New York, whatever clock this browser is on. */
function tradingDay(latest: LatestPrice): string {
  return (
    latest.closeDate ??
    new Intl.DateTimeFormat('en-CA', { timeZone: 'America/New_York' }).format(new Date(latest.asOf))
  );
}

/** Three to five round numbers that hold every price: 0.5, 1, 2, 2.5 or 5 of some power of ten. */
export function ticks(low: number, high: number): number[] {
  const span = high - low || Math.abs(high) * 0.1 || 1;
  const power = 10 ** Math.floor(Math.log10(span / 3));
  const step = [1, 2, 2.5, 5, 10].map((n) => n * power).find((s) => span / s <= 4)!;
  const first = Math.floor(low / step);
  const last = Math.max(Math.ceil(high / step), first + 1);
  return Array.from({ length: last - first + 1 }, (_, i) =>
    Number(((first + i) * step).toPrecision(10)),
  );
}

/**
 * Daily closes as one line, with the days it was bought and sold on it and the latest quote beside
 * its end. The quote is a ring of its own and is never joined to the line: it is a moment, and the
 * line is closes.
 *
 * <p>Pointing anywhere names the nearest day; the arrow keys do the same. Every figure is in the
 * table under the drawing as well.
 */
@Component({
  selector: 'app-symbol-chart',
  templateUrl: './symbol-chart.html',
  styleUrl: './symbol-chart.scss',
})
export class SymbolChartComponent {
  readonly symbol = input.required<string>();
  /** Oldest first, already cut to the stretch on show. Never empty. */
  readonly points = input.required<PricePoint[]>();
  readonly latest = input<LatestPrice | null>(null);
  readonly trades = input<OwnedTrade[]>([]);
  /** What the line covers, for its accessible name: "1 year". */
  readonly stretch = input.required<string>();

  protected readonly height = HEIGHT;
  protected readonly baseline = HEIGHT - BOTTOM;
  protected readonly shortDate = shortDate;
  protected readonly priceOf = priceOf;
  protected readonly quoted = quoted;
  protected readonly counted = counted;
  /** The table is drawn when it is opened: ten years is 2,500 rows. */
  protected readonly tableOpen = signal(false);

  private readonly frame = viewChild.required<ElementRef<HTMLElement>>('frame');
  protected readonly width = signal(720);
  /** Which day is pointed at. Another stretch starts with none. */
  protected readonly at = linkedSignal<PricePoint[], number | null>({
    source: this.points,
    computation: () => null,
  });

  constructor() {
    const destroyed = inject(DestroyRef);
    // Drawn at its real width, so that text and marks are never stretched.
    afterNextRender(() => {
      if (typeof ResizeObserver === 'undefined') return;
      const watcher = new ResizeObserver(([entry]) => {
        const width = Math.round(entry.contentRect.width);
        if (width > 0) this.width.set(width);
      });
      watcher.observe(this.frame().nativeElement);
      destroyed.onDestroy(() => watcher.disconnect());
    });
  }

  /** The quote, unless it is the last close itself. */
  protected readonly moment = computed(() => {
    const latest = this.latest();
    const last = this.points().at(-1)!;
    if (!latest) return null;
    const day = tradingDay(latest);
    return day < last.date || (latest.closeDate !== null && day === last.date)
      ? null
      : { ...latest, day };
  });

  private readonly scale = computed(() => {
    const points = this.points();
    const prices = points.map((p) => p.close);
    const moment = this.moment();
    if (moment) prices.push(moment.price);
    const lines = ticks(Math.min(...prices), Math.max(...prices));
    const low = lines[0];
    const high = lines.at(-1)!;
    // Room for the widest price written down the side.
    const left = Math.max(...lines.map((t) => priceOf(t).length)) * 6.6 + 10;
    const from = dayOf(points[0].date);
    const to = Math.max(dayOf(points.at(-1)!.date), moment ? dayOf(moment.day) : 0);
    const room = this.width() - left - RIGHT;
    return {
      left,
      lines,
      from,
      to,
      x: (day: number) =>
        to === from ? left + room / 2 : left + ((day - from) / (to - from)) * room,
      y: (price: number) => TOP + (1 - (price - low) / (high - low)) * (HEIGHT - TOP - BOTTOM),
    };
  });

  protected readonly left = computed(() => this.scale().left);
  protected readonly right = computed(() => this.width() - RIGHT);
  protected readonly gridLines = computed(() =>
    this.scale().lines.map((price) => ({ y: this.scale().y(price), label: priceOf(price) })),
  );

  protected readonly placed = computed(() => {
    const { x, y } = this.scale();
    return this.points().map((p) => ({ x: x(dayOf(p.date)), y: y(p.close) }));
  });

  protected readonly line = computed(() =>
    this.placed()
      .map((p, i) => `${i ? 'L' : 'M'}${p.x.toFixed(1)} ${p.y.toFixed(1)}`)
      .join(''),
  );

  /** As many dates as fit side by side, evenly spaced, first and last among them. */
  protected readonly dates = computed(() => {
    const { from, to, x, left } = this.scale();
    const fit = Math.max(2, Math.min(6, Math.floor((this.width() - left - RIGHT) / DATE_ROOM)));
    const count = Math.max(1, Math.min(fit, to - from + 1));
    const long = to - from > 400;
    return Array.from({ length: count }, (_, i) => {
      const day = count === 1 ? from : Math.round(from + ((to - from) * i) / (count - 1));
      return {
        x: x(day),
        anchor: count === 1 ? 'middle' : i === 0 ? 'start' : i === count - 1 ? 'end' : 'middle',
        label: new Date(day * 86_400_000).toLocaleDateString('en-US', {
          timeZone: 'UTC',
          month: 'short',
          ...(long ? { year: 'numeric' } : { day: 'numeric' }),
        }),
      };
    });
  });

  protected readonly ring = computed(() => {
    const moment = this.moment();
    return moment
      ? { x: this.scale().x(dayOf(moment.day)), y: this.scale().y(moment.price) }
      : null;
  });

  /** Purchases and sales in the stretch, each on the line at its day. One a day of each kind. */
  protected readonly marks = computed<Mark[]>(() => {
    const placed = this.placed();
    const seen = new Set<string>();
    const marks: Mark[] = [];
    for (const trade of this.inStretch()) {
      const key = `${trade.date}${trade.kind}`;
      if (seen.has(key)) continue;
      seen.add(key);
      marks.push({
        ...placed[this.nearest(dayOf(trade.date))],
        kind: trade.kind as 'buy' | 'sell',
      });
    }
    return marks;
  });
  protected readonly bought = computed(() => this.marks().some((m) => m.kind === 'buy'));
  protected readonly sold = computed(() => this.marks().some((m) => m.kind === 'sell'));

  private readonly inStretch = computed(() => {
    const first = this.points()[0].date;
    const last = this.points().at(-1)!.date;
    return this.trades().filter(
      (t) => (t.kind === 'buy' || t.kind === 'sell') && t.date >= first && t.date <= last,
    );
  });

  /** What is said about the day pointed at. */
  protected readonly shown = computed(() => {
    const at = this.at();
    if (at === null) return null;
    const point = this.points()[at];
    const place = this.placed()[at];
    return {
      ...point,
      ...place,
      // Kept inside the drawing at either end.
      side: place.x > this.width() / 2 ? 'before' : 'after',
      trades: this.inStretch()
        .filter((t) => this.nearest(dayOf(t.date)) === at)
        .map(
          (t) =>
            `${t.kind === 'buy' ? 'Bought' : 'Sold'} ${Math.abs(t.quantity)}` +
            `${t.price === null ? '' : ` at ${priceOf(t.price)}`}, ${t.accountName}`,
        ),
    };
  });

  protected readonly newestFirst = computed(() => [...this.points()].reverse());

  protected point(event: PointerEvent): void {
    const box = this.frame().nativeElement.getBoundingClientRect();
    const { from, to, left } = this.scale();
    const across = (event.clientX - box.left - left) / (this.width() - left - RIGHT);
    this.at.set(this.nearest(from + across * (to - from)));
  }

  protected key(event: KeyboardEvent): void {
    const last = this.points().length - 1;
    const now = this.at() ?? last;
    const to = {
      ArrowLeft: Math.max(0, now - 1),
      ArrowRight: Math.min(last, now + 1),
      Home: 0,
      End: last,
    }[event.key];
    if (event.key === 'Escape') this.at.set(null);
    if (to === undefined) return;
    event.preventDefault();
    this.at.set(to);
  }

  /** The index of the point closest to a day. The points are in order, so this halves its way. */
  private nearest(day: number): number {
    const points = this.points();
    let low = 0;
    let high = points.length - 1;
    while (low < high) {
      const middle = (low + high) >> 1;
      if (dayOf(points[middle].date) < day) low = middle + 1;
      else high = middle;
    }
    return low > 0 && day - dayOf(points[low - 1].date) <= dayOf(points[low].date) - day
      ? low - 1
      : low;
  }
}
