import { NgTemplateOutlet } from '@angular/common';
import { Component, computed, input, output, signal } from '@angular/core';
import { MatButtonToggleModule } from '@angular/material/button-toggle';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatSelectModule } from '@angular/material/select';
import { RouterLink } from '@angular/router';
import { money, shortDate, sumMoney } from '../../core/money';
import { HistoryGap, JoinedAccount, WorkedHistory, WorkedLine } from '../../core/models';
import { counted } from '../../core/words';
import { addDays, daysBetween, hostWidth, roughMoney } from '../../shared/chart-scale';
import { DaySeries, LinesChartComponent } from '../../shared/lines-chart';
import { QuietGapComponent } from '../findings/quiet-gap';
import { rememberChoice, rememberedChoice } from '../../shared/tab-choice';
import { TimeChartComponent, TimeMarker } from '../../shared/time-chart';
import { RANGES, Range, SHORTEST, nearestDay, rangeStart } from './net-worth-range';

/** One of the two smaller lines: a chart of its own, on the time axis they all share. */
interface Panel {
  key: string;
  name: string;
  line: WorkedLine;
  /** That its prices are still to come, which is never folded away with the notes. */
  filling: string | null;
  /** Said under this one only. */
  notes: string[];
}

/** The most accounts named one by one in a tooltip. */
const NAMED = 4;
/** The most notes read without being asked for. */
const FEW = 2;
/** The width the choices need to stand in a row. */
const ROW = 600;
const KEY = 'dashboard.net-worth-range';

const max = (a: string, b: string) => (a > b ? a : b);

const signed = (amount: number) => `${amount < 0 ? '' : '+'}${money(amount)}`;

/** The accounts in one entry, by name. */
function namesIn(j: JoinedAccount): string[] {
  return j.together.length ? j.together.map((a) => a.name) : [j.name];
}

/** "+$5.00", and "+$5.00 net" for something owned with the debts secured by it. */
const brought = (j: JoinedAccount, figure: (amount: number) => string) =>
  `${figure(j.amount)}${j.together.length ? ' net' : ''}`;

/** "Example brokerage opened, first money in May 11, 2023", or on that day, "opened with +$5.00". */
function openedWith(j: JoinedAccount, figure: (amount: number) => string): string {
  if (!j.firstMoney) return `${j.name} opened, with no money in yet`;
  return j.firstMoney.asOf === j.openedOn
    ? `${j.name} opened with ${figure(j.firstMoney.amount)}`
    : `${j.name} opened, first money in ${shortDate(j.firstMoney.asOf)}`;
}

/** "Checking is counted from this day, +$5.00". Never a gain: its records begin there. */
const countedFrom = (j: JoinedAccount) =>
  j.opened
    ? openedWith(j, signed)
    : `${j.name} ${j.together.length ? 'are' : 'is'} counted from this day, ${brought(j, signed)}`;

function byDay(
  joined: JoinedAccount[],
  day: (j: JoinedAccount) => string,
): Map<string, JoinedAccount[]> {
  const days = new Map<string, JoinedAccount[]>();
  for (const j of joined) days.set(day(j), [...(days.get(day(j)) ?? []), j]);
  return days;
}

/** The name of a mark on a day accounts are first counted, in full and in fewer words. */
function arrival(joined: JoinedAccount[]): { label: string; short: string; weight: number } {
  const amount = sumMoney(joined.map((j) => j.amount));
  const accounts = joined.flatMap(namesIn).length;
  const who =
    joined.length === 1
      ? joined[0].name
      : accounts === 2
        ? `${joined[0].name} and ${joined[1].name}`
        : `${accounts} accounts`;
  if (joined.every((j) => j.opened)) {
    return {
      label: joined.length === 1 ? openedWith(joined[0], roughMoney) : `${who} opened`,
      short: `${who} opened`,
      weight: Math.abs(sumMoney(joined.map((j) => j.firstMoney?.amount ?? 0))),
    };
  }
  const figure = joined.length === 1 ? brought(joined[0], roughMoney) : roughMoney(amount);
  const how = joined.some((j) => j.opened) ? 'opened or counted' : 'counted';
  return {
    label: `${who} ${how} from here, ${figure}`,
    short: `${who} from here, ${figure}`,
    weight: Math.abs(amount),
  };
}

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
 * much they come to, so the line's last figure is never taken for net worth, and
 * they have a chart of their own beneath it.
 *
 * <p>Days before anything owned is on record are not net worth either. The server returns them apart,
 * and they are folded away under the line in a chart that says what was owed.
 *
 * <p>The chart is what is seen first. The bank accounts and the investments have a chart each and are not lines in the first:
 * investments can be many times what is in the bank, and on one scale the bank line would lie flat
 * along the bottom. All of them share the time axis, so a line that starts later is seen to.
 */
