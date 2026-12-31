/** Formatting helpers. Deliberately no arithmetic but `sumMoney`. See the note in models.ts. */

const CURRENCY = new Intl.NumberFormat('en-US', {
  style: 'currency',
  currency: 'USD',
  minimumFractionDigits: 2,
  maximumFractionDigits: 2,
});

/**
 * `-$696.31`. The sign is always shown, so colour is never the only cue.
 *
 * <p>Negative zero is zero. `Intl` formats `-0` as `-$0.00`, and `money(-row.netAmount)` on an
 * income row that netted to nothing printed exactly the string the QA brief tells a tester to hunt
 * for. `-0 === 0` is true, which is what the comparison relies on.
 */
export function money(value: number | null | undefined): string {
  if (value === null || value === undefined) {
    return '—';
  }
  return CURRENCY.format(value === 0 ? 0 : value);
}

/**
 * The one sum this app does in the browser: amounts already on the screen, added in whole
 * ten-thousandths of a dollar, the places the server keeps, so no cent is lost on the way.
 */
export function sumMoney(amounts: number[]): number {
  return amounts.reduce((sum, amount) => sum + Math.round(amount * 10000), 0) / 10000;
}

/** Commas are thousands separators or nothing: "84,31" is not 8,431, and "1,2" is not 12. */
const TYPED = /^(\d+|[1-9]\d{0,2}(,\d{3})+)(\.(\d+))?$/;

/**
 * An amount as a person types it, "1,200.50", as the server takes it, "1200.50"; null when it is not
 * one. Text all the way: nothing is rounded here, and more decimals than `places` is refused.
 */
export function typedAmount(text: string, places = 2): string | null {
  const match = TYPED.exec(text.trim());
  return match && (match[4]?.length ?? 0) <= places ? text.trim().replaceAll(',', '') : null;
}

/** What a figure in a column wears: see `toneClass`. */
export function amountClass(value: number | null | undefined): string {
  return `amount ${toneClass(value)}`.trim();
}

/**
 * The colour alone, for a figure that is not in a column. Money in, or held, is green. Money out, a debt
 * or a fall in price has its minus sign and no colour: red is for something that failed, and none of
 * those is a failure. Nothing at all is no colour either.
 */
export function toneClass(value: number | null | undefined): string {
  return value && value > 0 ? 'amount--positive' : '';
}

/**
 * "August 2026" from an ISO date, or an empty string if it is not one.
 *
 * <p>The empty return is the point. `toLocaleDateString` on an unparseable date does not throw and
 * does not return nothing — it returns the literal text "Invalid Date", which is a truthy string, so
 * it sails through a `?? ''` upstream and a `|| 'fallback'` downstream and lands in front of the
 * user. That is exactly how it reached the dashboard: an account with no transactions yet rendered
 * "Invalid Date" as the first thing a new user saw.
 */
export function monthLabel(iso: string): string {
  const [year, month] = (iso ?? '').split('-').map(Number);
  if (!Number.isFinite(year) || !Number.isFinite(month) || month < 1 || month > 12) {
    return '';
  }
  return new Date(year, month - 1, 1).toLocaleDateString('en-US', {
    month: 'long',
    year: 'numeric',
  });
}

/**
 * ISO yyyy-mm-dd for a Date, in local time — these are calendar dates, not instants.
 *
 * <p>Returns null for anything that is not a real date. A datepicker writes `null` into its
 * control when the text is cleared and an `Invalid Date` when it is mistyped; the previous
 * version threw on the first (inside a `valueChanges` subscription, which tore the subscription
 * down for good and left a spinner running forever) and produced `NaN-NaN-NaN` on the second.
 */
export function isoDate(date: Date | null | undefined): string | null {
  if (!(date instanceof Date) || !Number.isFinite(date.getTime())) {
    return null;
  }
  const year = date.getFullYear();
  const month = `${date.getMonth() + 1}`.padStart(2, '0');
  const day = `${date.getDate()}`.padStart(2, '0');
  return `${year}-${month}-${day}`;
}

/**
 * The two clock reads take an optional `now`, so a component can hold the moment it loaded in a
 * signal and re-evaluate on refresh — a `computed` over a bare `new Date()` evaluates once and a
 * dashboard left open across a month boundary kept showing the old month.
 */
export function firstOfThisMonth(now: Date = new Date()): string {
  return isoDate(new Date(now.getFullYear(), now.getMonth(), 1))!;
}

/** The 1st of the month after this one. */
export function firstOfNextMonth(now: Date = new Date()): string {
  return isoDate(new Date(now.getFullYear(), now.getMonth() + 1, 1))!;
}

export function today(now: Date = new Date()): string {
  return isoDate(now)!;
}

/**
 * The one way this app writes a date: "Dec 23, 2026". A date on its own is a calendar day and is
 * never moved by a time zone; a timestamp is the day it was here. Missing is a dash, and anything
 * that is not a date comes back as it was rather than as "Invalid Date".
 *
 * <p>Always US English, not the browser's language: the server writes the same form in its own
 * sentences (`Dates.java`), and a digest line and the screen it links to must agree.
 */
export function shortDate(iso: string | null | undefined, timeZone?: string): string {
  return written(iso, { year: 'numeric', month: 'short', day: 'numeric', timeZone });
}

/** "Dec 23, 2026, 6:19 PM", on this browser's clock. */
export function shortMoment(iso: string | null | undefined): string {
  return written(iso, {
    year: 'numeric',
    month: 'short',
    day: 'numeric',
    hour: 'numeric',
    minute: '2-digit',
  });
}

/** "6:19 PM", on this browser's clock, for a moment whose day is said beside it. */
export function timeOfDay(iso: string): string {
  return written(iso, { hour: 'numeric', minute: '2-digit' });
}

/**
 * When a price bar was. A daily bar is a trading day, stamped at midnight in New York, so read on
 * a clock further west it is the evening before: it is given as New York's date and no time.
 */
export function barTime(iso: string | null | undefined, timeframe: string): string {
  return timeframe === '1Day' ? shortDate(iso, 'America/New_York') : shortMoment(iso);
}

/** The day in New York that a price or a figure off one belongs to, as "2026-09-25". */
export function marketDay(iso: string): string {
  return new Date(iso).toLocaleDateString('en-CA', { timeZone: 'America/New_York' });
}

function written(iso: string | null | undefined, how: Intl.DateTimeFormatOptions): string {
  if (!iso) {
    return '—';
  }
  const dateOnly = /^\d{4}-\d{2}-\d{2}$/.test(iso);
  const parsed = new Date(dateOnly ? `${iso}T00:00:00` : iso);
  if (Number.isNaN(parsed.getTime())) {
    return iso;
  }
  // Some engines put a narrow no-break space before AM and PM, which neither a search nor a test
  // for "6:19 PM" finds.
  return parsed
    .toLocaleString('en-US', dateOnly ? { ...how, timeZone: undefined } : how)
    .replace(/\u202f/g, ' ');
}

/** "5 minutes" from the server's "PT5M", or the text as it came when it is not a duration. */
export function duration(iso: string): string {
  const match = /^PT(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?$/.exec(iso ?? '');
  if (!match) {
    return iso;
  }
  const units = ['hour', 'minute', 'second'];
  const parts = units
    .map((unit, i) => ({ unit, n: Number(match[i + 1] ?? 0) }))
    .filter((part) => part.n > 0)
    .map((part) => `${part.n} ${part.unit}${part.n === 1 ? '' : 's'}`);
  return parts.join(' ') || iso;
}
