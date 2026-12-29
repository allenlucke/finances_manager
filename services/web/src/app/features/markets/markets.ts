import { Component, computed, inject, signal, viewChild } from '@angular/core';
import { FormBuilder, FormGroupDirective, ReactiveFormsModule, Validators } from '@angular/forms';
import { clearAfterSave } from '../../core/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { MatSelectModule } from '@angular/material/select';
import { MatMenuModule } from '@angular/material/menu';
import { MatSnackBar } from '@angular/material/snack-bar';
import { MatTableModule } from '@angular/material/table';
import { MatTooltipModule } from '@angular/material/tooltip';
import { RouterLink } from '@angular/router';
import { ApiClient } from '../../core/api';
import { counted } from '../../core/words';
import { LoadState } from '../../core/load-state';
import { amountClass, duration, money, shortDate, shortMoment } from '../../core/money';
import { ALERT_RULES, describeAlert, pct, quoted, removeAlertQuestion, since } from './price-words';
import { AskFirst } from '../../shared/ask-first';
import { OrdersCardComponent } from './orders-card';
import {
  AlertEvent,
  AlertRule,
  HoldingAtMarket,
  MarketStatus,
  PriceAlert,
  QuoteRow,
  WatchlistEntry,
} from '../../core/models';

/** A ticker, or a crypto pair with its slash. The server has the last word on both. */
const WATCHABLE = /^([A-Za-z][A-Za-z0-9.\-]{0,15}|[A-Za-z0-9]{2,10}\/[A-Za-z]{3,4})$/;

/**
 * Watching the market (M7a): the watchlist with its latest quotes, price alerts and their
 * firings, and every holding valued at the latest quote beside the value its snapshot gave it.
 *
 * <p>A price is not money. Nothing on this screen is summed into a balance; the "at last quote"
 * figures are labelled as a moment and the snapshot figures as what the broker asserted. A quote
 * from the fake provider says so on every row.
 */
@Component({
  selector: 'app-markets',
  imports: [
    RouterLink,
    ReactiveFormsModule,
    MatCardModule,
    MatTableModule,
    MatFormFieldModule,
    MatInputModule,
    MatSelectModule,
    MatButtonModule,
    MatIconModule,
    MatTooltipModule,
    MatProgressBarModule,
    MatMenuModule,
    OrdersCardComponent,
  ],
  templateUrl: './markets.html',
  styleUrl: './markets.scss',
})
export class MarketsComponent {
  private readonly api = inject(ApiClient);
  private readonly askFirst = inject(AskFirst);
  private readonly forms = inject(FormBuilder);
  private readonly snackBar = inject(MatSnackBar);

  protected readonly status = new LoadState<MarketStatus>(
    'Could not check the market-data service.',
  );
  protected readonly watchlist = new LoadState<WatchlistEntry[]>(
    'Could not load the watchlist. Nothing can be taken off it until it loads.',
  );
  protected readonly quotes = new LoadState<QuoteRow[]>('Could not load quotes.');
  protected readonly holdings = new LoadState<HoldingAtMarket[]>('Could not load holdings.');
  protected readonly alerts = new LoadState<PriceAlert[]>('Could not load alerts.');
  protected readonly events = new LoadState<AlertEvent[]>('Could not load alert history.');
  protected readonly refreshing = signal(false);
  protected readonly saving = signal(false);

  protected readonly money = money;
  protected readonly duration = duration;
  protected readonly shortMoment = shortMoment;
  protected readonly shortDate = shortDate;
  protected readonly amountClass = amountClass;

  protected readonly rules = ALERT_RULES;
  protected readonly describe = describeAlert;
  protected readonly quoted = quoted;
  protected readonly since = since;
  protected readonly pct = pct;

  protected readonly quoteColumns = ['symbol', 'price', 'change', 'drawn', 'asOf', 'more'];
  protected readonly holdingColumns = [
    'account',
    'symbol',
    'quantity',
    'snapshot',
    'live',
    'quoteAsOf',
  ];
  protected readonly alertColumns = ['symbol', 'rule', 'state', 'lastFired', 'more'];
  protected readonly eventColumns = ['firedAt', 'message', 'delivered'];

  protected readonly watchForm = this.forms.nonNullable.group({
    symbol: ['', [Validators.required, Validators.pattern(WATCHABLE)]],
    note: [''],
  });

  protected readonly alertForm = this.forms.nonNullable.group({
    symbol: ['', [Validators.required, Validators.pattern(WATCHABLE)]],
    rule: ['above' as AlertRule, Validators.required],
    // A string all the way to the server, like every amount in this app.
    threshold: ['', [Validators.required, Validators.pattern(/^\d+(\.\d{1,6})?$/)]],
    note: [''],
  });

  /** Quotes that are only watched, listed first; held ones appear in the holdings table too. */
  protected readonly quoteRows = computed(() => this.quotes.value() ?? []);

  /** A fake provider is a stand-in for a stack with no vendor. It must never read as market data. */
  protected readonly fakeData = computed(
    () =>
      this.status.value()?.provider === 'fake' ||
      (this.quotes.value() ?? []).some((q) => q.source === 'fake'),
  );

  protected readonly alertsOpen = signal(false);
  protected readonly heldCount = computed(() => this.quoteRows().filter((q) => q.held).length);
  private readonly alertsOn = computed(() => (this.alerts.value() ?? []).filter((a) => a.active));
  protected readonly onCount = computed(() => this.alertsOn().length);
  protected readonly firedCount = computed(() => this.alertsOn().filter((a) => !a.armed).length);
  private readonly orders = viewChild(OrdersCardComponent);
  /** Null until the orders have loaded, and when they could not be: that is not "none". */
  protected readonly orderDrafts = computed(() => this.orders()?.drafts() ?? null);
  /** Half the track is the largest move on the list, so each is drawn against the others. */
  private readonly largestMove = computed(() =>
    Math.max(...this.quoteRows().map((q) => Math.abs(q.changePct ?? 0))),
  );

