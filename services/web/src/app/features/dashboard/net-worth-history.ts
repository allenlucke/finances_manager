import { Component, computed, input } from '@angular/core';
import { money, shortDate } from '../../core/money';
import { WorkedHistory, WorkedLine } from '../../core/models';

/** One line as it is drawn: a panel of its own, on the time axis both share. */
interface Panel {
  key: string;
  name: string;
  line: WorkedLine;
  /** Null when nothing in the line is on record, and then the sentence stands alone. */
  points: string | null;
  high: number;
  low: number;
  flat: boolean;
  /** One strip a point, so hovering anywhere over the drawing names the nearest day. */
  strips: { x: number; width: number; title: string }[];
}

/** Whole days from one ISO date to another. UTC, so a clock change is never a day short. */
function daysBetween(from: string, to: string): number {
  return Math.round((Date.parse(to) - Date.parse(from)) / 86_400_000);
}

/**
 * Net worth, and the bank accounts and cards, on past days: worked out by the server from the
 * ledger, with the sentences that say from when and why.
 *
 * <p>Two panels and not two lines in one: investments can be many times what is in the bank, and
 * on one scale the bank line would lie flat along the bottom. They share the time axis, so a line
 * that starts later is seen to start later, and each has its own high and low in words.
 */
@Component({
  selector: 'app-net-worth-history',
  templateUrl: './net-worth-history.html',
  styleUrl: './net-worth-history.scss',
})
export class NetWorthHistoryComponent {
  readonly history = input.required<WorkedHistory>();

  protected readonly money = money;
  protected readonly shortDate = shortDate;

  /** First and last day of the axis, over both lines; null when neither has a point. */
  protected readonly axis = computed(() => {
    const { banks, netWorth } = this.history();
    const days = [...banks.points, ...netWorth.points].map((p) => p.asOf).sort();
    return days.length === 0 ? null : { from: days[0], to: days[days.length - 1] };
  });

  protected readonly panels = computed<Panel[]>(() => {
    const axis = this.axis();
    if (!axis) return [];
    const { banks, netWorth } = this.history();
    return [
      panel('net-worth', 'Net worth over time', netWorth, axis),
      panel('banks', 'Bank accounts and cards over time', banks, axis),
    ];
  });

  /** The drawn figures, newest first. A day one line does not reach is a dash there, not a zero. */
  protected readonly rows = computed(() => {
    const { banks, netWorth } = this.history();
    const rows = new Map<string, { asOf: string; banks: number | null; netWorth: number | null }>();
    for (const p of banks.points) {
      rows.set(p.asOf, { asOf: p.asOf, banks: p.amount, netWorth: null });
    }
    for (const p of netWorth.points) {
      rows.set(p.asOf, {
        asOf: p.asOf,
        banks: rows.get(p.asOf)?.banks ?? null,
        netWorth: p.amount,
      });
    }
    return [...rows.values()].sort((a, b) => b.asOf.localeCompare(a.asOf));
  });
}

function panel(
  key: string,
  name: string,
  line: WorkedLine,
  axis: { from: string; to: string },
): Panel {
  const values = line.points.map((p) => p.amount);
  const low = Math.min(...values);
  const high = Math.max(...values);
  const flat = high === low;
  // Placed by date, not by position: a month between two points is wider than a day.
  const days = daysBetween(axis.from, axis.to);
  const xs = line.points.map((p) =>
    days === 0 ? 100 : (daysBetween(axis.from, p.asOf) / days) * 100,
  );
  const at = line.points.map((p, i) => {
    const y = flat ? 20 : 38 - ((p.amount - low) / (high - low)) * 36;
    return `${xs[i].toFixed(2)},${y.toFixed(2)}`;
  });
  return {
    key,
    name,
    line,
    // A single day is drawn as a dot: a line of no length with round ends.
    points: at.length === 0 ? null : (at.length === 1 ? [at[0], at[0]] : at).join(' '),
    high,
    low,
    flat,
    strips: line.points.map((p, i) => {
      const left = i === 0 ? Math.max(0, xs[0] - 1) : (xs[i - 1] + xs[i]) / 2;
      const right = i === xs.length - 1 ? 100 : (xs[i] + xs[i + 1]) / 2;
      return {
        x: left,
        width: Math.max(0, right - left),
        title: `${shortDate(p.asOf)}: ${money(p.amount)}`,
      };
    }),
  };
}
