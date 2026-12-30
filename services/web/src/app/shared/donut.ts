import { Component, computed, input, output, signal } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { money, sumMoney } from '../core/money';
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

/** What a donut needs of a category. */
export interface DonutCategory {
  categoryId: number | null;
  name: string | null;
  amount: number;
  /** Its place among every category by all that was ever spent. Picks a colour, nothing else. */
  position: number | null;
  /** Said quietly under its name. */
  note?: string;
}

export interface DonutPart {
  key: string;
  /** What picking it asks for. Null for what is no one category. */
  picks: PickedCategory | null;
  name: string;
  note?: string;
  amount: number;
  /** The class that colours it: s1 to s6, `other`, `none` or `unplanned`. */
  tone: string;
  /** What Other is made of. */
  within?: DonutPart[];
}

interface Slice extends DonutPart {
  share: string;
  path: string;
  /** How far across the drawing the tooltip points, as a percentage. */
  x: number;
}

/**
 * A whole in slices, and beside it a table of the same figures. The table is the one to check, and it
 * is the legend too, so no slice depends on its colour.
 *
 * <p>What the whole is, and what goes in it, is for whoever uses it to say:
 * {@link SpendingDonutComponent} and the budget's plan do.
 */
@Component({
  selector: 'app-donut',
  imports: [MatButtonModule],
  templateUrl: './donut.html',
  styleUrl: './donut.scss',
})
export class DonutComponent {
  readonly parts = input.required<DonutPart[]>();
  /** What the parts add up to. */
  readonly whole = input.required<number>();
  /** The drawing's accessible name: "Spending by category, May 2027". */
  readonly label = input.required<string>();
  /** Over the whole in the middle: "Spent". */
  readonly centre = input.required<string>();
  /** The heading of the amounts. */
  readonly amounts = input.required<string>();
  /** What a share is a share of: "spending". */
  readonly of = input.required<string>();
  /** The name of a last row with the whole in it, or null for none. */
  readonly total = input<string | null>(null);

  /**
   * Whether the plain table is beside it. Off, whoever uses it puts a fuller one there, with the same
   * figures and a swatch in each part's `tone`, and that is the legend.
   */
  readonly table = input(true);

  /** Whether a slice or its row can be picked. Off, they only say what they are. */
  readonly pickable = input(false);
  readonly picked = output<PickedCategory>();

  protected readonly money = money;
  protected readonly active = signal<string | null>(null);
  protected readonly showOther = signal(false);

  protected readonly slices = computed<Slice[]>(() => {
    const whole = this.whole();
    if (whole <= 0) return [];
    let start = 0;
    return this.parts().map((part) => {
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

  protected readonly anyWithin = computed(() => this.parts().some((part) => part.within?.length));

  protected readonly pointed = computed(
    () => this.slices().find((slice) => slice.key === this.active()) ?? null,
  );

  /** Other is not a category: picking it opens what is in it. */
  protected pick(slice: Slice): void {
    if (!this.pickable()) return;
    if (slice.picks) this.picked.emit(slice.picks);
    else if (slice.within) this.showOther.update((shown) => !shown);
  }

  protected pickKey(event: Event, slice: Slice): void {
    if (!this.pickable()) return;
    event.preventDefault();
    this.pick(slice);
  }

  protected share(amount: number): string {
    const percent = (amount / (this.whole() || 1)) * 100;
    return percent < 0.1 ? 'under 0.1%' : `${percent.toFixed(1)}%`;
  }
}

/**
 * The largest categories, a part each, and the rest as one part named Other.
 *
 * @param categories the largest first, every amount above zero
 * @param one what one of them is called, and `many` more than one, in the name of Other
 */
export function categoryParts(
  categories: DonutCategory[],
  one = 'category',
  many = 'categories',
): DonutPart[] {
  const named = categories.slice(0, NAMED);
  const others = categories.slice(NAMED);
  const tones = colours(named);
  const part = (c: DonutCategory, tone: string): DonutPart => ({
    key: `c${c.categoryId}`,
    picks: { category: c.categoryId ?? 'none', name: c.name ?? 'Uncategorized' },
    name: c.name ?? '',
    note: c.note,
    amount: c.amount,
    tone,
  });
  const parts = named.map((c) => part(c, tones.get(c.categoryId) ?? 'other'));
  if (others.length) {
    parts.push({
      key: 'other',
      picks: null,
      name: `Other, ${counted(others.length, one, many)}`,
      amount: sumMoney(others.map((c) => c.amount)),
      tone: 'other',
      within: others.map((c) => part(c, 'other')),
    });
  }
  return parts;
}

/** A colour for each category on show: its own if it owns one, or one nobody on show owns. */
export function colours(
  shown: Pick<DonutCategory, 'categoryId' | 'position'>[],
): Map<number | null, string> {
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
