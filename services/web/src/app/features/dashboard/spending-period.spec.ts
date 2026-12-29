import { PERIODS, stretchOf } from './spending-period';

describe('stretchOf', () => {
  const all = (now: Date) =>
    PERIODS.map(({ value }) => {
      const { from, to, words } = stretchOf(value, now);
      return [from, to, words];
    });

  it('works out each period from the day, across the turn of a year and in February', () => {
    expect(all(new Date(2026, 11, 29))).toEqual([
      ['2026-12-01', '2026-12-31', 'December 2026 so far'],
      ['2026-11-01', '2026-11-30', 'November 2026'],
      ['2026-09-01', '2026-11-30', 'September to November 2026'],
      ['2026-01-01', '2026-12-31', '2026 so far'],
      ['2025-01-01', '2025-12-31', '2025'],
    ]);
    expect(all(new Date(2028, 1, 29))).toEqual([
      ['2028-02-01', '2028-02-29', 'February 2028 so far'],
      ['2028-01-01', '2028-01-31', 'January 2028'],
      ['2027-11-01', '2028-01-31', 'November 2027 to January 2028'],
      ['2028-01-01', '2028-02-29', '2028 so far'],
      ['2027-01-01', '2027-12-31', '2027'],
    ]);
  });

  it('never says nothing was spent in a time the records may not reach', () => {
    const now = new Date(2026, 11, 29);
    expect(stretchOf('last-year', now).empty).toBe('No spending is on record for 2025.');
    expect(stretchOf('this-year', now).empty).toBe('Nothing has been spent in 2026 yet.');
  });
});
