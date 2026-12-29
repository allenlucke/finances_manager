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
import { FormBuilder, FormGroupDirective, ReactiveFormsModule, Validators } from '@angular/forms';
import { clearAfterSave } from '../../core/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatCheckboxModule } from '@angular/material/checkbox';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatMenuModule } from '@angular/material/menu';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { MatSelectModule } from '@angular/material/select';
import { MatSnackBar } from '@angular/material/snack-bar';
import { MatTableModule } from '@angular/material/table';
import { Observable } from 'rxjs';
import { RouterLink } from '@angular/router';
import { ACCOUNT_TYPES, accountTypeLabel, owedType } from '../../core/account-types';
import { ApiClient } from '../../core/api';
import { booksLabel } from '../../core/books';
import { LoadState } from '../../core/load-state';
import { amountClass, money, shortDate, shortMoment, sumMoney, today } from '../../core/money';
import { Account, Holding, LedgerEntity, NetWorthRow } from '../../core/models';
import { focusOnce } from '../../shared/focus';
import { AccountGroup, groupAccounts } from './account-groups';
import { BooksCardComponent } from './books-card';
import { HoldingsTableComponent } from './holdings-table';

/**
 * Every account by kind, with a total for each kind: what is owned, what is owed, and apart from them
 * what is held for someone else. Correcting one opens above the list; what is seldom needed is folded.
 */
@Component({
  selector: 'app-accounts',
  imports: [
    ReactiveFormsModule,
    RouterLink,
    BooksCardComponent,
    HoldingsTableComponent,
    MatCardModule,
    MatTableModule,
    MatCheckboxModule,
    MatFormFieldModule,
    MatInputModule,
    MatSelectModule,
    MatButtonModule,
    MatIconModule,
    MatMenuModule,
    MatProgressBarModule,
  ],
  templateUrl: './accounts.html',
  styleUrl: './accounts.scss',
})
export class AccountsComponent {
  private readonly api = inject(ApiClient);
  private readonly forms = inject(FormBuilder);
  private readonly snackBar = inject(MatSnackBar);
  private readonly injector = inject(Injector);
  private readonly host = inject<ElementRef<HTMLElement>>(ElementRef).nativeElement;
  private readonly editCard = viewChild('editCard', { read: ElementRef<HTMLElement> });

  protected readonly accounts = new LoadState<Account[]>('Could not load accounts.');
  protected readonly entities = new LoadState<LedgerEntity[]>('Could not load the sets of books.');
  protected readonly netWorth = new LoadState<NetWorthRow[]>('Could not load net worth.');
  protected readonly holdings = new LoadState<Holding[]>('Could not load holdings.');
  protected readonly saving = signal(false);
  protected readonly money = money;
  protected readonly shortDate = shortDate;
  protected readonly shortMoment = shortMoment;
  protected readonly booksLabel = booksLabel;
  protected readonly amountClass = amountClass;

  protected readonly accountTypes = ACCOUNT_TYPES;
  protected readonly typeLabel = accountTypeLabel;

