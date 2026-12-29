import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { provideRouter } from '@angular/router';
import { AccountsComponent } from './accounts';

describe('AccountsComponent', () => {
  let backend: HttpTestingController;
  let component: Record<string, any>;
  let fixture: ReturnType<typeof TestBed.createComponent<AccountsComponent>>;

  /** Opens a row's one menu and presses what it is asked for. */
  const fromMenu = (account: string, item: string) => {
    (fixture.nativeElement as HTMLElement)
      .querySelector<HTMLButtonElement>(`button[aria-label="More for ${account}"]`)!
      .click();
    fixture.detectChanges();
    [...document.querySelectorAll<HTMLElement>('[mat-menu-item]')]
      .filter((i) => i.textContent?.includes(item))
      .at(-1)!
      .click();
    fixture.detectChanges();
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
    fixture = TestBed.createComponent(AccountsComponent);
    component = fixture.componentInstance as unknown as Record<string, any>;
    backend = TestBed.inject(HttpTestingController);
  });

  it('a net worth that could not be loaded is a sentence, not a dash beside one', () => {
    backend.expectOne('/api/v1/entities').flush([]);
    backend.expectOne('/api/v1/accounts').flush([]);
    backend
      .expectOne('/api/v1/reports/net-worth')
      .flush(null, { status: 500, statusText: 'Error' });
    backend.expectOne('/api/v1/holdings').flush([]);
    fixture.detectChanges();

    const text = (fixture.nativeElement as HTMLElement).textContent ?? '';
    expect(text).toContain('Could not load net worth');
    expect(
      (fixture.nativeElement as HTMLElement).querySelector('.worth .figure')?.textContent,
    ).toBe('—');
    // Red is not enough: it has to be announced too.
    expect(
      (fixture.nativeElement as HTMLElement).querySelector('[role="alert"]')?.textContent,
    ).toContain('Could not load net worth. Reload the page to try again.');
  });

  afterEach(() => backend.verify());

  it('takes net worth from the API rather than summing balances with floats', () => {
    // Three balances that do not sum cleanly in binary. The API's NUMERIC figure is authoritative;
    // reduce(+) in the browser produced a second net worth that could disagree with the dashboard.
    backend.expectOne('/api/v1/entities').flush([]);
    backend.expectOne('/api/v1/accounts').flush([
      {
        id: 1,
        name: 'A',
        accountType: 'checking',
        ledgerEntityId: 1,
        currency: 'USD',
        active: true,
        balance: 0.1,
        transactionCount: 1,
        lastActivity: null,
        mask: null,
        balanceSource: 'transactions',
        balanceAsOf: null,
        costBasis: null,
        owner: null,
        securedByAccountId: null,
        openedOn: null,
        formerMasks: [],
      },
      {
        id: 2,
        name: 'B',
        accountType: 'checking',
        ledgerEntityId: 1,
        currency: 'USD',
        active: true,
        balance: 0.2,
        transactionCount: 1,
        lastActivity: null,
        mask: null,
        balanceSource: 'transactions',
        balanceAsOf: null,
        costBasis: null,
        owner: null,
        securedByAccountId: null,
        openedOn: null,
        formerMasks: [],
      },
    ]);
    backend.expectOne('/api/v1/reports/net-worth').flush([{ ledgerEntityId: null, netWorth: 0.3 }]);
    backend.expectOne('/api/v1/holdings').flush([]);

    expect(component['combined']()).toBe(0.3);
    expect(component['total']).toBeUndefined();
  });

  it('groups holdings under the account that holds them', () => {
    backend.expectOne('/api/v1/entities').flush([]);
    backend.expectOne('/api/v1/accounts').flush([
      {
        id: 7,
        name: 'Brokerage',
        accountType: 'brokerage',
        ledgerEntityId: 1,
        currency: 'USD',
        active: true,
        balance: 3100,
        transactionCount: 0,
        lastActivity: null,
        mask: null,
        balanceSource: 'holdings',
        balanceAsOf: '2026-08-27',
        costBasis: null,
        owner: null,
        securedByAccountId: null,
        openedOn: null,
        formerMasks: [],
      },
    ]);
    backend.expectOne('/api/v1/reports/net-worth').flush([]);
    backend.expectOne('/api/v1/holdings').flush([
      {
        id: 1,
        accountId: 7,
        symbol: 'AAPL',
        name: 'APPLE',
        cash: false,
        securityType: 'unknown',
        asOf: '2026-08-27',
        quantity: 10,
        lastPrice: 220,
        marketValue: 2200,
        costBasis: 1800,
        owner: null,
        totalGainLoss: 400,
      },
      {
        id: 2,
        accountId: 7,
        symbol: 'SPAXX',
        name: null,
        cash: true,
        securityType: 'money_market',
        asOf: '2026-08-27',
        quantity: null,
        lastPrice: null,
        marketValue: 900,
        costBasis: null,
        owner: null,
        totalGainLoss: null,
      },
    ]);

    const groups = component['holdingsByAccount']();
    expect(groups).toHaveLength(1);
    expect(groups[0].account.name).toBe('Brokerage');
    expect(groups[0].asOf).toBe('2026-08-27');
    expect(groups[0].rows.map((r: { symbol: string }) => r.symbol)).toEqual(['AAPL', 'SPAXX']);
  });

  it('a card balance is typed as what is owed and sent negative; a missing start is said', () => {
    const card = {
      id: 7,
      name: 'Card',
      accountType: 'credit_card',
      ledgerEntityId: 1,
      currency: 'USD',
      active: true,
      balance: -20,
      transactionCount: 1,
      lastActivity: '2026-08-02',
      mask: null,
      balanceSource: 'transactions',
      balanceAsOf: null,
      costBasis: null,
      owner: 'Joint',
      securedByAccountId: null,
      openedOn: null,
      formerMasks: [],
    };
    const flush = () => {
      backend.expectOne('/api/v1/accounts').flush([card]);
      backend.expectOne('/api/v1/reports/net-worth').flush([]);
      backend.expectOne('/api/v1/holdings').flush([]);
    };
    backend.expectOne('/api/v1/entities').flush([]);
    flush();
    fixture.detectChanges();
    const element = fixture.nativeElement as HTMLElement;
    expect(element.textContent).toContain('no starting balance');
    expect(element.textContent).toContain('Joint');

    const component = fixture.componentInstance as unknown as Record<string, any>;
    // Unknown where it starts is a caution, and owing on a card is neither that nor a failure.
    expect(element.querySelector('.balances .caution')?.textContent).toBe('no starting balance');
    expect(element.querySelector('.balances .cell-figure')?.className).not.toMatch(/negative|warn/);
    fromMenu('Card', 'Edit it');
    expect(element.textContent).toContain('Amount owed');
    component['balanceForm'].setValue({ amount: '612.40', asOf: '2026-07-31' });
    component['saveBalance']();
    const request = backend.expectOne('/api/v1/accounts/7/balance');
    expect(request.request.body).toEqual({ balance: '-612.40', asOf: '2026-07-31' });
    request.flush(card);
    flush();
  });

  describe('what a debt is secured by', () => {
    const account = (id: number, name: string, accountType: string, more = {}) => ({
      id,
      name,
      accountType,
      ledgerEntityId: 1,
      currency: 'USD',
      active: true,
      balance: 1,
      transactionCount: 0,
      lastActivity: null,
      mask: null,
      balanceSource: 'checkpoint',
      balanceAsOf: '2026-08-31',
      costBasis: null,
      owner: null,
      securedByAccountId: null as number | null,
      openedOn: null as string | null,
      formerMasks: [],
      ...more,
    });
    const house = account(1, 'House', 'property');
    const mortgage = account(2, 'Mortgage', 'loan');
    const others = [
      account(3, 'Other loan', 'loan'),
      account(4, 'Shop building', 'property', { ledgerEntityId: 2 }),
      account(5, 'Sold car', 'property', { active: false }),
    ];
    const element = () => fixture.nativeElement as HTMLElement;
    const picker = () => element().querySelector<HTMLElement>('.secured-by');
    const button = (name: string) =>
      [...element().querySelectorAll('button')].find((b) => b.textContent?.trim() === name)!;
    const answer = (accounts: object[]) => {
      backend.expectOne('/api/v1/accounts').flush(accounts);
      backend.expectOne('/api/v1/reports/net-worth').flush([]);
      backend.expectOne('/api/v1/holdings').flush([]);
      fixture.detectChanges();
    };
    const edit = (name: string) => fromMenu(name, 'Edit it');
    const options = async () => {
      const select = picker()!.querySelector<HTMLElement>('mat-select')!;
      select.click();
      fixture.detectChanges();
      await fixture.whenStable();
      const list = document.querySelector(`[id="${select.getAttribute('aria-controls')}"]`)!;
      return [...list.querySelectorAll<HTMLElement>('mat-option')];
    };
    const start = (accounts: object[]) => {
      backend.expectOne('/api/v1/entities').flush([{ id: 1, name: 'Home', kind: 'personal' }]);
      answer(accounts);
    };

    it('is asked of a loan, offering only what is owned in the same books, and sent when chosen', async () => {
      start([house, mortgage, ...others]);
      edit('House');
      expect(picker()).toBeNull();

      edit('Mortgage');
      expect(picker()?.textContent).toContain('This loan is secured by');
      const offered = await options();
      expect(offered.map((o) => o.textContent?.trim())).toEqual(['Nothing, or not said', 'House']);
      offered[1].click();
      fixture.detectChanges();
      await fixture.whenStable();
      expect(picker()?.querySelector('.mat-mdc-select-value')?.textContent).toContain('House');

      button('Save changes').click();
      const request = backend.expectOne('/api/v1/accounts/2');
      expect(request.request.body.securedByAccountId).toBe(1);
      expect(request.request.body).not.toHaveProperty('unsecured');
      request.flush(mortgage);
      answer([house, mortgage]);
    });

    it('is taken off by choosing nothing, and says so to the server in as many words', async () => {
      start([house, { ...mortgage, securedByAccountId: 1 }]);
      edit('Mortgage');
      await fixture.whenStable();
      fixture.detectChanges();
      expect(picker()?.querySelector('.mat-mdc-select-value')?.textContent).toContain('House');
      (await options())[0].click();
      fixture.detectChanges();

      button('Save changes').click();
      const request = backend.expectOne('/api/v1/accounts/2');
      expect(request.request.body.unsecured).toBe(true);
      expect(request.request.body).not.toHaveProperty('securedByAccountId');
      request.flush(mortgage);
      answer([house, mortgage]);
    });

    it('takes the day it opened, takes it off again, and otherwise says nothing of it', () => {
      const field = () => element().querySelector<HTMLInputElement>('.opened-on input')!;
      const save = (day: string) => {
        field().value = day;
        field().dispatchEvent(new Event('input'));
        button('Save changes').click();
        return backend.expectOne('/api/v1/accounts/1');
      };
      start([house]);
      edit('House');
      expect(element().querySelector('.opened-on')?.textContent?.replace(/\s+/g, ' ')).toContain(
        'Before this day the account is counted as nothing, which is different from not known.',
      );
      const set = save('2023-05-01');
      expect(set.request.body.openedOn).toBe('2023-05-01');
      set.flush(house);
      answer([{ ...house, openedOn: '2023-05-01' }]);

      edit('House');
      expect(field().value).toBe('2023-05-01');
      button('Save changes').click();
      const same = backend.expectOne('/api/v1/accounts/1');
      expect(same.request.body).not.toHaveProperty('openedOn');
      expect(same.request.body).not.toHaveProperty('openedNotKnown');
      same.flush(house);
      answer([{ ...house, openedOn: '2023-05-01' }]);

      edit('House');
      const off = save('');
      expect(off.request.body.openedNotKnown).toBe(true);
      expect(off.request.body).not.toHaveProperty('openedOn');
      off.flush(house);
      answer([house]);
    });

    describe('a number it used to have', () => {
      const card = account(6, 'Travel card', 'credit_card', { mask: '1234' });
      const old = {
        mask: '5678',
        note: 'replaced as lost',
        saidBy: 'person',
        saidAt: '2026-12-28T15:00:00Z',
      };
      const section = () => element().querySelector('.earlier')!;
      const said = () => section().textContent!.replace(/\s+/g, ' ').trim();
      const type = (control: string, value: string) => {
        const input = section().querySelector<HTMLInputElement>(`[formcontrolname="${control}"]`)!;
        input.value = value;
        input.dispatchEvent(new Event('input'));
        input.dispatchEvent(new Event('blur'));
        fixture.detectChanges();
      };

      it('is asked for with what it is for, and sent with why', () => {
        start([card]);
        edit('Travel card');
        expect(said()).toContain('Earlier numbers this account had');
        expect(said()).toContain(
          'A card that was replaced keeps its history under its old number.',
        );
        expect(said()).not.toContain('Said by');
        expect(section().querySelector('.former-note')).toBeNull();

        type('formerMask', '56a');
        expect(said()).toContain('Only digits, up to four.');
        expect(button('Save changes').disabled).toBe(true);
        type('formerMask', '5678');
        expect(said()).not.toContain('Only digits');
        type('formerNote', ' replaced as lost ');
        button('Save changes').click();
        const request = backend.expectOne('/api/v1/accounts/6');
        expect(request.request.body.addFormerMask).toEqual({
          mask: '5678',
          note: 'replaced as lost',
        });
        expect(request.request.body.mask).toBe('1234');
        expect(request.request.body).not.toHaveProperty('formerMask');
        expect(request.request.body).not.toHaveProperty('removeFormerMasks');

        const detail =
          'Store card ends in 5678, so that cannot be an earlier number of Travel card.';
        request.flush({ detail }, { status: 422, statusText: 'Unprocessable' });
        fixture.detectChanges();
        expect(element().querySelector('.edit-card [role="alert"]')?.textContent).toContain(detail);
      });

      it('is listed with who said it, and comes off only when the form is saved', () => {
        start([{ ...card, formerMasks: [old] }]);
        edit('Travel card');
        expect(said()).toContain('••••5678 replaced as lost');
        expect(said()).toContain('Said by you on');
        expect(said()).not.toContain('will be taken off');

        const remove = () =>
          section()
            .querySelector<HTMLButtonElement>('button[aria-label="Remove earlier number 5678"]')!
            .click();
        remove();
        fixture.detectChanges();
        expect(said()).toContain('5678 will be taken off when you save.');
        expect(said()).not.toContain('••••5678');
        // Left without saving, nothing has changed.
        button('Cancel').click();
        fixture.detectChanges();
        edit('Travel card');
        expect(said()).toContain('••••5678');

        remove();
        button('Save changes').click();
        const request = backend.expectOne('/api/v1/accounts/6');
        expect(request.request.body.removeFormerMasks).toEqual(['5678']);
        expect(request.request.body).not.toHaveProperty('addFormerMask');
        request.flush(card);
        answer([card]);
      });

      it('that a new account is given is refused in words', () => {
        start([card]);
        const detail = '5678 is an earlier number of Travel card, so New card cannot end in it.';
        const component = fixture.componentInstance as unknown as Record<string, any>;
        component['form'].patchValue({ name: 'New card', mask: '5678' });
        component['submit']();
        backend
          .expectOne('/api/v1/accounts')
          .flush({ detail }, { status: 422, statusText: 'Unprocessable' });
        fixture.detectChanges();
        expect(document.body.textContent).toContain(detail);
      });
    });

    it('left as it was sends nothing about it, and a refusal is read out', () => {
      start([house, { ...mortgage, securedByAccountId: 1 }]);
      edit('House');
      button('Save changes').click();
      const request = backend.expectOne('/api/v1/accounts/1');
      expect(request.request.body).not.toHaveProperty('unsecured');
      expect(request.request.body).not.toHaveProperty('securedByAccountId');
      const detail = 'Mortgage is secured by House, so House cannot be a debt itself.';
      request.flush({ detail }, { status: 422, statusText: 'Unprocessable' });
      fixture.detectChanges();
      expect(element().querySelector('.edit-card [role="alert"]')?.textContent).toContain(detail);
    });
  });

  describe('the list by kind', () => {
    const account = (
      id: number,
      name: string,
      accountType: string,
      balance: number,
      more = {},
    ) => ({
      id,
      name,
      accountType,
      ledgerEntityId: 1,
      currency: 'USD',
      active: true,
      balance,
      transactionCount: 1,
      lastActivity: null,
      mask: null,
      balanceSource: 'checkpoint',
      balanceAsOf: '2026-08-31',
      costBasis: null,
      owner: null,
      securedByAccountId: null,
      openedOn: null,
      formerMasks: [],
      ...more,
    });
    const books = [
      { id: 1, name: 'Home', kind: 'personal', active: true },
      { id: 3, name: 'Robin', kind: 'held', active: true },
    ];
    const accounts = [
      account(1, 'Travel card', 'credit_card', -250.25),
      account(2, 'Everyday', 'checking', 1000.1),
      account(3, 'Rainy day', 'savings', 500.2),
      account(4, 'Mortgage', 'loan', -100000),
      account(5, 'House', 'property', 300000),
      account(6, 'Robin savings', 'savings', 75, { ledgerEntityId: 3 }),
    ];
    const root = () => fixture.nativeElement as HTMLElement;
    const words = (of: Element | null) => (of?.textContent ?? '').replace(/\s+/g, ' ').trim();
    const start = (entities: object[] | null) => {
      const request = backend.expectOne('/api/v1/entities');
      if (entities) request.flush(entities);
      else request.flush(null, { status: 500, statusText: 'Error' });
      backend.expectOne('/api/v1/accounts').flush(accounts);
      // 1000.10 + 500.20 + 300000 - 250.25 - 100000, and Robin's 75 apart.
      backend
        .expectOne('/api/v1/reports/net-worth')
        .flush([{ ledgerEntityId: null, netWorth: 201250.05, heldForOthers: 75 }]);
      backend.expectOne('/api/v1/holdings').flush([]);
      fixture.detectChanges();
    };
    const heads = () => [...root().querySelectorAll('.group-head')].map(words);

    it('totals each kind, and what is held for someone else is a group of its own', () => {
      start(books);
      expect(heads()).toEqual([
        'Checking, savings and cash$1,500.30',
        'Property$300,000.00',
        'Credit cards-$250.25',
        'Loans and mortgages-$100,000.00',
        'Robin, held for someone else$75.00',
      ]);
      expect(words(root().querySelector('.group.held'))).toContain('In none of the figures above.');
      expect(words(root().querySelector('.worth'))).toBe(
        'Net worth$201,250.05$75.00 held for someone else is kept apart from it.',
      );
      // Owned less owed is the net worth above: 301,500.30 - 100,250.25.
      expect(words(root().querySelector('.strip .owned'))).toBe('Owned$301,500.30');
      expect(words(root().querySelector('.strip .owed'))).toBe('Owed$100,250.25');
    });

    it('gives no total while it is not known whose the accounts are', () => {
      start(null);
      expect(heads()).toEqual([
        'Checking, savings and cash',
        'Property',
        'Credit cards',
        'Loans and mortgages',
      ]);
      expect(words(root().querySelector('.balances [role="alert"]'))).toContain(
        'what is held for someone else cannot be told apart and there are no totals.',
      );
      expect(words(root().querySelector('.strip .owned'))).toBe('Owned—');
      expect(words(root().querySelector('.strip .owed'))).toBe('Owed—');
      // The balances themselves are known, and stay.
      expect(words(root().querySelector('.balances'))).toContain('$1,000.10');
    });
  });

  describe('sets of books', () => {
    const home = { id: 1, name: 'Home', kind: 'personal', active: true };
    const shop = { id: 2, name: 'The shop', kind: 'business', active: true };
    const children = { id: 3, name: 'Children', kind: 'held', active: true };
    const account = (id: number, ledgerEntityId: number) => ({
      id,
      name: `Account ${id}`,
      accountType: 'checking',
      mask: null,
      ledgerEntityId,
      active: true,
      balance: 1,
      balanceSource: 'checkpoint',
      transactionCount: 1,
      balanceAsOf: '2026-08-31',
      costBasis: null,
      owner: null,
      securedByAccountId: null,
      openedOn: null,
      formerMasks: [],
    });
    const element = () => fixture.nativeElement as HTMLElement;
    const card = () => element().querySelector('app-books-card') as HTMLElement;
    const text = () => (card().textContent ?? '').replace(/\s+/g, ' ');
    const labelled = <T extends HTMLElement>(label: string) =>
      card().querySelector<T>(`[aria-label="${label}"]`);
    const button = (name: string) =>
      [...card().querySelectorAll('button')].find((b) => b.textContent?.includes(name));
    const type = (input: HTMLInputElement, value: string) => {
      input.value = value;
      input.dispatchEvent(new Event('input'));
      fixture.detectChanges();
    };
    const rest = (accounts: object[] | null) => {
      const request = backend.expectOne('/api/v1/accounts');
      if (accounts) request.flush(accounts);
      else request.flush(null, { status: 500, statusText: 'Error' });
      backend.expectOne('/api/v1/reports/net-worth').flush([]);
      backend.expectOne('/api/v1/holdings').flush([]);
      fixture.detectChanges();
    };
    const books = (list: object[]) => {
      backend.expectOne('/api/v1/entities').flush(list);
      fixture.detectChanges();
    };
    /** Opens a picker and gives what it offers. A closed one can linger, so only its own panel. */
    const open = async (select: HTMLElement) => {
      select.click();
      fixture.detectChanges();
      await fixture.whenStable();
      const panel = [
        ...document.querySelectorAll(`[id="${select.getAttribute('aria-controls')}"]`),
      ].at(-1)!;
      return [...panel.querySelectorAll<HTMLElement>('mat-option')];
    };
    const words = (options: HTMLElement[]) => options.map((o) => o.textContent?.trim());
    /** What a picker of the form above offers. */
    const offered = async (control: string) => {
      const options = words(
        await open(element().querySelector(`mat-select[formcontrolname="${control}"]`)!),
      );
      [...document.querySelectorAll<HTMLElement>('.cdk-overlay-backdrop')].at(-1)!.click();
      fixture.detectChanges();
      await fixture.whenStable();
      return options;
    };

    it('says what kind each is and how many accounts are in it', () => {
      books([children, home, shop]);
      rest([account(1, 1), account(2, 1), account(3, 3)]);

      const rows = [...card().querySelectorAll('li')].map((li) =>
        [...li.querySelectorAll('.what > div')].map((d) => d.textContent?.trim()).join(': '),
      );
      expect(rows).toEqual([
        'Children: Held for someone else · 1 account',
        'Home: Personal · 2 accounts',
        'The shop: Business · no accounts',
      ]);
      expect(text()).toContain(
        'tracked here, and left out of your net worth, budget, tithing and every household total.',
      );
      expect(text()).not.toContain('No sets of books yet');
    });

    it('a list that could not be loaded is an error, and never an empty list', () => {
      backend.expectOne('/api/v1/entities').flush(null, { status: 500, statusText: 'Error' });
      rest([]);

      expect(card().querySelector('[role="alert"]')?.textContent).toContain(
        'Could not load the sets of books. Reload the page to try again.',
      );
      expect(text()).not.toContain('No sets of books yet');
      expect(card().querySelector('ul')).toBeNull();
    });

    it('does not count accounts it could not load', () => {
      books([home]);
      rest(null);
      expect(text()).toContain('Personal');
      expect(text()).not.toContain('no accounts');
      expect(text()).not.toContain('Could not load the sets of books');
    });

    it('adds one, and every picker offers it without losing the books already chosen', async () => {
      books([home, shop]);
      rest([account(1, 1)]);
      component['form'].patchValue({ ledgerEntityId: 2 });
      expect(await offered('ledgerEntityId')).toEqual(['Home', 'The shop']);
      expect(button('Add books')?.disabled).toBe(true);

      type(card().querySelector('input[formcontrolname="name"]')!, ' Children ');
      const kinds = await open(card().querySelector('mat-select')!);
      expect(words(kinds)).toEqual(['Personal', 'Business', 'Held for someone else']);
      kinds[2].click();
      fixture.detectChanges();
      await fixture.whenStable();
      button('Add books')?.click();

      const request = backend.expectOne('/api/v1/entities');
      expect(request.request.method).toBe('POST');
      expect(request.request.body).toEqual({ name: 'Children', kind: 'held' });
      request.flush(children);
      books([children, home, shop]);

      expect(text()).toContain('Children');
      expect(card().querySelector('[role="alert"]')).toBeNull();
      // Emptied for the next one, and not in red for being empty.
      expect(card().querySelector<HTMLInputElement>('input')?.value).toBe('');
      expect(card().querySelector('.mat-form-field-invalid')).toBeNull();
      expect(component['form'].value.ledgerEntityId).toBe(2);
      expect(await offered('ledgerEntityId')).toEqual([
        'Children · Held for someone else',
        'Home',
        'The shop',
      ]);
    });

    it('an account added leaves its form emptied, and not in red for being empty', () => {
      books([home, shop]);
      rest([account(1, 1)]);
      const name = element().querySelector<HTMLInputElement>(
        'input[formcontrolname="name"][placeholder="Everyday card"]',
      )!;
      const addForm = name.closest('form')!;
      type(name, 'Rainy day');
      component['form'].patchValue({ ledgerEntityId: 2 });
      fixture.detectChanges();
      addForm.querySelector<HTMLButtonElement>('button[type="submit"]')!.click();

      const request = backend.expectOne('/api/v1/accounts');
      expect(request.request.method).toBe('POST');
      expect(request.request.body.name).toBe('Rainy day');
      request.flush(account(2, 2));
      rest([account(1, 1), account(2, 2)]);

      expect(name.value).toBe('');
      expect(addForm.querySelector('.mat-form-field-invalid')).toBeNull();
      // The books and the type stay as chosen, for adding the next one beside it.
      expect(component['form'].value.ledgerEntityId).toBe(2);
      expect(component['form'].value.accountType).toBe('checking');
    });

    it('reads out why one was not added, and keeps what was typed', () => {
      books([home]);
      rest([]);
      const input = card().querySelector<HTMLInputElement>('input[formcontrolname="name"]')!;
      type(input, 'Home');
      expect(card().querySelector('[role="alert"]')).toBeNull();
      button('Add books')?.click();
      const detail = 'There is already a set of books called "Home".';
      backend
        .expectOne('/api/v1/entities')
        .flush({ detail }, { status: 409, statusText: 'Conflict' });
      fixture.detectChanges();
      expect(card().querySelector('[role="alert"]')?.textContent).toContain(detail);
      expect(input.value).toBe('Home');
    });

    it('renames one, and the balances and the pickers say the new name', async () => {
      books([home, shop]);
      rest([account(1, 2)]);
      labelled('Edit books: The shop')?.click();
      fixture.detectChanges();
      const input = labelled<HTMLInputElement>('New name for The shop')!;
      expect(input.value).toBe('The shop');
      expect(text()).not.toContain('A set of books needs a name.');

      type(input, '  ');
      expect(text()).toContain('A set of books needs a name.');
      expect(button('Save')?.disabled).toBe(true);

      type(input, 'Home');
      expect(text()).not.toContain('A set of books needs a name.');
      button('Save')?.click();
      const detail = 'There is already a set of books called "Home".';
      backend
        .expectOne('/api/v1/entities/2')
        .flush({ detail }, { status: 409, statusText: 'Conflict' });
      fixture.detectChanges();
      expect(text()).toContain(detail);

      type(input, ' Corner shop ');
      button('Save')?.click();
      const request = backend.expectOne('/api/v1/entities/2');
      expect(request.request.method).toBe('PUT');
      expect(request.request.body).toEqual({ name: 'Corner shop' });
      request.flush({ ...shop, name: 'Corner shop' });
      books([{ ...shop, name: 'Corner shop' }, home]);

      expect(text()).toContain('Corner shop');
      expect(text()).not.toContain(detail);
      expect(element().textContent).not.toContain('The shop');
      expect(element().querySelector('.balances td.cell-wide')?.textContent).toContain(
        'Corner shop',
      );
      expect(labelled('New name for The shop')).toBeNull();
      expect(await offered('ledgerEntityId')).toEqual(['Corner shop', 'Home']);
    });
  });
});
