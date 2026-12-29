import { Component, computed, input, output } from '@angular/core';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { LoadState } from '../core/load-state';
import { money } from '../core/money';
import { SpendingByCategory } from '../core/models';
import { categoryParts, DonutComponent, DonutPart, PickedCategory } from './donut';

/**
 * Where the money went: a donut, and beside it a table of the same figures.
 *
 * <p>The table is the one to check, and it is the legend too, so no slice depends on its colour. The
 * whole is what was spent before any category that came out at zero or below; those cannot be a slice
 * and are listed under it. Uncategorized is a slice of its own with its own name.
 *
 * <p>A category keeps its colour from one view to the next. The six it has spent most under, ever,
 * own one each; any other category on show takes a colour whose owner is not. All six can be told
 * apart in any order, which slices sorted by size need; see the stylesheet of {@link DonutComponent}.
 */
@Component({
  selector: 'app-spending-donut',
  imports: [DonutComponent, MatProgressBarModule],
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

  private readonly spent = computed(() =>
    (this.state().value()?.categories ?? []).filter((c) => c.amount > 0),
  );
  /** Refunds came to as much as the spending, or more: there is no slice of less than nothing. */
  protected readonly netted = computed(() =>
    (this.state().value()?.categories ?? []).filter((c) => c.amount <= 0),
  );

  protected readonly parts = computed<DonutPart[]>(() => {
    const parts = categoryParts(this.spent().filter((c) => c.categoryId !== null));
    const unsorted = this.spent().find((c) => c.categoryId === null);
    return unsorted
      ? [
          ...parts,
          {
            key: 'none',
            picks: { category: 'none', name: 'Uncategorized' },
            name: 'Uncategorized',
            amount: unsorted.amount,
            tone: 'none',
          },
        ]
      : parts;
  });
}
