import { Component, computed, input, signal } from '@angular/core';
import { MatButtonToggleModule } from '@angular/material/button-toggle';
import { money, shortDate, sumMoney } from '../../core/money';
import { JoinedAccount, WorkedHistory, WorkedLine } from '../../core/models';
import { counted } from '../../core/words';
import { addDays, daysBetween, roughMoney } from '../../shared/chart-scale';
import { TimeChartComponent, TimeMarker } from '../../shared/time-chart';

/** One of the two smaller lines: a chart of its own, on the time axis they all share. */
interface Panel {
  key: string;
  name: string;
  line: WorkedLine;
  /** Said under this one only. */
  notes: string[];
}

/** The most accounts named one by one in a tooltip, and listed without being asked for. */
const NAMED = 4;

const signed = (amount: number) => `${amount < 0 ? '' : '+'}${money(amount)}`;

/** The accounts in one entry, by name. */
function namesIn(j: JoinedAccount): string[] {
  return j.together.length ? j.together.map((a) => a.name) : [j.name];
}

/** "+$5.00", and "+$5.00 net" for something owned with the debts secured by it. */
const brought = (j: JoinedAccount, figure: (amount: number) => string) =>
  `${figure(j.amount)}${j.together.length ? ' net' : ''}`;

/** "Checking is counted from this day, +$5.00". Never a gain: its records begin there. */
const countedFrom = (j: JoinedAccount) =>
  `${j.name} ${j.together.length ? 'are' : 'is'} counted from this day, ${brought(j, signed)}`;

/** What each of them brought, for more than one: " (Brokerage +$9.00, Margin loan -$4.00)". */
function parts(j: JoinedAccount): string {
  return j.together.length
    ? ` (${j.together.map((a) => `${a.name} ${signed(a.amount)}`).join(', ')})`
    : '';
}

/**
 * Net worth on past days, worked out by the server from the ledger, with the sentences that say
 * from when and why.
 *
 * <p>The main line is what is known: every account from its own first day. Before the day the last
 * of them starts it is drawn lighter and dashed, says who is missing, and marks each day one is
 * first counted with its name and what it brought, because a jump that is an account arriving is
 * not money made. A debt tied to what it is secured by arrives with it, as one mark with their net.
 *
 * <p>Property and the debts tied to it are not in the line. The server's sentence under it says how
 * much they come to, so the line's last figure is never taken for net worth.
 *
 * <p>The bank accounts and the investments have a chart each and are not lines in the first:
 * investments can be many times what is in the bank, and on one scale the bank line would lie flat
 * along the bottom. All of them share the time axis, so a line that starts later is seen to.
 */
@Component({
  selector: 'app-net-worth-history',
  imports: [MatButtonToggleModule, TimeChartComponent],
  templateUrl: './net-worth-history.html',
  styleUrl: './net-worth-history.scss',
})
export class NetWorthHistoryComponent {
  readonly history = input.required<WorkedHistory>();

  protected readonly money = money;
  protected readonly shortDate = shortDate;
  /** How many days back to show, or null for all of it. */
  protected readonly range = signal<number | null>(null);

  /** First and last day over every line; null when none has a point. */
  private readonly whole = computed(() => {
    const { banks, netWorth, known, investments } = this.history();
    const days = [banks, netWorth, known, investments]
      .flatMap((line) => line?.points ?? [])
      .map((p) => p.asOf)
      .sort();
    return days.length === 0 ? null : { from: days[0], to: days[days.length - 1] };
  });
  /** Only the stretches shorter than what there is: a button that changes nothing is a riddle. */
  protected readonly ranges = computed(() => {
    const whole = this.whole();
    const long = whole ? daysBetween(whole.from, whole.to) : 0;
    const shorter = [
      { days: 91, name: '3 months' },
      { days: 365, name: '1 year' },
    ].filter((r) => r.days < long);
    return shorter.length ? [...shorter, { days: null, name: 'All' }] : [];
  });
  protected readonly axis = computed(() => {
    const whole = this.whole();
    const range = this.range();
    if (!whole || range === null) return whole;
    const from = addDays(whole.to, -range);
    return { from: from > whole.from ? from : whole.from, to: whole.to };
  });

