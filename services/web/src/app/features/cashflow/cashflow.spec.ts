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
    shortfall:
      'By Oct 20, 2026 the expected charges come to $135.49, which is $50.93 more than the $84.56 of cash on hand.' as
        string | null,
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
        perMonth: 15.49 as number | null,
        ending: null as unknown,
        missing: null as unknown,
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
        perMonth: null as number | null,
        ending: null as unknown,
        missing: {
          key: 'missing_charge:b',
          text: 'PLANET FITNESS ($40.00 monthly) has not appeared since Jun 3, 2026; expected around Jul 3, 2026',
          hidden: null as unknown,
        },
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
        perMonth: null as number | null,
        ending: null as unknown,
        missing: null as unknown,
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
        perMonth: 120 as number | null,
        ending: null as unknown,
        missing: null as unknown,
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

  const element = () => fixture.nativeElement as HTMLElement;
  const labelled = (label: string) =>
    element().querySelector(`button[aria-label="${label}"]`) as HTMLButtonElement;
  const named = (name: string) =>
    [...element().querySelectorAll('button')].find((b) => b.textContent?.trim() === name)!;
  /** Chooses from the menu of one series, whichever part of the screen it is in. */
  const choose = (series: string, action: string) => {
    labelled('More for ' + series).click();
    fixture.detectChanges();
    const panels = document.querySelectorAll('.mat-mdc-menu-panel');
    [...panels[panels.length - 1].querySelectorAll('button')]
      .find((b) => b.textContent?.trim().endsWith(action))!
      .click();
    fixture.detectChanges();
  };
  const said = (selector: string) =>
    (element().querySelector(selector)?.textContent ?? '').replace(/\s+/g, ' ').trim();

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
    expect(said('.missing')).toContain(
      'PLANET FITNESS ($40.00 monthly) has not appeared since Jun 3, 2026; expected around Jul 3, 2026',
    );
    expect(said('.missing')).toContain('Everyday checking · seen 5 times');
    expect(text()).toContain('varies');
    expect(text()).toContain('CITY POWER was $310.00 on Sep 20, 2026, usually about $120.00');
    expect(said('.strip .out')).toContain('$135.49');
    expect(text()).toContain('1 missing');
    // A charge that stopped is said to have stopped, and is not counted as missing.
    expect(text()).toContain('stopped: last seen Mar 10, 2026');
    expect(text()).not.toContain('2 missing');
    expect(text()).toContain(
      '$84.56 on hand covers about 2.7 weeks of recurring charges at $135.49 a month.',
    );
    expect(text()).toContain('Not recurring, you said: CORNER COFFEE');
  });

  it('"not recurring" is remembered by key, and undo sends it back', () => {
    flush(report);
    fixture.detectChanges();

    choose('PLANET FITNESS', 'Not recurring');
    const mute = backend.expectOne('/api/v1/cashflow/mute');
    expect(mute.request.method).toBe('PUT');
    expect(mute.request.body).toEqual({ key: 'b', label: 'PLANET FITNESS', muted: true });
    mute.flush(report);
    flush(report);
    fixture.detectChanges();

    labelled('It is recurring after all: CORNER COFFEE').click();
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
    // The sentence is in the fold, which is open to say it, and nothing is said to be fine.
    expect(element().querySelector<HTMLDetailsElement>('.all details')!.open).toBe(true);
    expect(text()).not.toContain('Nothing looks wrong');
  });

  it('a failed request is a sentence, not an empty ledger', () => {
    flush(null, 500);
    fixture.detectChanges();

    expect(text()).toContain('Could not read the ledger for recurring charges');
    expect(text()).not.toContain('No recurring charges found yet');
  });

  it('lists a series once: the missing one at the top, what stopped last, the rest in the fold', () => {
    // By next date, as the server sends them, the one that stopped longest ago is at the top.
    const [netflix, gym, reader, power] = report.series;
    flush({ ...report, series: [reader, gym, netflix, power] });
    fixture.detectChanges();

    expect(element().querySelector<HTMLDetailsElement>('.all details')!.open).toBe(false);
    const rows = [...element().querySelectorAll('.series tr.mat-mdc-row:has(strong)')];
    expect(rows.map((r) => r.querySelector('strong')?.textContent)).toEqual([
      'NETFLIX.COM',
      'CITY POWER',
      'WEEKLY READER',
    ]);
    expect(rows.every((r) => r.querySelectorAll('button').length === 1)).toBe(true);
    const next = rows.map((r) => r.querySelector('.mat-column-next')?.textContent?.trim());
    expect(next).toEqual(['Oct 15, 2026', 'Oct 20, 2026', '—']);
    expect(text().match(/PLANET FITNESS/g)).toHaveLength(1);
    expect(said('.all')).toContain('4 found · 1 missing · 1 stopped');
    expect(said('.all')).toContain('What is missing is at the top of the screen');
  });

  it('counts what looks wrong, puts the missing one first, and keeps red for a failure', () => {
    flush(report);
    fixture.detectChanges();
    expect(said('.strip .looks')).toBe('Looks wrong21 missing, 1 unusual amount');
    expect(element().querySelector('.strip .warn')).not.toBeNull();
    const lines = [...element().querySelectorAll('.wrong .items li')];
    expect(lines.map((l) => l.querySelector('.sev-word')!.textContent)).toEqual([
      'missing',
      'medium',
    ]);
    expect(element().querySelector('.amount--negative, .state-error-inline')).toBeNull();
  });

  it('says when nothing looks wrong, with no amber', () => {
    flush({ ...report, series: [report.series[0]], anomalies: [] });
    fixture.detectChanges();
    expect(said('.strip .looks')).toBe('Looks wrongNothing');
    expect(said('.wrong')).toContain('Nothing looks wrong.');
    expect(element().querySelector('.warn, .doubt')).toBeNull();
    expect(said('.all')).not.toContain('at the top of the screen');
  });

  it('a missing one that is hidden is not counted, is back in the list, and can be brought back', () => {
    const [netflix, gym] = report.series;
    const hidden = { note: 'On hold', hiddenBy: 'person', hiddenAt: '2026-09-26T15:00:00Z' };
    const quiet = { ...gym, missing: { ...(gym.missing as object), hidden } };
    flush({ ...report, series: [gym, netflix], anomalies: [] });
    fixture.detectChanges();
    labelled('Seen, hide this: ' + (gym.missing as { text: string }).text).click();
    fixture.detectChanges();
    named('Seen, hide this').click();
    const hide = backend.expectOne('/api/v1/digest/hidden');
    expect(hide.request.body).toEqual({ key: 'missing_charge:b', hidden: true, note: null });
    hide.flush([]);
    flush({ ...report, series: [quiet, netflix], anomalies: [] });
    fixture.detectChanges();

    expect(said('.strip .looks')).toBe('Looks wrongNothing');
    expect(said('.wrong')).toContain('Nothing else looks wrong.');
    expect(said('.series')).toContain('missing: expected around Jul 3, 2026, not seen since');
    named('1 hidden, show').click();
    fixture.detectChanges();
    expect(said('.wrong')).toContain('On hold');
  });

  it('folds older doubts under their count, past four', () => {
    const many = Array.from({ length: 6 }, (_, i) => ({
      ...report.anomalies[0],
      key: 'duplicate:' + i,
      kind: 'duplicate',
      text: 'Possible duplicate: SHOP ' + i,
    }));
    flush({ ...report, anomalies: many });
    fixture.detectChanges();
    expect(said('.strip .looks')).toBe('Looks wrong71 missing, 6 possible duplicates');
    expect(said('.wrong .lesser summary')).toBe('2 older');
    expect(said('.wrong .lesser')).toContain('SHOP 5');
    expect(said('.wrong .lesser')).not.toContain('SHOP 3');
  });

  it('draws the weeks ahead, with the same figures in a table that comes to the totals above', () => {
    flush({ ...report, expectedIn: 0 });
    fixture.detectChanges();
    const weeks = [...element().querySelectorAll('.weeks tbody tr')].map((r) =>
      r.textContent!.replace(/\s+/g, ' ').trim(),
    );
    expect(weeks[0]).toContain('Oct 10 to Oct 16, 2026');
    expect(weeks[0]).toContain('$15.49');
    expect(weeks[1]).toContain('$120.00');
    expect(said('.weeks tfoot')).toContain('$135.49');
    // A bar for each week with money in it, and none for a week with nothing.
    expect(element().querySelectorAll('.coming path.tone-out')).toHaveLength(2);
    expect(element().querySelectorAll('.coming path.tone-in')).toHaveLength(0);
    element().querySelectorAll('.coming .hit')[0].dispatchEvent(new Event('pointerenter'));
    fixture.detectChanges();
    expect(said('.coming .tip')).toContain('NETFLIX.COM -$15.49');
    expect(said('.coming .tip')).not.toContain('CITY POWER');
  });

  it('an answer that is not taken says so, and leaves the figures', () => {
    flush(report);
    fixture.detectChanges();
    expect(element().querySelector('[role="alert"]')).toBeNull();
    choose('NETFLIX.COM', 'Not recurring');
    backend.expectOne('/api/v1/cashflow/mute').flush(null, { status: 500, statusText: 'Error' });
    fixture.detectChanges();
    expect(said('[role="alert"]')).toBe('Could not change that series.');
    expect(said('.strip .out')).toContain('$135.49');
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

  it('takes "two more" for a series that is ending, and says how that stands', async () => {
    flush(report);
    fixture.detectChanges();
    expect(element().querySelector('app-ending-form')).toBeNull();

    choose('NETFLIX.COM', 'It is ending');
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

    // The menu is a moment closing, and is not filled again until it has.
    await vi.waitFor(() => expect(document.querySelector('.mat-mdc-menu-panel')).toBeNull());
    choose('NETFLIX.COM', 'Not ending after all');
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
    choose('CITY POWER', 'It is ending');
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
        { ...gym, status: 'ended as expected', ending: said, missing: null },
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
    flush({ ...report, series: [report.series[0]], anomalies: [{ ...wrong, hidden }] });
    fixture.detectChanges();

    expect(text()).not.toContain('CITY POWER was $310.00');
    expect(element().querySelector('.doubt')).toBeNull();
    named('1 hidden, show').click();
    fixture.detectChanges();
    expect(text()).toContain('CITY POWER was $310.00');
    expect(text()).toContain('Hidden by the assistant on Sep 26, 2026');
  });

  it('draws what each charge comes to in a month, largest first, and says what is left out', () => {
    flush(report);
    fixture.detectChanges();
    const card = element().querySelector('.a-month')!;
    const words = card.textContent!.replace(/\s+/g, ' ');
    expect(words).toContain('$135.49 in all.');
    expect(words).toContain('one that is missing or has stopped is not counted');
    const rows = [...card.querySelectorAll('li')].map((l) =>
      l.textContent!.replace(/\s+/g, ' ').trim(),
    );
    expect(rows).toEqual(['CITY POWER · monthly $120.00', 'NETFLIX.COM · monthly $15.49']);
    // The same figures are in a table under it.
    expect(card.querySelectorAll('tbody tr').length).toBe(2);
  });

  it('draws the smallest together past ten, and nothing of one charge alone', () => {
    const many = Array.from({ length: 12 }, (_, i) => ({
      ...report.series[0],
      key: 'm' + i,
      label: 'PAYEE ' + i,
      perMonth: 100 - i,
    }));
    flush({ ...report, series: many });
    fixture.detectChanges();
    const rows = [...element().querySelectorAll('.a-month li')];
    expect(rows.length).toBe(10);
    // 91 + 90 + 89
    expect(rows[9].textContent!.replace(/\s+/g, ' ')).toContain('3 smaller ones');
    expect(rows[9].textContent).toContain('$270.00');
  });

  it('has no chart of a single charge', () => {
    flush({ ...report, series: [report.series[0]] });
    fixture.detectChanges();
    expect(element().querySelector('.a-month')).toBeNull();
    expect(text()).not.toContain('What each comes to in a month');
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
    expect(said()).toContain(report.shortfall);
    expect(said()).not.toContain('Lowest on');
    expect(said()).toContain('One-off spending is not in it');
    const svg = card.querySelector('svg')!;
    svg.dispatchEvent(new KeyboardEvent('keydown', { key: 'Home' }));
    svg.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowRight' }));
    fixture.detectChanges();
    expect(card.querySelector('.tip')?.textContent).toContain('NETFLIX.COM -$15.49');
  });

  it('names the lowest day, and nothing about a shortfall, when there is enough', () => {
    flush({ ...report, lowest: { date: '2026-10-20', amount: 12.5 }, shortfall: null });
    fixture.detectChanges();
    const card = (fixture.nativeElement as HTMLElement).querySelector('.forecast')!;
    expect(card.textContent!.replace(/\s+/g, ' ')).toContain('Lowest on Oct 20, 2026: $12.50.');
    expect(card.querySelector('.short')).toBeNull();
  });

  it('with no cash on hand says so instead of drawing a line along zero', () => {
    flush({
      ...report,
      liquidCash: 0,
      runwayWeeks: null,
      forecast: [],
      lowest: null,
      shortfall: null,
    });
    fixture.detectChanges();
    const card = (fixture.nativeElement as HTMLElement).querySelector('.forecast')!;
    expect(card.querySelector('svg')).toBeNull();
    expect(card.textContent).toContain('so there is nothing to draw.');
    expect(card.textContent).not.toContain('Lowest');
  });
});
