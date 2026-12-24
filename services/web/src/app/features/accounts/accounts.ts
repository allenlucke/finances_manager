import {
  Component,
  ElementRef,
  Injector,
  afterNextRender,
  computed,
  inject,
  signal,
  viewChild,
} from '@angular/core';
import { FormBuilder, ReactiveFormsModule, Validators } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatCheckboxModule } from '@angular/material/checkbox';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { MatSelectModule } from '@angular/material/select';
import { MatSnackBar } from '@angular/material/snack-bar';
import { MatTableModule } from '@angular/material/table';
import { MatTooltipModule } from '@angular/material/tooltip';
import { Observable } from 'rxjs';
import { ApiClient } from '../../core/api';
import { booksLabel } from '../../core/books';
import { LoadState } from '../../core/load-state';
import { amountClass, money, shortDate, today } from '../../core/money';
import { Account, Holding, LedgerEntity, NetWorthRow } from '../../core/models';
import { BooksCardComponent } from './books-card';

/** Accounts and their balances, what each brokerage holds, and the form to add an account. */
@Component({
  selector: 'app-accounts',
  imports: [
    ReactiveFormsModule,
    BooksCardComponent,
    MatCardModule,
    MatTableModule,
    MatCheckboxModule,
    MatFormFieldModule,
    MatInputModule,
    MatSelectModule,
    MatButtonModule,
    MatIconModule,
    MatProgressBarModule,
    MatTooltipModule,
  ],
  templateUrl: './accounts.html',
  styleUrl: './accounts.scss',
})
export class AccountsComponent {
  private readonly api = inject(ApiClient);
  private readonly forms = inject(FormBuilder);
  private readonly snackBar = inject(MatSnackBar);
  private readonly injector = inject(Injector);
  private readonly editCard = viewChild('editCard', { read: ElementRef<HTMLElement> });

  protected readonly accounts = new LoadState<Account[]>('Could not load accounts.');
  protected readonly entities = new LoadState<LedgerEntity[]>('Could not load the sets of books.');
  protected readonly netWorth = new LoadState<NetWorthRow[]>('Could not load net worth.');
  protected readonly holdings = new LoadState<Holding[]>('Could not load holdings.');
  protected readonly saving = signal(false);
  protected readonly money = money;
  protected readonly shortDate = shortDate;
  protected readonly booksLabel = booksLabel;
  protected readonly amountClass = amountClass;

  /**
   * Values mirror the `account_type` CHECK constraint in V2 exactly.
   *
   * <p>Lowercase on purpose: the same spelling crosses Postgres, Java, the Python service and this
   * client. Sending the Java constant name worked only by accident of Jackson's default binding.
   */
  protected readonly accountTypes = [
    { value: 'checking', label: 'Checking' },
    { value: 'savings', label: 'Savings' },
    { value: 'credit_card', label: 'Credit card' },
    { value: 'brokerage', label: 'Brokerage' },
    { value: 'retirement', label: 'Retirement (401k, IRA)' },
    { value: 'property', label: 'Property (home, car)' },
    { value: 'loan', label: 'Loan or mortgage' },
    { value: 'cash', label: 'Cash' },
  ];

  protected readonly columns = ['name', 'type', 'entity', 'balance', 'actions'];
  protected readonly holdingColumns = ['symbol', 'quantity', 'price', 'value', 'gain'];

  protected readonly form = this.forms.nonNullable.group({
    name: ['', [Validators.required, Validators.maxLength(160)]],
    accountType: ['checking', Validators.required],
    // Null, not 0: `required` accepts a zero, and an id of 0 is a 400 the person cannot read.
    ledgerEntityId: [null as number | null, Validators.required],
    // Last four only: docs/SECURITY.md is explicit that full account numbers are not stored
    // without a concrete reason.
    mask: ['', [Validators.pattern(/^\d{0,4}$/)]],
    owner: ['', Validators.maxLength(60)],
  });

  /** The account being corrected, and the one whose balance is being stated. One at a time. */
  protected readonly editing = signal<Account | null>(null);
  protected readonly notice = signal<string | null>(null);
  protected readonly editForm = this.forms.nonNullable.group({
    name: ['', [Validators.required, Validators.maxLength(160)]],
    accountType: ['', Validators.required],
    ledgerEntityId: [0, Validators.required],
    mask: ['', Validators.pattern(/^\d{0,4}$/)],
    owner: ['', Validators.maxLength(60)],
    active: [true],
  });
  protected readonly balanceForm = this.forms.nonNullable.group({
    // A string to the server, like every amount. The sign is ours to add: people know what they
    // owe, not which way this ledger writes it.
    amount: ['', [Validators.required, Validators.pattern(/^\d+(\.\d{1,2})?$/)]],
    asOf: [today(), Validators.required],
  });

  protected owes(account: Account): boolean {
    return account.accountType === 'credit_card' || account.accountType === 'loan';
  }

  protected typeLabel(value: string): string {
    return this.accountTypes.find((t) => t.value === value)?.label ?? value.replace('_', ' ');
  }

