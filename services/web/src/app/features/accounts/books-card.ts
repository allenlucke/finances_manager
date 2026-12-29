import { Component, computed, inject, input, output, signal } from '@angular/core';
import { FormBuilder, FormGroupDirective, ReactiveFormsModule, Validators } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { MatSelectModule } from '@angular/material/select';
import { MatSnackBar } from '@angular/material/snack-bar';
import { MatTooltipModule } from '@angular/material/tooltip';
import { Observable } from 'rxjs';
import { ApiClient } from '../../core/api';
import { BOOKS_KINDS } from '../../core/books';
import { LoadState } from '../../core/load-state';
import { Account, EntityKind, LedgerEntity } from '../../core/models';

/**
 * The sets of books: what there is, a name for each, and one more when it is needed.
 *
 * <p>Folded, because it is set up once. The list belongs to the screen, which also fills its pickers from it, so this card says when
 * it changed and the screen loads it again. A kind is chosen once: it decides which totals the
 * accounts inside count in.
 */
@Component({
  selector: 'app-books-card',
  imports: [
    ReactiveFormsModule,
    MatCardModule,
    MatFormFieldModule,
    MatInputModule,
    MatSelectModule,
    MatButtonModule,
    MatIconModule,
    MatProgressBarModule,
    MatTooltipModule,
  ],
  templateUrl: './books-card.html',
  styleUrl: './books-card.scss',
})
export class BooksCardComponent {
  private readonly api = inject(ApiClient);
  private readonly forms = inject(FormBuilder);
  private readonly snackBar = inject(MatSnackBar);

  readonly books = input.required<LoadState<LedgerEntity[]>>();
  readonly accounts = input.required<LoadState<Account[]>>();
  readonly changed = output<void>();

  protected readonly open = signal(false);
  protected readonly kinds = BOOKS_KINDS;
  protected readonly saving = signal(false);
  /** What was refused, beside the thing that was refused. */
  protected readonly addNotice = signal<string | null>(null);
  protected readonly renameNotice = signal<string | null>(null);
  protected readonly editing = signal<number | null>(null);
  protected readonly draft = signal('');

  protected readonly form = this.forms.nonNullable.group({
    name: ['', [Validators.required, Validators.pattern(/\S/), Validators.maxLength(120)]],
    kind: ['personal' as EntityKind, Validators.required],
  });

  /** Null until the accounts are known: "no accounts" is a claim, not a default. */
  private readonly counts = computed(() => {
    const accounts = this.accounts().error() ? null : this.accounts().value();
    if (!accounts) return null;
    const byBooks = new Map<number, number>();
    for (const account of accounts) {
      byBooks.set(account.ledgerEntityId, (byBooks.get(account.ledgerEntityId) ?? 0) + 1);
    }
    return byBooks;
  });

  protected describe(entity: LedgerEntity): string {
    const kind = this.kinds.find((k) => k.value === entity.kind)?.label ?? entity.kind;
    const counts = this.counts();
    if (!counts) return kind;
    const count = counts.get(entity.id) ?? 0;
    return `${kind} · ${count === 0 ? 'no accounts' : count === 1 ? '1 account' : `${count} accounts`}`;
  }

  protected edit(entity: LedgerEntity): void {
    this.renameNotice.set(null);
    this.draft.set(entity.name);
    this.editing.set(entity.id);
  }

  protected rename(entity: LedgerEntity): void {
    const name = this.draft().trim();
    if (!name || this.saving()) return;
    if (name === entity.name) {
      this.editing.set(null);
      return;
    }
    this.save(this.api.renameEntity(entity.id, name), this.renameNotice, 'Set of books saved', () =>
      this.editing.set(null),
    );
  }

  protected add(directive: FormGroupDirective): void {
    if (this.form.invalid || this.saving()) return;
    const { name, kind } = this.form.getRawValue();
    this.save(
      this.api.createEntity({ name: name.trim(), kind }),
      this.addNotice,
      'Set of books added',
      // Not form.reset(): that leaves the form "submitted", and the emptied field in red.
      () => directive.resetForm(),
    );
  }

  private save(
    request: Observable<LedgerEntity>,
    notice: { set(value: string | null): void },
    done: string,
    onDone: () => void,
  ): void {
    this.saving.set(true);
    notice.set(null);
    request.subscribe({
      next: () => {
        this.saving.set(false);
        onDone();
        this.changed.emit();
        this.snackBar.open(done, undefined, { duration: 2500 });
      },
      error: (error: { error?: { detail?: string | null } | null }) => {
        this.saving.set(false);
        notice.set(error?.error?.detail || 'Could not save that set of books.');
      },
    });
  }
}
