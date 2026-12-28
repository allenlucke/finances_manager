import { provideZonelessChangeDetection } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { NEVER, of, throwError } from 'rxjs';
import { LoadState } from '../../core/load-state';
import { Fund, Funds } from '../../core/models';
import { FundsCardComponent } from './funds-card';

/** The funds that build up, as a person reads them. */
describe('FundsCardComponent', () => {
  let fixture: ReturnType<typeof TestBed.createComponent<FundsCardComponent>>;
  let state: LoadState<Funds>;

  const root = () => fixture.nativeElement as HTMLElement;
  const text = () => (root().textContent ?? '').replace(/\s+/g, ' ');
  const lines = () =>
    [...root().querySelectorAll('dl > div')].map((d) =>
      [...d.children].map((e) => e.textContent?.trim()).join(' '),
    );
  const plan =
    'This is a plan and not an account. The money itself is wherever the household keeps its cash.';

  // 3,500 + 5,000 - 6,000 = 2,500.
  const vehicles: Fund = {
    categoryId: 1,
    name: 'Vehicles',
    ledgerEntityId: 1,
    books: 'Personal',
    perYear: 5000,
    since: '2027-01-01',
    begun: true,
    year: 2028,
    carriedIn: 3500,
    added: 5000,
    spent: 6000,
    left: 2500,
    sentence: '',
  };

  beforeEach(() => {
    TestBed.configureTestingModule({ providers: [provideZonelessChangeDetection()] });
    fixture = TestBed.createComponent(FundsCardComponent);
    state = new LoadState<Funds>('Could not load the funds that build up.');
    fixture.componentRef.setInput('funds', state);
    fixture.componentRef.setInput('household', 1);
  });

  const show = (...funds: Fund[]) => {
    state.run(of({ on: '2028-06-30', funds, sentence: plan }));
    fixture.detectChanges();
  };

  it('lists what was carried in, added, spent and left, and says it is not an account', () => {
    show(vehicles);
    expect(text()).toContain('Funds that build up');
    expect(text()).toContain('$5,000.00 a year since Jan 1, 2027');
    expect(lines()).toEqual([
      'Carried in $3,500.00',
      'Added for 2028 $5,000.00',
      'Spent in 2028 $6,000.00',
      'Left $2,500.00',
    ]);
    expect(text()).toContain(plan);
    expect(text()).not.toContain('Personal');
    expect(text()).not.toContain('Overdrawn');
    expect(root().querySelector('.over')).toBeNull();
  });

  it('says an overdrawn one is, as a caution, and what next year does about it', () => {
    show({
      ...vehicles,
      carriedIn: -200,
      spent: 5300,
      left: -500,
      ledgerEntityId: 2,
      books: 'Shop',
    });
    expect(lines()[0]).toBe('Carried in -$200.00');
    expect(lines()[3]).toBe('Left -$500.00');
    expect(root().querySelector('p.over')?.textContent?.replace(/\s+/g, ' ').trim()).toBe(
      "Overdrawn by $500.00. Next year's amount goes to that first.",
    );
    expect(root().querySelector('[role=alert]')).toBeNull();
    expect(text()).toContain('Vehicles · Shop');
  });

  it('says one has not begun, with no figures that would read as money in it', () => {
    show({ ...vehicles, begun: false, year: 2027, carriedIn: 0, spent: 0, left: 5000 });
    expect(text()).toContain('$5,000.00 a year from Jan 1, 2027');
    expect(text()).toContain(
      'It has not begun. Its first year is 2027, and nothing before that counts.',
    );
    expect(lines()).toEqual([]);
  });

  it('is not there when no target builds up', () => {
    show();
    expect(root().querySelector('mat-card')).toBeNull();
    expect(text().trim()).toBe('');
  });

  it('is loading, or could not be loaded, and neither is having none', () => {
    state.run(NEVER);
    fixture.detectChanges();
    expect(text()).toContain('Loading the funds.');
    state.run(throwError(() => new Error('no')));
    fixture.detectChanges();
    expect(root().querySelector('[role=alert]')?.textContent).toContain(
      'Could not load the funds that build up. Reload the page to try again.',
    );
    expect(text()).not.toContain('Loading the funds.');
  });
});
