import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { EventMeasure, EventSet, EventStudy, KeptEventStudy } from '../../core/event-models';
import { answerAsked, asked } from '../../shared/ask-first.testing';
import { EventStudiesComponent } from './event-studies';
import { pastedEvents } from './pasted-events';

const API = '/api/v1/event-studies';

/** What a person reads and can do on the Event studies screen, read from the DOM. */
describe('EventStudiesComponent', () => {
  let backend: HttpTestingController;
  let fixture: ReturnType<typeof TestBed.createComponent<EventStudiesComponent>>;

  const root = () => fixture.nativeElement as HTMLElement;
  const words = (from: Element | null | undefined) =>
    (from?.textContent ?? '').replace(/\s+/g, ' ').trim();
  const text = () => words(root());
  const all = (selector: string) => [...root().querySelectorAll<HTMLElement>(selector)];

  const set: EventSet = {
    id: 4,
    name: 'TV picks',
    events: 2,
    symbols: 1,
    kinds: ['tv pick'],
    firstDay: '2026-06-03',
    lastDay: '2026-06-10',
  };
  const kept: KeptEventStudy = {
    id: 9,
    setId: 4,
    name: 'TV picks',
    ranAt: '2026-07-31T17:00:00Z',
    runs: 2,
    events: 2,
    says: 'From the close of day 0, the 2 cases studied moved 0.31% more than the market.',
    tooFew: true,
  };
  const measure = (mean: number, t: number | null): EventMeasure => ({
    excess: { mean, median: mean, positive: 1, best: 4.5, worst: -2.25 },
    share: { mean: mean + 1, median: 1, positive: 2, best: 5, worst: 1 },
    market: { mean: 1, median: 1, positive: 2, best: 1, worst: 1 },
    t,
    chance: 'Over 2 events, this could easily be chance.',
  });
  const study: EventStudy = {
    id: 9,
    setId: 4,
    name: 'TV picks',
    kind: 'tv pick',
    symbols: null,
    ranAt: '2026-07-31T17:00:00Z',
    events: 2,
    saidDown: 0,
    says: kept.says,
    cautions: [
      'Too few to say: 2 events 1 session after.',
      'A person chose these events.',
      'A past pattern is not a promise.',
    ],
    horizons: [
      {
        sessions: 1,
        counted: 2,
        fromDay0: measure(-0.12, -0.4),
        fromBefore: measure(2.2, 1.9),
        earlier: null,
        later: null,
      },
      {
        sessions: 5,
        counted: 2,
        fromDay0: measure(0.31, 0.93),
        fromBefore: measure(2.5, null),
        earlier: null,
        later: null,
      },
      { sessions: 20, counted: 0, fromDay0: null, fromBefore: null, earlier: null, later: null },
    ],
    leftOut: [
      {
        symbol: 'MSFT',
        day: '2026-06-10',
        kind: 'tv pick',
        who: 'A. Host',
        sessions: [5, 20],
        why: 'split',
        says: 'MSFT split on Jun 12, 2026.',
      },
    ],
    waitingFor: ['NVDA'],
    waitingForResults: [],
    split: null,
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
    fixture = TestBed.createComponent(EventStudiesComponent);
    backend = TestBed.inject(HttpTestingController);
    fixture.detectChanges();
    // The record of insider filings is a card of its own, with its own spec.
    backend.expectOne('/api/v1/insider-watch').flush('no', { status: 500, statusText: 'Error' });
  });

  afterEach(() => backend.verify());

  const start = (sets: EventSet[] = [set], studies: KeptEventStudy[] = [kept], shown = study) => {
    backend.expectOne(`${API}/sets`).flush(sets);
    backend.expectOne(API).flush(studies);
    if (studies.length) backend.expectOne(`${API}/${studies[0].id}`).flush(shown);
    fixture.detectChanges();
  };
  const press = (name: string) => {
    const found = all('button').find((b) => (b.getAttribute('aria-label') ?? words(b)) === name);
    if (!found) throw new Error(`No button "${name}"`);
    found.click();
    fixture.detectChanges();
  };
  const fromMenu = (of: string, item: string) => {
    press(of);
    const found = [...document.querySelectorAll<HTMLElement>('.mat-mdc-menu-panel button')].find(
      (b) => words(b) === item,
    )!;
    found.click();
    fixture.detectChanges();
  };
  const type = (selector: string, value: string) => {
    const field = root().querySelector<HTMLInputElement>(selector)!;
    field.value = value;
    field.dispatchEvent(new Event('input'));
    fixture.detectChanges();
  };

  it('opens the newest study with its cautions before any of its figures', () => {
    start();
    const result = words(root().querySelector('app-event-study-result'));
    expect(all('.cautions li').map(words)).toEqual(study.cautions);
    expect(result.indexOf('Too few to say')).toBeGreaterThan(-1);
    expect(result.indexOf('Too few to say')).toBeLessThan(result.indexOf('+0.31%'));
    expect(result).toContain('Waiting for the closing prices of NVDA.');
    expect(words(root().querySelector('[data-study]'))).toContain('too few to say');
  });

  it('draws the mean at each horizon in blue from one zero, and says the same in the table', () => {
    start();
    expect(all('.chart strong').map(words)).toEqual(['-0.12%', '+0.31%']);
    expect(all('.chart i').map((i) => i.className)).toEqual(['rule', 'rule']);
    const zeros = all('.chart app-return-bars > b').map((b) => b.style.left);
    expect(new Set(zeros).size).toBe(1);

    const rows = all('table[data-from="day0"] tr.mat-mdc-row').map(words);
    expect(rows).toHaveLength(2);
    expect(rows[1]).toBe('5 sessions +0.31% 2 +0.31% 1 of 2 -2.25% to +4.50% +1.31% +1.00% 0.93');
    expect(text()).toContain('After 5 sessions: Over 2 events, this could easily be chance.');
    // With no spread there is no t, and that is not a zero.
    expect(words(all('table[data-from="before"] tr.mat-mdc-row')[1])).toMatch(/—$/);
    expect(root().querySelector('.amount--positive')).toBeNull();
    expect(text()).not.toContain('The earlier part and the later part');
    expect(words(root().querySelector('.left-out'))).toContain(
      'MSFT, Jun 10, 2026, tv pick, A. Host. Not in 5 and 20 sessions. MSFT split on Jun 12, 2026.',
    );
  });

  it('shows the held-out part apart when there is one, and no figure when nothing was counted', () => {
    const parts = {
      earlier: {
        counted: 40,
        from: '2026-01-05',
        to: '2026-02-27',
        meanExcess: 1,
        medianExcess: 1,
      },
      later: {
        counted: 20,
        from: '2026-03-02',
        to: '2026-03-27',
        meanExcess: -1,
        medianExcess: -1,
      },
    };
    start([set], [kept], { ...study, horizons: [{ ...study.horizons[0], ...parts }] });
    expect(words(root().querySelector('.parts'))).toBe(
      'After 1 session: +1.00% over 40 events from Jan 5, 2026 to Feb 27, 2026, then -1.00% over ' +
        '20 events from Mar 2, 2026 to Mar 27, 2026.',
    );

    press('Study TV picks');
    backend.expectOne(API).flush({ ...study, id: 10, says: null, horizons: [study.horizons[2]] });
    backend.expectOne(API).flush([{ ...kept, id: 10 }]);
    fixture.detectChanges();
    expect(root().querySelector('.chart')).toBeNull();
    expect(root().querySelector('.cautions')).not.toBeNull();
    expect(words(root().querySelector('app-event-study-result'))).not.toContain('%');
  });

  it('shows what followed each way the shares took the news, with its count before its figures', () => {
    const after = (first: EventMeasure | null, second: EventMeasure | null) => [
      { sessions: 1, counted: first ? 2 : 0, fromDay0: first },
      { sessions: 5, counted: second ? 2 : 0, fromDay0: second },
    ];
    start([], [{ ...kept, name: 'Results days: AAPL' }], {
      ...study,
      waitingForResults: ['AAPL', 'MSFT'],
      split: {
        groups: [
          {
            key: 'ahead',
            name: 'Rose more than the market on the news',
            events: 3,
            tooFew: 'Too few to say: 2 events 1 session after.',
            says: 'From the close of day 0, the 2 cases studied moved 2.00% more than the market.',
            after: after(measure(4, 3), measure(2, 0.67)),
          },
          {
            key: 'behind',
            name: 'Fell behind the market on the news',
            events: 1,
            tooFew: 'Too few to say: 0 events 1 session after.',
            says: null,
            after: after(null, null),
          },
        ],
        inNeither: 2,
        says: 'What the companies announced is not known here. 2 results days are in neither group.',
      },
    });
    expect(words(root().querySelector('.waiting-results'))).toBe(
      'Waiting for the older results days of AAPL, MSFT. They come in from the SEC, a few ' +
        'companies at a time. Run the study again then.',
    );
    expect(words(root().querySelector('.split'))).toContain('2 results days are in neither group.');
    const ahead = root().querySelector('[data-half="ahead"]')!;
    expect(words(ahead.querySelector('h4'))).toBe(
      'Rose more than the market on the news (3 results days)',
    );
    expect(words(ahead).indexOf('Too few to say')).toBeLessThan(words(ahead).indexOf('+4.00%'));
    expect([...ahead.querySelectorAll('.chart strong')].map(words)).toEqual(['+4.00%', '+2.00%']);
    const rows = [...ahead.querySelectorAll('table[data-from="ahead"] tr.mat-mdc-row')].map(words);
    expect(rows[1]).toBe('5 sessions +2.00% 2 +2.00% 1 of 2 -2.25% to +4.50% +3.00% +1.00% 0.67');
    expect(words(ahead)).toContain('After 5 sessions: Over 2 events, this could easily be chance.');

    // Nobody counted is said and not drawn.
    const behind = root().querySelector('[data-half="behind"]')!;
    expect(words(behind)).toBe(
      'Fell behind the market on the news (1 results day)Too few to say: 0 events 1 session after.',
    );
    expect(text().toLowerCase()).not.toMatch(/good news|bad news|expectations/);
  });

  it('names both sides as SPY in a study of the market itself, with how many stretches', () => {
    const own = (mean: number) => ({ ...measure(mean, 0.93), stretches: 2480 });
    start([], [{ ...kept, name: 'Statements' }], {
      ...study,
      aboutMarket: true,
      horizons: [{ ...study.horizons[1], fromDay0: own(0.31), fromBefore: own(2.5) }],
    });
    const result = words(root().querySelector('app-event-study-result'));
    expect(result).toContain("Against SPY's own average, from the close of day 0");
    expect(result).toContain("SPY's average over every stretch as long, at zero");
    expect(result).not.toContain('The shares');
    const headings = all('table[data-from="day0"] th').map(words);
    expect(headings).toContain('SPY after the events');
    expect(headings).toContain('SPY over every stretch');
    const rows = all('.own tr.mat-mdc-row').map(words);
    expect(rows[0]).toBe('SPY after the events, 5 sessions+1.31% 2 +1.00% 2 of 2 +1.00% to +5.00%');
    expect(rows[1]).toBe(
      'SPY over every stretch, 5 sessions+1.00% 2480 +1.00% 2 of 2480 +1.00% to +1.00%',
    );
    expect(words(root().querySelector('.before'))).toContain('Nobody who waited to hear it');
  });

  it('has no split and nothing waited for in a study of a set', () => {
    start();
    expect(root().querySelector('.split')).toBeNull();
    expect(root().querySelector('.waiting-results')).toBeNull();
  });

  it('tells nothing entered from could not ask', () => {
    backend.expectOne(`${API}/sets`).flush(null, { status: 500, statusText: 'no' });
    backend.expectOne(API).flush([]);
    fixture.detectChanges();
    expect(text()).toContain('Could not load the sets of events.');
    expect(text()).not.toContain('No events have been entered yet.');
    expect(text()).toContain('No event studies yet.');
  });

  it('says every refused line by its number and keeps it until the next try', () => {
    start([], []);
    expect(text()).toContain('No events have been entered yet.');
    expect(text()).not.toContain('Nothing was saved.');
    type('input[formControlName="set"]', 'TV picks');
    type('input[formControlName="kind"]', 'tv pick');
    type(
      'textarea',
      'MSFT, 2026-06-03, after, A. Host, up, https://a.invalid/x,y\n\nAAPL, 6/3/26\n',
    );
    press('Add the list');
    const sent = backend.expectOne(`${API}/events`);
    expect(sent.request.body).toEqual({
      set: 'TV picks',
      events: [
        {
          symbol: 'MSFT',
          day: '2026-06-03',
          timing: 'after',
          kind: 'tv pick',
          who: 'A. Host',
          direction: 'up',
          link: 'https://a.invalid/x,y',
        },
        {
          symbol: 'AAPL',
          day: '6/3/26',
          timing: '',
          kind: 'tv pick',
          who: '',
          direction: '',
          link: '',
        },
      ],
    });
    sent.flush(
      {
        detail: 'Nothing was saved. Row 2 …',
        refused: [{ row: 2, symbol: 'AAPL', reason: "'6/3/26' is not a day." }],
      },
      { status: 422, statusText: 'no' },
    );
    fixture.detectChanges();
    // The third line of what was pasted: the empty one is counted.
    expect(words(root().querySelector('.refused'))).toBe(
      "Nothing was saved.Line 3 (AAPL): '6/3/26' is not a day.",
    );
    type('textarea', 'MSFT, 2026-06-03');
    expect(root().querySelector('.refused')).not.toBeNull();

    press('Add the list');
    expect(root().querySelector('.refused')).toBeNull();
    backend.expectOne(`${API}/events`).flush({ ...set, events: 1 });
    backend.expectOne(`${API}/sets`).flush([set]);
    fixture.detectChanges();
    expect(text()).toContain('Added 1 event. "TV picks" has 1 event now.');
    expect(root().querySelector('.refused')).toBeNull();
    expect(root().querySelector('textarea')!.value).toBe('');
  });

  it('sends one event from the form, and says why under it when it is refused', () => {
    start([], []);
    press('Add the event');
    expect(words(root().querySelector('.refused'))).toContain('Give the set a name');
    type('input[formControlName="set"]', 'TV picks');
    type('.one input[formControlName="symbol"]', 'MSFT');
    press('Add the event');
    backend
      .expectOne(`${API}/events`)
      .flush(
        { refused: [{ row: 1, symbol: 'MSFT', reason: 'Give the day it became public.' }] },
        { status: 422, statusText: 'no' },
      );
    fixture.detectChanges();
    expect(words(root().querySelector('.refused'))).toBe(
      'Nothing was saved.MSFT: Give the day it became public.',
    );
  });

  it('asks before a set, an event or a study goes, and a no sends nothing', () => {
    start();
    fromMenu('More for TV picks', 'Remove this set');
    expect(asked()).toContain('Remove the set "TV picks"?');
    expect(asked()).toContain('2 events on 1 symbol. Jun 3, 2026 to Jun 10, 2026.');
    expect(asked()).toContain('What its studies found stays.');
    answerAsked('keep');
    backend.expectNone(`${API}/sets/4`);

    fromMenu('More for the study of TV picks', 'Remove this study');
    expect(asked()).toContain('2 events, studied 2 times');
    answerAsked('keep');
    backend.expectNone(`${API}/9`);

    fromMenu('More for TV picks', 'Show its events');
    backend.expectOne(`${API}/sets/4`).flush({
      set,
      events: [
        {
          id: 7,
          symbol: 'MSFT',
          day: '2026-06-03',
          timing: null,
          kind: 'tv pick',
          who: 'A. <b>Host</b>',
          direction: 'down',
          link: 'https://news.invalid/a',
          note: null,
          saidBy: 'person',
          enteredAt: '2026-07-01T00:00:00Z',
        },
      ],
    });
    fixture.detectChanges();
    const event = root().querySelector('[data-event="7"]')!;
    expect(words(event)).toContain(
      'MSFT, Jun 3, 2026: tv pick, A. <b>Host</b>, time of day not known, said down.',
    );
    expect(event.querySelector('a')!.getAttribute('rel')).toBe('noopener noreferrer');
    press('Remove MSFT on Jun 3, 2026');
    expect(asked()).toContain('Remove MSFT on Jun 3, 2026?');
    answerAsked('keep');
    backend.expectNone(`${API}/events/7`);

    press('Remove MSFT on Jun 3, 2026');
    answerAsked('yes');
    const gone = backend.expectOne(`${API}/events/7`);
    expect(gone.request.method).toBe('DELETE');
    gone.flush(null);
    backend.expectOne(`${API}/sets`).flush([{ ...set, events: 1 }]);
    backend.expectOne(`${API}/sets/4`).flush({ set, events: [] });
    fixture.detectChanges();
    expect(text()).toContain('There is nothing in this set.');
  });

  it('studies results days by name, and says why one was refused', () => {
    start([], []);
    press('Study results days');
    expect(text()).toContain('Name at least one company');
    type('.line input', 'aapl, MSFT');
    press('Study results days');
    const sent = backend.expectOne(API);
    expect(sent.request.body).toEqual({ resultsOf: ['aapl', 'MSFT'] });
    sent.flush(
      { detail: 'No results day is kept for AAPL and MSFT.' },
      { status: 422, statusText: 'no' },
    );
    fixture.detectChanges();
    expect(text()).toContain('No results day is kept for AAPL and MSFT.');
    expect(text()).not.toContain('Name at least one company');
  });
});

describe('pastedEvents', () => {
  it('reads tabs, skips a heading row and keeps each line number', () => {
    const { events, lines } = pastedEvents('Symbol\tDay\nMSFT\t2026-06-03\t\tHost, A.\tup', 'pick');
    expect(lines).toEqual([2]);
    expect(events[0]).toMatchObject({
      symbol: 'MSFT',
      timing: '',
      who: 'Host, A.',
      direction: 'up',
    });
  });
});
