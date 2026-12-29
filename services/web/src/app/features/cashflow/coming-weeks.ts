import { CashflowReport, ExpectedCharge } from '../../core/models';
import { money, shortDate, sumMoney, today } from '../../core/money';
import { addDays } from '../../shared/chart-scale';

/** Seven days from today, then the seven after them, to the end of what was asked for. */
export interface ComingWeek {
  from: string;
  to: string;
  name: string;
  tick: string;
  /** Fewer than seven days: where the stretch ends. */
  days: number;
  in: number;
  out: number;
  /** What is expected in it, a line each, for whoever points at it. */
  lines: string[];
}

/** The rows the server expects, put in weeks. Nothing is worked out here but their sum. */
export function comingWeeks(report: CashflowReport, now = today()): ComingWeek[] {
  if (!report.upcoming.length) return [];
  // The first day is the server's, or a browser in another time zone would lose what is due today.
  const first = report.forecast[0]?.date ?? [now, report.upcoming[0].date].sort()[0];
  const last = [addDays(first, report.days), report.upcoming.at(-1)!.date].sort()[1];
  const weeks: ComingWeek[] = [];
  for (let from = first; from <= last; from = addDays(from, 7)) {
    const to = [addDays(from, 6), last].sort()[0];
    const rows = report.upcoming.filter((u) => u.date >= from && u.date <= to);
    const total = (direction: string) =>
      sumMoney(rows.filter((u) => u.direction === direction).map((u) => u.amount));
    weeks.push({
      from,
      to,
      name: span(from, to),
      tick: shortDate(from).split(',')[0],
      days: (Date.parse(to) - Date.parse(from)) / 86_400_000 + 1,
      in: total('credit'),
      out: total('debit'),
      lines: rows.map(line),
    });
  }
  return weeks;
}

function line(u: ExpectedCharge): string {
  return `${u.label} ${money(u.direction === 'debit' ? -u.amount : u.amount)}`;
}

/** "Jan 4 to Jan 10, 2027": the year once, unless there are two of them. */
function span(from: string, to: string): string {
  if (from === to) return shortDate(from);
  const start =
    from.slice(0, 4) === to.slice(0, 4) ? shortDate(from).split(',')[0] : shortDate(from);
  return `${start} to ${shortDate(to)}`;
}
