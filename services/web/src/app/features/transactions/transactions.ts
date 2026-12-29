import { Component, ElementRef, Injector, computed, inject, signal } from '@angular/core';
import { toSignal } from '@angular/core/rxjs-interop';
import { FormBuilder, FormGroupDirective, ReactiveFormsModule, Validators } from '@angular/forms';
import { clearAfterSave } from '../../core/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatCheckboxModule } from '@angular/material/checkbox';
import { MatDatepickerModule } from '@angular/material/datepicker';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatMenuModule } from '@angular/material/menu';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { MatSelectModule } from '@angular/material/select';
import { MatSnackBar } from '@angular/material/snack-bar';
import { MatTableModule } from '@angular/material/table';
import { MatTooltipModule } from '@angular/material/tooltip';
import { ActivatedRoute, RouterLink } from '@angular/router';
import { debounceTime } from 'rxjs';
import { ApiClient } from '../../core/api';
import { Assistant } from '../../core/assistant';
import { booksLabel } from '../../core/books';
import { LoadState } from '../../core/load-state';
import { amountClass, isoDate, money, shortDate } from '../../core/money';
import {
  Account,
  Category,
  Direction,
  LedgerEntity,
  Page,
  SpendingByCategory,
  Transaction,
} from '../../core/models';
import { SpendingDonutComponent } from '../../shared/spending-donut';
import { focusOnce } from '../../shared/focus';
import { ScreenContext } from '../../core/screen-context';

/** The two fields a part of a split cannot do without. */
type PartField = 'category' | 'amount';

/** The ledger: browse a date range, add entries, recategorize, delete, and undo a delete. */
@Component({
  selector: 'app-transactions',
  imports: [
    ReactiveFormsModule,
    MatCardModule,
    MatTableModule,
    MatFormFieldModule,
    MatInputModule,
    MatSelectModule,
    MatButtonModule,
    MatIconModule,
    MatCheckboxModule,
    MatDatepickerModule,
    MatMenuModule,
    MatProgressBarModule,
    MatTooltipModule,
    RouterLink,
    SpendingDonutComponent,
  ],
  templateUrl: './transactions.html',
  styleUrl: './transactions.scss',
})
export class TransactionsComponent {
  private readonly api = inject(ApiClient);
  private readonly forms = inject(FormBuilder);
  private readonly snackBar = inject(MatSnackBar);
  private readonly route = inject(ActivatedRoute);
  private readonly injector = inject(Injector);
  private readonly host = inject<ElementRef<HTMLElement>>(ElementRef).nativeElement;
  protected readonly assistant = inject(Assistant);

  /** The entry form is put away until wanted: the page is for the ledger. */
  protected readonly adding = signal(false);

  /** The most rows one request asks for. Shown, so a truncated ledger says it is truncated. */
  protected readonly pageSize = 200;

  protected readonly ledger = new LoadState<Page<Transaction>>('Could not load transactions.');
  /** By category, for exactly what the ledger is asked for: every match, not only the rows listed. */
  protected readonly spending = new LoadState<SpendingByCategory>(
    'Could not load spending by category.',
  );
  protected readonly deleted = new LoadState<Transaction[]>('Could not load deleted transactions.');
  // Behind LoadState like everything else on the screen. A bare `.subscribe()` with no error
  // branch left the account select empty and every ledger row's account a dash when the request
  // failed — indistinguishable from an install with no accounts, on the one screen that enters
  // money by hand.
  protected readonly accounts = new LoadState<Account[]>('Could not load accounts.');
  protected readonly categories = new LoadState<Category[]>('Could not load categories.');
  protected readonly entities = new LoadState<LedgerEntity[]>(
    'Could not load the sets of books. Whose books a row is in cannot be changed until they load.',
  );
  protected readonly entityList = computed(() => this.entities.value() ?? []);
  protected readonly filter = this.forms.nonNullable.group({
    accountId: [null as number | null],
    q: [''],
    category: [null as number | 'none' | null],
  });
  protected readonly accountList = computed(() => this.accounts.value() ?? []);
  protected readonly categoryList = computed(() => this.categories.value() ?? []);
  protected readonly saving = signal(false);
  protected readonly showDeleted = signal(false);
  /** Set when the date range cannot be used; the ledger is left as it was rather than blanked. */
  protected readonly rangeError = signal<string | null>(null);

