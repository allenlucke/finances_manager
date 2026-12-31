import { Component, computed, input } from '@angular/core';
import { StrategyInfo } from '../../core/models';

/** A word on these screens and what it means here, in a sentence or two. */
export interface Word {
  term: string;
  means: string;
}

/** What each rule does, without the words a trader would use for it. */
const RULES: Record<string, string> = {
  buy_and_hold:
    'Buys once at the start and never sells. It is what every other rule has to do better than.',
  sma_cross:
    'Holds while the average price of the last few days is above the average of a longer stretch, and sells when it falls below.',
  rsi_reversion:
    'Buys when a price that fell hard begins to recover, and sells once it has risen a lot or a set number of bars has passed.',
  opening_range_breakout:
    'Buys when the price rises above the highest it reached in the first minutes of the day, and is out again before the close.',
  close_overnight_agree:
    'Buys at the open after a stock rose into the close and rose again after hours, and sells at 9:45 am.',
  ibs_dip:
    "Buys at 3:45 pm when the price is near the bottom of its day's range, and sells at 3:45 pm on the next trading day.",
  dip_in_uptrend:
    'The same trade as Buy the dip, but only when the price is above its average of the last 200 days.',
  rsi2_reversion:
    'Buys a stock that is above its 200-day average after it falls hard for a day or two, and sells once it closes above its 5-day average.',
  overnight_hold:
    'Buys at every close and sells at the next open, so it is never in during the day.',
  turn_of_month:
    "Holds from the close of a month's last trading day to the close of the third trading day of the next, and is in cash the rest of the time.",
  trend_200:
    "Looks once at each month's end. Holds for the next month if the price is above its 200-day average, and is in cash if not.",
  momentum_rotation:
    'Each month, holds the few symbols of a list that rose most over the past year, leaving out the latest month.',
  volatility_managed:
    'Each month, holds less of SPY the more it swung over the last month, with the rest in a fund of Treasury bills, and never more than all of it in SPY. It is for a smaller drop and a smoother ride, not for a higher return. Published by Moreira and Muir in 2017.',
  trend_allocation:
    'Keeps a fifth of the money for each of five funds: US shares, shares abroad, Treasuries, real estate and commodities. Each month it holds the ones above their average of the last 10 months, and puts the rest in a fund of Treasury bills. Published by Faber in 2007.',
};

/** What a rule does. One this file has not met is described in the list of rules' own words. */
export function ruleInWords(kind: string, info?: StrategyInfo): string {
  return RULES[kind] ?? info?.description ?? '';
}

/** What a test that beat holding is worth: something to look into, never a win. */
export function leadWords(beat: number): string {
  return `${beat === 1 ? 'It' : 'Each'} is a lead worth testing further, not a result.`;
}

/** The sentence tests carried before June 4, 2026's rule was written in, and still carry if kept. */
const OLD_DAY_RULE = 'limited to three day trades per five business days';

/** The sentence tests carried for a few days in December 2026, before Alpaca's own pages were read. */
const ASK_ANY_BROKER = 'so ask the broker';

/** A test's warning as it was kept, and what has changed since where something has. */
export function asKept(warning: string): string {
  if (warning.includes(OLD_DAY_RULE)) {
    return `${warning} That is the old rule: FINRA replaced it on June 4, 2026. Alpaca has been on the new one since that day. Another broker may stay on the old one until October 20, 2027, so ask it.`;
  }
  return warning.includes(ASK_ANY_BROKER)
    ? `${warning} Alpaca has been on the new rule since June 4, 2026.`
    : warning;
}

/** Whether a warning is about buying and selling within one day, in either rule's words. */
export function aboutOneDay(warning: string): boolean {
  return warning.includes(OLD_DAY_RULE) || warning.includes('intraday margin');
}

