import { NgTemplateOutlet } from '@angular/common';
import { Component, computed, inject, signal } from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { FormBuilder, FormGroupDirective, ReactiveFormsModule, Validators } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { MatSelectModule } from '@angular/material/select';
import { MatMenuModule } from '@angular/material/menu';
import { MatSnackBar } from '@angular/material/snack-bar';
import { MatTooltipModule } from '@angular/material/tooltip';
import { ActivatedRoute, RouterLink } from '@angular/router';
import { ApiClient } from '../../core/api';
import { clearAfterSave } from '../../core/forms';
import { LoadState } from '../../core/load-state';
import { AlertRule, PriceAlert, StrategyInfo } from '../../core/models';
import { money, shortDate, shortMoment, toneClass } from '../../core/money';
import {
  OptionWatch,
  OwnedPosition,
  OwnedTrade,
  PriceRange,
  SymbolAbout,
  SymbolActions,
  SymbolFiling,
  SymbolFilings,
  SymbolNews,
  SymbolOwned,
  SymbolPrices,
  SymbolTest,
  Told,
} from '../../core/symbol-models';
import { counted } from '../../core/words';
import { AskFirst } from '../../shared/ask-first';
import {
  ALERT_RULES,
  alertState,
  describeAlert,
  pct,
  priceOf,
  quoted,
  removeAlertQuestion,
  since,
  sourceName,
} from './price-words';
import { OptionWatchComponent } from './option-watch';
import { SymbolChartComponent } from './symbol-chart';

/** Trades and dividends listed before a person asks for the rest. */
const FEW = 6;
/** Alpaca's words for what kind of thing a symbol is. */
const CLASSES: Record<string, string> = {
  us_equity: 'US stock or fund',
  crypto: 'Crypto pair',
  us_option: 'Option',
};

type Refusal = { status?: number; error?: { detail?: string | null } | null };

/**
 * Everything here about one symbol: its price over time, what is owned of it, its alerts, what was
 * tested on it, and what the price source says about it.
 *
 * <p>Each part has a request of its own, so one that fails or that the source's plan does not cover
 * says so in its own card and hides nothing else. A price is not money: what a holding is worth is
 * the positions file's figure, and the live one beside it is a moment.
 */
@Component({
  selector: 'app-symbol',
  imports: [
    NgTemplateOutlet,
    RouterLink,
    ReactiveFormsModule,
    MatButtonModule,
    MatCardModule,
    MatFormFieldModule,
    MatIconModule,
    MatInputModule,
    MatProgressBarModule,
    MatSelectModule,
    MatMenuModule,
    MatTooltipModule,
    OptionWatchComponent,
    SymbolChartComponent,
  ],
  templateUrl: './symbol.html',
  styleUrl: './symbol.scss',
})
export class SymbolComponent {
  private readonly api = inject(ApiClient);
  private readonly askFirst = inject(AskFirst);
  private readonly forms = inject(FormBuilder);
  private readonly snackBar = inject(MatSnackBar);

  protected readonly symbol = signal('');
  protected readonly prices = new LoadState<SymbolPrices>('Could not load the prices.');
  protected readonly owned = new LoadState<SymbolOwned>('Could not load what you own of it.');
  protected readonly alerts = new LoadState<PriceAlert[]>('Could not load its alerts.');
  protected readonly tested = new LoadState<SymbolTest[]>('Could not load what was tested on it.');
  protected readonly about = new LoadState<Told<SymbolAbout>>('Could not load its details.');
  protected readonly actions = new LoadState<Told<SymbolActions>>(
    'Could not load its dividends and splits.',
  );
  protected readonly news = new LoadState<Told<SymbolNews>>('Could not load its news.');
  protected readonly filings = new LoadState<SymbolFilings>('Could not load its filings.');
  protected readonly options = new LoadState<OptionWatch>('Could not load its options.');
  /** Only for the rules' names. Without it a rule goes by its short one. */
  private readonly catalog = new LoadState<StrategyInfo[]>('');

  protected readonly refreshing = signal(false);
  protected readonly saving = signal(false);
  /** Said when older prices could not even be asked for. */
  protected readonly askFailed = signal<string | null>(null);
  protected readonly picked = signal<PriceRange['key']>('1y');
  protected readonly allTrades = signal(false);
  protected readonly allDividends = signal(false);
  protected readonly allFilings = signal(false);

  protected readonly rules = ALERT_RULES;
  protected readonly alertForm = this.forms.nonNullable.group({
    rule: ['above' as AlertRule, Validators.required],
    // A string all the way to the server, like every amount in this app.
    threshold: ['', [Validators.required, Validators.pattern(/^\d+(\.\d{1,6})?$/)]],
    note: [''],
  });

