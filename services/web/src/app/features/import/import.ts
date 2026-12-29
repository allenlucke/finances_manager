import { NgTemplateOutlet } from '@angular/common';
import { Component, ElementRef, Injector, computed, inject, signal } from '@angular/core';
import { toSignal } from '@angular/core/rxjs-interop';
import { FormBuilder, ReactiveFormsModule, Validators } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatCheckboxModule } from '@angular/material/checkbox';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatMenuModule } from '@angular/material/menu';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { MatSelectModule } from '@angular/material/select';
import { MatSnackBar } from '@angular/material/snack-bar';
import { MatTableModule } from '@angular/material/table';
import { MatTooltipModule } from '@angular/material/tooltip';
import { RouterLink } from '@angular/router';
import { firstValueFrom } from 'rxjs';
import { ApiClient } from '../../core/api';
import { counted } from '../../core/words';
import { LoadState } from '../../core/load-state';
import {
  Account,
  CategorizationStats,
  Category,
  HistoryGap,
  ImportResult,
  LedgerEntity,
  Page,
  Suggestion,
  Transaction,
} from '../../core/models';
import { amountClass, money, shortDate, shortMoment } from '../../core/money';
import { QuietGapComponent } from '../findings/quiet-gap';
import { AskAboutComponent } from '../../shared/ask-about';
import { focusOnce } from '../../shared/focus';

const REVIEW_FIRST = 10;
const BATCHES_FIRST = 5;

/**
 * Statement import, positions import, and the queue of rows the importer could not categorize.
 *
 * <p>The result is reported as applied-versus-duplicate rather than a bare success, because the
 * interesting answer when you re-import an overlapping statement is "nothing changed" — and a
 * message that just says "imported" would leave you wondering whether it doubled everything.
 */
@Component({
  selector: 'app-import',
  imports: [
    NgTemplateOutlet,
    MatMenuModule,
    ReactiveFormsModule,
    RouterLink,
    MatCardModule,
    MatCheckboxModule,
    MatTableModule,
    MatFormFieldModule,
    MatSelectModule,
    MatButtonModule,
    MatIconModule,
    MatProgressBarModule,
    MatTooltipModule,
    AskAboutComponent,
    QuietGapComponent,
  ],
  templateUrl: './import.html',
  styleUrl: './import.scss',
})
export class ImportComponent {
  private readonly api = inject(ApiClient);
  private readonly forms = inject(FormBuilder);
  private readonly snackBar = inject(MatSnackBar);
  private readonly injector = inject(Injector);
  private readonly host = inject<ElementRef<HTMLElement>>(ElementRef).nativeElement;

  // Behind LoadState like the rest of the screen. Bare `.subscribe()` calls with no error branch
  // left the account select empty and the create-accounts button disabled with no sentence
  // anywhere when a request failed — the state of an install with nothing in it, on a screen
  // whose whole job is putting something in.
  protected readonly accounts = new LoadState<Account[]>('Could not load accounts.');
  protected readonly entities = new LoadState<LedgerEntity[]>('Could not load the sets of books.');
  protected readonly categories = new LoadState<Category[]>('Could not load categories.');
  protected readonly accountList = computed(() => this.accounts.value() ?? []);
  protected readonly categoryList = computed(() => this.categories.value() ?? []);
  protected readonly referenceError = computed(
    () => this.accounts.error() ?? this.entities.error() ?? this.categories.error(),
  );
  protected readonly batches = new LoadState<ImportResult[]>('Could not load import history.');
  protected readonly reviewPage = new LoadState<Page<Transaction>>(
    'Could not load the review queue.',
  );
  protected readonly review = computed(() => this.reviewPage.value()?.content ?? []);
  protected readonly stats = new LoadState<CategorizationStats>(
    'Could not load how the suggestions have done.',
  );
  protected readonly suggesting = signal(false);
  protected readonly reviewTotal = computed(() => this.reviewPage.value()?.totalElements ?? 0);
  protected readonly asideCount = computed(() => this.review().filter((r) => r.setAside).length);