  protected readonly money = money;
  protected readonly shortDate = shortDate;
  protected readonly booksLabel = booksLabel;
  protected readonly byId = (_: number, row: Transaction) => row.id;
  protected readonly amountClass = amountClass;

  protected readonly rows = computed(() => this.ledger.value()?.content ?? []);
  protected readonly total = computed(() => this.ledger.value()?.totalElements ?? 0);
  protected readonly truncated = computed(() => this.total() > this.rows().length);

  protected readonly columns = ['date', 'description', 'account', 'category', 'amount', 'actions'];
  /** The row whose note is being edited, and what has been typed so far. */
  protected readonly noteRow = signal<number | null>(null);
  protected readonly noteDraft = signal('');
  protected readonly asideDraft = signal(false);
  /** The row whose books are being changed, when it does not already say them. */
  protected readonly booksRow = signal<number | null>(null);
  /** The row being split, and the parts as typed so far. Amounts stay strings: no rounding. */
  protected readonly splitRow = signal<number | null>(null);
  /** The fields somebody has been in and left, and whether they have tried to save. */
  private readonly splitLeft = signal<{ part: number; field: PartField }[]>([]);
  private readonly splitTried = signal(false);
  protected readonly splitDraft = signal<
    { categoryId: number | null; amount: string; ledgerEntityId: number | null }[]
  >([]);
  /** The hand-entered row being corrected, and its fields as typed so far. */
  protected readonly correctRow = signal<number | null>(null);
  protected readonly correctDraft = signal({ transactionDate: '', amount: '', description: '' });
  protected readonly deletedColumns = ['date', 'description', 'account', 'amount', 'actions'];

  protected readonly range = this.forms.nonNullable.group({
    from: [new Date(new Date().getFullYear(), new Date().getMonth(), 1) as Date | null],
    to: [new Date() as Date | null],
  });

  protected readonly form = this.forms.nonNullable.group({
    // Null, not 0. `Validators.required` treats a number as present, zero included, so with no
    // accounts the form was valid, Add was enabled, and the server answered 400 to account 0 —
    // reported here as "Could not save the transaction".
    accountId: [null as number | null, Validators.required],
    transactionDate: [new Date() as Date | null, Validators.required],
    // Kept as a string all the way to the server so the value is never rounded by a JS number.
    // Money is NUMERIC(19,4) / BigDecimal on the other side.
    amount: ['', [Validators.required, Validators.pattern(/^\d+(\.\d{1,4})?$/)]],
    direction: ['debit' as Direction, Validators.required],
    description: ['', Validators.required],
    categoryId: [null as number | null],
    transfer: [false],
    transferAccountId: [null as number | null],
  });

  /** A row in words, for a question about it. */
  protected askedAbout(row: Transaction): string {
    return `${shortDate(row.transactionDate)}, ${row.description}, ${money(row.signedAmount)}`;
  }

  /**
   * Derived from the control's value *stream*, not its `.value`.
   *
   * <p>`computed(() => control.value)` looks right and is silently broken: a reactive form control
   * is not a signal, so there is nothing for `computed` to track — it evaluates once and never
   * again. The visible symptom was ticking "Transfer" and watching the Category field refuse to
   * change, which is the one interaction on this form that has to work.
   */
  protected readonly isTransfer = toSignal(this.form.controls.transfer.valueChanges, {
    initialValue: false,
  });