  protected readonly money = money;
  protected readonly priceOf = priceOf;
  protected readonly pct = pct;
  protected readonly quoted = quoted;
  protected readonly since = since;
  protected readonly sourceName = sourceName;
  protected readonly describe = describeAlert;
  protected readonly alertState = alertState;
  protected readonly shortDate = shortDate;
  protected readonly shortMoment = shortMoment;
  protected readonly toneClass = toneClass;
  protected readonly counted = counted;

  protected readonly name = computed(
    () => this.prices.value()?.name ?? this.about.value()?.answer?.name ?? null,
  );
  /** Nothing here has the symbol, so there is nothing to show about it yet. */
  protected readonly unknown = computed(() => this.prices.value()?.known === false);
  protected readonly range = computed(
    () => this.prices.value()?.ranges.find((r) => r.key === this.picked()) ?? null,
  );
  protected readonly drawn = computed(() => {
    const from = this.range()?.from?.date;
    return from ? this.prices.value()!.points.filter((p) => p.date >= from) : [];
  });
  /** The household's own. What is held for someone else is listed, and not marked on the line. */
  protected readonly myTrades = computed(() =>
    (this.owned.value()?.trades ?? []).filter((t) => !t.heldForOthers),
  );
  protected readonly shownTrades = computed(() => {
    const trades = this.owned.value()?.trades ?? [];
    return this.allTrades() ? trades : trades.slice(0, FEW);
  });
  protected readonly shownDividends = computed(() => {
    const dividends = this.actions.value()?.answer?.dividends ?? [];
    return this.allDividends() ? dividends : dividends.slice(0, FEW);
  });
  protected readonly shownFilings = computed(() => {
    const newest = this.filings.value()?.reports.newest ?? [];
    return this.allFilings() ? newest : newest.slice(0, FEW);
  });
  /** Folded under their count: an insider files one for every trade, and a bank dozens of forms a day. */
  protected readonly foldedFilings = computed(() => {
    const kept = this.filings.value();
    if (!kept) return [];
    return [
      { name: 'insider filing', ...kept.insider },
      { name: 'other filing', ...kept.other },
    ].filter((group) => group.count > 0);
  });
  protected readonly mine = computed(() => {
    const id = this.symbol().toUpperCase();
    return (this.alerts.value() ?? []).filter((a) => a.symbol.toUpperCase() === id);
  });
  /** A made-up price or answer must never read as a real one. */
  protected readonly fake = computed(() => {
    const prices = this.prices.value();
    return (
      prices?.latest?.source === 'fake' ||
      (prices?.sources ?? []).includes('fake') ||
      [this.about, this.actions, this.news].some((p) => p.value()?.answer?.source === 'fake')
    );
  });

  constructor() {
    inject(ActivatedRoute)
      .paramMap.pipe(takeUntilDestroyed())
      .subscribe((params) => this.open(params.get('symbol') ?? ''));
  }

  private open(symbol: string): void {
    this.symbol.set(symbol);
    this.allTrades.set(false);
    this.allDividends.set(false);
    this.allFilings.set(false);
    this.askFailed.set(null);
    // Another symbol's figures must not stand under this one's name while its own are on the way.
    for (const part of [
      this.prices,
      this.owned,
      this.tested,
      this.about,
      this.actions,
      this.news,
      this.filings,
      this.options,
    ]) {
      part.clear();
    }
    this.loadPrices();
    this.loadAlerts();
    this.owned.run(this.api.symbolPart<SymbolOwned>('owned', symbol));
    this.tested.run(this.api.symbolPart<SymbolTest[]>('tested', symbol));
    this.about.run(this.api.symbolPart<Told<SymbolAbout>>('about', symbol));
    this.actions.run(this.api.symbolPart<Told<SymbolActions>>('actions', symbol));
    this.news.run(this.api.symbolPart<Told<SymbolNews>>('news', symbol));
    this.filings.run(this.api.symbolPart<SymbolFilings>('filings', symbol));
    this.options.run(this.api.symbolPart<OptionWatch>('options', symbol));
    if (!this.catalog.value()) this.catalog.run(this.api.strategyCatalog());
  }

  private loadPrices(): void {
    const symbol = this.symbol();
    this.prices.run(this.api.symbolPart<SymbolPrices>('prices', symbol), (prices) => {
      if (prices.wantsMore) this.askForMore(symbol);
    });
  }

  private loadAlerts(): void {
    this.alerts.run(this.api.priceAlerts());
  }

  /** A note to the price refreshes. The line on show stays while it is left. */
  private askForMore(symbol: string): void {
    this.api.askForCloses(symbol).subscribe({
      next: (prices) => {
        if (this.symbol() === symbol) this.prices.value.set(prices);
      },
      error: () => {
        if (this.symbol() === symbol) {
          this.askFailed.set('Older closing prices could not be asked for just now.');
        }
      },
    });
  }

