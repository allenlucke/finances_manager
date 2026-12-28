import { SpendRow } from './models';
import { yearStanding } from './targets';

/** The sentence a dashboard line says of a yearly target. The Budget screen has the figures in columns. */
describe('yearStanding', () => {
  const row = (more: Partial<SpendRow>): SpendRow => ({
    month: '2020-07-01',
    categoryId: 1,
    categoryName: 'Clothing',
    categoryKind: 'expense',
    ledgerEntityId: 1,
    netAmount: 100,
    targetAmount: null,
    remaining: null,
    transactionCount: 1,
    targetCadence: 'yearly',
    yearTarget: 1000,
    yearSpent: 1185,
    yearRemaining: -185,
    yearCarriedIn: null,
    ...more,
  });

  it('says how the year stands, over or under, and nothing for a monthly target', () => {
    expect(yearStanding(row({}))).toBe('$1,185.00 of $1,000.00 in 2020, $185.00 over');
    const now = { month: `${new Date().getFullYear()}-01-01`, yearSpent: 115, yearRemaining: 885 };
    expect(yearStanding(row(now))).toBe('$115.00 of $1,000.00 this year, $885.00 left');
    expect(yearStanding(row({ yearTarget: null, yearSpent: null }))).toBeNull();
  });

  it('says what came in of a yearly amount expected, with nothing left or over', () => {
    const income = { categoryKind: 'income' as const, yearSpent: -400, yearRemaining: null };
    expect(yearStanding(row(income))).toBe('$400.00 of $1,000.00 in 2020');
  });

  it('reads a fund by what is left with what earlier years left', () => {
    const fund = { yearTarget: 5000, yearSpent: 6000, yearRemaining: 2500, yearCarriedIn: 3500 };
    expect(yearStanding(row(fund))).toBe(
      '$2,500.00 left in the fund: $5,000.00 for 2020, $3,500.00 carried in, $6,000.00 spent',
    );
    expect(yearStanding(row({ yearSpent: 900, yearRemaining: -100, yearCarriedIn: -200 }))).toBe(
      'Fund overdrawn by $100.00: $1,000.00 for 2020, $200.00 overdrawn before, $900.00 spent',
    );
  });
});
