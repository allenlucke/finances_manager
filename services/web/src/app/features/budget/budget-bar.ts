import { Component, computed, input } from '@angular/core';

/**
 * How much of what there was to spend is gone, for the eye: the figures beside it say it to everyone.
 * Nothing spent is no bar at all.
 */
@Component({
  selector: 'app-budget-bar',
  template: `
    @if (share(); as part) {
      <div class="bar" [class.full]="left()! < 0" aria-hidden="true">
        <span [style.width.%]="part"></span>
      </div>
    }
  `,
  styles: `
    .bar {
      height: 4px;
      overflow: hidden;
      background: var(--mat-sys-surface-container-highest);
      border-radius: 3px;
    }

    span {
      display: block;
      height: 100%;
      // The kind of target it is of, by its group's colour.
      background: var(--accent, var(--budget-monthly));
      border-radius: inherit;
    }

    .full span {
      background: var(--app-warn);
    }
  `,
})
export class BudgetBarComponent {
  readonly spent = input.required<number | null>();
  readonly left = input.required<number | null>();

  /** As a width, or null where there is nothing to draw. */
  protected readonly share = computed(() => {
    const spent = this.spent();
    const left = this.left();
    if (spent === null || left === null || spent <= 0) {
      return null;
    }
    const whole = spent + left;
    return whole <= 0 ? 100 : Math.min(100, (spent / whole) * 100);
  });
}
