import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { provideRouter } from '@angular/router';
import { readLine } from '../../shared/read-chart.testing';
import { CashflowComponent } from './cashflow';

/** Recurring charges show their evidence, a missing one says so in words, and a failure is a sentence. */
describe('CashflowComponent', () => {
  let backend: HttpTestingController;
  let fixture: ReturnType<typeof TestBed.createComponent<CashflowComponent>>;

  const text = () =>
    ((fixture.nativeElement as HTMLElement).textContent ?? '').replace(/\s+/g, ' ');

  const report = {
    days: 30,
    expectedOut: 135.49,
    expectedIn: 0,
    monthlyRecurringOut: 135.49,
    liquidCash: 84.56,
    runwayWeeks: 2.7,
    forecast: [
      { date: '2026-10-10', amount: 84.56 },
      { date: '2026-10-15', amount: 69.07 },
      { date: '2026-10-20', amount: -50.93 },
      { date: '2026-10-25', amount: -50.93 },
    ],
    lowest: { date: '2026-10-20', amount: -50.93 } as { date: string; amount: number } | null,
    muted: [{ key: 'z', label: 'CORNER COFFEE' }],
    series: [
      {
        key: 'a',
        label: 'NETFLIX.COM',
        accountName: 'Everyday checking',
        direction: 'debit',
        cadence: 'monthly',
        typicalAmount: 15.49,
        amountVaries: false,
        lastAmount: 15.49,
        lastDate: '2026-09-15',
        nextExpected: '2026-10-15',
        occurrences: 6,
        status: 'upcoming',
        ending: null as unknown,
      },
      {
        key: 'b',
        label: 'PLANET FITNESS',
        accountName: 'Everyday checking',
        direction: 'debit',
        cadence: 'monthly',
        typicalAmount: 40,
        amountVaries: false,
        lastAmount: 40,
        lastDate: '2026-06-03',
        nextExpected: '2026-07-03',
        occurrences: 5,
        status: 'missing',
        ending: null as unknown,
      },
      {
        key: 'd',
        label: 'WEEKLY READER',
        accountName: 'Everyday checking',
        direction: 'debit',
        cadence: 'monthly',
        typicalAmount: 9,
        amountVaries: false,
        lastAmount: 9,
        lastDate: '2026-03-10',
        nextExpected: '2026-04-10',
        occurrences: 5,
        status: 'ended',
        ending: null as unknown,
      },
      {
        key: 'c',
        label: 'CITY POWER',
        accountName: 'Everyday checking',
        direction: 'debit',
        cadence: 'monthly',
        typicalAmount: 120,
        amountVaries: true,
        lastAmount: 310,
        lastDate: '2026-09-20',
        nextExpected: '2026-10-20',
        occurrences: 6,
        status: 'on track',
        ending: null as unknown,
      },
    ],
    upcoming: [
      {
        date: '2026-10-15',
        label: 'NETFLIX.COM',
        accountName: 'Everyday checking',
        direction: 'debit',
        amount: 15.49,
      },
      {
        date: '2026-10-20',
        label: 'CITY POWER',
        accountName: 'Everyday checking',
        direction: 'debit',
        amount: 120,
      },
    ],
    anomalies: [
      {
        kind: 'unusual_amount',
        severity: 'medium',
        text: 'CITY POWER was $310.00 on Sep 20, 2026, usually about $120.00',
        date: '2026-09-20',
        key: 'unusual_amount:9',
        amount: 310,
        hidden: null as unknown,
      },
    ],
  };

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        provideZonelessChangeDetection(),
        provideHttpClient(),
        provideHttpClientTesting(),
        provideRouter([]),
      ],
    });
    fixture = TestBed.createComponent(CashflowComponent);
    backend = TestBed.inject(HttpTestingController);
  });

  afterEach(() => backend.verify());

  const flush = (body: unknown, status = 200) =>
    backend
      .expectOne((r) => r.url === '/api/v1/cashflow')
      .flush(body as never, { status, statusText: status === 200 ? 'OK' : 'Error' });

  it('shows each series with its evidence, the missing one in words, and the anomaly', () => {
    flush(report);
    fixture.detectChanges();

    expect(text()).toContain('NETFLIX.COM');
    expect(text()).toContain('seen 6 times');
    expect(text()).toContain('-$15.49');
    expect(text()).toContain('due soon');
    expect(text()).toContain('Oct 15, 2026');
    // One way of writing a date: no ISO date is left anywhere on the screen.
    expect(text()).not.toMatch(/\d{4}-\d{2}-\d{2}/);
    expect(text()).toContain('missing: expected around Jul 3, 2026, not seen since Jun 3, 2026');
    expect(text()).toContain('varies');
    expect(text()).toContain('CITY POWER was $310.00 on Sep 20, 2026, usually about $120.00');
    expect(text()).toContain('-$135.49');
    expect(text()).toContain('1 missing');
    // A charge that stopped is said to have stopped, and is not counted as missing.
    expect(text()).toContain('stopped: last seen Mar 10, 2026');
    expect(text()).not.toContain('2 missing');
    expect(text()).toContain('2.7 weeks');
    expect(text()).toContain(
      '$84.56 on hand covers about 2.7 weeks of recurring charges at $135.49 a month.',
    );
    expect(text()).toContain('Not recurring, you said: CORNER COFFEE');
  });

  it('"not recurring" is remembered by key, and undo sends it back', () => {
    flush(report);
    fixture.detectChanges();
    const element = fixture.nativeElement as HTMLElement;

    (
      element.querySelector(
        'button[aria-label="Not recurring: PLANET FITNESS"]',
      ) as HTMLButtonElement
    ).click();
    const mute = backend.expectOne('/api/v1/cashflow/mute');
    expect(mute.request.method).toBe('PUT');
    expect(mute.request.body).toEqual({ key: 'b', label: 'PLANET FITNESS', muted: true });
    mute.flush(report);
    flush(report);
    fixture.detectChanges();

    (
      element.querySelector(
        'button[aria-label="It is recurring after all: CORNER COFFEE"]',
      ) as HTMLButtonElement
    ).click();
    const unmute = backend.expectOne('/api/v1/cashflow/mute');
    expect(unmute.request.body).toEqual({ key: 'z', label: 'CORNER COFFEE', muted: false });
    unmute.flush(report);
    flush(report);
  });

  it('says when nothing recurring has been found, and why', () => {
    flush({
      ...report,
      series: [],
      upcoming: [],
      anomalies: [],
      expectedOut: 0,
      monthlyRecurringOut: 0,
      runwayWeeks: null,
      muted: [],
    });
    fixture.detectChanges();

    expect(text()).toContain('No recurring charges found yet');
    expect(text()).toContain('three occurrences at a steady interval');
    expect(text()).toContain('Nothing recurring is expected in this window');
  });

  it('a failed request is a sentence, not an empty ledger', () => {
    flush(null, 500);
    fixture.detectChanges();

    expect(text()).toContain('Could not read the ledger for recurring charges');
    expect(text()).not.toContain('No recurring charges found yet');
  });

  it('puts what went missing first and what stopped last, neither with a next date that has gone by', () => {
    // By next date, as the server sends them, the one that stopped longest ago is at the top.
    const [netflix, gym, reader, power] = report.series;
    flush({ ...report, series: [reader, gym, netflix, power] });
    fixture.detectChanges();

    const rows = [
      ...(fixture.nativeElement as HTMLElement).querySelectorAll('tr.mat-mdc-row:has(strong)'),
    ];
    expect(rows.map((r) => r.querySelector('strong')?.textContent)).toEqual([
      'PLANET FITNESS',
      'NETFLIX.COM',
      'CITY POWER',
      'WEEKLY READER',
    ]);
    const next = rows.map((r) => r.querySelector('.mat-column-next')?.textContent?.trim());
    expect(next).toEqual(['—', 'Oct 15, 2026', 'Oct 20, 2026', '—']);
    // Something to look at is a caution; red is for a failure.
    const status = (i: number) => rows[i].querySelector('.mat-column-status')!.classList;
    expect(status(0)).toContain('caution');
    expect(status(1)).not.toContain('caution');
    expect(status(3)).not.toContain('caution');
    expect(text()).toContain('4 found · 1 missing · 1 stopped');
  });

  it('a new account has no red or green nothings', () => {
    const none = { series: [], upcoming: [], anomalies: [], muted: [] };
    flush({ ...report, ...none, expectedOut: 0, monthlyRecurringOut: 0, runwayWeeks: null });
    fixture.detectChanges();

    expect(text()).toContain('$0.00');
    expect(
      (fixture.nativeElement as HTMLElement).querySelector('.amount--negative, .amount--positive'),
    ).toBeNull();
  });

  const element = () => fixture.nativeElement as HTMLElement;
  const labelled = (label: string) =>
    element().querySelector(`button[aria-label="${label}"]`) as HTMLButtonElement;
  const named = (name: string) =>
    [...element().querySelectorAll('button')].find((b) => b.textContent?.trim() === name)!;

  it('takes "two more" for a series that is ending, and says how that stands', () => {
    flush(report);
    fixture.detectChanges();
    expect(element().querySelector('app-ending-form')).toBeNull();

    labelled('It is ending: NETFLIX.COM').click();
    fixture.detectChanges();
    expect(element().querySelectorAll('app-ending-form')).toHaveLength(1);
    expect(text()).toContain('The last one on record is Sep 15, 2026.');
    const answer = element().querySelector('app-ending-form input') as HTMLInputElement;

    // Nothing is sent until there is a number, and the screen says what is wanted.
    named('Save').click();
    fixture.detectChanges();
    expect(text()).toContain('Give a whole number from 0 to 60.');

    answer.value = '2';
    named('Save').click();
    const saved = backend.expectOne('/api/v1/cashflow/ending');
    expect(saved.request.method).toBe('PUT');
    expect(saved.request.body).toEqual({ key: 'a', ending: true, expectMore: 2 });
    saved.flush(report);
    const ending = {
      expectMore: 2,
      nothingAfter: null,
      countedFrom: '2026-09-15',
      seenSince: 0,
      left: 2,
      keptGoing: false,
      saidBy: 'person',
      saidAt: '2026-09-20T12:00:00Z',
    };
    flush({ ...report, series: [{ ...report.series[0], ending }, ...report.series.slice(1)] });
    fixture.detectChanges();
    expect(element().querySelector('app-ending-form')).toBeNull();
    expect(text()).toContain('due soon, 2 more expected');

    labelled('Not ending after all: NETFLIX.COM').click();
    const undone = backend.expectOne('/api/v1/cashflow/ending');
    expect(undone.request.body).toEqual({ key: 'a', ending: false });
    undone.flush(report);
    flush(report);
    fixture.detectChanges();
    expect(text()).not.toContain('more expected');
  });

  it('takes a last day instead, and shows a refusal in the words the server used', () => {
    flush(report);
    fixture.detectChanges();
    labelled('It is ending: CITY POWER').click();
    fixture.detectChanges();
    named('Until a day').click();
    fixture.detectChanges();
    const answer = element().querySelector('app-ending-form input') as HTMLInputElement;
    expect(answer.type).toBe('date');
    answer.value = '2026-12-31';
    named('Save').click();
    const saved = backend.expectOne('/api/v1/cashflow/ending');
    expect(saved.request.body).toEqual({ key: 'c', ending: true, nothingAfter: '2026-12-31' });
    saved.flush({ detail: 'Choose that day or a later one.' }, { status: 422, statusText: 'No' });
    fixture.detectChanges();

    expect(element().querySelector('app-ending-form [role="alert"]')?.textContent).toContain(
      'Choose that day or a later one.',
    );
  });

  it('one that ended as expected is quiet, last, and says what came; one that kept going says so', () => {
    const [netflix, gym, , power] = report.series;
    const said = {
      expectMore: 2,
      nothingAfter: null,
      countedFrom: '2026-04-03',
      seenSince: 1,
      left: 1,
      keptGoing: false,
      saidBy: 'person',
      saidAt: '2026-04-05T12:00:00Z',
    };
    flush({
      ...report,
      series: [
        { ...gym, status: 'ended as expected', ending: said },
        { ...netflix, ending: { ...said, seenSince: 3, left: 0, keptGoing: true } },
        { ...power, ending: { ...said, expectMore: null, left: null, nothingAfter: '2026-12-31' } },
      ],
    });
    fixture.detectChanges();

    expect(text()).toContain('ended as expected: last seen Jun 3, 2026, 1 of the 2 expected came');
    expect(text()).toContain('3 found · 1 ended as expected');
    expect(text()).not.toContain('missing:');
    expect(text()).toContain('you said it would end and it came again on Sep 15, 2026');
    expect(text()).toContain('on track, none expected after Dec 31, 2026');
    const names = [...element().querySelectorAll('td.mat-column-what strong')];
    expect(names.map((n) => n.textContent)).toEqual([
      'NETFLIX.COM',
      'CITY POWER',
      'PLANET FITNESS',
    ]);
  });

  it('a line under Looks wrong can be hidden, and the card then says it is hidden', () => {
    flush(report);
    fixture.detectChanges();
    const wrong = report.anomalies[0];
    expect(element().querySelector('.doubt')).not.toBeNull();
    labelled('Seen, hide this: ' + wrong.text).click();
    fixture.detectChanges();
    named('Seen, hide this').click();
    const hide = backend.expectOne('/api/v1/digest/hidden');
    expect(hide.request.body).toEqual({ key: 'unusual_amount:9', hidden: true, note: null });
    hide.flush([]);
    const hidden = { note: null, hiddenBy: 'assistant', hiddenAt: '2026-09-26T15:00:00Z' };
    flush({ ...report, anomalies: [{ ...wrong, hidden }] });
    fixture.detectChanges();

    expect(text()).not.toContain('CITY POWER was $310.00');
    expect(element().querySelector('.doubt')).toBeNull();
    named('1 hidden, show').click();
    fixture.detectChanges();
    expect(text()).toContain('CITY POWER was $310.00');
    expect(text()).toContain('Hidden by the assistant on Sep 26, 2026');
  });

  it('draws the cash day by day, marks the lowest and says when it is below nothing', () => {
    flush(report);
    fixture.detectChanges();
    const card = (fixture.nativeElement as HTMLElement).querySelector('.forecast')!;
    const said = () => (card.textContent ?? '').replace(/\s+/g, ' ');

    expect(readLine(card)).toEqual([
      { across: 0, dollars: 85 },
      { across: 33, dollars: 69 },
      { across: 67, dollars: -51 },
      { across: 100, dollars: -51 },
    ]);
    expect(card.querySelector('.mark-name')?.textContent?.trim()).toBe('Lowest, -$50.93');
    expect(said()).toContain('Lowest on Oct 20, 2026: -$50.93, which is less than you have.');
    expect(said()).toContain('One-off spending is not in it');
    const svg = card.querySelector('svg')!;
    svg.dispatchEvent(new KeyboardEvent('keydown', { key: 'Home' }));
    svg.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowRight' }));
    fixture.detectChanges();
    expect(card.querySelector('.tip')?.textContent).toContain('NETFLIX.COM -$15.49');
  });

  it('with no cash on hand says so instead of drawing a line along zero', () => {
    flush({ ...report, liquidCash: 0, runwayWeeks: null, forecast: [], lowest: null });
    fixture.detectChanges();
    const card = (fixture.nativeElement as HTMLElement).querySelector('.forecast')!;
    expect(card.querySelector('svg')).toBeNull();
    expect(card.textContent).toContain('so there is nothing to draw.');
    expect(card.textContent).not.toContain('Lowest');
  });
});
