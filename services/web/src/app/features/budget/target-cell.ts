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
import { money, shortDate, typedAmount } from '../../core/money';
import { cadenceLabel, ChosenCadence, UpcomingTarget, YEARLY_MEANS } from '../../core/targets';

export interface SavedTarget {
  amount: string;
  cadence: ChosenCadence;
}

/**
 * A category's target, changed where it is read. A click turns the figure into a box; Enter or Save
 * sets it from this month on, an empty box ends it, Escape or Cancel leaves it as it was. A yearly
 * one is read and typed by the year, and stays yearly unless somebody chooses a month.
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
  /** The figure in effect, by `cadence`, or null when there is none. */
  readonly amount = input.required<number | null>();
  readonly cadence = input<ChosenCadence>('monthly');
  /** One set to start in a later month, which nothing typed here changes. */
  readonly upcoming = input<UpcomingTarget | null>(null);
  /** Income is expected; it has no target to stay under. */
  readonly income = input(false);
  /** What a person should know before changing this one: a tooltip, and in words once it is open. */
  readonly note = input<string | null>(null);
  /** What was saved, or null when the target was ended. */
  readonly saved = output<SavedTarget | null>();

  protected readonly editing = signal(false);
  protected readonly draft = signal('');
  /** What the box is an amount for, while it is open. */
  protected readonly per = signal<ChosenCadence>('monthly');
  protected readonly saving = signal(false);
  protected readonly problem = signal<string | null>(null);
  protected readonly money = money;
  protected readonly cadenceLabel = cadenceLabel;
  protected readonly shortDate = shortDate;
  protected readonly yearlyMeans = YEARLY_MEANS;

  protected readonly noun = computed(() => (this.income() ? 'expected amount' : 'target'));
  protected readonly label = computed(() => {
    const later = this.upcoming();
    if (this.amount() === null) {
      return later === null
        ? `Set the ${this.noun()} for ${this.name()}`
        : `${this.later(later)}. Set the ${this.noun()} for ${this.name()} until then`;
    }
    return `${money(this.amount())} ${cadenceLabel(this.cadence())}, change the ${this.noun()} for ${this.name()}`;
  });
  /** What typing here does and does not do, when another figure is already set to start. */
  protected readonly laterNote = computed(() => {
    const later = this.upcoming();
    return later === null
      ? null
      : `An amount here runs from this month until ${shortDate(later.from)}. Then ` +
          `${money(later.amount)} ${cadenceLabel(later.cadence)} starts, and this does not change it.`;
  });

  /** The period was changed and the amount was not, so one of the two is likely wrong. */
  protected readonly unread = computed(
    () =>
      this.amount() !== null && this.per() !== this.cadence() && this.draft() === this.asTyped(),
  );

  private readonly box = viewChild<ElementRef<HTMLInputElement>>('box');
  private readonly figure = viewChild('figure', { read: ElementRef<HTMLElement> });

  protected open(): void {
    this.draft.set(this.asTyped());
    this.per.set(this.cadence());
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

  protected choose(per: string): void {
    this.per.set(per === 'yearly' ? 'yearly' : 'monthly');
  }

  protected save(): void {
    if (this.saving()) {
      return;
    }
    const amount = this.draft().trim();
    const cadence = this.per();
    // Nothing changed, so nothing is sent: a quarterly target shown by the month stays quarterly.
    if (amount === this.asTyped() && (amount === '' || cadence === this.cadence())) {
      this.close();
      return;
    }
    const read = typedAmount(amount);
    if (amount !== '' && read === null) {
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
        this.saved.emit(read === null ? null : { amount: read, cadence });
      },
      error: (error: { error?: { detail?: string | null } | null }) => {
        this.saving.set(false);
        this.problem.set(
          error?.error?.detail || `Could not save the ${this.noun()}. Nothing was changed.`,
        );
      },
    };
    if (read === null) {
      this.api.endTargetFromThisMonth(target).subscribe(done);
    } else {
      this.api.setTargetFromThisMonth({ ...target, amount: read, cadence }).subscribe(done);
    }
  }

  /** "$450.00 a month from Jan 1, 2027". */
  private later(target: UpcomingTarget): string {
    return `${money(target.amount)} ${cadenceLabel(target.cadence)} from ${shortDate(target.from)}`;
  }

  private asTyped(): string {
    return this.amount()?.toFixed(2) ?? '';
  }
}