  private readonly selectedAccountId = toSignal(this.form.controls.accountId.valueChanges, {
    initialValue: this.form.controls.accountId.value,
  });

  private readonly selectedDirection = toSignal(this.form.controls.direction.valueChanges, {
    initialValue: this.form.controls.direction.value,
  });

  /**
   * The other account's label follows the direction. The server records the chosen direction
   * on the account in the Account field and the opposite on the other one, so with "Money in"
   * selected the other account is where the money came FROM. The label said "Moved to" either
   * way, and a transfer entered that way moved both balances the wrong direction — net worth
   * unchanged, nothing visibly broken.
   */
  protected readonly transferLabel = computed(() =>
    this.selectedDirection() === 'credit' ? 'Moved from' : 'Moved to',
  );

  /** Accounts other than the one selected — a transfer needs two distinct sides. */
  protected readonly otherAccounts = computed(() =>
    this.accountList().filter((account) => account.id !== this.selectedAccountId()),
  );

  protected readonly expenseCategories = computed(() =>
    this.categoryList().filter((category) => category.kind === 'expense'),
  );

  protected readonly incomeCategories = computed(() =>
    this.categoryList().filter((category) => category.kind === 'income'),
  );

  constructor() {
    inject(ScreenContext).describe(() => ({
      from: isoDate(this.range.getRawValue().from ?? new Date()),
      to: isoDate(this.range.getRawValue().to ?? new Date()),
      account: this.accountList().find((a) => a.id === this.filter.getRawValue().accountId)?.name,
      search: this.filter.getRawValue().q.trim(),
    }));
    // An empty picker is not a picker. Until the accounts have arrived the control is disabled,
    // so nobody (and no browser test on a slow runner) opens a list with nothing in it and waits
    // for options that were added after the panel opened.
    this.form.controls.accountId.disable({ emitEvent: false });
    this.accounts.run(this.api.accounts(), (accounts) => {
      this.form.controls.accountId.enable({ emitEvent: false });
      if (accounts.length) {
        this.form.patchValue({ accountId: accounts[0].id });
      }
    });
    this.categories.run(this.api.categories());
    this.entities.run(this.api.entities());
    this.filter.valueChanges.pipe(debounceTime(250)).subscribe(() => this.reload());

    // Clearing the category when marking a transfer mirrors the server, which refuses a
    // categorized transfer outright — the budget was already charged at purchase.
    this.form.controls.transfer.valueChanges.subscribe((isTransfer) => {
      if (isTransfer) {
        this.form.patchValue({ categoryId: null }, { emitEvent: false });
      } else {
        this.form.patchValue({ transferAccountId: null }, { emitEvent: false });
      }
    });

    // A period to review, handed over from the dashboard or an account's page.
    const params = this.route.snapshot.queryParamMap;
    const from = parseIso(params.get('from'));
    const to = parseIso(params.get('to'));
    if (from && to) {
      this.range.setValue({ from, to }, { emitEvent: false });
    }
    // One account's page links here for that account alone.
    const accountId = Number(params.get('accountId'));
    if (Number.isInteger(accountId) && accountId > 0) {
      this.filter.patchValue({ accountId }, { emitEvent: false });
    }
    // The dashboard's spending and a slice on an account's page link here for one category.
    const categoryId = Number(params.get('categoryId'));
    if (params.get('uncategorized') === 'true') {
      this.filter.patchValue({ category: 'none' }, { emitEvent: false });
    } else if (Number.isInteger(categoryId) && categoryId > 0) {
      this.filter.patchValue({ category: categoryId }, { emitEvent: false });
    }

    // Debounced: a datepicker fires once per keystroke while typing a date, and each of those
    // used to be a request. Nothing inside reload() throws, which matters — an exception inside
    // this callback tears the subscription down for good, and that is exactly how clearing the
    // From field used to leave the spinner running until a page refresh.
    this.range.valueChanges.pipe(debounceTime(250)).subscribe(() => this.reload());
    this.reload();
  }