  /**
   * Both lists open on their first few rows. Each says how many there are and how many are out of
   * sight, so a short list is never mistaken for a short history.
   */
  protected readonly allReview = signal(false);
  protected readonly allBatches = signal(false);
  protected readonly shownReview = computed(() =>
    this.allReview() ? this.review() : this.review().slice(0, REVIEW_FIRST),
  );
  protected readonly moreReview = computed(() => Math.max(0, this.review().length - REVIEW_FIRST));
  /** Newest first, as the server sends them. */
  protected readonly shownBatches = computed(() => {
    const all = this.batches.value() ?? [];
    return this.allBatches() ? all : all.slice(0, BATCHES_FIRST);
  });
  private readonly olderBatches = computed(() => (this.batches.value() ?? []).slice(BATCHES_FIRST));
  protected readonly moreBatches = computed(() => this.olderBatches().length);
  protected readonly failedCount = computed(
    () => (this.batches.value() ?? []).filter((b) => b.status === 'failed').length,
  );
  protected readonly pastOpen = signal(false);
  protected readonly olderFailed = computed(
    () => this.olderBatches().filter((b) => b.status === 'failed').length,
  );
  protected readonly reviewFirst = REVIEW_FIRST;
  protected readonly batchesFirst = BATCHES_FIRST;

  protected readonly linking = signal(false);
  protected readonly file = signal<File | null>(null);
  protected readonly positionsFile = signal<File | null>(null);
  protected readonly busy = signal(false);
  protected readonly positionsOpen = signal(false);
  protected readonly specialOpen = signal(false);
  protected readonly isPdf = computed(() => /\.pdf$/i.test(this.file()?.name ?? ''));
  /** Why the last file was not taken, beside the button that sent it, until another is chosen. */
  protected readonly refused = signal<{ kind: 'statement' | 'positions'; why: string } | null>(
    null,
  );
  protected readonly lastResult = signal<ImportResult | null>(null);
  /**
   * Which upload produced `lastResult`. Both uploads write it, and both the result card and the
   * create-and-retry step used to guess from which file picker was empty — so with both pickers
   * populated, a positions upload that reported unlinked accounts was retried as the statement,
   * and a positions result read "N already present" for holdings that had been updated in place.
   */
  protected readonly lastKind = signal<'statement' | 'positions' | null>(null);

  /**
   * The file inputs, kept so they can be cleared after an upload. A file input fires `change`
   * only when its value changes, so after importing `cacu.csv` choosing `cacu.csv` again did
   * nothing at all: the signal stayed null and the button stayed disabled. Re-importing the same
   * file is a supported, common operation.
   */
  private statementInput: HTMLInputElement | null = null;
  private positionsInput: HTMLInputElement | null = null;

  protected readonly money = money;
  protected readonly counted = counted;
  protected readonly shortMoment = shortMoment;
  protected readonly shortDate = shortDate;
  protected readonly amountClass = amountClass;

  protected readonly batchColumns = ['started', 'filename', 'status', 'applied', 'duplicates'];
  protected readonly reviewColumns = ['date', 'description', 'amount', 'category', 'more'];

  /**
   * Starts as nothing chosen, and nothing is chosen for the person: the first account in the list
   * used to be, and a statement went to it unread. `'file'` is the person saying that the file
   * names its own accounts, as a brokerage history does; no account is sent then, and a file that
   * names none is refused by the API with a sentence.
   */
  protected readonly form = this.forms.nonNullable.group({
    accountId: [null as number | 'file' | null],
    // Never left on for the next file: it is an answer about this one.
    sharesOnly: false,
  });
  private readonly chosenAccount = toSignal(this.form.controls.accountId.valueChanges, {
    initialValue: null,
  });

