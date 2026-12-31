import { Component, computed, effect, inject, input, output, signal } from '@angular/core';
import { FormBuilder, ReactiveFormsModule, Validators } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatSnackBar } from '@angular/material/snack-bar';
import { MatTableModule } from '@angular/material/table';
import { MatTooltipModule } from '@angular/material/tooltip';
import { ApiClient } from '../../core/api';
import { BacktestRun, StrategyInfo } from '../../core/models';
import { barTime, marketDay, money, shortDate } from '../../core/money';
import { capital, heldAgainst, heldBy } from '../../core/study-models';
import { counted } from '../../core/words';
import {
  WORDS,
  WordsComponent,
  aboutOneDay,
  asKept,
  leadWords,
  ruleInWords,
} from './strategy-words';
import { barsIn, drawdown, dropWords, pct, pctClass } from './figures';
import { ReturnBar, ReturnBarsComponent, rangeOf } from './return-bars';
import { StudyReportComponent } from './study-report';
import { TimeChartComponent, TimePoint } from '../../shared/time-chart';

type Part = { total_return_pct: string | number; benchmark_return_pct: string | number };

/** A rule can trade every day for ten years, and the list is the last thing anybody reads. */
const TRADES_FIRST = 10;

/**
 * One run, the way the service makes its claim: what to doubt first, buy and hold beside the
 * return, the held-out part beside the rest, and the trades last.
 */
@Component({
  selector: 'app-backtest-result',
  imports: [
    ReactiveFormsModule,
    MatButtonModule,
    MatFormFieldModule,
    MatIconModule,
    MatInputModule,
    MatTableModule,
    MatTooltipModule,
    ReturnBarsComponent,
    StudyReportComponent,
    TimeChartComponent,
    WordsComponent,
  ],
  templateUrl: './backtest-result.html',
  styleUrl: './backtest-result.scss',
})
export class BacktestResultComponent {
  private readonly api = inject(ApiClient);
  private readonly forms = inject(FormBuilder);
  private readonly snackBar = inject(MatSnackBar);

  readonly run = input.required<BacktestRun>();
  /** The rule it ran, or undefined when the list of rules could not be read. */
  readonly info = input<StrategyInfo | undefined>();
  /** Its rule was saved as a strategy. */
  readonly saved = output<void>();

  protected readonly notice = signal<string | null>(null);
  protected readonly asKept = asKept;
  protected readonly drawdownMeans = WORDS.drawdown.means;
  protected readonly does = computed(() => ruleInWords(this.run().kind, this.info()));
  /** The words this result uses, and no others. */
  protected readonly words = computed<(keyof typeof WORDS)[]>(() => {
    const { result, dayTrades } = this.run();
    return [
      'fill',
      'slippage',
      'commission',
      'drawdown',
      'sharpe',
      ...(result?.in_sample ? (['inSample', 'outOfSample'] as const) : []),
      ...(result?.study ? (['move', 'cost', 'afterCosts'] as const) : []),
      ...(dayTrades || this.run().warnings.some(aboutOneDay) ? (['dayTrader'] as const) : []),
    ];
  });
  protected readonly saving = signal(false);
  protected readonly allTrades = signal(false);

  protected readonly money = money;
  protected readonly counted = counted;
  protected readonly shortDate = shortDate;
  protected readonly barTime = barTime;
  protected readonly barsIn = barsIn;
  protected readonly pct = pct;
  protected readonly pctClass = pctClass;
  protected readonly drawdown = drawdown;
  protected readonly tradesFirst = TRADES_FIRST;
  protected readonly tradeColumns = ['in', 'out', 'quantity', 'prices', 'pnl', 'why'];

  protected readonly saveForm = this.forms.nonNullable.group({
    name: ['', [Validators.required, Validators.maxLength(80)]],
    quantity: ['1', [Validators.required, Validators.pattern(/^(?!0+(\.0+)?$)\d+(\.\d{1,8})?$/)]],
    notes: [''],
  });

