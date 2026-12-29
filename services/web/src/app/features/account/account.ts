import { NgTemplateOutlet } from '@angular/common';
import { Component, computed, inject, signal } from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { MatSelectModule } from '@angular/material/select';
import { MatTableModule } from '@angular/material/table';
import { ActivatedRoute, RouterLink } from '@angular/router';
import { catchError, of, throwError } from 'rxjs';
import { accountTypeLabel, owedType } from '../../core/account-types';
import { ApiClient } from '../../core/api';
import { booksLabel } from '../../core/books';
import { LoadState } from '../../core/load-state';
import {
  amountClass,
  isoDate,
  money,
  monthLabel,
  sumMoney,
  shortDate,
  shortMoment,
  today,
} from '../../core/money';
import {
  Account,
  AccountFile,
  AccountHistory,
  Holding,
  LedgerEntity,
  Page,
  QuietStretch,
  SecurityNames,
  SpendingByCategory,
  Transaction,
  WorkedLine,
} from '../../core/models';
import { counted } from '../../core/words';
import { CategoryBar, CategoryBarsComponent } from '../../shared/category-bars';
import { ColumnChartComponent, ColumnMonth, ColumnSeries } from '../../shared/column-chart';
import { PickedCategory } from '../../shared/donut';
import { SpendingDonutComponent } from '../../shared/spending-donut';
import { TimeChartComponent } from '../../shared/time-chart';
import { QuietStretchesComponent } from '../findings/quiet-stretches';
import { HoldingsTableComponent } from '../accounts/holdings-table';
import { ScreenContext } from '../../core/screen-context';

const RECENT = 25;
/** Rows of the two record lists shown before a person asks for the rest. */
const FEW = 8;
const FEW_ROWS = 12;
/** Holdings with a bar of their own. The rest are one bar, named Other. */
const NAMED = 8;

/**
 * One account: what it is worth and why, then what it is for (where its money went and its rows, what
 * it holds, or what a house was worth), and folded under that where its records came from.
 *
 * <p>Read-only. Changing an account stays on the Accounts screen, where every other one is. Each
 * request has its own state, so a list that could not be loaded never hides the balance, and an
 * account that is not there is said to be not there rather than drawn as an empty one.
 */
@Component({
  selector: 'app-account',
  imports: [
    NgTemplateOutlet,
    RouterLink,
    MatButtonModule,
    MatCardModule,
    MatFormFieldModule,
    MatProgressBarModule,
    MatSelectModule,
    MatTableModule,
    HoldingsTableComponent,
    CategoryBarsComponent,
    ColumnChartComponent,
    SpendingDonutComponent,
    TimeChartComponent,
    QuietStretchesComponent,
  ],
  templateUrl: './account.html',
  styleUrl: './account.scss',
})
export class AccountComponent {
  private readonly api = inject(ApiClient);

  protected readonly account = new LoadState<Account | 'missing'>('Could not load this account.');
  protected readonly entities = new LoadState<LedgerEntity[]>('Could not load the sets of books.');
  protected readonly history = new LoadState<AccountHistory>(
    'Could not load what is on record for this account.',
  );
  protected readonly holdings = new LoadState<Holding[]>('Could not load holdings.');
  protected readonly recent = new LoadState<Page<Transaction>>('Could not load transactions.');

  protected readonly worked = new LoadState<WorkedLine>(
    'Could not load what this account was worth over time.',
  );
  protected readonly quiet = new LoadState<QuietStretch[]>(
    'Could not load the stretches you said were quiet.',
  );
  /** Asked for only of an investment account: nothing else has a history with names in it. */
  protected readonly names = new LoadState<SecurityNames>(
    'Could not load what its history calls things.',
  );
  protected readonly quietOpen = signal(false);
  protected readonly namesOpen = signal(false);
  /** The category a slice was picked for; the recent rows are then only its own. */
  protected readonly picked = signal<PickedCategory | null>(null);

  protected readonly spending = new LoadState<SpendingByCategory>(
    'Could not load spending by category.',
  );
  /** The first of a month to look at, or null for the last twelve. */
  protected readonly spendingMonth = signal<string | null>(null);

  protected readonly money = money;
  protected readonly amountClass = amountClass;
  protected readonly shortDate = shortDate;
  protected readonly shortMoment = shortMoment;
  protected readonly monthLabel = monthLabel;
  protected readonly typeLabel = accountTypeLabel;
  protected readonly owedType = owedType;
  protected readonly counted = counted;

  protected readonly monthColumns = ['month', 'in', 'out'];
  protected readonly recentColumns = ['date', 'description', 'amount'];
  protected readonly checkpointColumns = ['asOf', 'source', 'balance'];
  protected readonly fileColumns = ['filename', 'at', 'brought'];

