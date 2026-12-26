import { Component, computed, input, output, signal } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { LoadState } from '../core/load-state';
import { money, sumMoney } from '../core/money';
import { CategorySpending, SpendingByCategory } from '../core/models';
import { counted } from '../core/words';

/** The most categories with a slice of their own. The rest are one slice, named Other. */
const NAMED = 6;
const COLOURS = 6;
const CENTRE = 100;
const OUTER = 98;
const INNER = 64;

/** A category somebody pointed at, or `none` for what has no category. */
export interface PickedCategory {
  category: number | 'none';
  name: string;
}

export interface Slice {
  key: string;
  /** What picking it asks for. Null for Other, which is no one category. */
  picks: PickedCategory | null;
  name: string;
  amount: number;
  share: string;
  /** The class that colours it: s1 to s6, `other` or `none`. */
  tone: string;
  path: string;
  /** How far across the drawing the tooltip points, as a percentage. */
  x: number;
}

/**
 * Where the money went: a donut, and beside it a table of the same figures.
 *
 * <p>The table is the one to check, and it is the legend too, so no slice depends on its colour. The
 * whole is what was spent before any category that came out at zero or below; those cannot be a slice
 * and are listed under it. Uncategorized is a slice of its own with its own name.
 *
 * <p>A category keeps its colour from one view to the next. The six it has spent most under, ever,
 * own one each; any other category on show takes a colour whose owner is not. All six can be told
 * apart in any order, which slices sorted by size need; see the stylesheet.
 */
@Component({
  selector: 'app-spending-donut',
  imports: [MatButtonModule, MatProgressBarModule],
  templateUrl: './spending-donut.html',
  styleUrl: './spending-donut.scss',
})
export class SpendingDonutComponent {
  readonly state = input.required<LoadState<SpendingByCategory>>();
  /** What the figures cover, for the drawing's accessible name: "Spending by category, May 2027". */
  readonly label = input.required<string>();
  /** Said when nothing was spent. */
  readonly empty = input('Nothing was spent in these dates.');

  /** Whether a slice or its row can be picked. Off, they only say what they are. */
  readonly pickable = input(false);
  readonly picked = output<PickedCategory>();

  protected readonly money = money;
  protected readonly counted = counted;
  protected readonly active = signal<string | null>(null);
  protected readonly showOther = signal(false);

  private readonly spent = computed(() =>
    (this.state().value()?.categories ?? []).filter((c) => c.amount > 0),
  );
  private readonly categories = computed(() => this.spent().filter((c) => c.categoryId !== null));
  private readonly named = computed(() => this.categories().slice(0, NAMED));
  protected readonly others = computed(() => this.categories().slice(NAMED));
  /** Refunds came to as much as the spending, or more: there is no slice of less than nothing. */
  protected readonly netted = computed(() =>
    (this.state().value()?.categories ?? []).filter((c) => c.amount <= 0),
  );

  protected readonly slices = computed<Slice[]>(() => {
    const whole = this.state().value()?.charted ?? 0;
    if (whole <= 0) return [];
    const tones = colours(this.named());
    const parts: Omit<Slice, 'share' | 'path' | 'x'>[] = this.named().map((c) => ({
      key: `c${c.categoryId}`,
      picks: picks(c),
      name: c.name ?? '',
      amount: c.amount,
      tone: tones.get(c.categoryId) ?? 'other',
    }));
    if (this.others().length) {
      parts.push({
        key: 'other',
        picks: null,
        name: `Other, ${counted(this.others().length, 'category', 'categories')}`,
        amount: sumMoney(this.others().map((c) => c.amount)),
        tone: 'other',
      });
    }
    const unsorted = this.spent().find((c) => c.categoryId === null);
    if (unsorted) {
      parts.push({
        key: 'none',
        picks: { category: 'none', name: 'Uncategorized' },
        name: 'Uncategorized',
        amount: unsorted.amount,
        tone: 'none',
      });
    }
    let start = 0;
    return parts.map((part) => {
      const from = start;
      start += part.amount / whole;
      return {
        ...part,
        share: this.share(part.amount),
        path: ring(from, start),
        x: point((from + start) / 2, (OUTER + INNER) / 2).x / 2,
      };
    });
  });

  protected readonly pointed = computed(
    () => this.slices().find((slice) => slice.key === this.active()) ?? null,
  );

  protected readonly picks = picks;

  /** Other is not a category: picking it opens what is in it. */
  protected pick(slice: Slice): void {
    if (!this.pickable()) return;
    if (slice.picks) this.picked.emit(slice.picks);
    else this.showOther.update((shown) => !shown);
  }

  protected pickKey(event: Event, slice: Slice): void {
    if (!this.pickable()) return;
    event.preventDefault();
    this.pick(slice);
  }

  protected share(amount: number): string {
    const percent = (amount / (this.state().value()?.charted || 1)) * 100;
    return percent < 0.1 ? 'under 0.1%' : `${percent.toFixed(1)}%`;
  }
}

function picks(category: CategorySpending): PickedCategory {
  return { category: category.categoryId ?? 'none', name: category.name ?? 'Uncategorized' };
}

/** A colour for each category on show: its own if it owns one, or one nobody on show owns. */
export function colours(shown: CategorySpending[]): Map<number | null, string> {
  const free = Array.from({ length: COLOURS }, (_, i) => i + 1);
  const tones = new Map<number | null, string>();
  const byPosition = [...shown].sort((a, b) => (a.position ?? Infinity) - (b.position ?? Infinity));
  for (const category of byPosition) {
    const at = Math.max(0, free.indexOf(category.position ?? 0));
    const [colour] = free.splice(at, 1);
    tones.set(category.categoryId, `s${colour}`);
  }
  return tones;
}

/** A point on a circle, from the top, clockwise; `turn` runs from 0 to 1. */
function point(turn: number, radius: number): { x: number; y: number } {
  const angle = turn * 2 * Math.PI;
  return { x: CENTRE + radius * Math.sin(angle), y: CENTRE - radius * Math.cos(angle) };
}

/**
 * One slice of the ring. A whole turn is two circles, the inner one a hole (the stylesheet's
 * `evenodd`): an arc that ends where it starts draws nothing.
 */
function ring(from: number, to: number): string {
  if (to - from > 0.9999) {
    return [OUTER, INNER]
      .map(
        (r) => `M${CENTRE},${CENTRE - r}a${r},${r} 0 1 1 0,${2 * r}a${r},${r} 0 1 1 0,${-2 * r}Z`,
      )
      .join('');
  }
  const at = (turn: number, radius: number) => {
    const p = point(turn, radius);
    return `${p.x.toFixed(2)},${p.y.toFixed(2)}`;
  };
  const large = to - from > 0.5 ? 1 : 0;
  return (
    `M${at(from, OUTER)}A${OUTER},${OUTER} 0 ${large} 1 ${at(to, OUTER)}` +
    `L${at(to, INNER)}A${INNER},${INNER} 0 ${large} 0 ${at(from, INNER)}Z`
  );
}
