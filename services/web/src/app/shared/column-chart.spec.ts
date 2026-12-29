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

  it('marks what a month is held against, and outlines one that is held against nothing', () => {
    const { fixture, root, text } = draw({
      series: [{ name: 'Spent', tone: 'out' }],
      markName: 'Target',
      hollowName: 'Spent, no target',
      months: [
        { month: '2026-10-01', values: [300], mark: null, hollow: true },
        { month: '2026-11-01', values: [200], mark: 400 },
      ],
    });
    expect(root.querySelectorAll('g.hollow path')).toHaveLength(1);
    const marks = root.querySelectorAll('line.mark');
    expect(marks).toHaveLength(1);
    // The axis has room for a mark above every bar, and 400 is twice as high as 200.
    const zero = Number(root.querySelector('.baseline')!.getAttribute('y1'));
    const bar = Number(
      /H[\d.]+Q[\d.]+,([\d.]+)/.exec(
        root.querySelectorAll('path.tone-out')[1].getAttribute('d')!,
      )![1],
    );
    const mark = Number(marks[0].getAttribute('y1'));
    expect((zero - mark) / (zero - bar)).toBeCloseTo(2, 1);
    expect(text('.legend')).toBe('SpentSpent, no targetTarget');

    const say = (at: number) => {
      root.querySelectorAll('.hit')[at].dispatchEvent(new Event('pointerenter'));
      fixture.detectChanges();
      return text('[aria-live]');
    };
    expect(say(1)).toBe('November 2026: Spent $200.00. Target $400.00.');
    expect(say(0)).toBe('October 2026: Spent, no target $300.00.');
    expect(text('tbody')).toBe('November 2026$200.00$400.00October 2026$300.00—');
  });

  it('needs no legend for one series of whole months', () => {
    const { root } = draw({
      series: [{ name: 'Spent', tone: 'out' }],
      months: [{ month: '2026-10-01', values: [40] }],
    });
    expect(root.querySelector('.legend')).toBeNull();
  });

  it('takes names, a unit and more to say, and keeps every column of a fitted one in view', () => {
    const { fixture, root, text } = draw({
      unit: 'Week',
      fit: true,
      partialName: 'only 3 days',
      months: Array.from({ length: 40 }, (_, i) => ({
        month: '2027-01-04',
        name: 'Week ' + i,
        tick: 'Jan 4',
        values: [10, 5],
        details: i === 1 ? ['Rent -$5.00'] : [],
        partial: i === 39,
      })),
    });
    const chart = fixture.componentInstance as unknown as Record<string, () => number>;
    expect(chart['wide']() + chart['left']()).toBeLessThanOrEqual(chart['host']());
    // Names that would run into each other are left out, and neither end is cut.
    const names = [...root.querySelectorAll('text.month')].filter((t) => t.textContent!.trim());
    expect(names.length).toBeGreaterThan(2);
    expect(names.length).toBeLessThan(20);
    expect(Number(names[0].getAttribute('x'))).toBeGreaterThanOrEqual(15);

    root.querySelectorAll('.hit')[1].dispatchEvent(new Event('pointerenter'));
    fixture.detectChanges();
    expect(text('.tip')).toContain('Rent -$5.00');
    expect(text('[aria-live]')).toContain('Week 1: Came in $10.00. Kept $5.00. Rent -$5.00');
    root.querySelectorAll('.hit')[2].dispatchEvent(new Event('pointerenter'));
    fixture.detectChanges();
    expect(text('.tip')).not.toContain('Rent');
    expect(text('.legend')).toContain('Fainter: only 3 days');
    expect(text('thead')).toContain('Week');
    expect(root.querySelector('svg[role=img]')!.getAttribute('aria-label')).toContain('each week.');
  });
});
