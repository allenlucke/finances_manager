import {
  amountClass,
  barTime,
  duration,
  firstOfThisMonth,
  isoDate,
  money,
  monthLabel,
  shortDate,
  shortMoment,
  today,
  toneClass,
  typedAmount,
} from './money';

describe('money formatting', () => {
  it('always shows the sign, so colour is never the only cue', () => {
    expect(money(-696.31)).toContain('-');
    expect(money(-696.31)).toContain('696.31');
    expect(money(2303.69)).toBe('$2,303.69');
  });

  it('renders a missing value as a dash rather than $0.00', () => {
    // A blank target and a zero target mean different things; conflating them would mislead.
    expect(money(null)).toBe('—');
    expect(money(undefined)).toBe('—');
    expect(money(0)).toBe('$0.00');
  });

  it('never prints -$0.00', () => {
    // `money(-row.netAmount)` on an income row that netted to nothing produced negative zero,
    // which Intl formats with a sign — one of the exact strings the QA brief hunts for.
    expect(money(-0)).toBe('$0.00');
    expect(money(0 - 0)).toBe('$0.00');
  });

  it('classes negative and positive amounts differently, and zero as neither', () => {
    expect(amountClass(-1)).toContain('amount--negative');
    expect(amountClass(1)).toContain('amount--positive');
    expect(amountClass(0)).toBe('amount');
    expect(amountClass(null)).toBe('amount');
  });

  it('labels a month without shifting it across a timezone boundary', () => {
    // Parsing "2026-08-01" as UTC then formatting locally can land in July. It must not.
    expect(monthLabel('2026-08-01')).toBe('August 2026');
    expect(monthLabel('2026-01-01')).toBe('January 2026');
  });

  it('returns nothing at all for a date it cannot read', () => {
    // Not cosmetic. toLocaleDateString answers an unparseable date with the *string* "Invalid
    // Date" — truthy, so every `|| fallback` guarding these call sites was dead code, and a brand
    // new account saw "Invalid Date" as the first thing on its dashboard.
    for (const notADate of ['', '   ', 'August', '2026', '2026-13-01', '2026-00-01', 'nope']) {
      expect(monthLabel(notADate)).toBe('');
    }
  });

  it('formats a Date as a local calendar date', () => {
    expect(isoDate(new Date(2026, 7, 14))).toBe('2026-08-14');
    expect(isoDate(new Date(2026, 0, 1))).toBe('2026-01-01');
  });

  it('isoDate refuses anything that is not a real date', () => {
    // A datepicker writes null when its text is cleared and an Invalid Date when mistyped. The
    // old version threw on the first — inside a valueChanges subscription, which tore it down for
    // good — and produced "NaN-NaN-NaN" for the second.
    expect(isoDate(null)).toBeNull();
    expect(isoDate(undefined)).toBeNull();
    expect(isoDate(new Date('not a date'))).toBeNull();
    expect(isoDate(new Date(2026, 7, 14))).toBe('2026-08-14');
  });

  it('the clock reads accept a moment, so a refresh can move the month', () => {
    const september = new Date(2026, 8, 3);
    expect(firstOfThisMonth(september)).toBe('2026-09-01');
    expect(today(september)).toBe('2026-09-03');
  });

  it('writes a date one way, and never moves a calendar day across a time zone', () => {
    expect(shortDate('2026-12-23')).toBe('Dec 23, 2026');
    expect(shortDate('2026-01-01')).toBe('Jan 1, 2026');
    expect(shortDate(null)).toBe('—');
    expect(shortDate(undefined)).toBe('—');
    expect(shortDate('ongoing')).toBe('ongoing');
  });

  it('writes a moment as the date and the clock time, in plain characters', () => {
    // Built from local parts, so the answer is the same wherever the test runs.
    const evening = new Date(2026, 11, 23, 18, 19).toISOString();
    expect(shortMoment(evening)).toBe('Dec 23, 2026, 6:19 PM');
    expect(shortDate(evening)).toBe('Dec 23, 2026');
    expect(shortMoment(null)).toBe('—');
    expect(shortMoment('soon')).toBe('soon');
  });

  it("gives a daily bar the trading day it belongs to, not the evening before on this browser's clock", () => {
    // Midnight in New York, which is 11 PM the day before in Chicago.
    expect(barTime('2026-09-25T04:00:00Z', '1Day')).toBe('Sep 25, 2026');
    expect(barTime(new Date(2026, 8, 25, 9, 45).toISOString(), '15Min')).toBe(
      'Sep 25, 2026, 9:45 AM',
    );
  });

  it('says a duration in words', () => {
    expect(duration('PT5M')).toBe('5 minutes');
    expect(duration('PT1H')).toBe('1 hour');
    expect(duration('PT1H30M')).toBe('1 hour 30 minutes');
    expect(duration('whenever')).toBe('whenever');
  });

  it('reads an amount as it is typed, with commas only where thousands go', () => {
    const read: Record<string, string> = {
      '250': '250',
      '250.5': '250.5',
      '1200.00': '1200.00',
      '1,200': '1200',
      '1,200.50': '1200.50',
      '12,345': '12345',
      '1,234,567.89': '1234567.89',
      ' 84.31 ': '84.31',
      '0': '0',
      '0.50': '0.50',
    };
    for (const [typed, amount] of Object.entries(read)) {
      expect(typedAmount(typed), typed).toBe(amount);
    }
    const refused = ['84,31', '1,2', '1,2000', '1200,000', ',200', '1,', '1,,200', '0,123'];
    refused.push('1,20,000', '1.2,000', '12.345', '1,200.505', '1.', '.5', '', '-5', '$5', '1 200');
    for (const typed of refused) {
      expect(typedAmount(typed), typed).toBeNull();
    }
    expect(typedAmount('1,200.5055', 4)).toBe('1200.5055');
  });

  it('gives nothing no colour: it is neither good nor bad', () => {
    expect(toneClass(-0.01)).toBe('amount--negative');
    expect(toneClass(0.01)).toBe('amount--positive');
    for (const nothing of [0, -0, null, undefined]) {
      expect(toneClass(nothing)).toBe('');
    }
  });
});