  protected spendingLabel(report: SpendingByCategory | null): string {
    return report
      ? `Spending by category, ${shortDate(report.from)} to ${shortDate(report.to)}`
      : 'Spending by category';
  }

  protected accountName(id: number | null): string {
    if (id === null) return '—';
    return this.accountList().find((account) => account.id === id)?.name ?? '—';
  }

  protected categoryName(id: number | null): string {
    if (id === null) return '';
    return this.categoryList().find((category) => category.id === id)?.name ?? '';
  }

  protected reload(then?: () => void): void {
    const { from, to } = this.range.getRawValue();
    const start = isoDate(from);
    const end = isoDate(to);
    if (start === null || end === null) {
      this.rangeError.set('Choose a real date at both ends of the range.');
      return;
    }
    if (start > end) {
      this.rangeError.set('The range ends before it starts.');
      return;
    }
    this.rangeError.set(null);
    const filter = this.filter.getRawValue();
    this.ledger.run(this.api.transactions(start, end, 0, this.pageSize, filter), then);
    this.spending.run(this.api.spendingByCategory(start, end, filter));
    if (this.showDeleted()) {
      this.deleted.run(this.api.deletedTransactions());
    }
  }

  /** One account, a category or a search is on: an empty list then says nothing about the ledger. */
  protected narrowed(): boolean {
    const { accountId, q, category } = this.filter.getRawValue();
    return accountId !== null || category !== null || q.trim() !== '';
  }

  protected pickCategory(category: number | 'none' | null): void {
    this.filter.patchValue({ category });
  }

  protected setDeletedOpen(open: boolean): void {
    if (open === this.showDeleted()) return;
    this.showDeleted.set(open);
    if (open) {
      this.deleted.run(this.api.deletedTransactions());
    }
  }

  protected submit(directive?: FormGroupDirective): void {
    if (this.form.invalid || this.saving()) {
      return;
    }
    const value = this.form.getRawValue();
    const date = isoDate(value.transactionDate);
    if (date === null) {
      this.snackBar.open('Choose a real date.', undefined, { duration: 3500 });
      return;
    }
    if (value.accountId === null) {
      return; // `required` already refuses this; the check narrows the type.
    }
    if (value.transfer && !value.transferAccountId) {
      this.snackBar.open(
        value.direction === 'credit'
          ? 'Choose the account the money came from.'
          : 'Choose the account the money moved to.',
        undefined,
        { duration: 3500 },
      );
      return;
    }

    this.saving.set(true);
    this.api
      .createTransaction({
        accountId: value.accountId,
        transactionDate: date,
        amount: value.amount,
        direction: value.direction,
        description: value.description,
        categoryId: value.transfer ? null : value.categoryId,
        transfer: value.transfer,
        transferAccountId: value.transfer ? value.transferAccountId : null,
      })
      .subscribe({
        next: (legs) => {
          this.saving.set(false);
          // Emptied through the form's directive, so nothing just saved is left in red: that
          // reads as though the save failed.
          clearAfterSave(this.form, directive, {
            ...value,
            amount: '',
            description: '',
            categoryId: null,
          });
          this.reload();
          this.snackBar.open(
            legs.length > 1 ? 'Transfer recorded on both accounts' : 'Transaction added',
            undefined,
            { duration: 2500 },
          );
        },
        error: (error: { status?: number; error?: { detail?: string | null } | null }) => {
          this.saving.set(false);
          this.snackBar.open(
            error?.status === 409
              ? 'An identical transaction is already recorded for that day. If this is a second one, add something to the description that tells them apart.'
              : error?.error?.detail || 'Could not save the transaction.',
            undefined,
            { duration: 6000 },
          );
        },
      });
  }

  /**
   * Loads the ledger again after something was done to a row, and leaves the keyboard on that row's
   * menu; on the one that took its place when the row has gone.
   */
  private reloadFrom(row: Transaction): void {
    const place = this.rows().findIndex((r) => r.id === row.id);
    this.reload(() => this.toRow(row.id, place));
  }

