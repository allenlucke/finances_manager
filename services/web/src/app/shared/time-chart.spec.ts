import { provideZonelessChangeDetection } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { readLine } from './read-chart.testing';
import { TimeChartComponent } from './time-chart';

/** The line is where its figures are, its lighter part ends where it should, and it can be read. */
describe('TimeChartComponent', () => {
  const points = [
    { asOf: '2026-12-01', amount: 1000 },
    { asOf: '2026-12-05', amount: 3000 },
    { asOf: '2026-12-06', amount: -500 },
    { asOf: '2026-12-11', amount: 2000 },
  ];

  function draw(inputs: Record<string, unknown> = {}) {
    TestBed.configureTestingModule({ providers: [provideZonelessChangeDetection()] });
    const fixture = TestBed.createComponent(TimeChartComponent);
    for (const [name, value] of Object.entries({ label: 'Cash', points, ...inputs })) {
      fixture.componentRef.setInput(name, value);
    }
    fixture.detectChanges();
    const root = fixture.nativeElement as HTMLElement;
    const all = (selector: string) =>
      [...root.querySelectorAll(selector)].map((e) => e.textContent?.replace(/\s+/g, ' ').trim());
    const key = (name: string) => {
      root.querySelector('svg')!.dispatchEvent(new KeyboardEvent('keydown', { key: name }));
      fixture.detectChanges();
    };
    return { fixture, root, all, key };
  }

  it('places each figure by its date, against dollars at round lines', () => {
    const { root, all } = draw();
    expect(readLine(root)).toEqual([
      { across: 0, dollars: 1000 },
      { across: 40, dollars: 3000 },
      { across: 50, dollars: -500 },
      { across: 100, dollars: 2000 },
    ]);
    expect(all('text.dollars')).toEqual(['-$1,000', '$0', '$1,000', '$2,000', '$3,000']);
    expect(all('text.day')).toContain('Dec 1');
    // Zero is on the axis, so the fill down to it says no more than the figures do.
    expect(root.querySelector('polygon.area')).not.toBeNull();
    expect(root.querySelector('.lighter')).toBeNull();
  });

  it('draws percents as percents, on the axis, in the tip and in the table', () => {
    const { root, all, key } = draw({
      percent: true,
      points: [
        { asOf: '2026-12-01', amount: 1.5 },
        { asOf: '2026-12-11', amount: 4.76 },
      ],
    });
    expect(all('text.dollars')).toEqual(['0%', '2%', '4%', '6%']);
    key('End');
    expect(all('.tip strong')).toEqual(['4.8%']);
    expect(root.textContent).not.toContain('$');
  });

  it('holds a stated figure level until the next one, and does not slope to it', () => {
    const { root } = draw({ stepped: true });
    expect(readLine(root)).toEqual([
      { across: 0, dollars: 1000 },
      { across: 40, dollars: 1000 },
      { across: 40, dollars: 3000 },
      { across: 50, dollars: 3000 },
      { across: 50, dollars: -500 },
      { across: 100, dollars: -500 },
      { across: 100, dollars: 2000 },
    ]);
  });

  it('draws a line far from zero close up, and does not fill under it', () => {
    const { root, all } = draw({
      points: [
        { asOf: '2026-12-01', amount: 41_000 },
        { asOf: '2026-12-11', amount: 44_000 },
      ],
    });
    expect(all('text.dollars')).toEqual(['$41K', '$42K', '$43K', '$44K']);
    expect(root.querySelector('polygon.area')).toBeNull();
  });

  it('draws what is before the complete part lighter, up to its first day', () => {
    const { root } = draw({ solidFrom: '2026-12-06' });
    expect(readLine(root, '.lighter').map((p) => p.across)).toEqual([0, 40, 50]);
    expect(readLine(root).map((p) => p.across)).toEqual([50, 100]);
  });

  it('names a marked day, and never two names over each other', () => {
    const { root, all } = draw({
      markers: [
        { asOf: '2026-12-05', label: 'House joins, +$2,000', weight: 2000 },
        { asOf: '2026-12-06', label: 'Loan joins, -$3,500', weight: 3500 },
      ],
    });
    expect(all('.mark-name')).toEqual(['House joins, +$2,000', 'Loan joins, -$3,500']);
    const rows = [...root.querySelectorAll('.mark-name')].map((t) => t.getAttribute('y'));
    const sides = [...root.querySelectorAll('.mark-name')].map((t) =>
      t.getAttribute('text-anchor'),
    );
    expect(rows[0] !== rows[1] || sides[0] !== sides[1]).toBe(true);
    expect(root.querySelectorAll('.ring')).toHaveLength(2);
  });

  it('names a marked day in fewer words only when the whole of it has no room', () => {
    const marked = (label: string) =>
      draw({ markers: [{ asOf: '2026-12-05', label, short: 'Loan, -$3,500', weight: 1 }] }).all(
        '.mark-name',
      );
    expect(marked('Loan counted from here, -$3,500')).toEqual(['Loan counted from here, -$3,500']);
    TestBed.resetTestingModule();
    expect(marked('x'.repeat(200))).toEqual(['Loan, -$3,500']);
  });

  it('marks a day it has no room to name, and leaves out one off the axis', () => {
    const { all, root } = draw({
      markers: [
        { asOf: '2026-12-05', label: 'x'.repeat(200), weight: 1 },
        { asOf: '2026-01-01', label: 'Long ago', weight: 9 },
      ],
    });
    expect(all('.mark-name')).toEqual([]);
    expect(root.querySelectorAll('.ring')).toHaveLength(1);
  });

  it('reads out a day at a time from the keyboard, with what else there is to say, and stops', () => {
    const { root, all, key, fixture } = draw({
      valueName: 'Cash',
      details: (day: string) => (day === '2026-12-06' ? ['CITY POWER -$3,500.00'] : []),
    });
    expect(root.querySelector('.tip')).toBeNull();

    root.querySelector('svg')!.dispatchEvent(new Event('focus'));
    fixture.detectChanges();
    expect(all('.tip')[0]).toContain('$2,000.00');
    key('ArrowLeft');
    expect(all('.tip')[0]).toBe('-$500.00Cash, Dec 6, 2026CITY POWER -$3,500.00');
    expect(all('[aria-live]')[0]).toBe('Dec 6, 2026: -$500.00. CITY POWER -$3,500.00');
    key('Home');
    key('ArrowLeft');
    expect(all('.tip')[0]).toContain('$1,000.00');
    expect(all('.tip')[0]).not.toContain('CITY POWER');
    key('Escape');
    expect(root.querySelector('.tip')).toBeNull();
    expect(all('[aria-live]')[0]).toBe('');
  });

  it('has the same figures in a table, newest first, unless the screen has its own', () => {
    expect(draw({ valueName: 'Cash' }).all('tbody tr')).toEqual([
      'Dec 11, 2026$2,000.00',
      'Dec 6, 2026-$500.00',
      'Dec 5, 2026$3,000.00',
      'Dec 1, 2026$1,000.00',
    ]);
    TestBed.resetTestingModule();
    expect(draw({ table: false }).root.querySelector('table')).toBeNull();
  });

  it('draws one day as a dot and no line', () => {
    const { root } = draw({ points: [points[0]] });
    expect(root.querySelector('polyline')).toBeNull();
    expect(root.querySelectorAll('circle.dot')).toHaveLength(1);
  });
});
