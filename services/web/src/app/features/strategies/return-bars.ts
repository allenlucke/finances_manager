import { Component, computed, input } from '@angular/core';

export interface ReturnBar {
  of: 'rule' | 'holding';
  value: number;
}

/** The stretch a set of bars is drawn on, with zero always in it. */
export interface ReturnRange {
  low: number;
  high: number;
}

export function rangeOf(values: number[]): ReturnRange {
  return { low: Math.min(0, ...values), high: Math.max(0, ...values) };
}

/**
 * A rule's return and holding's, each a bar from one zero: blue for the rule, grey for holding. The
 * figures are always in words beside them, so a reader is not told of the bars.
 */
@Component({
  selector: 'app-return-bars',
  host: { 'aria-hidden': 'true' },
  template: `
    @for (bar of drawn(); track bar.of) {
      <span class="bar"
        ><i [class]="bar.of" [style.left.%]="bar.left" [style.width.%]="bar.width"></i
      ></span>
    }
    <b [style.left.%]="zeroAt()"></b>
  `,
  styles: `
    :host {
      position: relative;
      display: grid;
      gap: 2px;
      padding: 4px 0;
    }
    .bar {
      position: relative;
      height: 8px;
    }
    i {
      position: absolute;
      inset-block: 0;
      min-width: 2px;
      border-radius: 2px;
    }
    .rule {
      background: var(--series-in);
    }
    .holding {
      background: var(--series-due);
    }
    b {
      position: absolute;
      inset-block: 0;
      width: 1px;
      background: var(--mat-sys-outline);
    }
  `,
})
export class ReturnBarsComponent {
  readonly bars = input.required<ReturnBar[]>();
  /** Shared by every pair that is meant to be compared. */
  readonly range = input.required<ReturnRange>();

  private readonly span = computed(() => this.range().high - this.range().low || 1);
  protected readonly zeroAt = computed(() => (-this.range().low / this.span()) * 100);
  protected readonly drawn = computed(() =>
    this.bars().map(({ of, value }) => ({
      of,
      left: ((Math.min(0, value) - this.range().low) / this.span()) * 100,
      width: (Math.abs(value) / this.span()) * 100,
    })),
  );
}
