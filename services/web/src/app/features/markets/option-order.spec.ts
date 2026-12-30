import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { TradeOrder } from '../../core/models';
import { shortMoment } from '../../core/money';
import { OptionOrderComponent } from './option-order';

/** The contract comes from the broker's list, and every no is in the server's words, on the screen. */
describe('OptionOrderComponent', () => {
  let backend: HttpTestingController;
  let fixture: ReturnType<typeof TestBed.createComponent<OptionOrderComponent>>;
  let form: any;
  let drafted: TradeOrder[];

  const element = () => fixture.nativeElement as HTMLElement;
  const text = () => (element().textContent ?? '').replace(/\s+/g, ' ');
  const field = (name: string) => element().querySelector(`[formcontrolname="${name}"]`);
  const save = () => element().querySelector<HTMLButtonElement>('button[type="submit"]')!;
  const at = '2026-12-30T15:00:00Z';

  const type = (name: string, value: string) => {
    const box = field(name) as HTMLInputElement;
    box.value = value;
    box.dispatchEvent(new Event('input'));
    box.dispatchEvent(new Event('change'));
    fixture.detectChanges();
  };
  const answer = (path: string, body: unknown, status = 200) => {
    const request = backend.expectOne((r) => r.url === `/api/v1/orders/options/${path}`);
    request.flush(body as never, { status, statusText: 'Answered' });
    fixture.detectChanges();
    return Object.fromEntries(
      request.request.params.keys().map((k) => [k, request.request.params.get(k)]),
    );
  };
  const days = (over = {}) => ({
    symbol: 'AAPL',
    expirations: ['2027-01-15', '2027-02-19'],
    whole: true,
    failure: null,
    ...over,
  });
  const strikes = (over = {}) => ({
    symbol: 'AAPL',
    expiresOn: '2027-01-15',
    sharePrice: 345,
    sharePriceAt: at,
    strikes: [
      { strike: 345, openInterest: 6 },
      { strike: 350, openInterest: null },
    ],
    whole: true,
    failure: null,
    ...over,
  });
  const pick = (name: string, value: string) => {
    form.controls[name].setValue(value);
    fixture.detectChanges();
  };

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        provideZonelessChangeDetection(),
        provideHttpClient(),
        provideHttpClientTesting(),
      ],
    });
    fixture = TestBed.createComponent(OptionOrderComponent);
    form = (fixture.componentInstance as any).form;
    drafted = [];
    fixture.componentInstance.drafted.subscribe((order) => drafted.push(order));
    backend = TestBed.inject(HttpTestingController);
    fixture.detectChanges();
  });

  afterEach(() => backend.verify());

  function filled() {
    type('symbol', 'aapl');
    expect(answer('expirations', days())).toEqual({ symbol: 'AAPL', kind: 'call' });
    pick('expiresOn', '2027-01-15');
    answer('strikes', strikes());
    pick('strike', '350');
    answer('estimate', { bid: 3, ask: 3.2, asOf: at, failure: null });
  }

  it('asks for the expirations, then the strikes, then an estimate, and never for a contract’s name', () => {
    expect(text()).toContain('are never counted');
    expect(field('expiresOn')).toBeNull();
    expect(field('strike')).toBeNull();

    type('symbol', 'aapl');
    expect(answer('expirations', days())).toEqual({ symbol: 'AAPL', kind: 'call' });
    expect(field('expiresOn')).not.toBeNull();
    expect(field('strike')).toBeNull();

    pick('expiresOn', '2027-01-15');
    expect(answer('strikes', strikes())).toEqual({
      symbol: 'AAPL',
      kind: 'call',
      expiresOn: '2027-01-15',
    });
    expect(field('strike')).not.toBeNull();
    expect(text()).toContain(`AAPL was $345.00, ${shortMoment(at)}.`);
    expect(text()).not.toContain('Estimated');

    pick('strike', '350');
    expect(answer('estimate', { bid: 3, ask: 3.2, asOf: at, failure: null })).toEqual({
      symbol: 'AAPL',
      kind: 'call',
      expiresOn: '2027-01-15',
      strike: '350',
    });
    expect(text()).toContain('Estimated: bid $3.00, ask $3.20, for one share,');

    // A put is another list, and nothing picked for the call is kept.
    pick('intent', 'cash_secured_put');
    expect(answer('expirations', days())).toEqual({ symbol: 'AAPL', kind: 'put' });
    expect(form.controls.strike.value).toBe('');
    expect(field('strike')).toBeNull();
    expect(text()).not.toContain('Estimated');
  });

  it('saves a draft as strings, then empties itself and asks for nothing', () => {
    filled();
    expect(save().disabled).toBe(true);
    type('contracts', '2');
    type('limitPrice', '3.10');
    expect(save().disabled).toBe(false);
    save().click();

    const request = backend.expectOne('/api/v1/orders/options');
    expect(request.request.body).toEqual({
      symbol: 'AAPL',
      intent: 'covered_call',
      kind: 'call',
      expiresOn: '2027-01-15',
      strike: '350',
      contracts: '2',
      limitPrice: '3.10',
      proposedBy: 'person',
      rationale: null,
    });
    request.flush({ id: 12 });
    fixture.detectChanges();
    expect(drafted).toEqual([{ id: 12 }]);
    expect(form.controls.symbol.value).toBe('');
    expect(field('expiresOn')).toBeNull();
  });

  it('a contract is whole and a premium is in cents', () => {
    filled();
    type('contracts', '1.5');
    type('limitPrice', '3.10');
    expect(save().disabled).toBe(true);
    type('contracts', '1');
    expect(save().disabled).toBe(false);
    for (const wrong of ['0', '0.00', '3.105', '']) {
      type('limitPrice', wrong);
      expect(save().disabled, wrong).toBe(true);
    }
  });

  it('a refusal stays under the form in the server’s words until the next try', () => {
    filled();
    type('limitPrice', '3.10');
    expect(element().querySelector('.refused')).toBeNull();
    save().click();
    const no =
      '1 contract needs 100 shares of AAPL in the paper account, and it has 0 that are free.';
    backend
      .expectOne('/api/v1/orders/options')
      .flush({ detail: no }, { status: 422, statusText: 'No' });
    fixture.detectChanges();
    expect(element().querySelector('.refused')?.textContent).toContain(no);
    // Nothing that was picked is lost.
    expect(form.controls.strike.value).toBe('350');
    expect(drafted).toEqual([]);

    save().click();
    fixture.detectChanges();
    expect(element().querySelector('.refused')).toBeNull();
    backend.expectOne('/api/v1/orders/options').flush({ id: 12 });
  });

  it('could not ask, none listed and a failed request are three different sentences', () => {
    type('symbol', 'AAPL');
    answer('expirations', days({ expirations: [], failure: "TRADING_BROKER is 'none'." }));
    expect(text()).toContain("TRADING_BROKER is 'none'.");
    expect(text()).not.toContain('lists no calls');

    type('symbol', 'MSFT');
    answer('expirations', days({ symbol: 'MSFT', expirations: [] }));
    expect(text()).toContain('The broker lists no calls on MSFT.');
    expect(text()).not.toContain('TRADING_BROKER');

    type('symbol', 'AAPL');
    answer('expirations', null, 500);
    expect(text()).toContain('Could not load the expirations.');
    expect(text()).not.toContain('lists no calls');
  });

  it('says when no price or no estimate is known, and when a list was cut short', () => {
    type('symbol', 'AAPL');
    answer('expirations', days({ whole: false }));
    expect(text()).toContain('There are more contracts than were read');
    pick('expiresOn', '2027-01-15');
    answer('strikes', strikes({ sharePrice: null, sharePriceAt: null }));
    expect(text()).toContain(
      'No price is known here for AAPL, so the strikes begin with the lowest.',
    );
    pick('strike', '350');
    answer('estimate', { bid: null, ask: null, asOf: null, failure: 'It is off.' });
    expect(text()).toContain('No estimated bid and ask. It is off.');
  });
});