  protected toRow(id: number, place = 0): void {
    focusOnce(this.injector, () => {
      // Somebody who has gone on to something else is left there.
      const now = document.activeElement;
      if (now && now !== document.body && !now.closest('[data-row]')) return null;
      const near = this.rows()[Math.min(Math.max(place, 0), this.rows().length - 1)];
      return this.menuOf(id) ?? (near ? this.menuOf(near.id) : null);
    });
  }

  private menuOf(id: number): HTMLElement | null {
    return this.host.querySelector(`[data-row="${id}"] .more`);
  }

  /** Into the editor just opened in a row. */
  private intoRow(id: number, field: string): void {
    focusOnce(this.injector, () => this.host.querySelector(`[data-row="${id}"] ${field}`));
  }

  protected noteWords(row: Transaction): string {
    if (row.note) return 'Edit the note';
    return row.transfer || row.categoryId !== null ? 'Add a note' : 'Add a note, or set aside';
  }

  protected askBooks(row: Transaction): void {
    this.booksRow.set(row.id);
    this.intoRow(row.id, '.books');
  }

  protected recategorize(row: Transaction, categoryId: number | null): void {
    const place = this.rows().findIndex((r) => r.id === row.id);
    this.api.categorize(row.id, categoryId).subscribe({
      // A row that has left a list of one category takes the keyboard with it: on to the next one's.
      next: () =>
        this.reload(() =>
          focusOnce(this.injector, () => {
            const next = this.rows()[Math.min(place, this.rows().length - 1)];
            return document.activeElement === document.body && next
              ? this.host.querySelector<HTMLElement>(`[data-row="${next.id}"] .inline-select`)
              : null;
          }),
        ),
      error: (error: { status?: number }) => {
        // 422 is the double-count rule: a transfer may never carry a category.
        this.snackBar.open(
          error?.status === 422
            ? 'Transfers are not categorized: the budget was charged when the purchase happened.'
            : 'Could not change the category.',
          undefined,
          { duration: 5000 },
        );
        // Reload on failure too. The select is bound one-way, so without this it kept showing
        // the category the server had just refused — the message said no, the row said yes.
        this.reload();
      },
    });
  }

  protected editNote(row: Transaction): void {
    this.noteDraft.set(row.note ?? '');
    this.asideDraft.set(row.setAside === true);
    this.correctRow.set(null);
    this.noteRow.set(row.id);
    this.intoRow(row.id, '.note-input');
  }

  /**
   * Saves the note, and for a row still waiting for a category whether it is set aside. A decided
   * row is never asked to be set aside: the server would refuse, and there is nothing to come
   * back to.
   */
  protected saveNote(row: Transaction): void {
    const waiting = !row.transfer && row.categoryId === null;
    const body = waiting
      ? { note: this.noteDraft(), setAside: this.asideDraft() }
      : { note: this.noteDraft() };
    this.api.setNote(row.id, body).subscribe({
      next: () => {
        this.noteRow.set(null);
        this.reloadFrom(row);
      },
      error: (error: { error?: { detail?: string | null } | null }) =>
        this.snackBar.open(error?.error?.detail || 'Could not save the note.', undefined, {
          duration: 5000,
        }),
    });
  }

  /**
   * Only a row typed by hand can be corrected: an imported one is what the bank said. A two-sided
   * transfer is removed and entered again, or its other side would still say the old thing.
   */
  protected canCorrect(row: Transaction): boolean {
    return row.source === 'manual' && row.transferGroupId === null;
  }

  /** The row's fields as the editor first shows them, and what a change is measured against. */
  private static fields(row: Transaction) {
    // Cents, unless the row was entered with more places than that: rounding here would show an
    // amount the row does not have.
    const places = (String(row.amount).split('.')[1] ?? '').length;
    return {
      transactionDate: row.transactionDate,
      amount: places > 2 ? String(row.amount) : row.amount.toFixed(2),
      description: row.description,
    };
  }

