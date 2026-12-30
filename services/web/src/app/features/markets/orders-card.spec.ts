import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { provideRouter } from '@angular/router';
import { money } from '../../core/money';
import { OrdersCardComponent } from './orders-card';
import { answerAsked, asked as question } from '../../shared/ask-first.testing';

/**
 * Nothing reaches a broker without a restatement, and every refusal is a sentence on screen.
 * Both halves are asserted against the DOM and against the exact body that leaves the browser.
 */
describe('OrdersCardComponent', () => {
  let backend: HttpTestingController;
  let fixture: ReturnType<typeof TestBed.createComponent<OrdersCardComponent>>;
  let component: Record<string, any>;

  const element = () => fixture.nativeElement as HTMLElement;
  /** The page's words with the template's line breaks collapsed, as a reader would see them. */
  const text = () => (element().textContent ?? '').replace(/\s+/g, ' ');
  /** A button by its label, ignoring the icon's ligature text that precedes some of them. */
  const labelOf = (b: HTMLButtonElement) =>
    [...b.childNodes]
      .filter((n) => (n as Element).tagName !== 'MAT-ICON')
      .map((n) => n.textContent ?? '')
      .join('')
      .replace(/\s+/g, ' ')
      .trim();
  const button = (label: string) =>
    [...element().querySelectorAll('button')].find((b) => labelOf(b).startsWith(label));
  const menuItem = (label: string) => {
    element().querySelector<HTMLButtonElement>('button[aria-label^="More for"]')!.click();
    fixture.detectChanges();
    return [...document.querySelectorAll<HTMLButtonElement>('.mat-mdc-menu-panel button')].find(
      (b) => labelOf(b).startsWith(label),
    )!;
  };
  const fold = () => element().querySelector('details')!;
  /** Clicks a submit button; the browser turns that into the form's submit, and so does the DOM here. */
  const submit = (label: string) => {
    const b = button(label)!;
    expect(b.disabled, label).toBe(false);
    b.click();
  };

  const off = {
    enabled: false,
    dailyNotionalCap: 1000,
    usedToday: 0,
    remainingToday: 1000,
    broker: {
      broker: 'none',
      available: false,
      paper: true,
      marketOpen: null,
      buyingPower: null,
      portfolioValue: null,
      detail: "TRADING_BROKER is 'none'.",
    },
  };
  const on = {
    ...off,
    enabled: true,
    usedToday: 760,
    remainingToday: 240,
    broker: { ...off.broker, broker: 'fake', available: true, marketOpen: true, detail: null },
  };

  const draft = {
    id: 7,
    symbol: 'AAPL',
    venue: 'paper',
    side: 'buy',
    quantity: 2,
    orderType: 'market',
    limitPrice: null,
    timeInForce: 'day',
    status: 'draft',
    proposedBy: 'assistant',
    rationale: 'a dip',
    referencePrice: 190,
    notionalEstimate: 380,
    broker: null,
    brokerOrderId: null,
    brokerStatus: null,
    filledQuantity: 0,
    filledAvgPrice: null,
    createdAt: '2026-09-26T14:00:00Z',
    confirmedAt: null,
    submittedAt: null,
    filledAt: null,
    closedAt: null,
    lastError: null,
    description: 'buy 2 AAPL at market (paper)',
  };

  type Answer = { body: unknown; status?: number };
  function answerAll(overrides: Partial<Record<string, Answer>> = {}) {
    const answers: Record<string, Answer> = {
      '/api/v1/orders/status': { body: off },
      '/api/v1/orders': { body: [] },
      ...overrides,
    };
    const sold = answers['/api/v1/orders/options/open'];
    delete answers['/api/v1/orders/options/open'];
    for (const [path, answer] of Object.entries(answers)) {
      const pending = backend.match((r) => r.url === path);
      expect(pending.length, path).toBeGreaterThan(0);
      const status = answer.status ?? 200;
      for (const request of pending) {
        request.flush(answer.body as never, {
          status,
          statusText: status === 200 ? 'OK' : 'Error',
        });
      }
    }
    // Asked for once the status says there is a broker, and never without one.
    const status = answers['/api/v1/orders/status'].body as { broker?: { available: boolean } };
    if (status?.broker?.available) {
      backend
        .expectOne('/api/v1/orders/options/open')
        .flush((sold?.body ?? { open: [], outcomes: [], failure: null }) as never, {
          status: sold?.status ?? 200,
          statusText: 'Answered',
        });
    }
  }

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        provideZonelessChangeDetection(),
        provideHttpClient(),
        provideHttpClientTesting(),
        provideRouter([]),
      ],
    });
    fixture = TestBed.createComponent(OrdersCardComponent);
    component = fixture.componentInstance as unknown as Record<string, any>;
    backend = TestBed.inject(HttpTestingController);
  });

  afterEach(() => backend.verify());

  it('is folded until a draft waits, and what else a row can do is in its menu', () => {
    answerAll({ '/api/v1/orders': { body: [{ ...draft, status: 'filled' }] } });
    fixture.detectChanges();
    expect(fold().open).toBe(false);
    expect(menuItem('Cancel this order')).toBeUndefined();

    component['reload']();
    answerAll({ '/api/v1/orders': { body: [draft] } });
    fixture.detectChanges();
    expect(fold().open).toBe(true);
    // Confirming stays a button of its own, and still asks for the symbol.
    expect(button('Confirm')).toBeDefined();
    menuItem('Cancel this order').click();
    expect(question()).toContain('Cancel this order? To buy 2 AAPL at market (paper)');
    expect(question()).toContain('It was not sent to the broker');
    answerAsked('keep');
    backend.expectNone('/api/v1/orders/7/cancel');
    menuItem('Cancel this order').click();
    answerAsked('yes');
    const request = backend.expectOne('/api/v1/orders/7/cancel');
    expect(request.request.body).toEqual({ actor: 'person' });
    request.flush({ ...draft, status: 'cancelled' });
    answerAll();
  });

  it('says trading is off, names the switch, and still lists the draft with its size', () => {
    answerAll({ '/api/v1/orders': { body: [draft] } });
    fixture.detectChanges();

    expect(text()).toContain('Trading is off');
    expect(text()).toContain('TRADING_ENABLED');
    expect(text()).toContain('buy 2 AAPL at market (paper)');
    expect(text()).toContain(money(380));
    expect(text()).toContain('proposed by the assistant');
    expect(text()).toContain('a dip');
    expect(button('Check with broker')?.disabled).toBe(true);
  });

  it('with trading on, shows the cap, what today has used, and what is left', () => {
    answerAll({ '/api/v1/orders/status': { body: on } });
    fixture.detectChanges();

    expect(text()).toContain('Trading is on');
    expect(text()).toContain(`paper cap ${money(1000)} a day`);
    expect(text()).toContain(`${money(760)} sent today`);
    expect(text()).toContain(`${money(240)} left`);
    expect(text()).toContain('market open');
    expect(button('Check with broker')?.disabled).toBe(false);
  });

  it('confirming needs the symbol typed back, then sends the draft’s own numbers as strings', () => {
    answerAll({ '/api/v1/orders/status': { body: on }, '/api/v1/orders': { body: [draft] } });
    fixture.detectChanges();

    button('Confirm')!.click();
    fixture.detectChanges();
    expect(text()).toContain('Type AAPL to confirm');
    expect(text()).toContain('goes to the paper broker as soon as you confirm');
    const send = button('Confirm buy')!;
    expect(send.disabled).toBe(true);

    component['echo'].setValue('aapl');
    fixture.detectChanges();
    expect(send.disabled).toBe(false);
    submit('Confirm buy');

    const request = backend.expectOne('/api/v1/orders/7/confirm');
    expect(request.request.body).toEqual({
      symbol: 'AAPL',
      side: 'buy',
      quantity: '2',
      limitPrice: null,
      actor: 'person',
    });
    request.flush({ ...draft, status: 'accepted', broker: 'fake', brokerOrderId: 'b-1' });
    answerAll({
      '/api/v1/orders/status': { body: on },
      '/api/v1/orders': { body: [{ ...draft, status: 'accepted', broker: 'fake' }] },
    });
    fixture.detectChanges();

    expect(text()).toContain('accepted by the broker');
    expect(text()).toContain('fake broker');
    expect(text()).not.toContain('Type AAPL to confirm');
  });

  it('a refusal is the server’s sentence, on screen, and the draft is reloaded', () => {
    answerAll({ '/api/v1/orders/status': { body: on }, '/api/v1/orders': { body: [draft] } });
    fixture.detectChanges();
    button('Confirm')!.click();
    component['echo'].setValue('AAPL');
    fixture.detectChanges();
    submit('Confirm buy');

    backend.expectOne('/api/v1/orders/7/confirm').flush(
      {
        detail:
          'Over the daily cap: 760 already sent today, this order adds 380, and the cap is 1000.',
      },
      { status: 422, statusText: 'Unprocessable' },
    );
    answerAll({
      '/api/v1/orders/status': { body: on },
      '/api/v1/orders': { body: [{ ...draft, status: 'cancelled' }] },
    });
    fixture.detectChanges();

    expect(text()).toContain('Over the daily cap');
    expect(element().querySelector('[role="alert"]')?.textContent).toContain('760');
    expect(text()).toContain('cancelled');
  });

  it('a manual ticket is confirmed without a broker, then marked placed with its fill', () => {
    const ticket = {
      ...draft,
      id: 9,
      venue: 'manual',
      side: 'sell',
      quantity: 3,
      orderType: 'limit',
      limitPrice: 195,
      status: 'confirmed',
      notionalEstimate: 585,
      description: 'sell 3 AAPL at a limit of 195 (manual)',
    };
    answerAll({ '/api/v1/orders': { body: [ticket] } });
    fixture.detectChanges();

    expect(text()).toContain('confirmed, take it to Fidelity');
    expect(button('Confirm')).toBeUndefined();
    button('Mark placed')!.click();
    fixture.detectChanges();
    expect(text()).toContain('Placed sell 3 AAPL at a limit of 195 (manual) at Fidelity?');
    component['fillPrice'].setValue('195.10');
    fixture.detectChanges();
    submit('Placed at Fidelity');

    const request = backend.expectOne('/api/v1/orders/9/placed');
    expect(request.request.body).toEqual({ fillPrice: '195.10', actor: 'person' });
    request.flush({ ...ticket, status: 'placed_manually', filledAvgPrice: 195.1 });
    answerAll({
      '/api/v1/orders': {
        body: [{ ...ticket, status: 'placed_manually', filledAvgPrice: 195.1 }],
      },
    });
    fixture.detectChanges();

    expect(text()).toContain(`placed at Fidelity at ${money(195.1)}`);
  });

  it('a draft is sent as strings, with the venue and reason, and never as the assistant', () => {
    answerAll();
    fixture.detectChanges();

    component['proposeForm'].setValue({
      symbol: 'msft',
      side: 'sell',
      quantity: '1.5',
      orderType: 'limit',
      limitPrice: '410.25',
      venue: 'manual',
      rationale: 'trim',
    });
    fixture.detectChanges();
    button('Save draft')!.click();

    const request = backend.expectOne('/api/v1/orders');
    expect(request.request.method).toBe('POST');
    expect(request.request.body).toEqual({
      symbol: 'MSFT',
      venue: 'manual',
      side: 'sell',
      quantity: '1.5',
      orderType: 'limit',
      limitPrice: '410.25',
      timeInForce: 'day',
      proposedBy: 'person',
      rationale: 'trim',
    });
    request.flush({ ...draft, id: 11, description: 'sell 1.5 MSFT at a limit of 410.25 (manual)' });
    answerAll();
  });

  it('a limit order without a price cannot be saved', () => {
    answerAll();
    fixture.detectChanges();

    component['proposeForm'].setValue({
      symbol: 'MSFT',
      side: 'buy',
      quantity: '1',
      orderType: 'limit',
      limitPrice: '',
      venue: 'paper',
      rationale: '',
    });
    fixture.detectChanges();

    expect(button('Save draft')?.disabled).toBe(true);
  });

  it('the history names each actor and step', () => {
    answerAll({
      '/api/v1/orders': { body: [{ ...draft, status: 'filled', filledAvgPrice: 189.95 }] },
    });
    fixture.detectChanges();

    menuItem('Its history').click();
    backend.expectOne('/api/v1/orders/7/events').flush([
      {
        id: 1,
        at: '2026-09-26T14:00:00Z',
        fromStatus: null,
        toStatus: 'draft',
        actor: 'assistant',
        note: 'a dip',
      },
      {
        id: 2,
        at: '2026-09-26T14:05:00Z',
        fromStatus: 'draft',
        toStatus: 'confirmed',
        actor: 'person',
        note: null,
      },
      {
        id: 3,
        at: '2026-09-26T14:05:01Z',
        fromStatus: 'confirmed',
        toStatus: 'accepted',
        actor: 'broker',
        note: 'new',
      },
      {
        id: 4,
        at: '2026-09-26T14:06:00Z',
        fromStatus: 'accepted',
        toStatus: 'filled',
        actor: 'broker',
        note: 'filled',
      },
    ]);
    fixture.detectChanges();

    expect(text()).toContain(`filled at ${money(189.95)}`);
    expect(text()).toContain('the assistant: draft');
    expect(text()).toContain('the person: draft → confirmed');
    expect(text()).toContain('the broker: accepted → filled');
  });

  it('lists the orders before the form for another, and says at the form why a draft was refused', () => {
    answerAll({ '/api/v1/orders/status': { body: on }, '/api/v1/orders': { body: [draft] } });
    fixture.detectChanges();
    const form = element().querySelector('form.propose')!;
    const follows = (a: Element, b: Element) =>
      !!(a.compareDocumentPosition(b) & Node.DOCUMENT_POSITION_FOLLOWING);
    expect(follows(element().querySelector('table')!, form)).toBe(true);

    component['proposeForm'].patchValue({ symbol: 'AAPL', quantity: '1' });
    fixture.detectChanges();
    submit('Save draft');
    backend
      .expectOne('/api/v1/orders')
      .flush({ detail: 'No price is known for AAPL.' }, { status: 422, statusText: 'No' });
    fixture.detectChanges();
    const alert = element().querySelector('[role="alert"]')!;
    expect(alert.textContent).toContain('No price is known for AAPL.');
    expect(alert.nextElementSibling).toBe(form);
  });

  it('a failed orders request is a sentence, not "No orders yet"', () => {
    answerAll({ '/api/v1/orders': { body: null, status: 500 } });
    fixture.detectChanges();

    expect(text()).toContain('Could not load orders');
    expect(text()).not.toContain('No orders yet');
  });

  it('a broker that is not paper is an alarm in text, and is not folded away', () => {
    answerAll({
      '/api/v1/orders/status': { body: { ...on, broker: { ...on.broker, paper: false } } },
    });
    fixture.detectChanges();

    expect(fold().open).toBe(true);
    expect(element().querySelector('[role="alert"]')?.textContent).toContain(
      'This broker is not a paper account',
    );
  });

  // ---------- options on paper (M13f) ----------

  const put = {
    ...draft,
    id: 12,
    side: 'sell',
    quantity: 2,
    orderType: 'limit',
    limitPrice: 0.5,
    rationale: null,
    referencePrice: null,
    notionalEstimate: 1000,
    description:
      'sell 2 cash-secured AAPL $5.00 puts that expire on Jan 15, 2027, at a limit of $0.50 a share (paper)',
    option: {
      intent: 'cash_secured_put',
      contract: 'AAPL270115P00005000',
      expiresOn: '2027-01-15',
      strike: 5,
      kind: 'put',
      meaning: {
        premium: 100,
        says: [
          'If AAPL is below $5.00 on Jan 15, 2027, you buy 200 shares at $5.00 each, $1,000.00 in all, whatever the price is then.',
          'The most that can be lost is $900.00, if AAPL goes to nothing.',
        ],
      },
    },
  };
  const sold = {
    open: [
      {
        contract: 'AAPL270115P00005000',
        symbol: 'AAPL',
        kind: 'put',
        strike: 5,
        expiresOn: '2027-01-15',
        contracts: 2,
        takenIn: 110,
        closable: 2,
        description: '2 AAPL $5.00 puts',
      },
      {
        contract: 'MSFT270115C00400000',
        symbol: 'MSFT',
        kind: 'call',
        strike: 400,
        expiresOn: '2027-01-15',
        contracts: 1,
        takenIn: null,
        closable: 0,
        description: '1 MSFT $400.00 call',
      },
    ],
    outcomes: [
      {
        id: 1,
        noticedAt: '2026-12-29T15:00:00Z',
        note: 'The paper account no longer has 1 AAPL $4.00 put sold here.',
      },
    ],
    failure: null,
  };

  it('says what an option means before it is confirmed, and restates every part of it', () => {
    answerAll({
      '/api/v1/orders/status': { body: { ...on, remainingToday: 1000 } },
      '/api/v1/orders': { body: [put, draft] },
    });
    fixture.detectChanges();
    expect(text()).toContain('counts against the cap at its strike times its shares');
    expect(text()).not.toContain('The most that can be lost');

    element().querySelector<HTMLButtonElement>('button[aria-label^="Confirm sell"]')!.click();
    fixture.detectChanges();
    const panel = element().querySelector('[aria-label="Confirm order"]')!;
    expect([...panel.querySelectorAll('.means li')].map((li) => li.textContent?.trim())).toEqual(
      put.option.meaning.says,
    );
    const words = panel.textContent!.replace(/\s+/g, ' ');
    expect(words).toContain(`It counts as ${money(1000)} against the day's cap: the strike times`);
    expect(words).not.toContain('confirming it would cancel it');
    expect(
      panel.querySelector('.means')!.compareDocumentPosition(panel.querySelector('form')!) &
        Node.DOCUMENT_POSITION_FOLLOWING,
    ).toBeTruthy();

    component['echo'].setValue('AAPL');
    fixture.detectChanges();
    submit('Confirm sell');
    const request = backend.expectOne('/api/v1/orders/12/confirm');
    expect(request.request.body).toEqual({
      symbol: 'AAPL',
      side: 'sell',
      quantity: '2',
      limitPrice: '0.5',
      option: { intent: 'cash_secured_put', expiresOn: '2027-01-15', strike: '5', kind: 'put' },
      actor: 'person',
    });
    const no = 'Trading is off (TRADING_ENABLED=false).';
    request.flush({ detail: no }, { status: 422, statusText: 'No' });
    answerAll({ '/api/v1/orders': { body: [put] } });
    fixture.detectChanges();
    expect(text()).toContain(no);
  });

  it('warns before confirming what the day’s cap would cancel', () => {
    answerAll({ '/api/v1/orders/status': { body: on }, '/api/v1/orders': { body: [put] } });
    fixture.detectChanges();
    button('Confirm')!.click();
    fixture.detectChanges();
    expect(text()).toContain(
      `more than the ${money(240)} left today, so confirming it would cancel`,
    );
  });

  it('a share order says nothing about options when it is confirmed', () => {
    answerAll({ '/api/v1/orders/status': { body: on }, '/api/v1/orders': { body: [draft] } });
    fixture.detectChanges();
    button('Confirm')!.click();
    fixture.detectChanges();
    expect(element().querySelector('.means')).toBeNull();
    expect(text()).not.toContain('It counts as');
    expect(text()).not.toContain('Options sold on paper');
  });

  it('shows the option’s fields only when an option is what is written down', () => {
    answerAll();
    fixture.detectChanges();
    expect(element().querySelector('form.propose')).not.toBeNull();
    expect(element().querySelector('app-option-order')).toBeNull();
    expect(text()).not.toContain('are never counted');

    component['what'].setValue('option');
    fixture.changeDetectorRef.markForCheck();
    fixture.detectChanges();
    expect(element().querySelector('form.propose')).toBeNull();
    expect(element().querySelector('app-option-order')).not.toBeNull();
    expect(text()).toContain('shares in your positions files are at another broker');

    component['what'].setValue('shares');
    fixture.changeDetectorRef.markForCheck();
    fixture.detectChanges();
    expect(element().querySelector('app-option-order')).toBeNull();
  });

  it('lists what was sold, and buys back only by a draft that was asked about first', () => {
    const answers = {
      '/api/v1/orders/status': { body: on },
      '/api/v1/orders/options/open': { body: sold },
    };
    answerAll(answers);
    fixture.detectChanges();
    expect(text()).toContain('Options sold on paper');
    expect(text()).toContain('2 AAPL $5.00 puts');
    expect(text()).toContain(money(110));
    expect(text()).toContain('The paper account no longer has 1 AAPL $4.00 put sold here.');
    // One this app did not sell has no menu.
    expect(text()).toContain('sold elsewhere');
    expect(element().querySelectorAll('button[aria-label^="Options for"]')).toHaveLength(1);

    const begin = () => {
      element().querySelector<HTMLButtonElement>('button[aria-label^="Options for"]')!.click();
      fixture.detectChanges();
      [...document.querySelectorAll<HTMLButtonElement>('.mat-mdc-menu-panel button')]
        .find((b) => labelOf(b).startsWith('Buy to close'))!
        .click();
      backend
        .expectOne((r) => r.url === '/api/v1/orders/options/estimate')
        .flush({ bid: 0.2, ask: 0.3, asOf: '2026-12-30T15:00:00Z', failure: null });
      fixture.detectChanges();
    };
    begin();
    const panel = () => element().querySelector('[aria-label="Buy to close"]')!;
    expect(panel().textContent).toContain('Estimated: bid $0.20, ask $0.30');
    const limit = panel().querySelector<HTMLInputElement>('input[formcontrolname="limitPrice"]')!;
    limit.value = '0.25';
    limit.dispatchEvent(new Event('input'));
    fixture.detectChanges();

    submit('Write a draft');
    expect(question()).toContain('2 of the 2 AAPL $5.00 puts that expire on Jan 15, 2027');
    expect(question()).toContain('Nothing is sent.');
    answerAsked('keep');
    backend.expectNone('/api/v1/orders/options');

    submit('Write a draft');
    answerAsked('yes');
    const request = backend.expectOne('/api/v1/orders/options');
    expect(request.request.body).toEqual({
      symbol: 'AAPL',
      intent: 'buy_to_close',
      kind: 'put',
      expiresOn: '2027-01-15',
      strike: '5',
      contracts: '2',
      limitPrice: '0.25',
      proposedBy: 'person',
      rationale: null,
    });
    request.flush({ detail: 'There is 1 left to buy back.' }, { status: 422, statusText: 'No' });
    fixture.detectChanges();
    expect(panel().querySelector('.refused')?.textContent).toContain(
      'There is 1 left to buy back.',
    );

    submit('Write a draft');
    answerAsked('yes');
    fixture.detectChanges();
    expect(panel().querySelector('.refused')).toBeNull();
    backend.expectOne('/api/v1/orders/options').flush(put);
    answerAll(answers);
    fixture.detectChanges();
    expect(element().querySelector('[aria-label="Buy to close"]')).toBeNull();
  });

  it('options that could not be asked about are not "none"', () => {
    answerAll({
      '/api/v1/orders/status': { body: on },
      '/api/v1/orders/options/open': {
        body: {
          open: [],
          outcomes: [],
          failure: 'The paper broker could not be asked: a timeout.',
        },
      },
    });
    fixture.detectChanges();
    expect(text()).toContain('Options sold on paper');
    expect(text()).toContain('could not be asked: a timeout.');

    component['reload']();
    answerAll({
      '/api/v1/orders/status': { body: on },
      '/api/v1/orders/options/open': { body: null, status: 500 },
    });
    fixture.detectChanges();
    expect(text()).toContain('Could not load the options sold.');
  });
});
