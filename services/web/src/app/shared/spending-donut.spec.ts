import { provideZonelessChangeDetection } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { Subject, of, throwError } from 'rxjs';
import { LoadState } from '../core/load-state';
import { CategorySpending, SpendingByCategory } from '../core/models';
import { colours } from './donut';
import { SpendingDonutComponent } from './spending-donut';

/** The donut and the table that is its legend, read from the DOM. */
describe('SpendingDonutComponent', () => {
  const category = (
    categoryId: number | null,
    name: string | null,
    amount: number,
    position: number | null = categoryId,
  ): CategorySpending => ({ categoryId, name, amount, count: 1, position });
  const report = (categories: CategorySpending[], more: Partial<SpendingByCategory> = {}) => ({
    from: '2026-11-01',
    to: '2026-11-30',
    accountId: null,
    total: categories.reduce((sum, c) => sum + c.amount, 0),
    charted: categories.reduce((sum, c) => sum + Math.max(0, c.amount), 0),
    heldForOthers: 0,
    categories,
    ...more,
  });

  function draw(value: SpendingByCategory | null) {
    TestBed.configureTestingModule({ providers: [provideZonelessChangeDetection()] });
    const fixture = TestBed.createComponent(SpendingDonutComponent);
    const state = new LoadState<SpendingByCategory>('Could not load spending by category.');
    if (value) state.run(of(value));
    fixture.componentRef.setInput('state', state);
    fixture.componentRef.setInput('label', 'Spending by category, November 2026');
    fixture.detectChanges();
    const root = fixture.nativeElement as HTMLElement;
    return {
      fixture,
      state,
      root,
      text: () => (root.textContent ?? '').replace(/\s+/g, ' '),
      rows: () =>
        [...root.querySelectorAll('tbody tr')].map((row) =>
          [...row.children].map((c) => c.textContent?.trim()).join(' | '),
        ),
      slices: () => [...root.querySelectorAll('path.slice')],
    };
  }

  it('a slice and a row for each category, with uncategorized named as its own', () => {
    const { rows, slices, text } = draw(
      report([
        category(1, 'Groceries', 237.4),
        category(null, null, 60),
        category(2, 'Clothing', 45),
        category(3, 'Travel', -80),
      ]),
    );
    // Of 342.40: 69.3%, 13.1% and 17.5%.
    expect(rows()).toEqual([
      'Groceries | $237.40 | 69.3%',
      'Clothing | $45.00 | 13.1%',
      'Uncategorized | $60.00 | 17.5%',
    ]);
    expect(slices().map((s) => s.getAttribute('aria-label'))).toEqual([
      'Groceries: $237.40, 69.3% of spending',
      'Clothing: $45.00, 13.1% of spending',
      'Uncategorized: $60.00, 17.5% of spending',
    ]);
    // More came back than went out: no slice, and said underneath with what is left.
    expect(text()).toContain('so this is not a slice: Travel -$80.00');
    expect(text()).toContain('With refunds taken off, spending comes to $262.40.');
    expect(text()).not.toContain('books held for someone else');
  });

  it('puts all but six in Other, which opens to show them', () => {
    const { fixture, root, rows, slices, text } = draw(
      report(Array.from({ length: 9 }, (_, i) => category(i + 1, `Kind ${i + 1}`, 100 - i * 10))),
    );
    expect(slices()).toHaveLength(7);
    expect(rows()).toHaveLength(7);
    // 40 + 30 + 20 of 540.
    expect(rows()[6]).toBe('Other, 3 categories | $90.00 | 16.7%');
    expect(text()).not.toContain('Kind 7');
    expect(text()).not.toContain('Refunds came to as much');

    root.querySelector('button')!.click();
    fixture.detectChanges();
    expect(rows().slice(7)).toEqual([
      'Kind 7 | $40.00 | 7.4%',
      'Kind 8 | $30.00 | 5.6%',
      'Kind 9 | $20.00 | 3.7%',
    ]);
    expect(text()).toContain('Hide what is in Other');
  });

  it('says a slice’s figures on hover and on keyboard focus, and stops', () => {
    const { fixture, root, slices } = draw(
      report([category(1, 'Groceries', 75), category(2, 'Fuel', 25)]),
    );
    expect(root.querySelector('.tip')).toBeNull();
    slices()[1].dispatchEvent(new Event('focus'));
    fixture.detectChanges();
    expect(root.querySelector('.tip')?.textContent?.replace(/\s+/g, ' ')).toContain('$25.00');
    expect(root.querySelector('.tip')?.textContent).toContain('Fuel');
    expect(root.querySelector('tr.active')?.textContent).toContain('Fuel');
    slices()[1].dispatchEvent(new Event('blur'));
    fixture.detectChanges();
    expect(root.querySelector('.tip')).toBeNull();
    slices()[0].dispatchEvent(new Event('pointerenter'));
    fixture.detectChanges();
    const tip = root.querySelector<HTMLElement>('.tip')!;
    expect(tip.textContent).toContain('75.0%');
    // Never hung from the slice's own height, which put it over the total in the middle.
    expect(tip.style.top).toBe('');
  });

  it('one category is a whole ring, not nothing', () => {
    const { slices } = draw(report([category(1, 'Groceries', 75)]));
    expect(slices()).toHaveLength(1);
    expect(
      slices()[0]
        .getAttribute('d')
        ?.match(/a98,98/g),
    ).toHaveLength(2);
  });

  it('a category keeps its colour whatever else is on show', () => {
    const groceries = category(1, 'Groceries', 10, 1);
    const fuel = category(2, 'Fuel', 90, 4);
    const rare = category(3, 'Rare', 50, 11);
    const all = colours([fuel, rare, groceries]);
    const fewer = colours([groceries, fuel]);
    expect(all.get(1)).toBe('s1');
    expect(all.get(2)).toBe('s4');
    expect(fewer.get(1)).toBe('s1');
    expect(fewer.get(2)).toBe('s4');
    // One outside the first six takes a colour nobody on show owns.
    expect(new Set(all.values()).size).toBe(3);
    const six = colours([1, 9, 3, 12, 5, 30].map((p) => category(p, `K${p}`, 1, p)));
    expect(new Set(six.values()).size).toBe(6);
  });

  it('nothing spent, only refunds, still loading and a failure are four different things', () => {
    const none = draw(report([]));
    expect(none.text()).toContain('Nothing was spent in these dates.');
    expect(none.root.querySelector('svg')).toBeNull();
    TestBed.resetTestingModule();

    const refunds = draw(report([category(3, 'Travel', -80)], { heldForOthers: 35 }));
    expect(refunds.text()).toContain('Travel -$80.00');
    expect(refunds.text()).toContain('$35.00 spent in books held for someone else is left out.');
    expect(refunds.root.querySelector('svg')).toBeNull();
    TestBed.resetTestingModule();

    // More came back in the held books than went out: said that way round, never "-$35.00 spent".
    const credit = draw(report([category(3, 'Travel', 80)], { heldForOthers: -35 }));
    expect(credit.text()).toContain('left out: $35.00 more came back in them than was spent.');
    expect(credit.text()).not.toContain('-$35.00');
    TestBed.resetTestingModule();

    const failed = draw(null);
    failed.state.run(new Subject<SpendingByCategory>());
    failed.fixture.detectChanges();
    expect(failed.root.querySelector('mat-progress-bar')).not.toBeNull();
    expect(failed.text()).not.toContain('Nothing was spent');
    failed.state.run(throwError(() => new Error('no')));
    failed.fixture.detectChanges();
    expect(failed.root.querySelector('[role="alert"]')?.textContent).toContain(
      'Could not load spending by category.',
    );
    expect(failed.text()).not.toContain('Nothing was spent');
  });

  it('can be picked from a slice, its row or the keyboard, and only where that is asked for', () => {
    const { fixture, root, slices } = draw(
      report([
        ...Array.from({ length: 8 }, (_, i) => category(i + 1, `Kind ${i + 1}`, 100 - i)),
        category(null, null, 5),
      ]),
    );
    const picked: unknown[] = [];
    fixture.componentInstance.picked.subscribe((p) => picked.push(p));
    slices()[0].dispatchEvent(new Event('click'));
    expect(picked).toEqual([]);
    expect(root.querySelector('button.pick')).toBeNull();
    expect(slices()[0].getAttribute('role')).toBe('img');

    fixture.componentRef.setInput('pickable', true);
    fixture.detectChanges();
    expect(slices()[0].getAttribute('role')).toBe('button');
    slices()[0].dispatchEvent(new Event('click'));
    slices()[1].dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter' }));
    root.querySelectorAll<HTMLButtonElement>('button.pick')[2].click();
    slices()[7].dispatchEvent(new Event('click'));
    expect(picked).toEqual([
      { category: 1, name: 'Kind 1' },
      { category: 2, name: 'Kind 2' },
      { category: 3, name: 'Kind 3' },
      { category: 'none', name: 'Uncategorized' },
    ]);

    // Other is no category: it opens to show what is in it, and those can be picked.
    slices()[6].dispatchEvent(new Event('click'));
    fixture.detectChanges();
    expect(picked).toHaveLength(4);
    root.querySelector<HTMLButtonElement>('tr.within button.pick')!.click();
    expect(picked[4]).toEqual({ category: 7, name: 'Kind 7' });
  });
});
