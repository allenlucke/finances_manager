import { provideZonelessChangeDetection } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { MonthOverTime } from '../core/models';
import { MoneyMonthsComponent } from './money-months';

const month = (iso: string, income: number, spending: number, complete = true) =>
  ({
    month: `${iso}-01`,
    income,
    spending,
    kept: income - spending,
    complete,
    onRecord: true,
  }) as MonthOverTime;

/** The drawing and the table are the same months. */
describe('MoneyMonthsComponent', () => {
  const draw = (months: MonthOverTime[], income: number | null = 1) => {
    TestBed.configureTestingModule({ providers: [provideZonelessChangeDetection()] });
    const fixture = TestBed.createComponent(MoneyMonthsComponent);
    fixture.componentRef.setInput('months', months);
    fixture.componentRef.setInput('label', 'Each month');
    fixture.componentRef.setInput('foot', { name: 'All of it', income, spending: 2, kept: 3 });
    fixture.detectChanges();
    const root = fixture.nativeElement as HTMLElement;
    const rows = [...root.querySelectorAll('tbody tr, tfoot tr')].map((r) =>
      [...r.children].map((c) => c.textContent?.replace(/\s+/g, ' ').trim()),
    );
    return { root, rows };
  };

  it('lists the newest first, and only the month under way says so far', () => {
    const { root, rows } = draw([month('2026-11', 100, 130), month('2026-12', 5, 0, false)]);
    expect(rows).toEqual([
      ['December 2026 so far', '$5.00', '$0.00', '$5.00'],
      ['November 2026', '$100.00', '$130.00', '-$30.00'],
      ['All of it', '$1.00', '$2.00', '$3.00'],
    ]);
    expect(root.querySelectorAll('tr.under-way')).toHaveLength(1);
    expect(root.querySelectorAll('g.partial')).toHaveLength(1);
    expect(root.querySelector('details')?.open).toBe(true);
  });

  it('a figure nobody can give is a dash, and months of nothing are not drawn', () => {
    const { root, rows } = draw([month('2026-12', 0, 0, false)], null);
    expect(rows.at(-1)).toEqual(['All of it', '—', '$2.00', '$3.00']);
    expect(root.querySelector('svg')).toBeNull();
  });

  it('folds the table once there are more months than fit beside the drawing', () => {
    const months = Array.from({ length: 14 }, (_, i) =>
      month(`${2025 + Math.floor(i / 12)}-${String((i % 12) + 1).padStart(2, '0')}`, 1, 1),
    );
    expect(draw(months).root.querySelector('details')?.open).toBe(false);
  });
});
