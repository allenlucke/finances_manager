import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { of } from 'rxjs';
import { LoadState } from '../../core/load-state';
import { LedgerEntity } from '../../core/models';
import { StartBudgetComponent } from './start-budget';

/** A budget from what was spent: shown, changed, and saved only when asked. */
describe('StartBudgetComponent', () => {
  let backend: HttpTestingController;
  let fixture: ReturnType<typeof TestBed.createComponent<StartBudgetComponent>>;
  let saved: number[];

  const root = () => fixture.nativeElement as HTMLElement;
  const text = () => (root().textContent ?? '').replace(/\s+/g, ' ');
  const button = (label: string) =>
    [...root().querySelectorAll('button')].find((b) => b.textContent?.trim() === label);
  const box = (name: string) =>
    root().querySelector<HTMLInputElement>(`[aria-label="Monthly budget for ${name}"]`)!;
  const type = (name: string, value: string) => {
    box(name).value = value;
    box(name).dispatchEvent(new Event('input'));
    fixture.detectChanges();
  };

  const row = (categoryId: number, name: string, amounts: number[], proposed: number | null) => ({
    categoryId,
    name,
    parentName: null as string | null,
    amounts,
    average: proposed,
    proposed,
    currentTarget: null as number | null,
    currentCadence: null as string | null,
  });
  const proposal = {
    months: 3,
    ledgerEntityId: 1,
    window: [
      { month: '2026-09-01', onRecord: false },
      { month: '2026-10-01', onRecord: true },
      { month: '2026-11-01', onRecord: true },
    ],
    countedMonths: 2,
    categories: [
      row(1, 'Groceries', [0, 400, 167.4], 283.7),
      { ...row(2, 'Electric', [0, 90, 110], 100), parentName: 'Utilities' },
      { ...row(3, 'Rent', [0, 1500, 1500], 1500), currentTarget: 1450, currentCadence: 'monthly' },
      { ...row(4, 'Travel', [0, 0, -80], null), average: -40 },
      row(5, 'Pets', [0, 0, 0], null),
    ],
    uncategorizedOut: 60,
    uncategorizedCount: 1,
    summary: 'Each amount is the average of 2 full months. The month under way is left out.',
  };

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        provideZonelessChangeDetection(),
        provideHttpClient(),
        provideHttpClientTesting(),
      ],
    });
    fixture = TestBed.createComponent(StartBudgetComponent);
    backend = TestBed.inject(HttpTestingController);
    const entities = new LoadState<LedgerEntity[]>('Could not load the sets of books.');
    entities.run(of([{ id: 1, name: 'Household', kind: 'personal', active: true }]));
    fixture.componentRef.setInput('entities', entities);
    saved = [];
    fixture.componentInstance.saved.subscribe((count) => saved.push(count));
    fixture.detectChanges();
  });

  afterEach(() => backend.verify());

  const request = () => backend.expectOne((r) => r.url === '/api/v1/targets/proposal');
  const begin = (answer: unknown = proposal) => {
    button('Show my average month')!.click();
    request().flush(answer as never);
    fixture.detectChanges();
  };

  it('asks for nothing until it is opened', () => {
    expect(text()).toContain('Start from what you actually spent');
    expect(text()).toContain('nothing is saved until you say so');
    expect(button('Save this budget')).toBeUndefined();
  });

  it('shows each amount beside the months it came from, and leaves the rest blank', () => {
    begin();
    expect(text()).toContain('The month under way is left out.');
    expect(text()).toContain('1 transaction worth $60.00 in those months has no category yet');
    expect(box('Groceries').value).toBe('283.70');
    expect(text()).toContain('Average $283.70. By month: Oct $400.00,Nov $167.40.');
    // A month nobody has records for is not a month of nothing.
    expect(text()).not.toContain('Sep $');
    expect(text()).toContain('Electric under Utilities');

    // One that has a target is not replaced unless something is typed.
    expect(box('Rent').value).toBe('');
    expect(text()).toContain('Its target is $1,450.00 a month already.');
    expect(box('Travel').value).toBe('');
    expect(text()).toContain('Refunds came to as much as the spending');
    expect(text()).toContain('Nothing spent in those months');
    expect(box('Pets').value).toBe('');
    // 283.70 + 100.00.
    expect(text()).toContain('This sets 2 monthly targets, $383.70 a month in all');
  });

  it('saves what the boxes say, all at once, and only when asked', () => {
    begin();
    type('Groceries', '250');
    type('Electric', '');
    type('Pets', '20.50');
    expect(text()).toContain('This sets 2 monthly targets, $270.50 a month in all');
    backend.expectNone('/api/v1/targets/all');

    button('Save this budget')!.click();
    const save = backend.expectOne('/api/v1/targets/all');
    expect(save.request.body).toEqual({
      targets: [
        { categoryId: 1, ledgerEntityId: 1, amount: '250' },
        { categoryId: 5, ledgerEntityId: 1, amount: '20.50' },
      ],
    });
    save.flush([{ id: 1 }, { id: 2 }]);
    fixture.detectChanges();
    expect(saved).toEqual([2]);
    expect(text()).not.toContain('Groceries');
  });

  it('says which amount cannot be read, and only then', () => {
    begin();
    expect(text()).not.toContain('needs an amount');
    type('Groceries', 'lots');
    expect(text()).toContain('Groceries needs an amount in dollars and cents');
    expect(button('Save this budget')!.disabled).toBe(true);
    type('Groceries', '300');
    expect(text()).not.toContain('needs an amount');
    expect(button('Save this budget')!.disabled).toBe(false);
  });

  it('reads out a refusal and keeps what was typed', () => {
    begin();
    type('Groceries', '250');
    expect(text()).not.toContain('Nothing was saved.');
    button('Save this budget')!.click();
    backend
      .expectOne('/api/v1/targets/all')
      .flush(
        { detail: 'A target for Groceries already starts on or after Dec 1, 2026.' },
        { status: 409, statusText: 'Conflict' },
      );
    fixture.detectChanges();
    expect(root().querySelector('[role="alert"]')?.textContent).toContain(
      'A target for Groceries already starts on or after Dec 1, 2026. Nothing was saved.',
    );
    expect(box('Groceries').value).toBe('250');
    expect(saved).toEqual([]);
  });

  it('works it out again for another number of months', () => {
    begin();
    const component = fixture.componentInstance as unknown as Record<string, any>;
    component['setMonths'](12);
    fixture.detectChanges();
    // Three months' figures never sit under "12".
    expect(text()).not.toContain('Groceries');
    const again = request();
    expect(again.request.params.get('months')).toBe('12');
    again.flush({ ...proposal, months: 12 });
    fixture.detectChanges();
    expect(text()).toContain('Groceries');
  });

  it('a failure is not an empty budget', () => {
    button('Show my average month')!.click();
    request().flush(null, { status: 500, statusText: 'Error' });
    fixture.detectChanges();
    expect(text()).toContain('Could not work out your averages.');
    expect(text()).not.toContain('There are no expense categories yet');
    expect(text()).not.toContain('Every box is blank');
  });
});
