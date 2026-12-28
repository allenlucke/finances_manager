import { provideZonelessChangeDetection } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { DaySeries, LinesChartComponent } from './lines-chart';
import { readLine } from './read-chart.testing';

/** Each line is where its figures are, on one axis, and can be read without seeing it. */
describe('LinesChartComponent', () => {
  const at = (asOf: string, amount: number) => ({ asOf, amount });
  const house: DaySeries = {
    name: 'House',
    note: 'from Dec 3, 2026',
    tone: 'in',
    points: [at('2026-12-03', 3000), at('2026-12-07', 4000), at('2026-12-11', 4000)],
    stepped: true,
    marks: ['2026-12-03', '2026-12-07'],
  };
  const loan: DaySeries = {
    name: 'Loan',
    note: 'from Dec 1, 2026',
    tone: 'out',
    points: [at('2026-12-01', -2000), at('2026-12-11', -1000)],
    stepped: false,
    marks: [],
  };

  function draw(series: DaySeries[]) {
    TestBed.configureTestingModule({ providers: [provideZonelessChangeDetection()] });
    const fixture = TestBed.createComponent(LinesChartComponent);
    const inputs = { label: 'House and Loan', series, from: '2026-12-01', to: '2026-12-11' };
    for (const [name, value] of Object.entries(inputs)) fixture.componentRef.setInput(name, value);
    fixture.detectChanges();
    const root = fixture.nativeElement as HTMLElement;
    const all = (selector: string) =>
      [...root.querySelectorAll(selector)].map((e) => e.textContent?.replace(/\s+/g, ' ').trim());
    const key = (name: string) => {
      root.querySelector('svg')!.dispatchEvent(new KeyboardEvent('keydown', { key: name }));
      fixture.detectChanges();
    };
    return { root, all, key };
  }

  it('draws a stated value level until the next, and a debt straight, about one zero', () => {
    const { root, all } = draw([house, loan]);
    expect(readLine(root, '[data-series="House"] .line')).toEqual([
      { across: 20, dollars: 3000 },
      { across: 60, dollars: 3000 },
      { across: 60, dollars: 4000 },
      { across: 100, dollars: 4000 },
      { across: 100, dollars: 4000 },
    ]);
    expect(readLine(root, '[data-series="Loan"] .line')).toEqual([
      { across: 0, dollars: -2000 },
      { across: 100, dollars: -1000 },
    ]);
    expect(root.querySelectorAll('.baseline')).toHaveLength(1);
    expect(root.querySelectorAll('.ring')).toHaveLength(2);
    expect(all('.legend > span')).toEqual(['House, from Dec 3, 2026', 'Loan, from Dec 1, 2026']);
    expect(all('.end-name')).toEqual(['House', 'Loan']);
  });

  it('names no line at its end when two end on top of each other', () => {
    const { all } = draw([house, { ...loan, points: [at('2026-12-11', 3990)] }]);
    expect(all('.end-name')).toEqual([]);
  });

  it('reads out every line on a day, and says not known before one begins', () => {
    const { all, key } = draw([house, loan]);
    key('Home');
    expect(all('.tip span')).toEqual(['House: not known', 'Loan: -$2,000.00']);
    key('End');
    expect(all('.tip span')).toEqual(['House: $4,000.00', 'Loan: -$1,000.00']);
    key('Escape');
    expect(all('.tip')).toEqual([]);
    expect(all('tbody tr').at(-1)).toMatch(/^Dec 1, 2026 ?— ?-\$2,000\.00$/);
  });

  it('has no legend for one line', () => {
    expect(draw([house]).all('.legend')).toEqual([]);
  });
});