  /** Why Import cannot be pressed yet, in words beside it. Null when it can. */
  protected readonly notReady = computed(() => {
    const account = this.chosenAccount() !== null;
    if (this.file()) return account ? null : 'Choose the account this file is for.';
    return account ? 'Choose a file.' : 'Choose an account and a file.';
  });
  protected readonly canUpload = computed(() => this.notReady() === null && !this.busy());
  protected readonly canUploadPositions = computed(() => !!this.positionsFile() && !this.busy());

  /** The set of books new accounts land in: personal, which is what an import of yours means. */
  protected readonly defaultEntity = computed<LedgerEntity | undefined>(() => {
    const entities = this.entities.value() ?? [];
    return entities.find((entity) => entity.kind === 'personal') ?? entities[0];
  });

  constructor() {
    this.accounts.run(this.api.accounts());
    this.categories.run(this.api.categories());
    this.entities.run(this.api.entities());
    this.reload();
  }

  /** The gap a note names, which can be answered beside it. */
  protected gapFor(result: ImportResult, warning: string): HistoryGap | null {
    return result.gaps.find((gap) => gap.note === warning) ?? null;
  }

  protected readonly byId = (_: number, row: Transaction) => row.id;

  protected accountName(id: number | null): string {
    if (id === null) return '—';
    return this.accountList().find((account) => account.id === id)?.name ?? '—';
  }

  protected chooseFile(event: Event): void {
    const input = event.target as HTMLInputElement;
    this.statementInput = input;
    this.file.set(input.files?.[0] ?? null);
    this.lastResult.set(null);
    this.refused.set(null);
  }

  protected choosePositions(event: Event): void {
    const input = event.target as HTMLInputElement;
    this.positionsInput = input;
    this.positionsFile.set(input.files?.[0] ?? null);
    this.lastResult.set(null);
    this.refused.set(null);
  }

  protected upload(): void {
    const chosen = this.file();
    if (!chosen || !this.canUpload()) {
      return;
    }
    this.busy.set(true);
    this.refused.set(null);

    const { accountId: account, sharesOnly } = this.form.getRawValue();
    this.api.importStatement(account === 'file' ? null : account, chosen, sharesOnly).subscribe({
      next: (result) => {
        this.busy.set(false);
        this.lastKind.set('statement');
        this.lastResult.set(result);
        // The file is kept when accounts still need creating, so the retry can reuse it.
        if (!result.unlinkedAccounts.length) {
          this.file.set(null);
          this.form.controls.sharesOnly.setValue(false);
          if (this.statementInput) this.statementInput.value = '';
        }
        this.reload();
        this.snackBar.open(
          result.sharesOnly
            ? 'Read for shares and prices. No transactions were added.'
            : result.appliedCount === 0
              ? `Nothing new. ${result.duplicateCount === 1 ? 'The 1 row was' : `All ${result.duplicateCount} rows were`} already here.`
              : `Added ${counted(result.appliedCount, 'transaction')}, skipped ${counted(result.duplicateCount, 'duplicate')}.`,
          undefined,
          { duration: 6000 },
        );
      },
      error: (error: { status?: number; error?: { detail?: string } }) => {
        this.busy.set(false);
        this.lastResult.set(null);
        this.refused.set({ kind: 'statement', why: failureMessage(error) });
        // No reason came back, so the sentence sends them to the history: it has to be in sight.
        if (!error.error?.detail) this.pastOpen.set(true);
        this.reload();
      },
    });
  }

