import { Component, ElementRef, Injector, computed, inject, signal } from '@angular/core';
import { FormBuilder, ReactiveFormsModule } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatInputModule } from '@angular/material/input';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { MatSelectModule } from '@angular/material/select';
import { RouterLink } from '@angular/router';
import { ApiClient } from '../../core/api';
import { LoadState } from '../../core/load-state';
import { shortDate } from '../../core/money';
import { AuthorRecord, Idea, WaitingPurchase, WaitingPurchases } from '../../core/notebook-models';
import { focusOnce } from '../../shared/focus';
import { IdeaCardComponent } from './idea-card';
import { IdeaRecordComponent } from './idea-record';
import { why } from './idea-words';
import { PurchaseReasonComponent } from './purchase-reason';
import { WordsComponent } from './strategy-words';

const EMPTY = { claim: '', symbol: '', direction: '', horizon: '', sureness: '' };

/** Ideas, the person's and the AI's, what became of each, and why each purchase was made (M13g). */
@Component({
  selector: 'app-notebook',
  imports: [
    IdeaCardComponent,
    IdeaRecordComponent,
    MatButtonModule,
    MatCardModule,
    MatFormFieldModule,
    MatInputModule,
    MatProgressBarModule,
    MatSelectModule,
    PurchaseReasonComponent,
    ReactiveFormsModule,
    RouterLink,
    WordsComponent,
  ],
  templateUrl: './notebook.html',
  styleUrl: './notebook.scss',
})
export class NotebookComponent {
  private readonly api = inject(ApiClient);
  private readonly forms = inject(FormBuilder);
  private readonly injector = inject(Injector);
  private readonly host = inject<ElementRef<HTMLElement>>(ElementRef);

  protected readonly ideas = new LoadState<Idea[]>('Could not load the ideas.');
  protected readonly purchases = new LoadState<WaitingPurchases>('Could not load the purchases.');
  protected readonly record = new LoadState<AuthorRecord[]>('Could not load the record.');

  protected readonly open = computed(() => this.in('open'));
  protected readonly over = computed(() =>
    (this.ideas.value() ?? []).filter((i) => i.state !== 'open'),
  );
  protected readonly passed = computed(() => this.in('passed'));

  protected readonly form = this.forms.nonNullable.group(EMPTY);
  protected readonly revising = signal<Idea | null>(null);
  protected readonly adding = signal(false);
  protected readonly refused = signal<string | null>(null);
  /** The purchase last marked as having no reason, until the next answer, so it can be taken back. */
  protected readonly marked = signal<WaitingPurchase | null>(null);
  protected readonly notice = signal<string | null>(null);

  protected readonly shortDate = shortDate;

  constructor() {
    this.ideas.run(this.api.ideas());
    this.purchases.run(this.api.purchasesWaiting());
    this.record.run(this.api.ideaRecord());
  }

  private in(state: Idea['state']): Idea[] {
    return (this.ideas.value() ?? []).filter((i) => i.state === state);
  }

  protected find(id: number | null): Idea | null {
    return this.ideas.value()?.find((i) => i.id === id) ?? null;
  }

  protected changed(idea: Idea): void {
    this.ideas.value.update((all) => all?.map((i) => (i.id === idea.id ? idea : i)) ?? all);
    // An objection moves an idea from one line of the record to another.
    this.record.run(this.api.ideaRecord());
  }

  protected changeMind(idea: Idea): void {
    this.refused.set(null);
    this.revising.set(idea);
    this.form.reset({ ...EMPTY, symbol: idea.symbol ?? '' });
    const fold = this.host.nativeElement.querySelector<HTMLDetailsElement>('details.add');
    if (fold) fold.open = true;
    focusOnce(this.injector, () => fold?.querySelector<HTMLElement>('textarea'));
  }

  protected add(): void {
    if (this.adding()) return;
    this.adding.set(true);
    this.refused.set(null);
    const { claim, symbol, direction, horizon, sureness } = this.form.getRawValue();
    this.api
      .addIdea({
        author: 'person',
        claim,
        symbol: symbol.trim() || null,
        direction: direction || null,
        horizon: horizon || null,
        sureness,
        revises: this.revising()?.id ?? null,
      })
      .subscribe({
        next: () => {
          this.adding.set(false);
          this.revising.set(null);
          this.form.reset();
          this.ideas.run(this.api.ideas());
        },
        error: (error) => {
          this.adding.set(false);
          this.refused.set(why(error, 'The idea could not be saved.'));
        },
      });
  }

  protected answered(purchase: WaitingPurchase, as: 'reason' | 'none'): void {
    this.notice.set(null);
    this.marked.set(as === 'none' ? purchase : null);
    this.purchases.run(this.api.purchasesWaiting());
    this.record.run(this.api.ideaRecord());
    if (as === 'reason') this.ideas.run(this.api.ideas());
  }

  protected askAgain(purchase: WaitingPurchase): void {
    this.notice.set(null);
    this.api.askAgainAboutPurchase(purchase.key).subscribe({
      next: () => {
        this.marked.set(null);
        this.purchases.run(this.api.purchasesWaiting());
        this.record.run(this.api.ideaRecord());
      },
      error: (error) => this.notice.set(why(error, 'That could not be undone.')),
    });
  }
}
