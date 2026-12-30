import { DestroyRef, ElementRef, Signal, afterNextRender, inject, signal } from '@angular/core';
import { monthLabel, shortDate } from '../core/money';

/** The series a chart can draw. Each keeps its colour on every screen. */
export type Tone = 'in' | 'out' | 'kept' | 'due';

export interface Scale {
  low: number;
  high: number;
  ticks: number[];
}

/** Whole days from one ISO date to another. UTC, so a clock change is never a day short. */
export function daysBetween(from: string, to: string): number {
  return Math.round((Date.parse(to) - Date.parse(from)) / 86_400_000);
}

export function addDays(iso: string, days: number): string {
  return new Date(Date.parse(iso) + days * 86_400_000).toISOString().slice(0, 10);
}

/**
 * A dollar axis with round figures at its lines. Bars always stand on zero. A line does when its
 * figures come near it; one that stays far above is drawn close up, and the axis says from where.
 */
export function scale(values: number[], onZero: boolean, count = 4): Scale {
  let low = Math.min(...values);
  let high = Math.max(...values);
  if (onZero || (low > 0 && low < high * 0.4)) low = Math.min(0, low);
  if (onZero || (high < 0 && high > low * 0.4)) high = Math.max(0, high);
  if (low === high) {
    const room = Math.abs(low) * 0.1 || 1;
    if (!onZero || low !== 0) low -= room;
    high += room;
  }
  const rough = (high - low) / count;
  const power = 10 ** Math.floor(Math.log10(rough));
  const step = [1, 2, 2.5, 5, 10].map((n) => n * power).find((n) => n >= rough * 0.999)!;
  const ticks: number[] = [];
  for (let i = Math.floor(low / step + 1e-9); ; i++) {
    ticks.push(Number((i * step).toPrecision(12)));
    if (i * step >= high - step * 1e-9) break;
  }
  // Mostly empty room under the lowest figure squeezes everything above it: then the axis ends at
  // the figure and not at the next line down.
  const roomy = low < 0 && low - ticks[0] > step / 2;
  if (roomy) ticks.shift();
  return { low: roomy ? low : ticks[0], high: ticks[ticks.length - 1], ticks };
}

/** "$4,000" up to ten thousand and "$25K" past it, one way for a whole axis. */
export function axisLabels(ticks: number[]): string[] {
  const top = Math.max(...ticks.map(Math.abs));
  const step = ticks.length > 1 ? ticks[1] - ticks[0] : top;
  const [unit, letter] = top >= 1_000_000 ? [1e6, 'M'] : top >= 10_000 ? [1e3, 'K'] : [1, ''];
  const inUnits = step / unit;
  const places = [0, 1, 2, 3].find((p) => Math.abs(inUnits - +inUnits.toFixed(p)) < 1e-9) ?? 3;
  // Cents are two places or none: $2.5 is not a way to write money.
  const digits = letter === '' && places > 0 ? 2 : places;
  return ticks.map((tick) => {
    if (tick === 0) return '$0';
    const figure = Math.abs(tick / unit).toLocaleString('en-US', {
      minimumFractionDigits: digits,
      maximumFractionDigits: digits,
    });
    return `${tick < 0 ? '-' : ''}$${figure}${letter}`;
  });
}

/** "2.5%", with as many places as the lines need, up to two. */
export function percentLabels(ticks: number[]): string[] {
  const places = [0, 1].find((p) => ticks.every((t) => Math.abs(t - +t.toFixed(p)) < 1e-9)) ?? 2;
  return ticks.map((tick) => `${tick.toFixed(places)}%`);
}

/** Whole dollars, for a mark on a graph. The exact figure is in its tooltip and its table. */
export function roughMoney(amount: number): string {
  const dollars = Math.round(Math.abs(amount)).toLocaleString('en-US');
  return `${amount < 0 ? '-' : '+'}$${dollars}`;
}

