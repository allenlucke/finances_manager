import { Benefit, BenefitKind, CostPer } from '../../core/models';
import { money, shortDate } from '../../core/money';

/** In the order they are shown, which is the server's too. */
export const KINDS: { kind: BenefitKind; label: string }[] = [
  { kind: 'medical', label: 'Medical' },
  { kind: 'dental', label: 'Dental' },
  { kind: 'vision', label: 'Vision' },
  { kind: 'hsa', label: 'Health savings account' },
  { kind: 'fsa', label: 'Flexible spending account' },
  { kind: 'life', label: 'Life insurance' },
  { kind: 'disability', label: 'Disability insurance' },
  { kind: 'retirement', label: 'Retirement' },
  { kind: 'equity', label: 'Stock and options' },
  { kind: 'pay', label: 'Pay and bonuses' },
  { kind: 'other', label: 'Other' },
];

export const COST_PER: { per: CostPer; label: string }[] = [
  { per: 'paycheck', label: 'a paycheck' },
  { per: 'month', label: 'a month' },
  { per: 'year', label: 'a year' },
];

export function kindLabel(kind: BenefitKind): string {
  return KINDS.find((k) => k.kind === kind)?.label ?? kind;
}

/** "$100.10 a paycheck, $2,402.40 a year". The yearly figure is the server's. */
export function costWords(b: Benefit): string {
  if (b.costAmount === null) return 'No cost on record';
  const per = COST_PER.find((c) => c.per === b.costPer)?.label ?? '';
  const cost = `${money(b.costAmount)} ${per}`;
  return b.costPer === 'year' ? cost : `${cost}, ${money(b.yearlyCost)} a year`;
}

export function whenWords(b: Benefit): string {
  const until = b.endsOn ? ` to ${shortDate(b.endsOn)}` : '';
  if (b.status === 'ended') return `Ended. ${shortDate(b.startsOn)}${until}`;
  if (b.status === 'upcoming') return `Starts ${shortDate(b.startsOn)}${until && `, runs${until}`}`;
  return b.endsOn
    ? `In effect ${shortDate(b.startsOn)}${until}`
    : `In effect since ${shortDate(b.startsOn)}`;
}

/** The server's own sentence for refusing, or one of ours when it gave none. */
export function refusal(error: unknown, otherwise: string): string {
  return (error as { error?: { detail?: string | null } | null })?.error?.detail || otherwise;
}
