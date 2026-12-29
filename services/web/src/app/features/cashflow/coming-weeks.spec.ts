import { CashflowReport, ExpectedCharge } from '../../core/models';
import { comingWeeks } from './coming-weeks';

/** The weeks are the server's own rows added up, so they come to its own totals. */
describe('comingWeeks', () => {
  const row = (date: string, label: string, amount: number, direction = 'debit') =>
    ({ date, label, amount, direction, accountName: 'Everyday checking' }) as ExpectedCharge;
  const report = (upcoming: ExpectedCharge[], days = 30, first = '2026-12-28') =>
    ({ upcoming, days, forecast: [{ date: first, amount: 900 }] }) as unknown as CashflowReport;

  it('puts each row in its week, today and the last day included, to the cent', () => {
    const weeks = comingWeeks(
      report([
        row('2026-12-28', 'Water', 48.1),
        row('2027-01-03', 'Music', 11.2),
        row('2027-01-04', 'Pay', 2150, 'credit'),
        row('2027-01-27', 'Yoga', 29),
      ]),
    );
    expect(weeks.map((w) => [w.name, w.in, w.out, w.days])).toEqual([
      ['Dec 28, 2026 to Jan 3, 2027', 0, 59.3, 7],
      ['Jan 4 to Jan 10, 2027', 2150, 0, 7],
      ['Jan 11 to Jan 17, 2027', 0, 0, 7],
      ['Jan 18 to Jan 24, 2027', 0, 0, 7],
      ['Jan 25 to Jan 27, 2027', 0, 29, 3],
    ]);
    expect(weeks[0].lines).toEqual(['Water -$48.10', 'Music -$11.20']);
    expect(weeks[1].lines).toEqual(['Pay $2,150.00']);
  });

  it('is whole weeks for ninety days, and none when nothing is expected', () => {
    const weeks = comingWeeks(report([row('2027-01-04', 'Rent', 900)], 90));
    expect(weeks).toHaveLength(13);
    expect(weeks.every((w) => w.days === 7)).toBe(true);
    expect(comingWeeks(report([]))).toEqual([]);
  });

  it('with no cash to start from, begins today, or on a row the server has a day earlier', () => {
    const none = { ...report([row('2026-12-28', 'Water', 48)]), forecast: [] };
    expect(comingWeeks(none, '2026-12-28')[0].from).toBe('2026-12-28');
    const early = comingWeeks(none, '2026-12-29');
    expect(early[0].from).toBe('2026-12-28');
    expect(early.reduce((sum, w) => sum + w.out, 0)).toBe(48);
  });
});