/** Days to name along a time axis: firsts of months over a long stretch, single days over a short one. */
export function dateTicks(
  from: string,
  to: string,
  most: number,
): { day: string; label: string }[] {
  const days = daysBetween(from, to);
  if (days < 75) {
    const step = [1, 2, 7, 14, 28].find((n) => days / n <= most - 1) ?? 28;
    const ticks = [];
    for (let i = 0; i <= days; i += step) {
      const day = addDays(from, i);
      ticks.push({ day, label: shortDate(day).split(',')[0] });
    }
    return ticks;
  }
  const [year, month] = from.split('-').map(Number);
  const firsts: string[] = [];
  for (let i = 1; ; i++) {
    const day = new Date(Date.UTC(year, month - 1 + i, 1)).toISOString().slice(0, 10);
    if (day > to) break;
    firsts.push(day);
  }
  const every = [1, 2, 3, 6, 12, 24, 60, 120].find((n) => firsts.length / n <= most) ?? 120;
  const kept = firsts.filter((day) => {
    const [y, m] = day.split('-').map(Number);
    return (y * 12 + m - 1) % every === 0;
  });
  // The first tick names its year as well, or a graph that ends before January never says one.
  return kept.map((day, i) => {
    const name = monthLabel(day).slice(0, 3);
    return {
      day,
      label:
        every >= 12
          ? day.slice(0, 4)
          : i === 0 || name === 'Jan'
            ? `${name} ${day.slice(0, 4)}`
            : name,
    };
  });
}

/**
 * Names under a run of months. January carries the year when it is not the first, or a year and a
 * month shows two Decembers with nothing between them to say which is which. Past a year or so every
 * name collides and says nothing about which year: then it is one a quarter, the year in place of
 * January, and the newest month.
 */
export function monthTicks(months: string[]): string[] {
  return months.map((iso, i) => {
    const name = monthLabel(iso).slice(0, 3);
    const month = Number(iso.slice(5, 7));
    if (months.length <= 13) return month === 1 && i > 0 ? iso.slice(0, 4) : name;
    if (month === 1) return iso.slice(0, 4);
    return i === months.length - 1 || month % 3 === 1 ? name : '';
  });
}

/**
 * Leaves out a name that would run into the one beside it: the first has a year in it and is pushed
 * in from the edge. Of two, the one without the year goes, or a graph never says one.
 */
export function apart<T extends { label: string; from: number; to: number }>(ticks: T[]): T[] {
  const kept: T[] = [];
  for (const tick of ticks) {
    const last = kept.at(-1);
    if (last && tick.from < last.to + 6) {
      if (last.label.length > tick.label.length) continue;
      kept.pop();
    }
    kept.push(tick);
  }
  return kept;
}

/** How wide the component is, kept up to date. A chart is drawn at its real size, so text is too. */
export function hostWidth(): Signal<number> {
  const host = inject<ElementRef<HTMLElement>>(ElementRef).nativeElement;
  const destroyed = inject(DestroyRef);
  const width = signal(640);
  afterNextRender(() => {
    if (typeof ResizeObserver === 'undefined') return;
    const measure = () => {
      if (host.clientWidth > 0) width.set(host.clientWidth);
    };
    const observer = new ResizeObserver(measure);
    observer.observe(host);
    destroyed.onDestroy(() => observer.disconnect());
    measure();
  });
  return width.asReadonly();
}

/** Where an arrow key moves to in a row of `count`, or null when it is not one of ours. */
export function stepTo(key: string, at: number | null, count: number): number | null {
  const from = at ?? count;
  switch (key) {
    case 'ArrowLeft':
      return Math.max(0, from - 1);
    case 'ArrowRight':
      return Math.min(count - 1, at === null ? 0 : from + 1);
    case 'Home':
      return 0;
    case 'End':
      return count - 1;
    default:
      return null;
  }
}

/** A bar from the zero line: square there, rounded at the end that says how much. */
export function columnPath(x: number, width: number, zero: number, y: number): string {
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
