import {
  apart,
  axisLabels,
  dateTicks,
  daysBetween,
  monthTicks,
  roughMoney,
  scale,
} from './chart-scale';

describe('chart scales', () => {
  it('ends an axis at round figures, and stands bars on zero', () => {
    expect(scale([0, 812.44, 1650], true)).toEqual({
      low: 0,
      high: 2000,
      ticks: [0, 500, 1000, 1500, 2000],
    });
    expect(scale([950, 1000], true).low).toBe(0);
    expect(scale([950, 1000], false).low).toBe(940);
  });

  it('does not leave half a chart empty under one low month', () => {
    expect(scale([0, 7900, -5300], true)).toEqual({
      low: -5300,
      high: 10000,
      ticks: [-5000, 0, 5000, 10000],
    });
  });

  it('has an axis for nothing but one figure, or nothing but zero', () => {
    const one = scale([800], false);
    expect(one.low).toBeLessThan(800);
    expect(one.high).toBeGreaterThan(800);
    expect(scale([0, 0], true).low).toBe(0);
    expect(scale([0, 0], true).high).toBeGreaterThan(0);
  });

  it('writes one kind of figure on an axis', () => {
    expect(axisLabels([0, 2000, 4000])).toEqual(['$0', '$2,000', '$4,000']);
    expect(axisLabels([-5000, 0, 5000, 10000])).toEqual(['-$5K', '$0', '$5K', '$10K']);
    expect(axisLabels([0, 2500, 5000, 7500, 10000])).toEqual([
      '$0',
      '$2.5K',
      '$5.0K',
      '$7.5K',
      '$10.0K',
    ]);
    expect(axisLabels([0, 0.5, 1])).toEqual(['$0', '$0.50', '$1.00']);
    expect(axisLabels([0, 1_000_000])).toEqual(['$0', '$1M']);
    expect(roughMoney(-150000.4)).toBe('-$150,000');
    expect(roughMoney(7500.5)).toBe('+$7,501');
  });

  it('names months over a long stretch, with a year, and days over a short one', () => {
    expect(dateTicks('2024-08-05', '2026-12-25', 5).map((t) => t.label)).toEqual([
      'Jan 2025',
      'Jul',
      'Jan 2026',
      'Jul',
    ]);
    expect(dateTicks('2026-12-22', '2026-12-25', 6).map((t) => t.label)).toEqual([
      'Dec 22',
      'Dec 23',
      'Dec 24',
      'Dec 25',
    ]);
    expect(dateTicks('2026-12-25', '2026-12-25', 6)).toHaveLength(1);
    // Across both clock changes.
    expect(daysBetween('2026-03-01', '2026-12-01')).toBe(275);
    expect(monthTicks(['2026-11-01', '2026-12-01'])).toEqual(['Nov', 'Dec']);
  });

  it('puts the year where January would be, so two Decembers are not one name', () => {
    expect(monthTicks(['2025-12-01', '2026-01-01', '2026-02-01'])).toEqual(['Dec', '2026', 'Feb']);
    expect(monthTicks(['2026-01-01', '2026-02-01'])).toEqual(['Jan', 'Feb']);
  });

  it('leaves out a name that would run into the one beside it, and keeps the one with the year', () => {
    const at = (label: string, from: number, to: number) => ({ label, from, to });
    const names = (ticks: ReturnType<typeof at>[]) => apart(ticks).map((t) => t.label);
    expect(names([at('Jul 2025', 0, 44), at('Aug', 40, 58), at('Sep', 90, 108)])).toEqual([
      'Jul 2025',
      'Sep',
    ]);
    expect(names([at('Dec', 0, 18), at('Jan 2026', 20, 64)])).toEqual(['Jan 2026']);
    expect(names([at('Oct', 0, 18), at('Nov', 40, 58)])).toEqual(['Oct', 'Nov']);
  });
});
