import { Component, computed, effect, inject, input, output, signal } from '@angular/core';
import { FormBuilder, ReactiveFormsModule, Validators } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatSnackBar } from '@angular/material/snack-bar';
import { MatTableModule } from '@angular/material/table';
import { ApiClient } from '../../core/api';
import { BacktestRun, StrategyInfo } from '../../core/models';
import { barTime, money, shortDate } from '../../core/money';
import { sizeOfList } from '../../core/study-models';
import { counted } from '../../core/words';
import { barsIn, drawdown, pct, pctClass } from './figures';
import { StudyReportComponent } from './study-report';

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
    StudyReportComponent,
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
    const on = held ? `, top ${held.top} of ${sizeOfList(held)}` : ` on ${this.run().symbol}`;
    return this.label() + on;
  });
  protected readonly size = computed(() => {
    const held = this.run().result?.study?.portfolio;
    return held ? sizeOfList(held) : null;
  });
  /** Beats or trails: the sentence beside the two returns. */
  protected readonly verdict = computed(() => {
    const size = this.size();
    const held = size ? `holding all ${size} equally` : 'buy and hold';
    const did = this.run().totalReturnPct > this.run().benchmarkReturnPct ? 'beat' : 'did not beat';
    return `${did} ${held} on these bars`;
  });
  private readonly trades = computed(() => this.run().result?.trades ?? []);
  protected readonly shownTrades = computed(() =>
    this.allTrades() ? this.trades() : this.trades().slice(0, TRADES_FIRST),
  );
  protected readonly moreTrades = computed(() => Math.max(0, this.trades().length - TRADES_FIRST));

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

  /** An SVG polyline of the equity curve, scaled to a 100×40 box. */
  protected curvePoints(run: BacktestRun): string {
    const curve = run.result?.equity_curve ?? [];
    if (curve.length < 2) return '';
    const values = curve.map((p) => Number(p.equity));
    const min = Math.min(...values);
    const max = Math.max(...values);
    const span = max - min || 1;
    return values
      .map((v, i) => {
        const x = (i / (values.length - 1)) * 100;
        const y = 40 - ((v - min) / span) * 36 - 2;
        return `${x.toFixed(2)},${y.toFixed(2)}`;
      })
      .join(' ');
  }
}
