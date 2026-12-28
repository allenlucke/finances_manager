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
import { TitleCasePipe } from '@angular/common';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { MatTooltipModule } from '@angular/material/tooltip';
import { ApiClient } from '../../core/api';
import { money, shortDate, today, typedAmount } from '../../core/money';
import {
  cadenceLabel,
  ChosenCadence,
  firstYearOf,
  FUND_ENDS,
  FUND_MEANS,
  UpcomingTarget,
  YEARLY_MEANS,
} from '../../core/targets';

/** What a save did. */
export interface SavedTarget {
  /** Null when the target was ended or removed. */
  amount: string | null;
  cadence: string;
  /** Whether it builds up from year to year. */
  carries: boolean;
  /** The day it starts when that is still to come, or null for this month. */
  from: string | null;
}

/**
 * A category's target, changed where it is read. A click turns the figure into a box; Enter or Save
 * sets it from this month on, an empty box ends it, Escape or Cancel leaves it as it was. A yearly
 * one is read and typed by the year, and stays yearly unless somebody chooses a month. One that builds up
 * from year to year goes on doing so until somebody takes that off.
 *
 * <p>With nothing in effect and one still to start, the box is that one's: it is saved on its own day,
 * and an empty box removes it. With both, the figure is this month's and a second one below it is the
 * later one's.
 *
 * <p>The figure shown is always the one it was given. A save says so to the screen, which asks again
 * for all of them, so no two tables can disagree.
 */
