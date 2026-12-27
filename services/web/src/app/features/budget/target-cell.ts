import {
  afterNextRender,
  ChangeDetectorRef,
  Component,
  computed,
  DestroyRef,
  ElementRef,
  inject,
  Injector,
  input,
  output,
  signal,
  viewChild,
} from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { MatTooltipModule } from '@angular/material/tooltip';
import { ApiClient } from '../../core/api';
import { money } from '../../core/money';

const AMOUNT = /^\d+(\.\d{1,2})?$/;

/**
 * A category's monthly target, changed where it is read. A click turns the figure into a box; Enter
 * or Save sets it from this month on, an empty box ends it, Escape or Cancel leaves it as it was.
 *
 * <p>The figure shown is always the one it was given. A save says so to the screen, which asks again
 * for all of them, so no two tables can disagree.
 */
@Component({
  selector: 'app-target-cell',
  imports: [MatButtonModule, MatIconModule, MatTooltipModule],
  templateUrl: './target-cell.html',
  styleUrl: './target-cell.scss',
  host: { '[class.open]': 'editing()' },
})
export class TargetCellComponent {
  private readonly api = inject(ApiClient);
  private readonly changes = inject(ChangeDetectorRef);
  private readonly injector = inject(Injector);
  private readonly destroyRef = inject(DestroyRef);

  readonly categoryId = input.required<number>();
  readonly ledgerEntityId = input.required<number>();
  /** The category in words, for the labels. */
  readonly name = input.required<string>();
  /** The monthly figure in effect, or null when there is none. */
  readonly amount = input.required<number | null>();
  /** Income is expected; it has no target to stay under. */
  readonly income = input(false);
  /** What a person should know before changing this one: a tooltip, and in words once it is open. */
  readonly note = input<string | null>(null);
  /** What was saved, as an amount, or null when the target was ended. */
  readonly saved = output<string | null>();

  protected readonly editing = signal(false);
  protected readonly draft = signal('');
  protected readonly saving = signal(false);
  protected readonly problem = signal<string | null>(null);
  protected readonly money = money;

  protected readonly noun = computed(() => (this.income() ? 'expected amount' : 'target'));
  protected readonly label = computed(() =>
    this.amount() === null
      ? `Set the ${this.noun()} for ${this.name()}`
      : `${money(this.amount())}, change the ${this.noun()} for ${this.name()}`,
  );

  private readonly box = viewChild<ElementRef<HTMLInputElement>>('box');
  private readonly figure = viewChild('figure', { read: ElementRef<HTMLElement> });

  protected open(): void {
    this.draft.set(this.asTyped());
    this.problem.set(null);
    this.editing.set(true);
    // Drawn and focused inside the tap itself: a phone only raises its keyboard for a focus that is.
    this.changes.detectChanges();
    this.box()?.nativeElement.focus();
    this.box()?.nativeElement.select();
  }

  protected close(): void {
    if (this.saving()) {
      return;
    }
    this.editing.set(false);
    // Back to where the keyboard was, rather than to the top of the page.
    afterNextRender(() => this.figure()?.nativeElement.focus(), { injector: this.injector });
  }

  protected type(text: string): void {
    this.draft.set(text);
    this.problem.set(null);
  }

  protected save(): void {
    if (this.saving()) {
      return;
    }
    const amount = this.draft().trim();
    // Nothing changed, so nothing is sent: a yearly target shown by the month stays a yearly one.
    if (amount === this.asTyped()) {
      this.close();
      return;
    }
    if (amount !== '' && !AMOUNT.test(amount)) {
      this.problem.set('Type an amount in dollars and cents, like 250 or 1200.00.');
      return;
    }
    this.problem.set(null);
    this.saving.set(true);
    const target = { categoryId: this.categoryId(), ledgerEntityId: this.ledgerEntityId() };
    const done = {
      next: () => {
        if (this.destroyRef.destroyed) {
          return; // The person has left; the screen asks afresh when they come back.
        }
        this.saving.set(false);
        this.close();
        this.saved.emit(amount === '' ? null : amount);
      },
      error: (error: { error?: { detail?: string | null } | null }) => {
        this.saving.set(false);
        this.problem.set(
          error?.error?.detail || `Could not save the ${this.noun()}. Nothing was changed.`,
        );
      },
    };
    if (amount === '') {
      this.api.endTargetFromThisMonth(target).subscribe(done);
    } else {
      this.api.setTargetFromThisMonth({ ...target, amount }).subscribe(done);
    }
  }

  private asTyped(): string {
    return this.amount()?.toFixed(2) ?? '';
  }
}
