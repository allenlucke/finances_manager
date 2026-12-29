import { MonthOverTime } from '../../core/models';
import { compareYears } from './compare-years';

const month = (iso: string, income: number, spending: number, more: Partial<MonthOverTime> = {}) =>
  ({
    month: `${iso}-01`,
    income,
    spending,
    kept: income - spending,
    complete: true,
    onRecord: true,
    ...more,
  }) as MonthOverTime;
const year = (y: number, count: number, income: number, spending: number) =>
  Array.from({ length: count }, (_, i) =>
    month(`${y}-${String(i + 1).padStart(2, '0')}`, income, spending),
  );

/** Like with like: a year that is not over is never held against a whole one. */
describe('compareYears', () => {
  it('compares two whole years, with nothing to add', () => {
    // 12 x 100 against 12 x 90, 12 x 50 against 12 x 60, and nothing changed is said too.
    expect(compareYears([...year(2024, 12, 90, 60), ...year(2025, 12, 100, 50)], 2025)).toEqual({
      income: '$120.00 more than in 2024',
      spending: '$120.00 less than in 2024',
      kept: '$240.00 more than in 2024',
      note: null,
    });
    const same = [...year(2024, 12, 90, 60), ...year(2025, 12, 90, 60)];
    expect(compareYears(same, 2025).income).toBe('The same as in 2024');
  });

  it('holds only the finished months against the same ones of the year before', () => {
    const months = [
      ...year(2025, 12, 1000, 400),
      month('2026-01', 1100, 400),
      month('2026-02', 1100, 350.5),
      month('2026-03', 5000, 9999, { complete: false }),
    ];
    // January and February only: 2200 against 2000, 750.50 against 800. March is in neither.
    expect(compareYears(months, 2026)).toEqual({
      income: 'January to February: $200.00 more than in 2025',
      spending: 'January to February: $49.50 less than in 2025',
      kept: 'January to February: $249.50 more than in 2025',
      note: '2026 is not over, so only its finished months are compared, with the same months of 2025.',
    });
  });

  it('leaves out months the year before does not have on record', () => {
    const months = [
      month('2024-10', 0, 0, { onRecord: false }),
      month('2024-11', 100, 10),
      month('2024-12', 100, 10),
      ...year(2025, 12, 150, 10),
    ];
    const compared = compareYears(months, 2025);
    expect(compared.income).toBe('November to December: $100.00 more than in 2024');
    expect(compared.spending).toBe('November to December: the same as in 2024');
    expect(compared.note).toBe('Only the months both years have in full are compared.');
  });

  it('says in words that there is nothing to compare with', () => {
    expect(compareYears(year(2026, 3, 1, 1), 2026)).toEqual({
      income: null,
      spending: null,
      kept: null,
      note: 'Nothing from 2025 is on record to compare this with.',
    });
    const first = [...year(2025, 12, 1, 1), month('2026-01', 1, 1, { complete: false })];
    expect(compareYears(first, 2026).income).toBeNull();
    expect(compareYears(first, 2026).note).toContain('nothing to compare yet');
  });
});
