import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { InsiderPurchase, InsiderWatch } from '../../core/event-models';
import { InsiderWatchCard } from './insider-watch-card';

const URL = '/api/v1/insider-watch';

/** What a person reads in the record of insider filings, read from the DOM. */
describe('InsiderWatchCard', () => {
  let backend: HttpTestingController;
  let fixture: ReturnType<typeof TestBed.createComponent<InsiderWatchCard>>;

  const root = () => fixture.nativeElement as HTMLElement;
  const words = (from: Element | null | undefined) =>
    (from?.textContent ?? '').replace(/\s+/g, ' ').trim();
  const text = () => words(root());

  const none: InsiderWatch = {
    on: true,
    standing: 'It looks at the list while the market is open.',
    cautions: ['This is a record of what was seen. Nothing was bought.', 'One exchange (IEX).'],
    since: null,
    seen: {
      filings: 0,
      timed: 0,
      tooFew: true,
      median: null,
      says: 'No filings have been seen yet.',
    },
    recorded: 0,
    moves: { counted: 0, tooFew: true, says: 'No purchase has both yet.' },
    troubles: [],
    purchases: [],
  };
  const purchase: InsiderPurchase = {
    id: 7,
    symbol: 'ZZEX',
    name: 'Example Widgets',
    relationship: 'officer',
    dollars: 305000,
    lowestPrice: 30.5,
    acceptedAt: '2026-06-02T15:00:21Z',
    firstSeenAt: '2026-06-02T15:00:50Z',
    seconds: 29,
    timed: true,
    quotes: [
      { moment: 'sight', outcome: 'had', note: 'one exchange (IEX)', ask: 31 },
      { moment: 'minute_1', outcome: 'had', note: 'one exchange (IEX)', ask: null },
      {
        moment: 'minute_5',
        outcome: 'no_quote',
        note: 'The price source has no quote for it.',
        ask: null,
      },
    ],
    close: 31.62,
    spyClose: 606,
    closeNote: null,
    movePct: 2,
    spyMovePct: -1,
  };

  async function show(answer: InsiderWatch | null): Promise<void> {
    fixture = TestBed.createComponent(InsiderWatchCard);
    const request = backend.expectOne(URL);
    if (answer) request.flush(answer);
    else request.flush('no', { status: 500, statusText: 'Server Error' });
    await fixture.whenStable();
  }

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        provideZonelessChangeDetection(),
        provideHttpClient(),
        provideHttpClientTesting(),
      ],
    });
    backend = TestBed.inject(HttpTestingController);
  });
  afterEach(() => backend.verify());

  it('is folded, and with nothing seen says so and draws no table', async () => {
    await show(none);
    expect(root().querySelector('details')?.open).toBe(false);
    expect(text()).toContain('No filings have been seen yet.');
    expect(text()).toContain('No purchase has been recorded yet.');
    expect(root().querySelector('table')).toBeNull();
    expect(text()).not.toContain('When it could not look');
  });

  it('has the cautions first, then each purchase with its asks and SPY beside its move', async () => {
    await show({
      ...none,
      recorded: 1,
      seen: { ...none.seen, filings: 40, timed: 31, says: 'Half were seen within 30.0 seconds.' },
      moves: { counted: 1, tooFew: true, says: 'Too few to say: 1 purchase so far.' },
      troubles: ['Jun 2, 2026, 10:00 AM: The SEC refused the request (429).'],
      purchases: [purchase],
    });
    const said = text();
    expect(said.indexOf('Nothing was bought')).toBeLessThan(said.indexOf('Half were seen'));
    expect(said).toContain('Too few to say: 1 purchase so far.');
    expect(said).toContain('The SEC refused the request (429).');
    expect(said).not.toContain('No purchase has been recorded yet.');

    const row = root().querySelector('[data-purchase="7"]');
    const cells = [...(row?.querySelectorAll('td') ?? [])].map(words);
    expect(cells[0]).toContain('ZZEX Example Widgets');
    expect(cells[0]).toContain('$305,000.00 by an officer');
    expect(cells[1]).toBe('29');
    expect(cells[2]).toBe('$31.00 one exchange (IEX)');
    expect(cells[3]).toBe('no ask Nobody was offering it there.');
    expect(cells[4]).toBe('no ask The price source has no quote for it.');
    expect(cells.slice(5)).toEqual(['$31.62', '+2.00%', '-1.00%']);
    expect(said).not.toContain('$0.00');
    expect(said).not.toContain('after a gap in looking');
    expect(root().querySelector('.amount--positive')).toBeNull();
    expect(root().querySelector('button')).toBeNull();
  });

  it('says when a time is not a measure, and why there is no close', async () => {
    await show({
      ...none,
      recorded: 120,
      purchases: [
        {
          ...purchase,
          symbol: null,
          timed: false,
          close: null,
          closeNote: 'The close is not in yet.',
          movePct: null,
          spyMovePct: null,
        },
      ],
    });
    expect(text()).toContain('No ticker');
    expect(text()).toContain('after a gap in looking');
    expect(text()).toContain('The close is not in yet.');
    expect(text()).toContain('The newest 1 of 120 are listed.');
    expect(words(root().querySelector('.ours'))).toBe('not known');
  });

  it('opens itself on a failure and never looks empty', async () => {
    await show(null);
    expect(root().querySelector('details')?.open).toBe(true);
    expect(text()).toContain('Could not load the record of insider filings.');
    expect(text()).not.toContain('No filings have been seen yet.');
  });
});