  protected readonly off = computed(() => {
    const status = this.status.value();
    return status !== null && !status.available;
  });

  constructor() {
    this.reload();
  }

  protected reload(): void {
    this.status.run(this.api.marketStatus());
    this.watchlist.run(this.api.watchlist());
    this.quotes.run(this.api.quotes());
    this.holdings.run(this.api.holdingsAtMarket());
    this.alerts.run(this.api.priceAlerts());
    this.events.run(this.api.alertEvents(20));
  }

  protected refresh(): void {
    if (this.refreshing()) return;
    this.refreshing.set(true);
    this.api.refreshQuotes().subscribe({
      next: (result) => {
        this.refreshing.set(false);
        this.reload();
        const fired = result.alertsFired ? `, ${counted(result.alertsFired, 'alert')} fired` : '';
        const warned = result.warnings.length ? `. ${result.warnings[0]}` : '';
        this.snackBar.open(
          // Nothing was asked, so there is no provider to name: the reason is the whole message.
          result.provider === 'none' && result.warnings.length
            ? result.warnings[0]
            : `${counted(result.fetched, 'quote')} from ${result.provider}${fired}${warned}`,
          undefined,
          { duration: 6000 },
        );
      },
      error: (error: { status?: number; error?: { detail?: string | null } | null }) => {
        this.refreshing.set(false);
        this.snackBar.open(
          error?.error?.detail ||
            (error?.status === 503 ? 'Market data is off.' : 'Could not refresh quotes.'),
          undefined,
          { duration: 7000 },
        );
      },
    });
  }

  protected watch(directive?: FormGroupDirective): void {
    if (this.watchForm.invalid || this.saving()) return;
    const value = this.watchForm.getRawValue();
    this.saving.set(true);
    this.api.watch(value.symbol.toUpperCase(), value.note || null).subscribe({
      next: (entry) => {
        this.saving.set(false);
        clearAfterSave(this.watchForm, directive, { symbol: '', note: '' });
        this.reload();
        this.snackBar.open(
          `Watching ${entry.symbol}. Refresh to fetch its first quote.`,
          undefined,
          {
            duration: 4000,
          },
        );
      },
      error: (error: { error?: { detail?: string | null } | null }) => {
        this.saving.set(false);
        this.snackBar.open(error?.error?.detail || 'Could not add that symbol.', undefined, {
          duration: 5000,
        });
      },
    });
  }

  protected askToUnwatch(row: QuoteRow): void {
    const entry = (this.watchlist.value() ?? []).find((w) => w.securityId === row.securityId);
    if (!entry) return;
    this.askFirst.ask(
      {
        title: `Stop watching ${entry.symbol}?`,
        says: [
          `On your list since ${shortDate(entry.createdAt)}.` +
            (entry.note ? ` Your note goes with it: ${entry.note}` : ''),
          row.held
            ? 'You hold it, so its price stays on this screen.'
            : 'Its price leaves this list. The prices already fetched are kept.',
          'Any alert on it stays set. You can add it again by typing its symbol.',
        ],
        verb: 'Stop watching',
        keep: 'Keep watching',
      },
      () => this.unwatch(entry),
    );
  }

  private unwatch(entry: WatchlistEntry): void {
    this.api.unwatch(entry.id).subscribe({
      next: () => this.reload(),
      error: () =>
        this.snackBar.open('Could not stop watching that.', undefined, { duration: 4000 }),
    });
  }

  protected addAlert(directive?: FormGroupDirective): void {
    if (this.alertForm.invalid || this.saving()) return;
    const value = this.alertForm.getRawValue();
    this.saving.set(true);
    this.api
      .addPriceAlert({
        symbol: value.symbol.toUpperCase(),
        rule: value.rule,
        threshold: value.threshold,
        note: value.note || null,
      })
      .subscribe({
        next: () => {
          this.saving.set(false);
          clearAfterSave(this.alertForm, directive, {
            symbol: '',
            rule: value.rule,
            threshold: '',
            note: '',
          });
          this.reload();
          this.snackBar.open(
            'Alert set. It fires once when the condition becomes true.',
            undefined,
            {
              duration: 4000,
            },
          );
        },
        error: (error: { error?: { detail?: string | null } | null }) => {
          this.saving.set(false);
          this.snackBar.open(error?.error?.detail || 'Could not set the alert.', undefined, {
            duration: 5000,
          });
        },
      });
  }

  protected toggleAlert(alert: PriceAlert, active: boolean): void {
    this.api.setAlertActive(alert.id, active).subscribe({
      next: () => this.reload(),
      error: () => {
        this.snackBar.open('Could not change that alert.', undefined, { duration: 4000 });
        this.reload();
      },
    });
  }

  protected askToDeleteAlert(alert: PriceAlert): void {
    this.askFirst.ask(removeAlertQuestion(alert), () => this.deleteAlert(alert));
  }

  private deleteAlert(alert: PriceAlert): void {
    this.api.deletePriceAlert(alert.id).subscribe({
      next: () => this.reload(),
      error: () =>
        this.snackBar.open('Could not remove that alert.', undefined, { duration: 4000 }),
    });
  }

  protected moveWidth(pct: number): number {
    return this.largestMove() ? (Math.abs(pct) / this.largestMove()) * 50 : 0;
  }

  protected stateClass(alert: PriceAlert): string {
    return alert.active && !alert.armed ? 'attention' : 'muted';
  }

  protected pctClass(value: number | null): string {
    return amountClass(value);
  }
}
