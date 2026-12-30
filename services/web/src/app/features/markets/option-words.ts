import { OptionEstimate } from '../../core/models';
import { money, shortMoment } from '../../core/money';

/** "Estimated: bid $3.00, ask $3.20, Dec 30, 2026, 9:00 AM." One side can be missing. */
export function estimateWords(estimate: OptionEstimate): string {
  if (estimate.failure !== null) {
    return `No estimated bid and ask. ${estimate.failure}`;
  }
  const bid = estimate.bid === null ? 'no bid' : `bid ${money(estimate.bid)}`;
  const ask = estimate.ask === null ? 'no ask' : `ask ${money(estimate.ask)}`;
  return `Estimated: ${bid}, ${ask}, for one share, ${shortMoment(estimate.asOf)}.`;
}
