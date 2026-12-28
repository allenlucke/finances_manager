import { TestBed } from '@angular/core/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { OwnedTrade } from '../../core/symbol-models';
import { SymbolChartComponent, ticks } from './symbol-chart';

const POINTS = [
  { date: '2026-12-21', close: 100 },
  { date: '2026-12-22', close: 104 },
  { date: '2026-12-23', close: 102 },
];
const QUOTE = {
  price: 103,
  previousClose: 102,
  previousCloseAt: null,
  changePct: 0.98,
  asOf: '2026-12-24T17:00:00Z',
  closeDate: null as string | null,
  source: 'alpaca',
  behind: '',
};
const trade = (over: Partial<OwnedTrade>): OwnedTrade => ({
  date: '2026-12-22',
  accountId: 1,
  accountName: 'Example brokerage',
  kind: 'buy',
  quantity: 3,
  cash: -312,
  price: 104,
  heldForOthers: false,
  listedAs: null,
  ...over,
});

describe('ticks', () => {
  it('are round numbers that hold every price', () => {
    expect(ticks(171.2, 201.8)).toEqual([170, 180, 190, 200, 210]);
    expect(ticks(0.071, 0.094)).toEqual([0.07, 0.08, 0.09, 0.1]);
  });

  it('still make a scale when every price is the same', () => {
    const flat = ticks(1, 1);
    expect(flat[0]).toBeLessThanOrEqual(1);
    expect(flat.at(-1)).toBeGreaterThan(flat[0]);
  });
});

describe('SymbolChartComponent', () => {
  function draw(inputs: Record<string, unknown> = {}) {
    TestBed.configureTestingModule({ providers: [provideZonelessChangeDetection()] });
    const fixture = TestBed.createComponent(SymbolChartComponent);
    const all = { symbol: 'AAPL', points: POINTS, stretch: '1 month', ...inputs };
    for (const [name, value] of Object.entries(all)) fixture.componentRef.setInput(name, value);
    fixture.detectChanges();
    const root = fixture.nativeElement as HTMLElement;
    return {
      root,
      text: () => (root.textContent ?? '').replace(/\s+/g, ' '),
      plot: root.querySelector<SVGElement>('.frame svg')!,
      tip: () => (root.querySelector('.tip')?.textContent ?? '').replace(/\s+/g, ' ').trim(),
      press: (key: string) => {
        root.querySelector('.frame svg')!.dispatchEvent(new KeyboardEvent('keydown', { key }));
        fixture.detectChanges();
      },
      update: () => fixture.detectChanges(),
    };
  }

  it('is one line, described in words, with no quote or trade it was not given', () => {
    const chart = draw();
    expect(chart.plot.querySelectorAll('path.line')).toHaveLength(1);
    expect(chart.plot.getAttribute('aria-label')).toContain(
      'AAPL daily closing prices, 1 month: $100.00 on Dec 21, 2026 to $102.00 on Dec 23, 2026',
    );
    expect(chart.plot.querySelector('.ring')).toBeNull();
    expect(chart.plot.querySelector('.mark')).toBeNull();
    expect(chart.text()).not.toContain('Latest quote');
    expect(chart.text()).not.toContain('Bought');
  });

  it('draws the quote as a ring of its own, and never as a point of the line', () => {
    const chart = draw({ latest: QUOTE });
    expect(chart.plot.querySelectorAll('.ring')).toHaveLength(1);
    expect(chart.plot.querySelector('path.line')!.getAttribute('d')!.match(/[ML]/g)).toHaveLength(
      3,
    );
    expect(chart.text()).toContain('Latest quote, $103.00, as of Dec 24, 2026');
  });

  it('draws no ring for a closing price that is already the end of the line', () => {
    const chart = draw({ latest: { ...QUOTE, closeDate: '2026-12-23' } });
    expect(chart.plot.querySelector('.ring')).toBeNull();
    expect(chart.text()).not.toContain('Latest quote');
  });

  it('marks purchases and sales in the stretch, and nothing else that moved', () => {
    const chart = draw({
      trades: [
        trade({}),
        trade({ kind: 'sell', quantity: -1, date: '2026-12-23' }),
        trade({ kind: 'split', price: null }),
        trade({ date: '2025-01-02' }),
      ],
    });
    expect(chart.plot.querySelectorAll('.mark')).toHaveLength(2);
    expect(chart.plot.querySelectorAll('.mark.sell')).toHaveLength(1);
    expect(chart.text()).toContain('Bought');
    expect(chart.text()).toContain('Sold');
  });

  it('reads a day at a time from the keyboard, with what was traded on it', () => {
    const chart = draw({ trades: [trade({})] });
    expect(chart.tip()).toBe('');
    chart.press('Home');
    expect(chart.tip()).toContain('$100.00');
    expect(chart.tip()).not.toContain('Bought');
    chart.press('ArrowRight');
    expect(chart.tip()).toContain('$104.00');
    expect(chart.tip()).toContain('Dec 22, 2026');
    expect(chart.tip()).toContain('Bought 3 at $104.00, Example brokerage');
    chart.press('Escape');
    expect(chart.tip()).toBe('');
  });

  it('has every figure in a table, newest first, once it is opened', () => {
    const chart = draw();
    const details = chart.root.querySelector('details')!;
    expect(chart.text()).toContain('Show the figures (3 days)');
    expect(details.querySelector('table')).toBeNull();
    details.open = true;
    details.dispatchEvent(new Event('toggle'));
    chart.update();
    const rows = [...details.querySelectorAll('tbody tr')].map((r) =>
      [...r.querySelectorAll('td')].map((c) => c.textContent?.trim()),
    );
    expect(rows).toEqual([
      ['Dec 23, 2026', '$102.00'],
      ['Dec 22, 2026', '$104.00'],
      ['Dec 21, 2026', '$100.00'],
    ]);
  });
});
