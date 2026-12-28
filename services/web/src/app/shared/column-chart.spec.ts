import { provideZonelessChangeDetection } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { ColumnChartComponent } from './column-chart';

describe('ColumnChartComponent', () => {
  function draw(inputs: Record<string, unknown> = {}) {
    TestBed.configureTestingModule({ providers: [provideZonelessChangeDetection()] });
    const fixture = TestBed.createComponent(ColumnChartComponent);
    const all = {
      label: 'Money each month',
      series: [
        { name: 'Came in', tone: 'in' },
        { name: 'Kept', tone: 'kept' },
      ],
      months: [
        { month: '2026-10-01', values: [4000, 1000] },
        { month: '2026-11-01', values: [0, -2000] },
        { month: '2026-12-01', values: [500, 420], partial: true },
      ],
      ...inputs,
    };
    for (const [name, value] of Object.entries(all)) fixture.componentRef.setInput(name, value);
    fixture.detectChanges();
    const root = fixture.nativeElement as HTMLElement;
    const text = (selector: string) =>
      (root.querySelector(selector)?.textContent ?? '').replace(/\s+/g, ' ').trim();
    return { fixture, root, text };
  }

  it('draws no bar for nothing, one below the line for less than nothing, and the month so far fainter', () => {
    const { root } = draw();
    expect(root.querySelectorAll('path.tone-in')).toHaveLength(2);
    expect(root.querySelectorAll('path.tone-kept')).toHaveLength(3);
    expect(root.querySelectorAll('g.partial path')).toHaveLength(2);
    const zero = Number(root.querySelector('.baseline')!.getAttribute('y1'));
    const ends = [...root.querySelectorAll('path.tone-kept')].map((p) =>
      Number(/V([\d.]+)/.exec(p.getAttribute('d')!)![1]),
    );
    expect(ends[0]).toBeLessThan(zero);
    expect(ends[1]).toBeGreaterThan(zero);
    // Dollars are beside what scrolls and not in it.
    expect(root.querySelectorAll('.chart-scroll text.dollars')).toHaveLength(0);
    expect(root.querySelectorAll('text.dollars').length).toBeGreaterThan(2);
  });

  it('fills the screen with whole months when there are more than fit', () => {
    const months = Array.from({ length: 40 }, (_, i) => ({
      month: `${2023 + Math.floor(i / 12)}-${String((i % 12) + 1).padStart(2, '0')}-01`,
      values: [100, 50],
    }));
    const { fixture } = draw({ months });
    const chart = fixture.componentInstance as unknown as Record<string, () => number>;
    const shown = (chart['host']() - chart['left']()) / chart['slot']();
    expect(shown).toBeLessThan(40);
    expect(shown).toBeCloseTo(Math.round(shown), 6);
  });

  it('says every figure of the month pointed at, and has them in a table', () => {
    const { fixture, root, text } = draw();
    expect(root.querySelector('.tip')).toBeNull();
    root.querySelectorAll('.hit')[1].dispatchEvent(new Event('pointerenter'));
    fixture.detectChanges();
    expect(text('.tip')).toBe('November 2026$0.00Came in-$2,000.00Kept');

    root
      .querySelector('.chart-scroll svg')!
      .dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowRight' }));
    fixture.detectChanges();
    expect(text('[aria-live]')).toBe('December 2026 so far: Came in $500.00. Kept $420.00.');
    expect(text('.legend')).toBe('Came inKeptFainter: the month so far');
    expect(text('tbody')).toBe(
      'December 2026 so far$500.00$420.00November 2026$0.00-$2,000.00October 2026$4,000.00$1,000.00',
    );
  });

  it('needs no legend for one series of whole months', () => {
    const { root } = draw({
      series: [{ name: 'Spent', tone: 'out' }],
      months: [{ month: '2026-10-01', values: [40] }],
    });
    expect(root.querySelector('.legend')).toBeNull();
  });
});