  protected editCorrection(row: Transaction): void {
    this.correctDraft.set(TransactionsComponent.fields(row));
    this.noteRow.set(null);
    this.splitRow.set(null);
    this.correctRow.set(row.id);
    this.intoRow(row.id, '.correct-date');
  }

  protected setCorrection(change: {
    transactionDate?: string;
    amount?: string;
    description?: string;
  }): void {
    this.correctDraft.update((draft) => ({ ...draft, ...change }));
  }

  /** What is wrong with the correction as typed, in words, or null when it can be saved. */
  protected readonly correctProblem = computed(() => {
    const draft = this.correctDraft();
    if (parseIso(draft.transactionDate) === null) {
      return 'Choose a real date.';
    }
    // The same amounts the entry form takes.
    const amount = draft.amount.trim();
    if (!/^\d+(\.\d{1,4})?$/.test(amount) || !/[1-9]/.test(amount)) {
      return 'A transaction needs an amount above zero.';
    }
    return draft.description.trim() ? null : 'A transaction needs a description.';
  });

  /** Sends only what was changed, so a field nobody touched cannot be altered by the trip. */
  protected saveCorrection(row: Transaction): void {
    if (this.correctProblem()) {
      return;
    }
    const was = TransactionsComponent.fields(row);
    const draft = this.correctDraft();
    const amount = draft.amount.trim();
    const description = draft.description.trim();
    const body = {
      ...(draft.transactionDate !== was.transactionDate
        ? { transactionDate: draft.transactionDate }
        : {}),
      ...(amount !== was.amount ? { amount } : {}),
      ...(description !== was.description.trim() ? { description } : {}),
    };
    if (Object.keys(body).length === 0) {
      this.correctRow.set(null);
      this.toRow(row.id);
      return;
    }
    this.api.updateTransaction(row.id, body).subscribe({
      next: () => {
        this.correctRow.set(null);
        this.reloadFrom(row);
      },
      error: (error: { error?: { detail?: string | null } | null }) =>
        this.snackBar.open(error?.error?.detail || 'Could not save the correction.', undefined, {
          duration: 6000,
        }),
    });
  }

  protected entityName(id: number | null | undefined): string {
    return this.entityList().find((entity) => entity.id === id)?.name ?? '';
  }

  /** Opens the split editor on what the row has now, or on one empty part. */
  protected editSplit(row: Transaction): void {
    const parts = (row.splits ?? []).map((s) => ({
      categoryId: s.categoryId as number | null,
      amount: s.amount.toFixed(2),
      ledgerEntityId: s.ledgerEntityId ?? null,
    }));
    this.splitDraft.set(
      parts.length ? parts : [{ categoryId: null, amount: '', ledgerEntityId: null }],
    );
    this.splitLeft.set([]);
    this.splitTried.set(false);
    this.noteRow.set(null);
    this.correctRow.set(null);
    this.splitRow.set(row.id);
    this.intoRow(row.id, '.split-editor select, .split-editor button');
  }

  protected addPart(): void {
    this.splitDraft.update((parts) => [
      ...parts,
      { categoryId: null, amount: '', ledgerEntityId: null },
    ]);
  }

  protected removePart(index: number): void {
    this.splitDraft.update((parts) => parts.filter((_, i) => i !== index));
    // The parts after it move up one, and what was left empty in each goes with it.
    this.splitLeft.update((left) =>
      left
        .filter((l) => l.part !== index)
        .map((l) => (l.part > index ? { ...l, part: l.part - 1 } : l)),
    );
  }

  protected setPart(
    index: number,
    change: { categoryId?: number | null; amount?: string; ledgerEntityId?: number | null },
  ): void {
    this.splitDraft.update((parts) => parts.map((p, i) => (i === index ? { ...p, ...change } : p)));
  }

