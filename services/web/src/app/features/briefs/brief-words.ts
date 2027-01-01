import { BriefEntry, SymbolName } from '../../core/models';
import { shortMoment } from '../../core/money';

const NTH = ['First', 'Second', 'Third'];

/** "12:00 PM" of "12:00:00", as the server words it in a brief's title. */
export function clockTime(at: string): string {
  const [hour, minute] = at.split(':');
  const h = Number(hour);
  return `${h % 12 || 12}:${minute} ${h < 12 ? 'AM' : 'PM'}`;
}

export function kindOf(entry: BriefEntry): string {
  if (entry.kind === 'alert') return 'Price alert';
  if (entry.kind === 'move') return 'Unusual move';
  if (entry.manual) return 'Brief sent by hand';
  // From before there were three a day.
  return entry.slot ? `${NTH[entry.slot - 1]} brief` : 'Daily digest';
}

/** Whether a channel took it, in words. With none set up it is kept here, and nothing went wrong. */
export function whatBecame(entry: BriefEntry): string {
  switch (entry.outcome) {
    case 'sent':
      if (entry.deliveryError) return `Sent, but not by every channel: ${entry.deliveryError}`;
      return entry.deliveredTo ? `Sent to ${entry.deliveredTo}.` : 'Sent.';
    case 'kept_here':
      return 'Kept here. No channel is set up.';
    case 'held':
      return entry.briefedAt
        ? `Past the day's limit for alerts, so it was not sent on its own. It is in the brief of ${shortMoment(entry.briefedAt)}.`
        : "Past the day's limit for alerts, so it was not sent on its own. The next brief has it.";
    case 'nothing_new':
      return 'Kept here and not sent, because nothing in it was new.';
    default:
      return `Not sent: ${entry.deliveryError ?? 'the reason was not kept.'}`;
  }
}

/** Something was tried and did not work, on one channel or on all of them. */
export function wentWrong(entry: BriefEntry): boolean {
  return entry.outcome === 'failed' || entry.deliveryError !== null;
}

/** Its first lines, run together, for where there is no room for all of it. */
export function firstLines(body: string): string {
  return body.split('\n').slice(0, 3).join(' ');
}

/** "XYZ is Example Bond ETF · ABC is Example Corp", under a text that has only the tickers. */
export function called(names: SymbolName[]): string {
  return names.map((n) => `${n.symbol} is ${n.name}`).join(' · ');
}
