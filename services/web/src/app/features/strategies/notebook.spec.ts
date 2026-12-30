import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { AuthorRecord, Idea, IdeaScore, WaitingPurchases } from '../../core/notebook-models';
import { NotebookComponent } from './notebook';

const API = '/api/v1/notebook';

/** What a person reads and can do in the notebook, read from the DOM. */
describe('NotebookComponent', () => {
  let backend: HttpTestingController;
  let fixture: ReturnType<typeof TestBed.createComponent<NotebookComponent>>;

  const root = () => fixture.nativeElement as HTMLElement;
  const words = (from: Element | null | undefined) =>
    (from?.textContent ?? '').replace(/\s+/g, ' ').trim();
  const all = (selector: string) => [...root().querySelectorAll<HTMLElement>(selector)];
  const one = (selector: string) => root().querySelector<HTMLElement>(selector);

  const mine: Idea = {
    id: 1,
    author: 'person',
    claim: 'Sales are growing <b>fast</b>.',
    hadRead: null,
    symbol: 'MSFT',
    direction: 'up',
    horizon: '2026-12-31',
    sureness: 'fairly',
    writtenAt: '2026-06-01T17:00:00Z',
    revises: null,
    revisedBy: [],
    state: 'open',
    withdrawnAt: null,
    scoreable: true,
    notScoreable: null,
    startPrice: 101.5,
    startOn: '2026-06-01',
    start: '$101.50, its last trade on Jun 1, 2026, 11:55 AM',
    soFar: {
      on: '2026-07-30',
      shareReturn: -5,
      indexReturn: 2.25,
      right: false,
      beatIndex: false,
      fake: false,
    },
    outcome: null,
    marks: [
      {
        mark: 'month_1',
        dueOn: '2026-07-01',
        measuredOn: '2026-07-01',
        shareReturn: 1,
        indexReturn: 0.5,
        right: true,
        beatIndex: true,
        fake: false,
        notMeasured: null,
      },
    ],
    waiting: null,
    bought: null,
    acted: null,
    objected: false,
    replies: [],
  };
  const its: Idea = {
    ...mine,
    id: 2,
    author: 'assistant',
    claim: 'This one falls.',
    hadRead: 'The 10-Q filed in May.',
    direction: 'down',
    soFar: null,
    marks: [],
    start: null,
    startPrice: null,
    waiting: 'Its starting price is not known yet.',
    replies: [
      {
        id: 5,
        author: 'person',
        kind: 'objection',
        text: 'It is cheap already.',
        writtenAt: '2026-06-02T17:00:00Z',
      },
    ],
  };
  const over: Idea = {
    ...mine,
    id: 3,
    state: 'passed',
    soFar: null,
    marks: [],
    outcome: {
      mark: 'horizon',
      dueOn: '2026-06-30',
      measuredOn: '2026-06-30',
      shareReturn: 3,
      indexReturn: 4,
      right: true,
      beatIndex: false,
      fake: false,
      notMeasured: null,
    },
  };
  const none: IdeaScore = {
    finished: 0,
    right: 0,
    beat: 0,
    beatOf: 0,
    rightRate: null,
    beatRate: null,
  };
  const record = (author: 'person' | 'assistant', score: IdeaScore, says: string) =>
    ({
      author,
      tooFew: score.rightRate === null,
      says,
      all: score,
      bySureness: [{ sureness: 'hunch', score: none }],
      objected: none,
      notObjected: score,
      notMeasured: 0,
      noReason: author === 'person' ? 2 : null,
    }) satisfies AuthorRecord;
  const nine = record(
    'person',
    { ...none, finished: 9, right: 7, beat: 4, beatOf: 9 },
    'Too few to say: 9 finished ideas. Under 10, how many were right is mostly luck.',
  );
  const nobody = record('assistant', none, 'Too few to say: 0 finished ideas.');
  const waiting: WaitingPurchases = {
    purchases: [
      {
        key: 'h-4-7-2026-06-03',
        symbol: 'VTI',
        boughtOn: '2026-06-03',
        quantity: 10,
        price: 125,
        account: 'Brokerage',
        paper: false,
      },
    ],
    older: '2 purchases from before May 2, 2026 have no reason written and are not listed.',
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
    fixture = TestBed.createComponent(NotebookComponent);
    backend = TestBed.inject(HttpTestingController);
    fixture.detectChanges();
  });

  afterEach(() => backend.verify());

  const start = (ideas: Idea[], records: AuthorRecord[] = [nine, nobody], bought = waiting) => {
    backend.expectOne(`${API}/ideas`).flush(ideas);
    backend.expectOne(`${API}/purchases`).flush(bought);
    backend.expectOne(`${API}/record`).flush(records);
    fixture.detectChanges();
  };
  /** The first row of an author's table. */
  const cells = (of: Element) =>
    [...of.querySelector('tr.mat-mdc-row')!.querySelectorAll('td')].map(words);
  const press = (name: string, within: ParentNode = root()) => {
    const found = [...within.querySelectorAll<HTMLElement>('button')].find(
      (b) => (b.getAttribute('aria-label') ?? words(b)) === name,
    );
    if (!found) throw new Error(`No button "${name}"`);
    found.click();
    fixture.detectChanges();
  };
  const fromMenu = (idea: number, item: string) => {
    one(`[data-idea="${idea}"] .row-menu`)!.click();
    fixture.detectChanges();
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

  it("puts the AI's tag on its idea with what it had read, and not on a person's", () => {
    start([its, mine]);
    const ai = one('[data-idea="2"]')!;
    expect(words(ai.querySelector('.head .whose.ai'))).toBe("the AI's");
    expect(words(ai)).toContain('It had read: The 10-Q filed in May.');
    const own = one('[data-idea="1"]')!;
    expect(own.querySelector('.ai')).toBeNull();
    expect(words(own.querySelector('.head .whose'))).toBe('yours');
    expect(words(own)).not.toContain("the AI's");
    expect(words(own)).not.toContain('It had read');
    // The reply on the AI's idea is the person's.
    expect(words(ai.querySelector('.replies'))).toMatch(/^yours Objects .*It is cheap already\.$/);
    expect(ai.querySelector('.replies .ai')).toBeNull();
  });

  it('says how an open idea stands "so far", beside SPY, and never as a result or in red', () => {
    start([mine]);
    const card = one('[data-idea="1"]')!;
    expect(words(card.querySelector('.heading'))).toBe('So far, by the close of Jul 30, 2026');
    expect(words(card.querySelector('.share'))).toBe('MSFT -5.00%');
    expect(words(card.querySelector('.index'))).toBe('SPY +2.25%');
    expect(card.querySelector('.outcome')).toBeNull();
    expect(words(card)).not.toMatch(/right|beat/);
    expect([...card.querySelectorAll('app-return-bars i')].map((i) => i.className)).toEqual([
      'rule',
      'holding',
    ]);
    expect(card.querySelector('.amount--positive, .amount--negative')).toBeNull();
    expect(words(card.querySelector('.marks'))).toBe(
      'After 1 month, Jul 1, 2026: MSFT +1.00%, SPY +0.50%.',
    );
  });

  it('gives a finished idea its outcome beside SPY, in its own fold, and no "so far"', () => {
    start([mine, over]);
    expect(all('.open-ideas [data-idea]')).toHaveLength(1);
    const card = one('.finished [data-idea="3"]')!;
    expect(words(card)).toContain('At its horizon, by the close of Jun 30, 2026');
    expect(words(card.querySelector('.outcome'))).toBe(
      'It was right, but it did not beat the index.',
    );
    expect(words(card)).not.toContain('So far');
    expect(all('.strip .figure').map(words)).toEqual(['1', '1', '1']);
  });

  it('shows what somebody wrote as text and never as markup, and says why there is no figure', () => {
    start([mine, its]);
    expect(words(one('[data-idea="1"] .claim'))).toBe('Sales are growing <b>fast</b>.');
    expect(one('.claim b')).toBeNull();
    expect(words(one('[data-idea="2"] .waiting'))).toBe('Its starting price is not known yet.');
    expect(one('[data-idea="2"] .returns')).toBeNull();
  });

  it('says too few to say at 9 finished ideas, with counts and no rate', () => {
    start([mine]);
    const yours = one('[data-record="person"]')!;
    expect(words(yours)).toContain('Too few to say: 9 finished ideas.');
    expect(cells(yours)).toEqual(['All', '9', '7 of 9', '4 of 9']);
    expect(words(yours)).not.toContain('%');
    expect(words(yours)).toContain('Bought with no reason written: 2.');
    expect(words(one('[data-record="assistant"]'))).not.toContain('Bought with no reason');
  });

  it('gives the rates at 10 and no longer says too few', () => {
    const ten = { finished: 10, right: 8, beat: 5, beatOf: 10, rightRate: 80, beatRate: 50 };
    start([mine], [record('person', ten, '10 finished ideas. 8 were right, 80%.'), nobody]);
    const yours = one('[data-record="person"]')!;
    expect(words(yours)).not.toContain('Too few to say');
    expect(cells(yours)).toEqual(['All', '10', '8 of 10, 80%', '5 of 10, 50%']);
  });

  it('sends the reason for a purchase, and says a refusal in its own words', () => {
    start([]);
    const row = one('[data-purchase="VTI"]')!;
    expect(words(row)).toContain('VTI, Jun 3, 2026 10 shares at $125.00, Brokerage');
    expect(words(one('.older'))).toBe(waiting.older);
    type('[data-purchase="VTI"] input[formControlName="why"]', 'The whole market, cheaply.');
    press('Save the reason', row);
    const at = `${API}/purchases/h-4-7-2026-06-03/reason`;
    backend
      .expectOne(at)
      .flush({ detail: 'Say how sure.' }, { status: 422, statusText: 'Unprocessable' });
    fixture.detectChanges();
    expect(words(row.querySelector('[role="alert"]'))).toBe('Say how sure.');

    row.querySelector<HTMLElement>('mat-select')!.click();
    fixture.detectChanges();
    [...document.querySelectorAll<HTMLElement>('mat-option')]
      .find((o) => words(o) === 'Very sure')!
      .click();
    fixture.detectChanges();
    press('Save the reason', row);
    const sent = backend.expectOne(at);
    expect(sent.request.body).toEqual({
      why: 'The whole market, cheaply.',
      horizon: null,
      sureness: 'very',
    });
    sent.flush(mine);
    start([mine], [nine, nobody], { purchases: [], older: null });
    expect(one('[data-purchase]')).toBeNull();
    expect(words(one('.journal'))).toContain('No purchase from the last 90 days is waiting');
  });

  it('marks a purchase as having no particular reason, and takes it back', () => {
    start([mine]);
    expect(one('.marked')).toBeNull();
    press('No particular reason');
    const sent = backend.expectOne(`${API}/purchases/h-4-7-2026-06-03/no-reason`);
    expect(sent.request.method).toBe('POST');
    sent.flush(null);
    backend.expectOne(`${API}/purchases`).flush({ purchases: [], older: null });
    backend.expectOne(`${API}/record`).flush([nine, nobody]);
    fixture.detectChanges();
    expect(words(one('.marked'))).toContain('VTI, Jun 3, 2026: no particular reason.');
    press('Undo');
    const back = backend.expectOne(`${API}/purchases/h-4-7-2026-06-03/no-reason`);
    expect(back.request.method).toBe('DELETE');
    back.flush(null);
    backend.expectOne(`${API}/purchases`).flush(waiting);
    backend.expectOne(`${API}/record`).flush([nine, nobody]);
    fixture.detectChanges();
    expect(one('.marked')).toBeNull();
    expect(one('[data-purchase="VTI"]')).not.toBeNull();
  });

  it('replies as the person, and withdraws an idea that then stays', () => {
    start([its]);
    type('[data-idea="2"] textarea', 'Look at the margins.');
    press('Reply', one('[data-idea="2"]')!);
    const reply = backend.expectOne(`${API}/ideas/2/replies`);
    expect(reply.request.body).toEqual({
      author: 'person',
      kind: 'agreement',
      text: 'Look at the margins.',
    });
    reply.flush(its);
    backend.expectOne(`${API}/record`).flush([nine, nobody]);
    fixture.detectChanges();

    fromMenu(2, 'Withdraw it');
    backend
      .expectOne(`${API}/ideas/2/withdraw`)
      .flush({ ...its, state: 'withdrawn', withdrawnAt: '2026-06-05T17:00:00Z' });
    backend.expectOne(`${API}/record`).flush([nine, nobody]);
    fixture.detectChanges();
    expect(one('.open-ideas [data-idea]')).toBeNull();
    expect(words(one('.finished [data-idea="2"]'))).toContain('withdrawn Jun 5, 2026');
  });

  it('writes a change of mind as a new idea that points at the old one', () => {
    start([mine]);
    expect(one('.revising')).toBeNull();
    fromMenu(1, 'I changed my mind');
    expect((one('details.add') as HTMLDetailsElement).open).toBe(true);
    expect(words(one('.revising'))).toContain('That one stays as it was and is still scored.');
    type('details.add textarea', 'I was wrong.');
    press('Save the idea');
    const sent = backend.expectOne(`${API}/ideas`);
    expect(sent.request.method).toBe('POST');
    expect(sent.request.body).toEqual({
      author: 'person',
      claim: 'I was wrong.',
      symbol: 'MSFT',
      direction: null,
      horizon: null,
      sureness: '',
      revises: 1,
    });
    sent.flush({ ...mine, id: 9 });
    backend.expectOne(`${API}/ideas`).flush([
      {
        ...mine,
        id: 9,
        claim: 'I was wrong.',
        revises: 1,
        scoreable: false,
        notScoreable: 'Not scoreable: it has no direction and no horizon.',
      },
      { ...mine, revisedBy: [9] },
    ]);
    fixture.detectChanges();
    expect(words(one('[data-idea="9"] .earlier'))).toContain('Sales are growing');
    expect(words(one('[data-idea="9"] .not-scoreable'))).toContain('Not scoreable');
    expect(one('[data-idea="1"] .not-scoreable')).toBeNull();
  });

  it('links an order that is there, of that symbol only', () => {
    start([mine]);
    fromMenu(1, 'An order came of it');
    const order = { id: 7, symbol: 'MSFT', description: 'buy 1 MSFT at market (paper)' };
    backend
      .expectOne((r) => r.url === '/api/v1/orders')
      .flush([
        { ...order, createdAt: '2026-06-01T17:00:00Z' },
        { ...order, id: 8, symbol: 'KO' },
      ]);
    fixture.detectChanges();
    expect(all('.acting button').map(words)).toEqual([
      'buy 1 MSFT at market (paper), Jun 1, 2026',
      'Put away',
    ]);
    press('buy 1 MSFT at market (paper), Jun 1, 2026');
    const sent = backend.expectOne(`${API}/ideas/1/acted`);
    expect(sent.request.body).toEqual({ orderId: 7 });
    sent.flush(mine);
    backend.expectOne(`${API}/record`).flush([nine, nobody]);
  });

  it('tells nothing written from could not ask, and opens a fold that failed', () => {
    backend.expectOne(`${API}/ideas`).flush(null, { status: 500, statusText: 'no' });
    backend.expectOne(`${API}/purchases`).flush(null, { status: 500, statusText: 'no' });
    backend.expectOne(`${API}/record`).flush([nobody, nobody]);
    fixture.detectChanges();
    expect(words(root())).toContain('Could not load the ideas.');
    expect(words(root())).not.toContain('No idea is open.');
    expect(one('.strip')).toBeNull();
    expect((one('details.journal') as HTMLDetailsElement).open).toBe(true);
    expect((one('details.record') as HTMLDetailsElement).open).toBe(false);
    expect(words(one('.journal'))).not.toContain('No purchase');
  });
});