  protected refresh(): void {
    if (this.refreshing()) return;
    this.refreshing.set(true);
    this.api.refreshQuotes().subscribe({
      next: (result) => {
        this.refreshing.set(false);
        this.loadPrices();
        this.owned.run(this.api.symbolPart<SymbolOwned>('owned', this.symbol()));
        this.loadAlerts();
        this.say(result.warnings[0] ?? 'Prices refreshed.');
      },
      error: (error: Refusal) => {
        this.refreshing.set(false);
        this.say(
          error?.error?.detail ||
            (error?.status === 503 ? 'Market data is off.' : 'Could not refresh prices.'),
        );
      },
    });
  }

  protected watch(): void {
    if (this.saving()) return;
    this.saving.set(true);
    this.api.watch(this.symbol().toUpperCase(), null).subscribe({
      next: (entry) => {
        this.saving.set(false);
        this.open(entry.symbol);
      },
      error: (error: Refusal) => {
        this.saving.set(false);
        this.say(error?.error?.detail || 'Could not watch that symbol.');
      },
    });
  }

  protected addAlert(directive?: FormGroupDirective): void {
    if (this.alertForm.invalid || this.saving()) return;
    const value = this.alertForm.getRawValue();
    this.saving.set(true);
    this.api
      .addPriceAlert({
        symbol: this.symbol().toUpperCase(),
        rule: value.rule,
        threshold: value.threshold,
        note: value.note || null,
      })
      .subscribe({
        next: () => {
          this.saving.set(false);
          clearAfterSave(this.alertForm, directive, { rule: value.rule, threshold: '', note: '' });
          this.loadAlerts();
          this.say('Alert set. It fires once when the condition becomes true.');
        },
        error: (error: Refusal) => {
          this.saving.set(false);
          this.say(error?.error?.detail || 'Could not set the alert.');
        },
      });
  }

  protected toggleAlert(alert: PriceAlert, active: boolean): void {
    this.api.setAlertActive(alert.id, active).subscribe({
      next: () => this.loadAlerts(),
      error: () => {
        this.say('Could not change that alert.');
        this.loadAlerts();
      },
    });
  }

  protected askToDeleteAlert(alert: PriceAlert): void {
    this.askFirst.ask(removeAlertQuestion(alert), () => this.deleteAlert(alert));
  }

  private deleteAlert(alert: PriceAlert): void {
    this.api.deletePriceAlert(alert.id).subscribe({
      next: () => this.loadAlerts(),
      error: () => this.say('Could not remove that alert.'),
    });
  }

  /** How old the price was when this page read it, in the largest whole unit. */
  protected age(asOf: string): string {
    const minutes = Math.floor((Date.now() - Date.parse(asOf)) / 60_000);
    if (minutes < 1) return 'under a minute old';
    if (minutes < 60) return `${counted(minutes, 'minute')} old`;
    const hours = Math.floor(minutes / 60);
    return hours < 48
      ? `${counted(hours, 'hour')} old`
      : `${counted(Math.floor(hours / 24), 'day')} old`;
  }

  /** What was paid, from the best thing that knows, and which one that was. */
  protected paidWords(p: OwnedPosition): string {
    const said: string[] = [];
    if (p.costBasis !== null) {
      said.push(`Paid ${money(p.costBasis)}, by the positions file.`);
    }
    if (p.historyFrom === null) {
      return said.concat('No history of its trades has been imported.').join(' ');
    }
    const sold = p.received ? `, and sales brought in ${money(p.received)}` : '';
    said.push(
      `Purchases since ${shortDate(p.historyFrom)} cost ${money(p.paid)}${sold}, by its history.`,
    );
    if (!p.historyIsWhole && p.quantity !== null) {
      said.push(
        `The history accounts for ${p.historyShares} of its ${p.quantity} shares, so that is not everything that was paid.`,
      );
    }
    return said.join(' ');
  }

  protected tradeWords(t: OwnedTrade): string {
    const shares = Math.abs(t.quantity);
    switch (t.kind) {
      case 'buy':
        return `Bought ${shares}`;
      case 'sell':
        return `Sold ${shares}`;
      case 'split':
        return `Split: ${t.quantity > 0 ? 'gained' : 'lost'} ${shares}`;
      case 'in':
        return `${shares} came in`;
      default:
        return `${shares} went out`;
    }
  }

  protected ruleWords(test: SymbolTest): string {
    const label = this.catalog.value()?.find((c) => c.kind === test.kind)?.label ?? test.kind;
    const settings = Object.entries(test.params ?? {}).map(([name, value]) => `${name} ${value}`);
    return settings.length ? `${label} (${settings.join(', ')})` : label;
  }

  protected filingWords(filing: SymbolFiling): string {
    const words = filing.words.join('; ');
    return words ? words[0].toUpperCase() + words.slice(1) : filing.form;
  }

  protected classWords(about: SymbolAbout): string | null {
    return about.assetClass ? (CLASSES[about.assetClass] ?? about.assetClass) : null;
  }

  private say(message: string): void {
    this.snackBar.open(message, undefined, { duration: 6000 });
  }
}