  /** Dollars and cents typed as text, in whole cents; null when it is not an amount. */
  private static cents(text: string): number | null {
    const match = /^(\d+)(?:\.(\d{1,2}))?$/.exec(text.trim());
    return match ? Number(match[1]) * 100 + Number((match[2] ?? '').padEnd(2, '0')) : null;
  }

  /**
   * What to say is wrong. A field nobody has got to yet is not wrong: it is said once somebody has
   * left it, or has tried to save.
   */
  protected splitProblem(row: Transaction): string | null {
    const problem = this.splitWrong(row);
    const unfinished = problem?.unfinished;
    if (!problem || (unfinished && !this.splitTried() && !this.hasLeft(unfinished))) return null;
    return problem.text;
  }

  protected leavePart(part: number, field: PartField): void {
    this.splitLeft.update((left) => [...left, { part, field }]);
  }

  private hasLeft({ part, field }: { part: number; field: PartField }): boolean {
    return this.splitLeft().some((l) => l.part === part && l.field === field);
  }

  /**
   * What is wrong with the parts as typed, or null when they can be saved. The server holds the same
   * rules; this is so the sentence appears before the request, not after.
   */
  private splitWrong(
    row: Transaction,
  ): { text: string; unfinished?: { part: number; field: PartField } } | null {
    let carved = 0;
    const seen = new Set<string>();
    for (const [i, part] of this.splitDraft().entries()) {
      if (part.categoryId === null) {
        return {
          text: 'Choose a category for each part.',
          unfinished: { part: i, field: 'category' },
        };
      }
      // Books that are the row's own are no books of the part's.
      const elsewhere =
        part.ledgerEntityId !== null && part.ledgerEntityId !== row.ledgerEntityId
          ? part.ledgerEntityId
          : 0;
      const key = `${part.categoryId}:${elsewhere}`;
      if (!elsewhere && part.categoryId === row.categoryId) {
        return {
          text: `${this.categoryName(row.categoryId)} keeps whatever the parts leave, so it is not listed as a part.`,
        };
      }
      if (seen.has(key)) {
        return { text: `${this.categoryName(part.categoryId)} is listed twice.` };
      }
      seen.add(key);
      const cents = TransactionsComponent.cents(part.amount);
      if (cents === null || cents === 0) {
        return {
          text: 'Each part needs an amount in dollars and cents, above zero.',
          // Words where an amount goes are wrong as soon as they are typed.
          ...(part.amount.trim() ? {} : { unfinished: { part: i, field: 'amount' as const } }),
        };
      }
      carved += cents;
    }
    if (this.splitDraft().length && carved >= Math.round(row.amount * 100)) {
      return {
        text: `The parts must leave something for ${this.categoryName(row.categoryId)}. To move all of it, change the category instead.`,
      };
    }
    return null;
  }

  /** What the row's own category would keep, from the parts as typed. */
  protected splitRemainder(row: Transaction): number {
    const carved = this.splitDraft().reduce(
      (sum, part) => sum + (TransactionsComponent.cents(part.amount) ?? 0),
      0,
    );
    return (Math.round(row.amount * 100) - carved) / 100;
  }

  protected saveSplit(row: Transaction): void {
    this.splitTried.set(true);
    if (this.splitWrong(row)) {
      return;
    }
    const parts = this.splitDraft().map((p) => ({
      categoryId: p.categoryId as number,
      amount: p.amount.trim(),
      ...(p.ledgerEntityId !== null && p.ledgerEntityId !== row.ledgerEntityId
        ? { ledgerEntityId: p.ledgerEntityId }
        : {}),
    }));
    this.api.splitTransaction(row.id, parts).subscribe({
      next: () => {
        this.splitRow.set(null);
        this.reloadFrom(row);
      },
      error: (error: { error?: { detail?: string | null } | null }) =>
        this.snackBar.open(error?.error?.detail || 'Could not save the split.', undefined, {
          duration: 6000,
        }),
    });
  }