@Component({
  selector: 'app-net-worth-history',
  imports: [
    MatButtonToggleModule,
    MatFormFieldModule,
    MatSelectModule,
    NgTemplateOutlet,
    RouterLink,
    LinesChartComponent,
    QuietGapComponent,
    TimeChartComponent,
  ],
  templateUrl: './net-worth-history.html',
  styleUrl: './net-worth-history.scss',
})
export class NetWorthHistoryComponent {
  readonly history = input.required<WorkedHistory>();
  /** Something was said here that changes the history, so it has to be asked for again. */
  readonly changed = output<void>();

  protected readonly money = money;
  protected readonly shortDate = shortDate;
  protected readonly counted = counted;
  protected readonly few = FEW;
  /** Room for the choices in a row. On a phone they are a menu. */
  private readonly width = hostWidth();
  protected readonly inARow = computed(() => this.width() >= ROW);
  protected readonly range = signal<Range>(rememberedChoice(KEY, RANGES, 'all'));

  /** First and last day over every line; null when none has a point. */
  private readonly whole = computed(() => {
    const { banks, netWorth, known, investments } = this.history();
    const apart = known.apart?.groups.flatMap((g) => g.accounts) ?? [];
    const inLines = [banks, netWorth, known, investments, ...apart].flatMap(
      (line) => line?.points ?? [],
    );
    // What was owed before the line has a chart and an axis of its own, and stretches this one only
    // when there is nothing else to draw.
    const days = (inLines.length ? inLines : (known.debtOnly?.points ?? []))
      .map((p) => p.asOf)
      .sort();
    return days.length === 0 ? null : { from: days[0], to: days[days.length - 1] };
  });
  protected readonly ranges = computed(() => {
    const whole = this.whole();
    return whole && daysBetween(whole.from, whole.to) > SHORTEST ? RANGES : [];
  });
  /** The first day the chosen range asks for, or null when it asks for everything. */
  private readonly askedFrom = computed(() => {
    const whole = this.whole();
    return whole && this.ranges().length ? rangeStart(this.range(), whole.to) : null;
  });
  protected readonly axis = computed(() => {
    const whole = this.whole();
    const asked = this.askedFrom();
    if (!whole || asked === null) return whole;
    const days = this.history().known.points.map((p) => p.asOf);
    return { from: days.length ? nearestDay(asked, days) : max(asked, whole.from), to: whole.to };
  });
  /** Said when the range goes back past the line's first day, which is then where it is drawn from. */
  protected readonly reachesPast = computed(() => {
    const asked = this.askedFrom();
    const first = this.history().known.points[0]?.asOf;
    if (asked === null || first === undefined || first <= asked) return null;
    return `That goes back to ${shortDate(asked)}, and the line begins on ${shortDate(first)}. It is drawn from there.`;
  });