export const WORDS = {
  tested: {
    term: 'Tested on',
    means:
      'The symbol, or how many symbols, the rule was tried on. Each symbol counts once, by its newest test.',
  },
  beat: {
    term: 'Did it beat holding?',
    means:
      'On how many of its symbols the rule returned more than buying the symbol at the start and keeping it, over the whole period and after the same costs. A portfolio is compared with its whole list held equally, or with SPY alone when SPY is what it holds more or less of.',
  },
  rule: {
    term: 'Rule returned',
    means:
      'What the rule made or lost over the whole period, after slippage and commission. For several symbols it is the middle one.',
  },
  holding: {
    term: 'Holding returned',
    means:
      'What buying at the start and keeping it made over the same days, after the same costs. For several symbols it is the middle one.',
  },
  inSample: {
    term: 'In sample',
    means: 'The first part of the period, the one a rule may have been chosen or adjusted to fit.',
  },
  outOfSample: {
    term: 'Out of sample, or held out',
    means:
      'The last part of the period, scored apart. A rule that did well in the first part and not here probably fitted the past and nothing more.',
  },
  fill: {
    term: 'Next-bar fill',
    means:
      'A bar is one stretch of prices, such as a day. A backtest decides once a bar has ended and trades at the opening price of the next one, because the price it decided on is gone by then. A study says its own times to buy and sell.',
  },
  slippage: {
    term: 'Slippage',
    means:
      'How much worse than the quoted price a real order does, taken off every buy and every sale. 100 bps is 1%.',
  },
  commission: {
    term: 'Commission',
    means: 'What the broker charges for each order, in dollars, bought or sold.',
  },
  drawdown: {
    term: 'Largest drop',
    means:
      'Also called drawdown: the furthest the account fell from a high before it reached a new one. It is what would have had to be sat through.',
  },
  sharpe: {
    term: 'Sharpe',
    means:
      'The return for each unit of ups and downs, over a year. Higher is steadier. It says little when there are few trades.',
  },
  move: { term: 'Move', means: 'What the average trade gained or lost, before costs.' },
  cost: { term: 'Cost', means: 'What slippage and commission took from the average trade.' },
  afterCosts: { term: 'After costs', means: 'The average trade once its costs are taken off.' },
  dayTrader: {
    term: 'Trading within one day',
    means:
      "In a margin account the broker works out whether the day's trading left an intraday margin deficit. It has to be covered as promptly as possible, and a practice of covering late, with one still open after the fifth business day, brings a 90-day restriction on opening or adding to short positions or debit balances. A deficit up to the lesser of $1,000 or 5% of equity does not count toward a practice. FINRA put this in place of the pattern day trader rule on June 4, 2026. Alpaca has been on the new rule since that day: it refuses an order that would leave a deficit, and gives four times intraday buying power from $2,000 of equity. Another broker may still be on the old rule, with its $25,000 minimum, until October 20, 2027, so ask it. A cash account was never under that rule: there, trades wait for settlement.",
  },
  excess: {
    term: 'Excess',
    means:
      'What the share did less what SPY did over the same sessions. For an event that said the share would fall, the sign is turned round, so a plus means it did what the event said. The mean is their average and the median is the middle one, which one large move cannot pull. In a study of the market itself it is what SPY did after the events less what SPY did on average over every stretch as long, in the same dates.',
  },
  dayZero: {
    term: 'Day 0',
    means:
      'The first session whose close came after the event was public. An event after the close, or on a day the market was shut, belongs to the next session. One with no time of day is taken as after the close.',
  },
  session: { term: 'Session', means: 'A day the market was open. Five are about a week.' },
  tStatistic: {
    term: 't statistic',
    means:
      'How large the mean excess is beside how much the events differ from one another, and how many there are. Under 2 in size, an average like this could easily be chance. At 2 or more it is unlikely to be chance alone. It takes the events as separate cases, and events on the same days or the same symbols are not. It does not say how likely the idea is to be right.',
  },
  soFar: {
    term: 'So far',
    means:
      'From the starting price to the newest closing price kept, with SPY over the same days. The idea is not over, so it is not a result and is in no count.',
  },
  beatIndex: {
    term: 'Beat the index',
    means:
      'The share did better than SPY over the same days. For an idea that said the share would fall, it did worse than SPY. An idea can be right and not beat it. One about SPY itself cannot.',
  },
  wasRight: {
    term: 'Right',
    means:
      'At the horizon the share had moved the way the idea said, by any amount. No move at all is not right.',
  },
  scoreable: {
    term: 'Scoreable',
    means:
      'It names a share or a fund, says up or down, and says by when. Without all three it is kept and never scored, because it could never be wrong.',
  },
} satisfies Record<string, Word>;

/**
 * What the words around it mean, folded away. The tooltips on the headings say the same, and a
 * phone has no pointer to rest on one.
 */
@Component({
  selector: 'app-words',
  template: `
    <details>
      <summary>{{ label() }}</summary>
      <dl>
        @for (word of words(); track word.term) {
          <div>
            <dt>{{ word.term }}</dt>
            <dd>{{ word.means }}</dd>
          </div>
        }
      </dl>
    </details>
  `,
  styles: `
    summary {
      color: var(--mat-sys-primary);
    }
    dl {
      margin: 0 0 12px;
      display: grid;
      grid-template-columns: repeat(auto-fit, minmax(min(100%, 320px), 1fr));
      gap: 12px 24px;
    }
    dt {
      font-weight: 500;
    }
    dd {
      margin: 0;
      color: var(--mat-sys-on-surface-variant);
    }
  `,
})
export class WordsComponent {
  readonly label = input('What these words mean');
  readonly of = input.required<(keyof typeof WORDS)[]>();
  /** Said before the others. */
  readonly first = input<Word[]>([]);
  protected readonly words = computed<Word[]>(() => [
    ...this.first(),
    ...this.of().map((key) => WORDS[key]),
  ]);
}