  protected markTransfer(row: Transaction): void {
    this.api.setTransfer(row.id, true).subscribe({
      next: () => {
        this.reloadFrom(row);
        this.snackBar.open('Marked as a transfer. It no longer counts as spending.', undefined, {
          duration: 4000,
        });
      },
      error: () => this.snackBar.open('Could not change that.', undefined, { duration: 5000 }),
    });
  }

  /**
   * Whether a row says whose books it is in: when they are not its account's own, or when someone
   * has asked to change them.
   */
  protected showsBooks(row: Transaction): boolean {
    if (this.entityList().length < 2) return false;
    if (this.booksRow() === row.id) return true;
    const account = this.accountList().find((a) => a.id === row.accountId);
    return account !== undefined && account.ledgerEntityId !== row.ledgerEntityId;
  }

  /** Counts the row in another set of books. The account it was paid from does not change. */
  protected setBooks(row: Transaction, ledgerEntityId: number): void {
    this.api.setBooks(row.id, ledgerEntityId).subscribe({
      next: () => {
        this.booksRow.set(null);
        this.reloadFrom(row);
      },
      error: (error: { error?: { detail?: string | null } | null }) => {
        this.snackBar.open(error?.error?.detail || 'Could not change the books.', undefined, {
          duration: 5000,
        });
        this.reload();
      },
    });
  }

  /**
   * Says a row is not a transfer after all — a Zelle to a plumber the importer or a rule read as
   * money moving between accounts. Until the API had a way back, the CHECK constraint kept such a
   * row uncategorizable for good.
   */
  protected unmarkTransfer(row: Transaction): void {
    this.api.setTransfer(row.id, false).subscribe({
      next: () => {
        this.reloadFrom(row);
        this.snackBar.open('Marked as spending. It is back in the review queue.', undefined, {
          duration: 4000,
        });
      },
      error: (error: { error?: { detail?: string | null } | null }) => {
        this.snackBar.open(error?.error?.detail || 'Could not change that.', undefined, {
          duration: 5000,
        });
      },
    });
  }

  /**
   * Deletes, and offers to undo in the same breath.
   *
   * <p>Deletion is soft on the server and every leg of a transfer goes together, so this is
   * reversible — which is what makes an undo action honest rather than a promise. The snackbar
   * carries it; a blocking "are you sure?" would interrupt every delete to guard against the rare
   * one that was a mistake, when the mistake can simply be undone.
   */
  protected remove(row: Transaction): void {
    this.api.deleteTransaction(row.id).subscribe({
      next: () => {
        this.reloadFrom(row);
        const notice = this.snackBar.open(
          row.transferGroupId ? 'Transfer removed from both accounts' : 'Transaction removed',
          'Undo',
          { duration: 8000 },
        );
        notice.onAction().subscribe(() => this.restore(row));
      },
      error: () => this.snackBar.open('Could not remove it.', undefined, { duration: 4000 }),
    });
  }

  protected restore(row: Transaction): void {
    this.api.restoreTransaction(row.id).subscribe({
      next: (legs) => {
        this.reload();
        this.snackBar.open(
          legs.length > 1 ? 'Transfer restored on both accounts' : 'Transaction restored',
          undefined,
          { duration: 2500 },
        );
      },
      error: () => this.snackBar.open('Could not restore it.', undefined, { duration: 4000 }),
    });
  }
}

/** A yyyy-mm-dd query parameter as a local Date, or null for anything else. */
function parseIso(value: string | null): Date | null {
  if (!value || !/^\d{4}-\d{2}-\d{2}$/.test(value)) return null;
  const [year, month, day] = value.split('-').map(Number);
  const date = new Date(year, month - 1, day);
  return Number.isFinite(date.getTime()) ? date : null;
}