  /** A positions export is a snapshot of holdings, not a statement; it never touches the ledger. */
  protected uploadPositions(): void {
    const chosen = this.positionsFile();
    if (!chosen || this.busy()) {
      return;
    }
    this.busy.set(true);
    this.refused.set(null);

    this.api.importPositions(chosen).subscribe({
      next: (result) => {
        this.busy.set(false);
        this.lastKind.set('positions');
        this.lastResult.set(result);
        if (!result.unlinkedAccounts.length) {
          this.positionsFile.set(null);
          if (this.positionsInput) this.positionsInput.value = '';
        }
        this.reload();
        this.snackBar.open(
          `Holdings recorded: ${counted(result.appliedCount, 'new position')}, ${result.duplicateCount} updated.`,
          undefined,
          { duration: 6000 },
        );
      },
      error: (error: { status?: number; error?: { detail?: string } }) => {
        this.busy.set(false);
        this.lastResult.set(null);
        this.refused.set({ kind: 'positions', why: failureMessage(error) });
        // No reason came back, so the sentence sends them to the history: it has to be in sight.
        if (!error.error?.detail) this.pastOpen.set(true);
        this.reload();
      },
    });
  }

  /**
   * Creates the accounts a file named but this system does not have, then imports again.
   *
   * <p>The file already carries the account's name and a stable link, so there is nothing for a
   * person to look up or type. Requiring someone to know their own last four digits — and to know
   * that typing them is what makes an import work — was the wrong design.
   */
  protected async createAndRetry(): Promise<void> {
    const result = this.lastResult();
    const entity = this.defaultEntity();
    if (!result?.unlinkedAccounts.length || !entity || this.linking()) {
      return;
    }
    const positions = this.lastKind() === 'positions';

    this.linking.set(true);
    try {
      for (const unlinked of result.unlinkedAccounts) {
        await firstValueFrom(
          this.api.createAccount({
            name: unlinked.name?.trim() || `Account ending ${unlinked.mask ?? '????'}`,
            accountType: guessType(result.filename, positions),
            ledgerEntityId: entity.id,
            mask: unlinked.mask,
            // The link, so this import — and every later one — matches exactly.
            externalId: unlinked.key,
          }),
        );
      }
      this.accounts.run(this.api.accounts());

      if (positions) {
        this.uploadPositions();
      } else if (this.file()) {
        // Safe to repeat: rows already present come back as duplicates.
        this.upload();
      } else {
        this.snackBar.open('Accounts created. Choose the file again to import it.', undefined, {
          duration: 5000,
        });
      }
    } catch (error) {
      // A refusal says what to do instead, as when the number is one an account here used to have.
      const refused = error as { status?: number; error?: { detail?: string | null } | null };
      const why = refused.status === 422 ? refused.error?.detail : null;
      this.snackBar.open(why ?? 'Could not create those accounts.', why ? 'Close' : undefined, {
        duration: why ? 0 : 4000,
      });
    } finally {
      this.linking.set(false);
    }
  }

  protected categorize(row: Transaction, categoryId: number | null): void {
    this.api.categorize(row.id, categoryId).subscribe({
      next: () => this.reloadFrom(row),
      error: () => {
        this.snackBar.open('Could not set the category.', undefined, { duration: 4000 });
        this.reload();
      },
    });
  }

  /** The rule named a category the person does not have: make it, then apply it. */
  protected createAndApply(row: Transaction): void {
    const name = row.suggestion?.suggestedName;
    if (!name) return;
    this.api.createCategory({ name, kind: 'expense' }).subscribe({
      next: (category) => this.categorize(row, category.id),
      error: () =>
        this.snackBar.open(`Could not create the category "${name}".`, undefined, {
          duration: 4000,
        }),
    });
  }

  protected suggest(): void {
    if (this.suggesting()) return;
    this.suggesting.set(true);
    this.api.suggestCategories().subscribe({
      next: (outcome) => {
        this.suggesting.set(false);
        const note = outcome.notes.length ? ` ${outcome.notes[0]}` : '';
        this.snackBar.open(
          `${outcome.applied} of ${outcome.considered} categorized automatically, ${
            outcome.suggested - outcome.applied
          } with a suggestion to review.${note}`,
          undefined,
          { duration: 7000 },
        );
        this.reload();
      },
      error: () => {
        this.suggesting.set(false);
        this.snackBar.open('Could not ask for suggestions.', undefined, { duration: 4000 });
      },
    });
  }

