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
import { accountTypeLabel } from '../../core/account-types';
import { ApiClient } from '../../core/api';
import { booksLabel } from '../../core/books';
import { LoadState } from '../../core/load-state';
import {
  amountClass,
  isoDate,
  money,
  monthLabel,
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
  SpendingByCategory,
  Transaction,
} from '../../core/models';
import { counted } from '../../core/words';
import { SpendingDonutComponent } from '../../shared/spending-donut';
import { HoldingsTableComponent } from '../accounts/holdings-table';
import { ScreenContext } from '../../core/screen-context';

const RECENT = 25;
/** Rows of the two record lists shown before a person asks for the rest. */
const FEW = 8;

/**
 * One account: what it is worth and why, what went through it, and where its records came from.
 *
 * <p>Read-only. Changing an account stays on the Accounts screen, where every other one is. Each
 * request has its own state, so a list that could not be loaded never hides the balance, and an
 * account that is not there is said to be not there rather than drawn as an empty one.
 */
@Component({
  selector: 'app-account',
  imports: [
    RouterLink,
    MatButtonModule,
    MatCardModule,
    MatFormFieldModule,
    MatProgressBarModule,
    MatSelectModule,
    MatTableModule,
    HoldingsTableComponent,
    SpendingDonutComponent,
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

  protected readonly spendingLabel = computed(() => {
    const month = this.spendingMonth();
    return `Spending by category, ${month ? monthLabel(month) : 'the last 12 months'}`;
  });
  /** An investment account mostly buys and sells. It has this card only when it was spent from. */
  protected readonly showsSpending = computed(
    () =>
      !this.invests() ||
      this.spendingMonth() !== null ||
      this.spending.error() !== null ||
      (this.spending.value()?.categories.length ?? 0) > 0,
  );

  protected readonly rows = computed(() => this.recent.value()?.content ?? []);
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
    }
  }

  /** A month whole, or this month and the eleven before it. */
  private loadSpending(id: number): void {
    const month = this.spendingMonth();
    const now = new Date();
    const [year, number] = month ? month.split('-').map(Number) : [];
    const from = month ?? isoDate(new Date(now.getFullYear(), now.getMonth() - 11, 1))!;
    const to = month ? isoDate(new Date(year, number, 0))! : today();
    this.spending.run(this.api.spendingByCategory(from, to, { accountId: id }));
  }

  private load(id: number): void {
    // Going from one account to another keeps this component; the last one's figures must not
    // sit under the next one's name while it loads.
    for (const state of [this.account, this.history, this.holdings, this.recent, this.spending]) {
      state.value.set(null);
    }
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
      this.recent.run(this.api.transactions('1900-01-01', today(), 0, RECENT, { accountId: id }));
      this.loadSpending(id);
      if (this.invests()) {
        this.holdings.run(this.api.accountHoldings(id));
      }
    });
  }
}