  protected readonly missing = computed(() => this.account.value() === 'missing');
  protected readonly found = computed(() => {
    const value = this.account.value();
    return value === null || value === 'missing' ? null : value;
  });
  protected readonly booksName = computed(() => {
    const books = this.entities.value()?.find((e) => e.id === this.found()?.ledgerEntityId);
    return books ? booksLabel(books) : null;
  });
  protected readonly invests = computed(() => {
    const account = this.found();
    return (
      account !== null &&
      (account.accountType === 'brokerage' ||
        account.accountType === 'retirement' ||
        account.balanceSource === 'holdings')
    );
  });

  /** Money is spent from it, so its ledger is what its page is for. */
  protected readonly spends = computed(() => {
    const type = this.found()?.accountType;
    return !this.invests() && type !== 'property' && type !== 'loan';
  });
  /** The month under way, once something has gone through the account. */
  protected readonly thisMonth = computed(() => {
    const newest = this.history.value()?.months[0];
    return newest && !newest.complete ? newest : null;
  });
  protected readonly tiles = computed(() => (this.invests() ? 2 : this.thisMonth() ? 3 : 1));
  protected readonly monthSeries: ColumnSeries[] = [
    { name: 'Came in', tone: 'in' },
    { name: 'Went out', tone: 'out' },
  ];
  /** The newest month anything went through it, or null when nothing did in any of them. */
  private readonly lastMoved = computed(
    () => this.history.value()?.months.find((m) => m.moneyIn !== 0 || m.moneyOut !== 0) ?? null,
  );
  protected readonly anyMoved = computed(() => this.lastMoved() !== null);
  /**
   * Oldest first, up to the last month with something in it. A phone opens on the newest months, and
   * in an account that has been still for a while those were an empty box over a table of figures.
   */
  protected readonly monthBars = computed<ColumnMonth[]>(() => {
    const last = this.lastMoved()?.month ?? '';
    return (this.history.value()?.months ?? [])
      .filter((m) => m.month <= last)
      .reverse()
      .map((m) => ({ month: m.month, values: [m.moneyIn, m.moneyOut], partial: !m.complete }));
  });
  /** The month the drawing ends with, when there are later ones it leaves out. */
  protected readonly quietSince = computed(() => {
    const last = this.lastMoved();
    return last && last !== this.history.value()?.months[0] ? last.month : null;
  });

  /**
   * Its balance is only ever what somebody or a statement said it was: a house, or anything else
   * with no rows. Between two of those nobody knows, so the line holds and does not slope.
   */
  protected readonly stated = computed(() => {
    const history = this.history.value();
    return (
      this.found()?.accountType === 'property' ||
      (!this.invests() && history !== null && !history.months.length && !history.insideCount)
    );
  });
  /** The line is a point a month further back, so a stated value gets a point on its own day. */
  protected readonly linePoints = computed(() => {
    const points = this.worked.value()?.points ?? [];
    if (!this.stated() || !points.length) return points;
    const days = new Set(points.map((p) => p.asOf));
    const said = (this.history.value()?.checkpoints ?? []).filter(
      (c) => !days.has(c.asOf) && c.asOf > points[0].asOf && c.asOf < points.at(-1)!.asOf,
    );
    return [...points, ...said.map((c) => ({ asOf: c.asOf, amount: c.balance }))].sort((a, b) =>
      a.asOf.localeCompare(b.asOf),
    );
  });
  protected readonly matches = computed(() =>
    (this.names.value()?.matches ?? []).filter((m) => m.accountId === this.found()?.id),
  );
  protected readonly unmatched = computed(() =>
    (this.names.value()?.unmatched ?? []).filter((u) => u.accountId === this.found()?.id),
  );

  protected readonly spendingLabel = computed(() => {
    const month = this.spendingMonth();
    return `Spending by category, ${month ? monthLabel(month) : 'the last 12 months'}`;
  });
  /** A brokerage mostly buys and sells, and a house does nothing. They have this only when spent from. */
  protected readonly showsSpending = computed(
    () =>
      this.spends() ||
      this.spendingMonth() !== null ||
      this.spending.error() !== null ||
      (this.spending.value()?.categories.length ?? 0) > 0,
  );

  /** What each holding is of the whole, largest first; the same symbol held twice is one bar. */
  protected readonly allocation = computed<CategoryBar[]>(() => {
    const bySymbol = new Map<string, number[]>();
    for (const h of this.holdings.value() ?? []) {
      const name = h.cash ? 'Cash' : h.symbol;
      bySymbol.set(name, [...(bySymbol.get(name) ?? []), h.marketValue]);
    }
    const all = [...bySymbol]
      .map(([name, values]) => ({ name, amount: sumMoney(values) }))
      .sort((a, b) => b.amount - a.amount);
    const whole = sumMoney(all.map((h) => h.amount));
    const rest = all.slice(NAMED);
    const shown =
      rest.length > 1
        ? [
            ...all.slice(0, NAMED),
            {
              name: `Other, ${rest.length} holdings`,
              amount: sumMoney(rest.map((h) => h.amount)),
            },
          ]
        : all;
    return shown.map((h) => ({
      key: h.name,
      ...h,
      note: whole > 0 ? `${((h.amount / whole) * 100).toFixed(1)}%` : null,
    }));
  });