  /** Money moving between the person's own accounts, or their word that it is not. */
  protected markTransfer(row: Transaction, transfer: boolean): void {
    this.api.setTransfer(row.id, transfer).subscribe({
      next: () => this.reloadFrom(row),
      error: (error: { error?: { detail?: string | null } | null }) =>
        this.snackBar.open(error?.error?.detail || 'Could not change that.', undefined, {
          duration: 5000,
        }),
    });
  }

  /**
   * "Come back to this": the row stays uncategorized in every total and goes to the end of the
   * queue. Notes are written on the Transactions screen, where there is room for them.
   */
  protected setAside(row: Transaction, setAside: boolean): void {
    this.api.setNote(row.id, { setAside }).subscribe({
      next: () => this.reloadFrom(row),
      error: (error: { error?: { detail?: string | null } | null }) =>
        this.snackBar.open(error?.error?.detail || 'Could not change that.', undefined, {
          duration: 5000,
        }),
    });
  }

  protected suggestionText(s: Suggestion): string {
    if (s.transfer) return 'a transfer between your accounts';
    const who =
      s.method === 'similarity' ? 'your history' : s.method === 'rule' ? 'a rule' : 'the model';
    return `${s.categoryName ?? s.suggestedName} (${Math.round(s.confidence * 100)}%, ${who})`;
  }

  /**
   * Loads the queue again after a row was answered, and leaves the keyboard on the category of the
   * row that took its place, so one after another can be sorted without going back to the top.
   */
  private reloadFrom(row: Transaction): void {
    const place = Math.max(
      0,
      this.shownReview().findIndex((r) => r.id === row.id),
    );
    this.reload(() =>
      focusOnce(this.injector, () => {
        // Somebody who has gone on to something else is left there.
        const now = document.activeElement;
        if (now && now !== document.body && !now.closest('[data-row]')) return null;
        const next = this.shownReview()[Math.min(place, this.shownReview().length - 1)];
        return next
          ? this.host.querySelector<HTMLElement>(`[data-row="${next.id}"] .inline-select`)
          : null;
      }),
    );
  }

  private reload(thenReview?: () => void): void {
    this.batches.run(this.api.imports());
    // The queue is only ever uncategorized, non-transfer rows: an uncategorized transfer is
    // correct, not pending.
    this.reviewPage.run(this.api.needsReview(0, 100), thenReview);
    this.stats.run(this.api.categorizationStats());
  }
}

/** The best type for an account a file named. Brokerage exports name brokerage accounts. */
function guessType(filename: string | null, positions: boolean): string {
  const name = (filename ?? '').toLowerCase();
  if (positions || name.includes('accounts_history') || name.includes('portfolio')) {
    return 'brokerage';
  }
  return 'checking';
}

/**
 * What to tell the person. The API's own sentence when it wrote one; a plain one otherwise.
 *
 * <p>Exported for its spec. Two things this must not do: hide a reason the API wrote because it
 * arrived as a 400 rather than a 422 ("Unknown account" did, and the screen showed the fallback),
 * and claim "Nothing was saved" for a status it cannot interpret. A gateway timeout mid-import
 * arrives with no body at all, and by then the batch may well have committed — the history below
 * is the only honest answer to "did it?"
 */
export function failureMessage(error: {
  status?: number;
  error?: { detail?: string | null } | null;
}): string {
  const detail = error?.error?.detail?.trim();
  if (detail) {
    return detail;
  }
  if (error?.status === 422) {
    return 'That file could not be read. Check it is the export your institution produced.';
  }
  if (!error?.status || error.status >= 500) {
    return 'The server could not be reached, or did not answer. Check the import history below before trying again.';
  }
  return 'The import did not finish. Check the import history below before trying again.';
}