  private readonly label = computed(() => this.info()?.label ?? this.run().kind);
  /** The rule and what it held. A portfolio's symbol is only what its run is kept under. */
  protected readonly title = computed(() => {
    const held = this.run().result?.study?.portfolio;
    const on = !held
      ? ` on ${this.run().symbol}`
      : held.held
        ? ` on ${held.held}`
        : `, ${heldBy(held)}`;
    return this.label() + on;
  });
  /** What a portfolio has to beat, in words. Null for one symbol, which has buy and hold. */
  protected readonly against = computed(() => {
    const held = this.run().result?.study?.portfolio;
    return held ? capital(heldAgainst(held)) : null;
  });
  /** Beats or trails: the sentence beside the two returns. */
  protected readonly verdict = computed(() => {
    const study = this.run().result?.study;
    const held = study?.portfolio ? `holding ${heldAgainst(study.portfolio)}` : 'buy and hold';
    const said =
      this.run().totalReturnPct > this.run().benchmarkReturnPct
        ? `beat ${held} on these bars. ${leadWords(1)}`
        : `did not beat ${held} on these bars`;
    // A rule with its own funds is for falling less, so the return is only half of its answer.
    const drops = study?.portfolio?.held
      ? dropWords(study.whole.max_drawdown_pct, study.whole.benchmark_max_drawdown_pct)
      : null;
    return drops ? `${said.replace(/\.$/, '')}. ${drops}` : said;
  });
  protected readonly ruleBar = computed<ReturnBar>(() => ({
    of: 'rule',
    value: Number(this.run().totalReturnPct),
  }));
  protected readonly holdingBar = computed<ReturnBar>(() => ({
    of: 'holding',
    value: Number(this.run().benchmarkReturnPct),
  }));
  protected readonly range = computed(() =>
    rangeOf([this.ruleBar().value, this.holdingBar().value]),
  );
  /** Only for the mark at the end of the graph; the figure said is the percent. */
  protected readonly holdingEnd = computed(
    () => Number(this.run().initialCash) * (1 + this.holdingBar().value / 100),
  );
  protected readonly partsRange = computed(() => {
    const body = this.run().result;
    const parts = [body?.in_sample, body?.out_of_sample].filter((p) => p != null);
    return rangeOf(parts.flatMap((p) => this.barsOf(p)).map((bar) => bar.value));
  });
  private readonly trades = computed(() => this.run().result?.trades ?? []);
  protected readonly shownTrades = computed(() =>
    this.allTrades() ? this.trades() : this.trades().slice(0, TRADES_FIRST),
  );
  protected readonly moreTrades = computed(() => Math.max(0, this.trades().length - TRADES_FIRST));

  /** The account at the last figure kept of each day, in the market's own days. */
  protected readonly curve = computed<TimePoint[]>(() => {
    const days = new Map<string, number>();
    for (const p of this.run().result?.equity_curve ?? []) {
      days.set(marketDay(p.ts), Number(p.equity));
    }
    return [...days].map(([asOf, amount]) => ({ asOf, amount }));
  });

  constructor() {
    effect(() => {
      const run = this.run();
      this.saveForm.controls.name.setValue(`${this.label()} on ${run.symbol}`);
      this.allTrades.set(false);
      this.notice.set(null);
    });
  }

  /** Saves the rule as a strategy, with the person's size for live proposals. */
  protected save(): void {
    if (this.saveForm.invalid || this.saving()) return;
    const run = this.run();
    const v = this.saveForm.getRawValue();
    this.saving.set(true);
    this.api
      .saveStrategy({
        name: v.name,
        kind: run.kind,
        params: run.params,
        symbol: run.symbol,
        timeframe: run.timeframe,
        quantity: v.quantity,
        notes: v.notes || null,
      })
      .subscribe({
        next: (saved) => {
          this.saving.set(false);
          this.notice.set(null);
          this.saved.emit();
          this.snackBar.open(
            `Saved "${saved.name}". It is off until you switch it on; on, it proposes drafts, never orders.`,
            undefined,
            { duration: 7000 },
          );
        },
        error: (error: { error?: { detail?: string | null } | null }) => {
          this.saving.set(false);
          this.notice.set(error?.error?.detail || 'Could not save the strategy.');
        },
      });
  }

  protected barsOf(part: Part): ReturnBar[] {
    return [
      { of: 'rule', value: Number(part.total_return_pct) },
      { of: 'holding', value: Number(part.benchmark_return_pct) },
    ];
  }

  /** Decimals arrive from the service as strings; money() wants a number. */
  protected dollars(value: string | number | null | undefined): string {
    if (value === null || value === undefined || value === '') return '—';
    return money(Number(value));
  }

  protected inSampleShare(run: BacktestRun): string {
    return `${Math.round((1 - run.outOfSampleFraction) * 100)}%`;
  }

  protected heldOutShare(run: BacktestRun): string {
    return `${Math.round(run.outOfSampleFraction * 100)}%`;
  }
}