  protected readonly columns = ['name', 'type', 'entity', 'from', 'balance', 'actions'];
  protected readonly byId = (_: number, account: Account) => account.id;
  protected readonly addOpen = signal(false);
  protected readonly holdingsOpen = signal(false);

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
    /** Empty for not known. */
    openedOn: [''],
    /** What a debt is secured by. Asked only while the kind chosen above is one that is owed. */
    securedByAccountId: [null as number | null],
    /** A last four it used to have, to add, and why it changed. */
    formerMask: ['', Validators.pattern(/^\d{1,4}$/)],
    formerNote: ['', Validators.maxLength(300)],
  });
  /** Earlier numbers to take off when the form is saved. Until then nothing has changed. */
  protected readonly takingOff = signal<string[]>([]);
  protected readonly keptNumbers = computed(() =>
    (this.editing()?.formerMasks ?? []).filter((f) => !this.takingOff().includes(f.mask)),
  );
  protected readonly owedType = owedType;
  protected readonly balanceForm = this.forms.nonNullable.group({
    // A string to the server, like every amount. The sign is ours to add: people know what they
    // owe, not which way this ledger writes it.
    amount: ['', [Validators.required, Validators.pattern(/^\d+(\.\d{1,2})?$/)]],
    asOf: [today(), Validators.required],
  });

  protected owes(account: Account): boolean {
    return owedType(account.accountType);
  }

  protected edit(shown: Account): void {
    // As it is now: a menu can still hold the row as it was before the last save.
    const account = this.accounts.value()?.find((a) => a.id === shown.id) ?? shown;
    this.notice.set(null);
    this.editing.set(account);
    this.takingOff.set([]);
    this.editForm.reset({
      name: account.name,
      accountType: account.accountType,
      ledgerEntityId: account.ledgerEntityId,
      mask: account.mask ?? '',
      owner: account.owner ?? '',
      active: account.active,
      openedOn: account.openedOn ?? '',
      securedByAccountId: account.securedByAccountId,
      formerMask: '',
      formerNote: '',
    });
    this.balanceForm.reset({ amount: '', asOf: today() });
    // It opens above the list, so without this pressing Edit far down one looked like nothing had
    // happened.
    afterNextRender(() => this.editCard()?.nativeElement.scrollIntoView?.({ block: 'start' }), {
      injector: this.injector,
    });
    focusOnce(this.injector, () => this.editCard()?.nativeElement.querySelector('input'), {
      preventScroll: true,
    });
  }

  /** The keyboard goes back to the row it came from. */
  protected closeEdit(): void {
    const id = this.editing()?.id;
    this.editing.set(null);
    focusOnce(this.injector, () =>
      this.host.querySelector<HTMLElement>(`[data-account="${id}"] .more`),
    );
  }

  protected takeOff(mask: string): void {
    this.takingOff.update((masks) => [...masks, mask]);
  }

  /**
   * What it can be secured by: what is owned in the books chosen in the form. The one it has now
   * stays on the list whatever is chosen, so a change that breaks the tie is refused in words and
   * not dropped without any.
   */
  protected securities(account: Account): Account[] {
    const books = this.editForm.controls.ledgerEntityId.value;
    return (this.accounts.value() ?? []).filter(
      (a) =>
        a.id === account.securedByAccountId ||
        (a.id !== account.id && a.active && !this.owes(a) && a.ledgerEntityId === books),
    );
  }

  protected saveEdit(): void {
    const account = this.editing();
    if (!account || this.editForm.invalid || this.saving()) return;
    const { securedByAccountId, openedOn, formerMask, formerNote, ...fields } =
      this.editForm.getRawValue();
    const securedBy = owedType(fields.accountType) ? securedByAccountId : null;
    const change =
      securedBy === account.securedByAccountId
        ? {}
        : securedBy === null
          ? { unsecured: true }
          : { securedByAccountId: securedBy };
    const opened =
      openedOn === (account.openedOn ?? '')
        ? {}
        : openedOn
          ? { openedOn }
          : { openedNotKnown: true as const };
    const earlier = {
      ...(formerMask
        ? { addFormerMask: { mask: formerMask, note: formerNote.trim() || null } }
        : {}),
      ...(this.takingOff().length ? { removeFormerMasks: this.takingOff() } : {}),
    };
    this.finish(
      this.api.updateAccount(account.id, { ...fields, ...change, ...opened, ...earlier }),
      'Account saved',
    );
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
        this.closeEdit();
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

  protected readonly heldForOthers = computed(
    () => this.netWorth.value()?.find((row) => row.ledgerEntityId === null)?.heldForOthers || null,
  );

  protected readonly groups = computed(() =>
    groupAccounts(
      this.accounts.value() ?? [],
      this.entities.error() ? null : this.entities.value(),
    ),
  );
  /** The totals of the groups under them, added up: together they are the net worth beside them. */
  protected readonly owned = computed(() => this.sumOf((g) => !g.owed));
  protected readonly owed = computed(() => {
    const total = this.sumOf((g) => g.owed);
    return total === null ? null : -total;
  });
  private readonly longest = computed(() =>
    Math.max(...this.groups().map((g) => Math.abs(g.total ?? 0))),
  );

  private sumOf(which: (group: AccountGroup) => boolean): number | null {
    if (this.accounts.error() || this.accounts.value() === null) return null;
    const totals = this.groups()
      .filter((g) => !g.held && which(g))
      .map((g) => g.total);
    return totals.includes(null) ? null : sumMoney(totals as number[]);
  }

  /** How far a group's bar goes, as a share of the longest. */
  protected reach(group: AccountGroup): number {
    const total = group.owed ? -(group.total ?? 0) : (group.total ?? 0);
    return total > 0 ? (total / this.longest()) * 100 : 0;
  }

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

  protected submit(directive?: FormGroupDirective): void {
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
          clearAfterSave(this.form, directive, { ...value, name: '', mask: '' });
          this.reload();
          this.snackBar.open('Account added', undefined, { duration: 2500 });
        },
        error: (error: { status?: number; error?: { detail?: string | null } | null }) => {
          this.saving.set(false);
          const refusal = error?.status === 422 ? error.error?.detail : null;
          // 409 is the entity-scoped unique name constraint, which is a real answer rather than
          // a bug: two accounts in the same entity may not share a name.
          this.snackBar.open(
            error?.status === 409
              ? 'An account with that name already exists for this entity.'
              : (refusal ?? 'Could not add the account.'),
            refusal ? 'Close' : undefined,
            // A refusal says what to do about it, which takes longer to read than four seconds.
            { duration: refusal ? 0 : 4000 },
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
