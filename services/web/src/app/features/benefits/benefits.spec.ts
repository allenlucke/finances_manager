import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { provideRouter } from '@angular/router';
import { Assistant } from '../../core/assistant';
import { Benefit, BenefitReport } from '../../core/models';
import { BenefitsComponent } from './benefits';
import { answerAsked, asked as question } from '../../shared/ask-first.testing';

/** What is in effect comes first and by kind, a total says what it leaves out, a refusal is read out. */
describe('BenefitsComponent', () => {
  let backend: HttpTestingController;
  let fixture: ReturnType<typeof TestBed.createComponent<BenefitsComponent>>;
  let root: HTMLElement;

  const words = (of: Element | null = root) => (of?.textContent ?? '').replace(/\s+/g, ' ').trim();

  const benefit = (changes: Partial<Benefit>): Benefit => ({
    id: 1,
    kind: 'medical',
    name: 'Sample High Plan',
    provider: null,
    covers: null,
    startsOn: '2026-01-01',
    endsOn: null,
    status: 'current',
    costAmount: null,
    costPer: null,
    yearlyCost: null,
    figures: [],
    notes: null,
    createdAt: '2026-01-01T00:00:00Z',
    updatedAt: '2026-01-01T00:00:00Z',
    ...changes,
  });
  const report = (benefits: Benefit[], changes: Partial<BenefitReport> = {}): BenefitReport => ({
    on: '2026-12-28',
    paychecksPerYear: 24,
    benefits,
    yearlyTotal: null,
    withoutCost: 0,
    upcoming: 0,
    ended: 0,
    ...changes,
  });

  const medical = benefit({
    provider: 'Example Health',
    covers: 'the family',
    costAmount: 100.1,
    costPer: 'paycheck',
    yearlyCost: 2402.4,
    figures: [
      { label: 'Family deductible', amount: 3000, text: null },
      { label: 'After the deductible', amount: null, text: 'the plan pays 80%' },
    ],
    notes: 'Cards come in January.',
  });
  const everything = report(
    [
      medical,
      benefit({ id: 2, kind: 'dental', name: 'Sample Dental' }),
      benefit({
        id: 3,
        kind: 'dental',
        name: 'Second Dental',
        yearlyCost: 60,
        costAmount: 60,
        costPer: 'year',
      }),
      benefit({
        id: 4,
        kind: 'vision',
        name: 'Next Vision',
        status: 'upcoming',
        startsOn: '2027-01-01',
      }),
      benefit({ id: 5, kind: 'life', name: 'Old Life', status: 'ended', endsOn: '2026-06-30' }),
    ],
    { yearlyTotal: 2462.4, withoutCost: 1, upcoming: 1, ended: 1 },
  );

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        provideZonelessChangeDetection(),
        provideHttpClient(),
        provideHttpClientTesting(),
        provideRouter([]),
      ],
    });
    fixture = TestBed.createComponent(BenefitsComponent);
    root = fixture.nativeElement as HTMLElement;
    backend = TestBed.inject(HttpTestingController);
    fixture.detectChanges();
  });

  afterEach(() => backend.verify());

  function answer(body: BenefitReport): void {
    backend
      .expectOne((r) => r.method === 'GET' && r.urlWithParams === '/api/v1/benefits?all=true')
      .flush(body);
    fixture.detectChanges();
  }

  function type(selector: string, value: string, within: Element = root): void {
    const field = within.querySelector<HTMLInputElement>(selector)!;
    field.value = value;
    field.dispatchEvent(new Event('input'));
  }

  function press(label: string, within: Element = root): void {
    [...within.querySelectorAll('button')]
      .find((b) => b.getAttribute('aria-label') === label || words(b) === label)!
      .click();
    fixture.detectChanges();
  }

  /** What a benefit's own menu offers. The menu is drawn outside the screen's element. */
  function choose(name: string, label: string): void {
    press(`More for ${name}`);
    [...document.querySelectorAll<HTMLButtonElement>('.mat-mdc-menu-panel button')]
      .filter((b) => words(b) === label)
      .at(-1)!
      .click();
    fixture.detectChanges();
  }

  const tiles = () =>
    [...root.querySelectorAll('.strip > div')].map((t) => [...t.children].map((c) => words(c)));

  const addForm = () => root.querySelector('.fold-card:not(.ended) app-benefit-form')!;
  function submit(form: Element): void {
    form.querySelector('form')!.dispatchEvent(new Event('submit'));
    fixture.detectChanges();
  }

  it('shows what is in effect by kind, in order, and folds the rest away', () => {
    expect(words()).toContain('Loading your benefits.');
    answer(everything);
    expect(words()).not.toContain('Loading your benefits.');

    const groups = [...root.querySelectorAll('section[data-kind]')];
    expect(groups.map((g) => words(g.querySelector('h2')))).toEqual(['Medical', 'Dental']);
    expect([...groups[1].querySelectorAll('h3')].map((h) => words(h))).toEqual([
      'Sample Dental',
      'Second Dental',
    ]);

    const card = words(groups[0]);
    expect(card).toContain('Example Health');
    expect(card).toContain('Covers the family');
    expect(card).toContain('$100.10 a paycheck, $2,402.40 a year');
    expect(card).toContain('Cards come in January.');
    expect(card).toContain('In effect since Jan 1, 2026');
    const figures = [...groups[0].querySelectorAll('.figures > div')].map((f) => [
      words(f.querySelector('dt')),
      words(f.querySelector('dd')),
    ]);
    expect(figures).toEqual([
      ['Family deductible', '$3,000.00'],
      ['After the deductible', 'the plan pays 80%'],
    ]);
    expect(words(groups[1])).toContain('No cost on record');

    expect(words(root.querySelector('.upcoming'))).toContain('Next VisionVision');
    expect(words(root.querySelector('.upcoming'))).toContain('Starts Jan 1, 2027');
    expect(words(root.querySelector('.ended'))).toContain('Ended. Jan 1, 2026 to Jun 30, 2026');
    expect([...root.querySelectorAll('details')].map((d) => d.open)).toEqual([false, false]);
  });

  it('says what it costs a year, and what is not in that', () => {
    answer(everything);
    expect(tiles()).toEqual([
      [
        'Cost a year, from your pay',
        '$2,462.40',
        '1 of them has no cost on record and is not in that.',
      ],
      ['In effect today', '3'],
      ['Starting later', '1', 'the first on Jan 1, 2027'],
    ]);
    // Largest first, and the one with no cost is not a bar of nothing.
    expect([...root.querySelectorAll('app-category-bars li')].map((b) => words(b))).toEqual([
      'Sample High Plan · Medical $2,402.40',
      'Second Dental · Dental $60.00',
    ]);
    expect(words()).toContain('A cost per paycheck is counted 24 times a year.');
  });

  it('with no cost on record it says so, and shows no zero', () => {
    answer(report([benefit({})], { withoutCost: 1 }));
    expect(words()).toContain('None of these has a cost on record.');
    expect(tiles()).toEqual([['In effect today', '1']]);
    expect(root.querySelector('app-category-bars')).toBeNull();
    expect(words()).not.toContain('is not in that');
    expect(words()).not.toContain('$0.00');
  });

  it('with nothing written down it says what this is for', () => {
    answer(report([]));
    expect(words()).toContain('No benefits are written down yet. This is a place to keep');
    expect(words()).not.toContain('from your pay');
    expect(words()).toContain('Add a benefit');
  });

  it('with only next year written down it does not say there is nothing', () => {
    answer(report([everything.benefits[3]], { upcoming: 1 }));
    expect(words()).toContain('Nothing on record is in effect today.');
    expect(tiles()).toEqual([
      ['In effect today', '0'],
      ['Starting later', '1', 'the first on Jan 1, 2027'],
    ]);
    expect(words()).toContain('Next Vision');
    expect(words()).not.toContain('No benefits are written down yet');
  });

  it('a failed request is a sentence, not an empty record', () => {
    backend
      .expectOne((r) => r.url === '/api/v1/benefits')
      .flush(null, { status: 500, statusText: 'Error' });
    fixture.detectChanges();
    expect(words(root.querySelector('[role="alert"]'))).toBe(
      'Could not load your benefits. Reload the page to try again.',
    );
    expect(words()).not.toContain('No benefits are written down yet');
    expect(words()).not.toContain('Add a benefit');
  });

  it('adds one, with amounts as text and blank rows left out', () => {
    answer(report([]));
    const form = addForm();
    expect(words(form)).toContain('Leave out member and account numbers');

    submit(form);
    expect(words(form.querySelector('[role="alert"]'))).toBe('A benefit needs a name.');

    type('[formControlName="name"]', 'Sample High Plan', form);
    type('[formControlName="startsOn"]', '2026-01-01', form);
    type('[formControlName="costAmount"]', '1,00', form);
    submit(form);
    expect(words(form.querySelector('[role="alert"]'))).toContain('"1,00" is not an amount.');

    type('[formControlName="costAmount"]', '$1,100.10', form);
    press('Add a figure', form);
    press('Add a figure', form);
    const rows = form.querySelectorAll('.figure');
    expect(rows.length).toBe(3);
    type('[formControlName="label"]', 'Family deductible', rows[0]);
    type('[formControlName="amount"]', '3,000', rows[0]);
    type('[formControlName="label"]', 'After it', rows[2]);
    type('[formControlName="text"]', 'the plan pays 80%', rows[2]);
    submit(form);
    expect(form.querySelector('[role="alert"]')).toBeNull();

    const request = backend.expectOne({ method: 'POST', url: '/api/v1/benefits' });
    expect(request.request.body).toEqual({
      kind: 'medical',
      name: 'Sample High Plan',
      provider: null,
      covers: null,
      startsOn: '2026-01-01',
      endsOn: null,
      costAmount: '1100.10',
      costPer: 'paycheck',
      notes: null,
      figures: [
        { label: 'Family deductible', amount: '3000', text: null },
        { label: 'After it', amount: null, text: 'the plan pays 80%' },
      ],
    });
    request.flush(medical, { status: 201, statusText: 'Created' });
    answer(report([medical], { yearlyTotal: 2402.4 }));

    expect(words(root.querySelector('[role="status"]'))).toBe('Added Sample High Plan.');
    expect(root.querySelector('section[data-kind="medical"]')).not.toBeNull();
    expect(addForm().querySelector<HTMLInputElement>('[formControlName="name"]')!.value).toBe('');
  });

  it("reads out the server's reason for refusing", () => {
    answer(report([]));
    const form = addForm();
    type('[formControlName="name"]', 'Plan', form);
    type('[formControlName="startsOn"]', '2026-01-01', form);
    submit(form);
    backend
      .expectOne({ method: 'POST', url: '/api/v1/benefits' })
      .flush(
        { detail: 'That has 9 or more digits in a row.' },
        { status: 422, statusText: 'Unprocessable' },
      );
    fixture.detectChanges();
    expect(words(form.querySelector('[role="alert"]'))).toBe('That has 9 or more digits in a row.');
    expect(form.querySelector<HTMLInputElement>('[formControlName="name"]')!.value).toBe('Plan');
  });

  it('changes one in place, starting from what is on record', () => {
    answer(everything);
    choose('Sample High Plan', 'Change it');
    const form = root.querySelector('section[data-kind="medical"] app-benefit-form')!;
    expect(form.querySelector<HTMLInputElement>('[formControlName="costAmount"]')!.value).toBe(
      '100.10',
    );
    type('[formControlName="endsOn"]', '2026-12-31', form);
    submit(form);

    const request = backend.expectOne({ method: 'PUT', url: '/api/v1/benefits/1' });
    expect(request.request.body).toMatchObject({
      endsOn: '2026-12-31',
      provider: 'Example Health',
      costAmount: '100.10',
      figures: [
        { label: 'Family deductible', amount: '3000.00', text: null },
        { label: 'After the deductible', amount: null, text: 'the plan pays 80%' },
      ],
    });
    request.flush(medical);
    answer(everything);
    expect(root.querySelector('section[data-kind="medical"] app-benefit-form')).toBeNull();
    expect(words(root.querySelector('[role="status"]'))).toBe('Saved Sample High Plan.');
  });

  it('asks before it removes one, and says when it could not', () => {
    answer(everything);
    choose('Sample High Plan', 'Remove it');
    expect(question()).toContain('Remove Sample High Plan? Medical. $100.10');
    expect(question()).toContain(
      'This also removes 2 figures and its notes. This cannot be undone.',
    );
    answerAsked('keep');
    backend.expectNone((r) => r.method === 'DELETE');

    choose('Sample High Plan', 'Remove it');
    answerAsked('yes');
    backend
      .expectOne({ method: 'DELETE', url: '/api/v1/benefits/1' })
      .flush(null, { status: 500, statusText: 'Error' });
    fixture.detectChanges();
    expect(words()).toContain('Could not remove the benefit.');

    choose('Sample High Plan', 'Remove it');
    answerAsked('yes');
    backend.expectOne({ method: 'DELETE', url: '/api/v1/benefits/1' }).flush(null);
    answer(report([]));
    expect(words(root.querySelector('[role="status"]'))).toBe('Removed Sample High Plan.');
    expect(root.querySelector('section[data-kind]')).toBeNull();
  });

  it('changes how many paychecks a year are counted', () => {
    answer(everything);
    press('Change how many paychecks a year');
    type('.paychecks input', 'often');
    submit(root.querySelector('.paychecks')!.parentElement!);
    expect(words()).toContain('Paychecks in a year is a whole number from 1 to 53.');

    type('.paychecks input', '26');
    submit(root.querySelector('.paychecks')!.parentElement!);
    const request = backend.expectOne({
      method: 'PUT',
      url: '/api/v1/benefits/paychecks-per-year',
    });
    expect(request.request.body).toEqual({ paychecksPerYear: 26 });
    request.flush(null);
    answer({ ...everything, paychecksPerYear: 26 });
    expect(words()).toContain('A cost per paycheck is counted 26 times a year.');
    expect(root.querySelector('.paychecks')).toBeNull();
  });

  it('asks the assistant about one by name', () => {
    answer(everything);
    const assistant = TestBed.inject(Assistant);
    choose('Sample High Plan', 'Ask about this');
    expect(assistant.draft()).toBe(
      'What does the record say about this benefit? "Sample High Plan (Medical)"',
    );
    expect(assistant.about()).toMatchObject({ kind: 'benefit', id: 1 });
    backend.expectOne('/api/v1/assistant/status').flush({ state: 'ready', message: 'Ready.' });
  });
});