  protected readonly known = computed(() => this.within(this.history().known));
  /** The day every account that belongs in the line is in. Before it the line is something less. */
  protected readonly completeFrom = computed(() => {
    const { points, joined, leavesOut, neverIn } = this.history().known;
    // An account that is never in it leaves the whole line something less, up to today.
    if (neverIn.length && points.length) return addDays(points[points.length - 1].asOf, 1);
    return leavesOut === null ? null : (joined.filter((j) => !j.opened).at(-1)?.asOf ?? null);
  });
  /** The first day one is missing, when that is after the line begins: all of them opened later. */
  protected readonly missingFrom = computed(() => {
    const { joined, startsOn, neverIn } = this.history().known;
    if (neverIn.length || startsOn === null) return null;
    const missing = joined.filter((j) => !j.opened && j.asOf > startsOn);
    const days = missing.map((j) => j.openedOn ?? startsOn).sort();
    return days.length && days[0] > startsOn ? days[0] : null;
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
    `${j.name} at ${brought(j, money)}${parts(j)}` +
    (j.opened && j.openedOn && j.openedOn < j.asOf ? ` (opened ${shortDate(j.openedOn)})` : '');
  protected readonly anyOpened = computed(() => this.history().known.joined.some((j) => j.opened));

  /** Everything that puts its first money in after the line begins, and is counted from its opening. */
  private readonly funded = computed(() => {
    const { joined, startsOn } = this.history().known;
    return joined.filter((j) => j.firstMoney && startsOn !== null && j.firstMoney.asOf > startsOn);
  });

  /** Each debt that is first counted while only debts are known, after the first of them. */
  protected readonly owedMarkers = computed<TimeMarker[]>(() => {
    const owed = this.history().known.debtOnly;
    const later = owed?.accounts.filter((j) => j.asOf > owed.from) ?? [];
    return [...byDay(later, (j) => j.asOf)].map(([asOf, joined]) => ({
      asOf,
      ...arrival(joined),
    }));
  });
  protected readonly owedDetails = computed(() => {
    const accounts = this.history().known.debtOnly?.accounts ?? [];
    return (asOf: string): string[] => [
      `Includes ${new Intl.ListFormat('en-US').format(
        accounts.filter((j) => j.asOf <= asOf).flatMap(namesIn),
      )}`,
    ];
  });

  /** One mark a day, however many are counted from it. */
  protected readonly markers = computed<TimeMarker[]>(() => {
    const days = byDay(this.joiners(), (j) => j.asOf);
    const marks = [...days].map(([asOf, joined]) => ({ asOf, ...arrival(joined) }));
    // The line moves when the money comes in, which can be long after the account opened.
    const began = new Set(this.joiners());
    for (const [asOf, funded] of byDay(this.funded(), (j) => j.firstMoney!.asOf)) {
      if (days.has(asOf)) continue;
      const amount = sumMoney(funded.map((j) => j.firstMoney!.amount));
      const into = funded.length === 1 ? funded[0].name : `${funded.length} accounts`;
      marks.push({
        asOf,
        label: `First money into ${into}, ${roughMoney(amount)}`,
        short: `First money into ${into}`,
        // Its opening says when this was; one the line began with has no mark but this.
        weight: funded.some((j) => began.has(j)) ? 0 : Math.abs(amount),
      });
    }
    return marks.sort((a, b) => a.asOf.localeCompare(b.asOf));
  });

  /** What is in the figure of a day, and who is first counted on it. */
  protected readonly included = computed(() => {
    const { joined, neverIn, apart } = this.history().known;
    const inLine = apart ? ' in this line' : '';
    const joiners = this.joiners();
    const funded = this.funded();
    return (asOf: string): string[] => {
      // One that had not opened yet is not missing from the figure.
      const there = joined.filter((j) => j.asOf <= asOf || !j.openedOn || j.openedOn <= asOf);
      const then = there.length < joined.length ? ' open then' : '';
      const total = there.flatMap(namesIn).length + neverIn.length;
      const known = there.filter((j) => j.asOf <= asOf).flatMap(namesIn);
      const names = new Intl.ListFormat('en-US').format(known);
      const included =
        known.length === total
          ? `Includes ${total === 1 ? 'the one account' : `all ${total} accounts`}${inLine}${then}`
          : known.length <= NAMED
            ? `Includes only ${names}`
            : `Includes ${known.length} of ${counted(total, 'account')}${inLine}${then}`;
      return [
        included,
        ...joiners.filter((j) => j.asOf === asOf).map(countedFrom),
        ...funded
          .filter((j) => j.firstMoney!.asOf === asOf)
          .map(
            (j) =>
              `First money into ${j.name}, ${signed(j.firstMoney!.amount)}. That is not money made.`,
          ),
      ];
    };
  });

  /** Property and the debts on it, a chart for each property. */
  protected readonly properties = computed(() =>
    (this.history().known.apart?.groups ?? []).map((group) => {
      const stepped = group.accounts.filter((a) => a.property);
      const series: DaySeries[] = [
        ...group.accounts.map((a, i) => ({
          name: a.name,
          note: `from ${shortDate(a.startsOn)}`,
          tone: a.property ? ('in' as const) : i > 1 ? ('due' as const) : ('out' as const),
          points: this.within(a),
          stepped: a.property,
          marks: a.property ? a.statedOn : [],
        })),
        ...(group.netFrom
          ? [
              {
                name: 'Net of them',
                note: `from ${shortDate(group.netFrom)}`,
                tone: 'kept' as const,
                points: this.within(group),
                stepped: false,
                marks: [],
              },
            ]
          : []),
      ];
      const owed = group.accounts.some((a) => !a.property);
      const says = [
        ...(owed ? ['What is owed is below zero.'] : []),
        ...stepped.map(
          (a) =>
            `A ring marks each day a value was stated for ${a.name}. It holds until the next one.`,
        ),
      ].join(' ');
      return { name: group.name, series, says };
    }),
  );

  protected choose(range: Range): void {
    this.range.set(range);
    rememberChoice(KEY, range);
  }

  protected gapFor(note: string): HistoryGap | null {
    return this.history().gaps.find((gap) => gap.note === note) ?? null;
  }

  protected readonly panels = computed<Panel[]>(() => {
    const { banks, investments, investmentNotes, fillingIn } = this.history();
    return [
      {
        key: 'banks',
        name: 'Bank accounts and cards over time',
        line: banks,
        filling: null,
        notes: [],
      },
      ...(investments
        ? [
            {
              key: 'investments',
              name: 'Investments over time',
              line: investments,
              filling: fillingIn,
              notes: investmentNotes,
            },
          ]
        : []),
    ];
  });

  /** "Property, bank accounts and cards, and investments, each by itself". */
  protected readonly partNames = computed(() => {
    const names = [
      ...(this.properties().length ? ['property'] : []),
      'bank accounts and cards',
      ...(this.history().investments ? ['investments'] : []),
    ];
    const listed = names.join(', ').replace(/, ([^,]*)$/, ', and $1');
    const said = listed[0].toUpperCase() + listed.slice(1);
    return names.length > 1 ? `${said}, each by itself` : `${said} by themselves`;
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

  protected within(line: Pick<WorkedLine, 'points'>): WorkedLine['points'] {
    const axis = this.axis();
    return axis ? line.points.filter((p) => p.asOf >= axis.from) : [];
  }
}
