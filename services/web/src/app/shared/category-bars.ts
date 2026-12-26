import { Component, computed, input } from '@angular/core';
import { NgTemplateOutlet } from '@angular/common';
import { MatIconModule } from '@angular/material/icon';
import { MatTooltipModule } from '@angular/material/tooltip';
import { Params, RouterLink } from '@angular/router';
import { money } from '../core/money';
import { Tone, axisLabels, scale } from './chart-scale';

export interface CategoryBar {
  key: string | number;
  name: string;
  /** Said quietly after the name: whose books, or what share. */
  note?: string | null;
  amount: number;
  target?: number | null;
  /** Where it leads, with its filters. */
  link?: string;
  query?: Params;
}

/**
 * Money by category: a bar each on one dollar axis, with its figure written at it, and its target
 * as a line across it where there is one. Past the target the bar is amber and says by how much.
 */
@Component({
  selector: 'app-category-bars',
  imports: [NgTemplateOutlet, RouterLink, MatIconModule, MatTooltipModule],
  templateUrl: './category-bars.html',
  styleUrl: './category-bars.scss',
  host: { '[class.tone-in]': "tone() === 'in'" },
})
export class CategoryBarsComponent {
  readonly label = input.required<string>();
  readonly bars = input.required<CategoryBar[]>();
  readonly tone = input<Tone>('out');
  /** What the figure is, at the head of its column: "Spent". */
  readonly valueName = input('Spent');
  /** Off where the screen has a table of the same figures already. */
  readonly table = input(true);

  protected readonly money = money;
  private readonly axis = computed(() =>
    scale([0, ...this.bars().flatMap((b) => [Math.max(0, b.amount), b.target ?? 0])], true, 3),
  );
  protected readonly ticks = computed(() => {
    const labels = axisLabels(this.axis().ticks);
    return this.axis().ticks.map((tick, i) => ({ at: this.across(tick), label: labels[i] }));
  });
  protected readonly anyTarget = computed(() => this.bars().some((b) => hasTarget(b)));

  protected readonly rows = computed(() =>
    this.bars().map((b) => {
      const target = hasTarget(b) ? b.target! : null;
      const over = target !== null && b.amount > target ? b.amount - target : null;
      const left = target !== null && over === null ? target - b.amount : null;
      return {
        ...b,
        target,
        over,
        width: b.amount > 0 ? this.across(b.amount) : 0,
        targetAt: target === null ? null : this.across(target),
        tip:
          `${b.name}: ${money(b.amount)}` +
          (target === null ? '' : ` of ${money(target)}`) +
          (over !== null ? `, ${money(over)} over` : left !== null ? `, ${money(left)} left` : '') +
          (b.link ? '. Open these transactions' : ''),
      };
    }),
  );

  private across(amount: number): number {
    return Math.round((amount / this.axis().high) * 10000) / 100;
  }
}

function hasTarget(bar: CategoryBar): boolean {
  return bar.target !== null && bar.target !== undefined;
}