  protected readonly known = computed(() => this.within(this.history().known));
  /** The day every account that belongs in the line is in. Before it the line is something less. */
  protected readonly completeFrom = computed(() => {
    const { points, joined, leavesOut, neverIn } = this.history().known;
    // An account that is never in it leaves the whole line something less, up to today.
    if (neverIn.length && points.length) return addDays(points[points.length - 1].asOf, 1);
    return leavesOut === null ? null : (joined.at(-1)?.asOf ?? null);
  });
  /** What the line's figure is called, which is not net worth when something is kept apart. */
  protected readonly knownName = computed(() =>
    this.history().known.apart ? 'Net worth without property' : 'Net worth, as far as known',
  );
  protected readonly everComplete = computed(() => this.history().known.neverIn.length === 0);
  protected readonly showsLighter = computed(() => {
    const from = this.completeFrom();
    return from !== null && this.known().some((p) => p.asOf < from);
  });
  /** Those that came in after the line began; the rest are what it began with. */
  protected readonly joiners = computed(() => {
    const { joined, startsOn } = this.history().known;
    return joined.filter((j) => startsOn !== null && j.asOf > startsOn);
  });
  protected readonly startedWith = computed(() =>
    this.history().known.joined.filter((j) => j.asOf === this.history().known.startsOn),
  );
  protected readonly joinedLine = (j: JoinedAccount) => countedFrom(j) + parts(j);
  protected readonly startedLine = (j: JoinedAccount) =>
    `${j.name} at ${brought(j, money)}${parts(j)}`;
  protected readonly fewJoiners = computed(() => this.joiners().length <= NAMED);

  /** One mark a day, however many are counted from it. */
  protected readonly markers = computed<TimeMarker[]>(() => {
    const days = new Map<string, JoinedAccount[]>();
    for (const j of this.joiners()) days.set(j.asOf, [...(days.get(j.asOf) ?? []), j]);
    return [...days].map(([asOf, joined]) => {
      const amount = sumMoney(joined.map((j) => j.amount));
      const accounts = joined.flatMap(namesIn).length;
      const [who, figure] =
        joined.length === 1
          ? [joined[0].name, brought(joined[0], roughMoney)]
          : [
              accounts === 2 ? `${joined[0].name} and ${joined[1].name}` : `${accounts} accounts`,
              roughMoney(amount),
            ];
      return {
        asOf,
        label: `${who} counted from here, ${figure}`,
        short: `${who} from here, ${figure}`,
        weight: Math.abs(amount),
      };
    });
  });

  /** What is in the figure of a day, and who is first counted on it. */
  protected readonly included = computed(() => {
    const { joined, neverIn, apart } = this.history().known;
    const inLine = apart ? ' in this line' : '';
    const total = joined.flatMap(namesIn).length + neverIn.length;
    const joiners = this.joiners();
    return (asOf: string): string[] => {
      const known = joined.filter((j) => j.asOf <= asOf).flatMap(namesIn);
      const names = new Intl.ListFormat('en-US').format(known);
      const included =
        known.length === total
          ? `Includes ${total === 1 ? 'the one account' : `all ${total} accounts`}${inLine}`
          : known.length <= NAMED
            ? `Includes only ${names}`
            : `Includes ${known.length} of ${counted(total, 'account')}${inLine}`;
      return [included, ...joiners.filter((j) => j.asOf === asOf).map(countedFrom)];
    };
  });

  protected readonly panels = computed<Panel[]>(() => {
    const { banks, investments, investmentNotes, fillingIn } = this.history();
    return [
      { key: 'banks', name: 'Bank accounts and cards over time', line: banks, notes: [] },
      ...(investments
        ? [
            {
              key: 'investments',
              name: 'Investments over time',
              line: investments,
              notes: [...(fillingIn ? [fillingIn] : []), ...investmentNotes],
            },
          ]
        : []),
    ];
  });

  /** The drawn figures, newest first. A day one line does not reach is a dash there, not a zero. */
  protected readonly rows = computed(() => {
    const { banks, netWorth, known, investments } = this.history();
    const [inBanks, inAll, isKnown, invested] = [banks, netWorth, known, investments].map(
      (line) => new Map((line?.points ?? []).map((p) => [p.asOf, p.amount])),
    );
    return [...new Set([...isKnown.keys(), ...inBanks.keys(), ...inAll.keys(), ...invested.keys()])]
      .sort((a, b) => b.localeCompare(a))
      .map((asOf) => ({
        asOf,
        known: isKnown.get(asOf) ?? null,
        banks: inBanks.get(asOf) ?? null,
        netWorth: inAll.get(asOf) ?? null,
        investments: invested.get(asOf) ?? null,
      }));
  });

  protected within(line: WorkedLine): WorkedLine['points'] {
    const axis = this.axis();
    return axis ? line.points.filter((p) => p.asOf >= axis.from) : [];
  }
}