  protected edit(account: Account): void {
    this.notice.set(null);
    this.editing.set(account);
    this.editForm.reset({
      name: account.name,
      accountType: account.accountType,
      ledgerEntityId: account.ledgerEntityId,
      mask: account.mask ?? '',
      owner: account.owner ?? '',
      active: account.active,
    });
    this.balanceForm.reset({ amount: '', asOf: today() });
    // On a phone the editor opens below the whole list, so without this pressing Edit looked like
    // nothing had happened.
    afterNextRender(() => this.editCard()?.nativeElement.scrollIntoView?.({ block: 'nearest' }), {
      injector: this.injector,
    });
  }

  protected saveEdit(): void {
    const account = this.editing();
    if (!account || this.editForm.invalid || this.saving()) return;
    this.finish(this.api.updateAccount(account.id, this.editForm.getRawValue()), 'Account saved');
  }

  protected saveBalance(): void {
    const account = this.editing();
    if (!account || this.balanceForm.invalid || this.saving()) return;
    const { amount, asOf } = this.balanceForm.getRawValue();
    const signed = this.owes(account) && Number(amount) !== 0 ? `-${amount}` : amount;
    this.finish(this.api.stateBalance(account.id, signed, asOf), 'Balance saved');
  }

  private finish(request: Observable<Account>, done: string): void {
    this.saving.set(true);
    request.subscribe({
      next: () => {
        this.saving.set(false);
        this.editing.set(null);
        this.notice.set(null);
        this.reload();
        this.snackBar.open(done, undefined, { duration: 2500 });
      },
      error: (error: { status?: number; error?: { detail?: string | null } | null }) => {
        this.saving.set(false);
        this.notice.set(
          error?.status === 409
            ? 'Another account in the same books already has that name.'
            : error?.error?.detail || 'Could not save that.',
        );
      },
    });
  }

  /**
   * From the API, not summed here. The first version did `reduce((sum, a) => sum + Number(a.balance))`
   * in the browser — float arithmetic on money, forbidden by the model file's own comment, and a
   * second net worth that could disagree with the dashboard's. The server has one figure, computed
   * in NUMERIC(19,4); this shows it.
   */
  protected readonly combined = computed(
    () => this.netWorth.value()?.find((row) => row.ledgerEntityId === null)?.netWorth ?? null,
  );

  /** Holdings grouped by the account that holds them, in account order. */
  protected readonly holdingsByAccount = computed(() => {
    const byId = new Map<number, Holding[]>();
    for (const holding of this.holdings.value() ?? []) {
      byId.set(holding.accountId, [...(byId.get(holding.accountId) ?? []), holding]);
    }
    return (this.accounts.value() ?? [])
      .filter((account) => byId.has(account.id))
      .map((account) => ({
        account,
        asOf: byId.get(account.id)![0].asOf,
        rows: byId.get(account.id)!,
      }));
  });

  constructor() {
    this.loadBooks();
    this.reload();
  }

  /** Every picker on the screen reads this one list, so loading it again is all a change needs. */
  protected loadBooks(): void {
    this.entities.run(this.api.entities(), (entities) => {
      const personal = entities.find((e) => e.kind === 'personal') ?? entities[0];
      // Only a form nobody has answered yet: books added while one is half filled in do not
      // change which books it says.
      if (personal && this.form.controls.ledgerEntityId.value === null) {
        this.form.patchValue({ ledgerEntityId: personal.id });
      }
    });
  }

  protected entityName(id: number): string {
    return this.entities.value()?.find((entity) => entity.id === id)?.name ?? '—';
  }

  protected submit(): void {
    if (this.form.invalid || this.saving()) {
      return;
    }
    const value = this.form.getRawValue();
    if (value.ledgerEntityId === null) {
      return; // `required` already refuses this; the check narrows the type.
    }
    this.saving.set(true);

    this.api
      .createAccount({
        name: value.name,
        accountType: value.accountType,
        ledgerEntityId: value.ledgerEntityId,
        mask: value.mask || null,
        owner: value.owner || null,
      })
      .subscribe({
        next: () => {
          this.saving.set(false);
          // reset, not patchValue: patching leaves the controls touched, so "required" flashes
          // red on a field the person just submitted successfully.
          this.form.controls.name.reset('');
          this.form.controls.mask.reset('');
          this.reload();
          this.snackBar.open('Account added', undefined, { duration: 2500 });
        },
        error: (error: { status?: number }) => {
          this.saving.set(false);
          // 409 is the entity-scoped unique name constraint, which is a real answer rather than
          // a bug: two accounts in the same entity may not share a name.
          this.snackBar.open(
            error?.status === 409
              ? 'An account with that name already exists for this entity.'
              : 'Could not add the account.',
            undefined,
            { duration: 4000 },
          );
        },
      });
  }

  private reload(): void {
    this.accounts.run(this.api.accounts());
    this.netWorth.run(this.api.netWorth());
    this.holdings.run(this.api.holdings());
  }
}