@Component({
  selector: 'app-target-cell',
  imports: [MatButtonModule, MatIconModule, MatTooltipModule, TitleCasePipe],
  templateUrl: './target-cell.html',
  styleUrl: './target-cell.scss',
  host: {
    '[class.open]': 'editing()',
    '[class.builds-up]': 'carries() && !quiet()',
    '[class.followed]': 'amount() !== null && upcoming() !== null && !laterOnly()',
    '[class.dated]': 'upcoming() !== null && !laterOnly() && !(quiet() && amount() === null)',
  },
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
  /** The yearly figure in effect builds up from year to year. */
  readonly carries = input(false);
  /** One that has not begun, changed or removed here on its own day. */
  readonly upcoming = input<UpcomingTarget | null>(null);
  /** The cell is only about the later one, and the day it starts is a heading over it. */
  readonly laterOnly = input(false);
  /** The period and the start day are said by the heading over it. The label still says them. */
  readonly quiet = input(false);
  /** Income is expected; it has no target to stay under. */
  readonly income = input(false);
  /** What a person should know before changing this one: a tooltip, and in words once it is open. */
  readonly note = input<string | null>(null);
  readonly saved = output<SavedTarget>();

  protected readonly editing = signal(false);
  protected readonly draft = signal('');
  /** What the box is an amount for, while it is open. */
  protected readonly per = signal<string>('monthly');
  /** Whether what is being typed builds up. It is asked only of a year. */
  protected readonly building = signal(false);
  /** The later target the box is for, or null when it is for this month. */
  protected readonly changing = signal<UpcomingTarget | null>(null);
  protected readonly saving = signal(false);
  protected readonly problem = signal<string | null>(null);
  protected readonly money = money;
  protected readonly cadenceLabel = cadenceLabel;
  protected readonly shortDate = shortDate;
  protected readonly yearlyMeans = YEARLY_MEANS;
  protected readonly fundMeans = FUND_MEANS;
  protected readonly fundEnds = FUND_ENDS;

  protected readonly noun = computed(() => (this.income() ? 'expected amount' : 'target'));
  protected readonly label = computed(() => {
    const later = this.upcoming();
    if (this.amount() === null) {
      return later === null ? `Set the ${this.noun()} for ${this.name()}` : this.laterLabel(later);
    }
    return `${money(this.amount())} ${cadenceLabel(this.cadence(), this.carries())}, change the ${this.noun()} for ${this.name()}`;
  });
  /** The figure the box is for, as it stands. */
  private readonly standing = computed(
    () =>
      this.changing() ?? {
        amount: this.amount(),
        cadence: this.cadence(),
        carries: this.carries(),
      },
  );
  /** A weekly or quarterly one keeps its own choice; the other two are always offered. */
  protected readonly choices = computed(() => {
    const own = this.standing().cadence;
    return [...new Set(['monthly', 'yearly', own])];
  });
  /** What typing here does and does not do, when another figure is already set to start. */
  protected readonly laterNote = computed(() => {
    const later = this.upcoming();
    const changing = this.changing();
    if (changing !== null) {
      return (
        `This is the ${this.noun()} from ${shortDate(changing.from)}. Nothing changes before then. ` +
        `Empty it and save to remove it${this.amount() === null ? '.' : ', and the one in effect now carries on.'}`
      );
    }
    return later === null
      ? null
      : `An amount here runs from this month until ${shortDate(later.from)}. Then ` +
          `${money(later.amount)} ${cadenceLabel(later.cadence, later.carries)} starts, and this does not change it.`;
  });

  /** The period was changed and the amount was not, so one of the two is likely wrong. */
  protected readonly unread = computed(
    () =>
      this.standing().amount !== null &&
      this.per() !== this.standing().cadence &&
      this.draft() === this.asTyped(),
  );
  /** Only spending by the year can build up. */
  protected readonly canBuild = computed(() => this.per() === 'yearly' && !this.income());
  private readonly builds = computed(() => this.canBuild() && this.building());
  /** It builds up now, and as the box stands it would not. */
  protected readonly ends = computed(() => this.standing().carries && !this.builds());
  /** Which year is its first, when saving this is what starts it. */
  protected readonly firstYear = computed(() => {
    const later = this.changing();
    if (!this.builds() || this.standing().carries || (later !== null && this.carries())) {
      return null; // One that is building up already goes on from what it has.
    }
    return later !== null
      ? firstYearOf(later.from)
      : `${firstYearOf(today())} To begin with a later year, use "A weekly or quarterly target, or a later start" on this screen.`;
  });
  protected readonly standingCarries = computed(() => this.standing().carries);
  protected readonly standingCadence = computed(() => this.standing().cadence);

  private readonly box = viewChild<ElementRef<HTMLInputElement>>('box');
  private readonly figure = viewChild('figure', { read: ElementRef<HTMLElement> });
  private readonly laterFigure = viewChild('laterFigure', { read: ElementRef<HTMLElement> });

  /** @param later the target still to start that is being changed, or null for this month's */
  protected open(later: UpcomingTarget | null): void {
    this.changing.set(later);
    this.draft.set(this.asTyped());
    this.per.set(this.standing().cadence);
    this.building.set(this.standing().carries);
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
    const wasLater = this.changing() !== null;
    afterNextRender(
      () => ((wasLater && this.laterFigure()) || this.figure())?.nativeElement.focus(),
      { injector: this.injector },
    );
  }

  protected type(text: string): void {
    this.draft.set(text);
    this.problem.set(null);
  }

  protected choose(per: string): void {
    this.per.set(per);
  }

  protected save(): void {
    if (this.saving()) {
      return;
    }
    const amount = this.draft().trim();
    const cadence = this.per();
    const later = this.changing();
    // Nothing changed, so nothing is sent: a quarterly target shown by the month stays quarterly.
    const same = cadence === this.standing().cadence && this.builds() === this.standing().carries;
    if (amount === this.asTyped() && (amount === '' || same)) {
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
    const carries = this.builds();
    // Said every time it can be, so what is saved is what the box showed.
    const kind = this.canBuild() ? { cadence, carriesForward: carries } : { cadence };
    const done = {
      next: () => {
        if (this.destroyRef.destroyed) {
          return; // The person has left; the screen asks afresh when they come back.
        }
        this.saving.set(false);
        this.close();
        this.saved.emit({ amount: read, cadence, carries, from: later?.from ?? null });
      },
      error: (error: { error?: { detail?: string | null } | null }) => {
        this.saving.set(false);
        this.problem.set(
          error?.error?.detail || `Could not save the ${this.noun()}. Nothing was changed.`,
        );
      },
    };
    if (later !== null) {
      if (read === null) {
        this.api.removeTarget(later.id).subscribe(done);
      } else {
        this.api
          .setTarget({ ...target, amount: read, ...kind, effectiveFrom: later.from })
          .subscribe(done);
      }
    } else if (read === null) {
      this.api.endTargetFromThisMonth(target).subscribe(done);
    } else {
      this.api.setTargetFromThisMonth({ ...target, amount: read, ...kind }).subscribe(done);
    }
  }

  protected laterLabel(target: UpcomingTarget): string {
    return (
      `${money(target.amount)} ${cadenceLabel(target.cadence, target.carries)} from ${shortDate(target.from)}, ` +
      `change or remove this ${this.noun()} for ${this.name()}`
    );
  }

  private asTyped(): string {
    return this.standing().amount?.toFixed(2) ?? '';
  }
}