  /** A house with no rows needs no card to say so. A list narrowed to nothing still has to say it. */
  protected readonly listsRows = computed(
    () =>
      this.spends() ||
      this.invests() ||
      this.recent.error() !== null ||
      this.picked() !== null ||
      this.rows().length > 0,
  );
  protected readonly rows = computed(() => this.recent.value()?.content ?? []);
  protected readonly allRecent = signal(false);
  /** A dozen: with all of them the column ran far past the one beside it. */
  protected readonly shownRows = computed(() =>
    this.allRecent() ? this.rows() : this.rows().slice(0, FEW_ROWS),
  );
  protected readonly allCheckpoints = signal(false);
  protected readonly allFiles = signal(false);
  protected readonly checkpoints = computed(() => {
    const list = this.history.value()?.checkpoints ?? [];
    return this.allCheckpoints() ? list : list.slice(0, FEW);
  });
  protected readonly files = computed(() => {
    const list = this.history.value()?.files ?? [];
    return this.allFiles() ? list : list.slice(0, FEW);
  });

  /** The ledger for this account alone, reaching back over everything this page shows. */
  protected readonly ledgerQuery = computed(() => {
    const picked = this.picked();
    if (picked) {
      return {
        accountId: this.found()?.id,
        ...(picked.category === 'none' ? { uncategorized: true } : { categoryId: picked.category }),
        ...this.spendingRange(),
      };
    }
    const starts = [this.rows().at(-1)?.transactionDate, this.history.value()?.months.at(-1)?.month]
      .filter((d): d is string => !!d)
      .sort();
    const accountId = this.found()?.id;
    return starts.length ? { accountId, from: starts[0], to: today() } : { accountId };
  });

  constructor() {
    inject(ScreenContext).describe(() => ({
      account: this.found()?.name,
      'account id': this.found()?.id,
    }));
    this.entities.run(this.api.entities());
    inject(ActivatedRoute)
      .paramMap.pipe(takeUntilDestroyed())
      .subscribe((params) => this.load(Number(params.get('id'))));
  }

  protected brought(file: AccountFile): string {
    const parts = [
      file.transactions ? counted(file.transactions, 'transaction') : '',
      file.holdings ? counted(file.holdings, 'holding') : '',
    ].filter(Boolean);
    return parts.join(', ') || 'nothing new';
  }

  protected pickSpending(month: string | null): void {
    this.spendingMonth.set(month);
    const id = this.found()?.id;
    if (id !== undefined) {
      this.loadSpending(id);
      if (this.picked()) this.loadRecent(id);
    }
  }

  /** Lists only what is in a slice, over the time the picture covers; null lists everything again. */
  protected pick(category: PickedCategory | null): void {
    this.picked.set(category);
    const id = this.found()?.id;
    if (id !== undefined) this.loadRecent(id);
  }

  protected reloadQuiet(id: number): void {
    this.quiet.run(this.api.quietStretches(id));
  }

  private loadRecent(id: number): void {
    this.allRecent.set(false);
    const picked = this.picked();
    const { from, to } = picked ? this.spendingRange() : { from: '1900-01-01', to: today() };
    this.recent.run(
      this.api.transactions(from, to, 0, RECENT, {
        accountId: id,
        category: picked?.category ?? null,
      }),
    );
  }

  /** A month whole, or this month and the eleven before it. */
  protected spendingRange(): { from: string; to: string } {
    const month = this.spendingMonth();
    const now = new Date();
    const [year, number] = month ? month.split('-').map(Number) : [];
    const from = month ?? isoDate(new Date(now.getFullYear(), now.getMonth() - 11, 1))!;
    const to = month ? isoDate(new Date(year, number, 0))! : today();
    return { from, to };
  }

  private loadSpending(id: number): void {
    const { from, to } = this.spendingRange();
    this.spending.run(this.api.spendingByCategory(from, to, { accountId: id }));
  }

  private load(id: number): void {
    // Going from one account to another keeps this component; the last one's figures must not
    // sit under the next one's name while it loads.
    for (const state of [
      this.account,
      this.history,
      this.holdings,
      this.recent,
      this.spending,
      this.worked,
      this.quiet,
      this.names,
    ]) {
      state.clear();
    }
    this.picked.set(null);
    this.allCheckpoints.set(false);
    this.allFiles.set(false);
    this.spendingMonth.set(null);
    if (!Number.isInteger(id) || id <= 0) {
      this.account.value.set('missing');
      return;
    }
    const account = this.api
      .account(id)
      .pipe(
        catchError((error: { status?: number }) =>
          error?.status === 404 ? of('missing' as const) : throwError(() => error),
        ),
      );
    this.account.run(account, (value) => {
      if (value === 'missing') return;
      this.history.run(this.api.accountHistory(id));
      this.worked.run(this.api.accountWorkedHistory(id));
      this.reloadQuiet(id);
      this.loadRecent(id);
      this.loadSpending(id);
      if (this.invests()) {
        this.holdings.run(this.api.accountHoldings(id));
        this.names.run(this.api.securityNames());
      }
    });
  }
}
