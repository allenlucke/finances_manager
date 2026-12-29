import { Component, computed, input, signal } from '@angular/core';
import { columnPath, hostWidth, scale, stepTo } from '../../shared/chart-scale';
import { pct } from './figures';

/** One symbol's two returns, in percent. */
export interface SymbolReturns {
  symbol: string;
  rule: number;
  holding: number;
}

/** Fewer than this and the table says it at a glance. */
export const LEADS_FROM = 3;

const HEIGHT = 200;
const TOP = 8;
const FOOT = 22;
const BAR = 24;
/** What a symbol's name needs under its bar. */
const NAME = 40;

/** Percentage points, with the sign in words' place: "+4.2 points". */
export function points(value: number): string {
  return `${value > 0 ? '+' : ''}${value.toFixed(1)} points`;
}

/**
 * What a rule returned less what holding did, a bar a symbol, the furthest ahead first. One axis, in
 * percentage points. The table of the same figures is the screen's own, folded beneath.
 */
@Component({
  selector: 'app-symbol-leads',
  template: `
    <h4>The rule less holding, on each symbol</h4>
    <div class="legend">
      <span><i class="swatch ahead" aria-hidden="true"></i>The rule ahead</span>
      <span><i class="swatch behind" aria-hidden="true"></i>Holding ahead</span>
      <span class="muted">in percentage points, over the whole period</span>
    </div>
    <div class="plot" (pointerleave)="active.set(null)">
      <svg
        role="img"
        tabindex="0"
        [attr.aria-label]="label()"
        [attr.width]="width()"
        [attr.height]="height"
        (keydown)="key($event)"
        (focus)="active() === null && active.set(0)"
        (blur)="active.set(null)"
      >
        @for (tick of ticks(); track tick.y) {
          <line
            class="grid"
            [attr.x1]="left"
            [attr.x2]="width()"
            [attr.y1]="tick.y"
            [attr.y2]="tick.y"
          />
          <text class="points" [attr.x]="left - 8" [attr.y]="tick.y + 4">{{ tick.label }}</text>
        }
        @for (bar of bars(); track bar.symbol; let i = $index) {
          <rect
            class="hit"
            y="0"
            [class.active]="active() === i"
            [attr.x]="bar.x"
            [attr.width]="slot()"
            [attr.height]="height - foot"
            (pointerenter)="active.set(i)"
            (pointerdown)="active.set(i)"
          />
          <path [attr.class]="bar.lead > 0 ? 'bar ahead' : 'bar behind'" [attr.d]="bar.path" />
          @if (named()) {
            <text class="name" [attr.x]="bar.middle" [attr.y]="height - 6">{{ bar.symbol }}</text>
          }
        }
        <line
          class="baseline"
          [attr.x1]="left"
          [attr.x2]="width()"
          [attr.y1]="zero()"
          [attr.y2]="zero()"
        />
      </svg>
      @if (pointed(); as p) {
        <div class="tip" aria-hidden="true" [style.--x]="p.middle + 'px'">
          <strong>{{ p.symbol }}: {{ points(p.lead) }}</strong>
          <span>Rule {{ pct(p.rule) }}, holding {{ pct(p.holding) }}</span>
        </div>
      }
      <span class="visually-hidden" aria-live="polite">
        @if (pointed(); as p) {
          {{ p.symbol }}: {{ points(p.lead) }}. Rule {{ pct(p.rule) }}, holding
          {{ pct(p.holding) }}.
        }
      </span>
    </div>
    @if (!named()) {
      <p class="muted small">Point at a bar for its symbol. They are all in the table beneath.</p>
    }
  `,
  styleUrl: './symbol-leads.scss',
})
export class SymbolLeadsComponent {
  readonly rows = input.required<SymbolReturns[]>();

  protected readonly pct = pct;
  protected readonly points = points;
  protected readonly height = HEIGHT;
  protected readonly foot = FOOT;
  protected readonly left = 52;
  protected readonly width = hostWidth();
  protected readonly active = signal<number | null>(null);

  private readonly sorted = computed(() =>
    this.rows()
      .map((r) => ({ ...r, lead: r.rule - r.holding }))
      .sort((a, b) => b.lead - a.lead || a.symbol.localeCompare(b.symbol)),
  );
  private readonly axis = computed(() => scale([0, ...this.sorted().map((r) => r.lead)], true));
  protected readonly ticks = computed(() =>
    this.axis().ticks.map((tick) => ({
      y: this.y(tick),
      label: `${tick > 0 ? '+' : ''}${tick.toLocaleString('en-US')}`,
    })),
  );
  protected readonly zero = computed(() => this.y(0));
  protected readonly slot = computed(() =>
    Math.min(72, (this.width() - this.left) / Math.max(1, this.rows().length)),
  );
  protected readonly named = computed(() => this.slot() >= NAME);
  protected readonly bars = computed(() => {
    const slot = this.slot();
    const bar = Math.max(1, Math.min(BAR, slot - 2));
    return this.sorted().map((r, i) => {
      const x = this.left + i * slot;
      return {
        ...r,
        x,
        middle: x + slot / 2,
        path: columnPath(x + (slot - bar) / 2, bar, this.zero(), this.y(r.lead)),
      };
    });
  });
  protected readonly pointed = computed(() => {
    const at = this.active();
    return at === null ? null : (this.bars()[at] ?? null);
  });
  protected readonly label = computed(() => {
    const ahead = this.sorted().filter((r) => r.lead > 0).length;
    return (
      `The rule's return less holding's on ${this.rows().length} symbols, the furthest ahead first. ` +
      `The rule was ahead on ${ahead}. Use the arrow keys to read each.`
    );
  });

  protected key(event: KeyboardEvent): void {
    if (event.key === 'Escape') {
      this.active.set(null);
      return;
    }
    const to = stepTo(event.key, this.active(), this.rows().length);
    if (to !== null) {
      event.preventDefault();
      this.active.set(to);
    }
  }

  private y(value: number): number {
    const { low, high } = this.axis();
    return HEIGHT - FOOT - ((value - low) / (high - low)) * (HEIGHT - FOOT - TOP);
  }
}
