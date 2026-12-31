import { expect, test } from '@playwright/test';
import resetDatabase from './reset-database';
import { signIn } from './helpers';

/**
 * A made-up brokerage history and positions file, through the real parser, database and price
 * path (with made-up closes), to the graph. The figures by hand are in HoldingsHistoryTest; this is
 * for what only the services together can get wrong.
 */
test.describe('Investments before the first positions file', () => {
  test.beforeAll(() => resetDatabase());
  test.afterAll(() => resetDatabase());

  const HISTORY = `Run Date,Account,Account Number,Action,Symbol,Description,Type,Price,Quantity,Commission,Fees,Accrued Interest,Amount,Settlement Date
07/15/2026,Example brokerage,Z99990001,YOU SOLD MADE UP CORP (ZZTEST) (Cash),ZZTEST,MADE UP CORP,Cash,12,-20,,,,240,07/16/2026
06/10/2026,Example brokerage,Z99990001,DISTRIBUTION SPLIT CORP (ZZSPLIT) (Cash),ZZSPLIT,SPLIT CORP,Cash,,18,,,,210,
03/04/2026,Example brokerage,Z99990001,YOU BOUGHT SPLIT CORP (ZZSPLIT) (Cash),ZZSPLIT,SPLIT CORP,Cash,100,2,,,,-200,03/05/2026
03/03/2026,Example brokerage,Z99990001,YOU BOUGHT MADE UP CORP (ZZTEST) (Cash),ZZTEST,MADE UP CORP,Cash,10,50,,,,-500,03/04/2026
03/02/2026,Example brokerage,Z99990001,Electronic Funds Transfer Received (Cash),,No Description,Cash,,,,,,1000,
`;

  test('a history imported again brings its shares, and the graph goes back', async ({ page }) => {
    await signIn(page);
    const headers = async () => ({
      'X-XSRF-TOKEN':
        (await page.context().cookies()).find((c) => c.name === 'XSRF-TOKEN')?.value ?? '',
    });
    const send = async (path: string, options: object) => {
      const r = await page.request.post(`/api/v1${path}`, { ...options, headers: await headers() });
      expect(r.ok(), `${path}: ${await r.text()}`).toBe(true);
      return r.json();
    };
    const get = async (path: string) => (await page.request.get(`/api/v1${path}`)).json();
    const upload = (path: string, name: string, body: string) =>
      send(path, {
        multipart: { file: { name, mimeType: 'text/csv', buffer: Buffer.from(body) } },
      });
    const worked = () => get('/reports/net-worth/worked-history');

    const quotes = await send('/market/watchlist', { data: { symbol: 'ZZTEST' } })
      .then(() => send('/market/watchlist', { data: { symbol: 'ZZSPLIT' } }))
      .then(() => send('/market/quotes/refresh', { data: {} }))
      .then(() => get('/market/quotes'));
    // The made-up price of each, so the positions file agrees with its closes.
    const price = (s: string) => quotes.find((q: { symbol: string }) => q.symbol === s).price;
    const at = { test: price('ZZTEST'), split: price('ZZSPLIT') };
    const positions = `Account number,Account name,Symbol,Description,Quantity,Last price,Current value,Cost basis total,Type
Z99990001,Example brokerage,ZZTEST,MADE UP CORP,30,$${at.test},$${(30 * at.test).toFixed(2)},$300.00,Cash
Z99990001,Example brokerage,ZZSPLIT,SPLIT CORP,20,$${at.split},$${(20 * at.split).toFixed(2)},$200.00,Cash
Z99990001,Example brokerage,SPAXX**,MONEY MARKET,,,$540.00,,Cash

"Date downloaded Aug-14-2026 2:14 p.m ET"
`;

    const books = (await get('/entities')).find((e: { kind: string }) => e.kind === 'personal').id;
    const missing = (await upload('/imports', 'history.csv', HISTORY)).unlinkedAccounts[0];
    await send('/accounts', {
      data: {
        name: missing.name,
        accountType: 'brokerage',
        ledgerEntityId: books,
        mask: missing.mask,
        externalId: missing.key,
      },
    });
    const first = await upload('/imports', 'history.csv', HISTORY);
    expect(first.appliedCount).toBe(4); // the split is not money
    expect(first.warnings.join(' ')).toContain('Kept 5 movements of shares and cash');
    await upload('/imports/positions', 'positions.csv', positions);
    const again = await upload('/imports', 'history.csv', HISTORY);
    expect([again.appliedCount, again.duplicateCount]).toEqual([0, 4]);
    expect(again.warnings.join(' ')).not.toContain('Kept');

    expect((await worked()).fillingIn).toContain('0 of 2 symbols are in');
    await page.reload();
    const panel = page.locator('[data-line="investments"]');
    await expect(panel).toContainText('Closing prices are still being filled in');

    await send('/market/quotes/refresh', { data: {} });
    const history = await worked();
    expect(history.fillingIn).toBeNull();
    expect(history.investmentNotes).toEqual([]);
    expect(history.investments.startsOn).toBe('2026-03-02');
    expect(history.investments.points[0]).toEqual({ asOf: '2026-03-02', amount: 1000 });
    const today = history.investments.points.at(-1).amount;
    expect(today).toBe(history.netWorth.points.at(-1).amount);
    // Ten for one: with the shares or the price alone changed, June would be a tenth or ten times May.
    const on = (day: string) =>
      history.investments.points.find((p: { asOf: string }) => p.asOf === day).amount;
    expect(on('2026-06-30') / on('2026-05-31')).toBeGreaterThan(0.75);
    expect(on('2026-06-30') / on('2026-05-31')).toBeLessThan(1.33);

    await page.reload();
    await expect(panel).toContainText('Starts on Mar 2, 2026');
    await expect(panel.locator('polyline')).toHaveCount(1);
    await expect(panel).not.toContainText('still being filled in');
  });

  /** Rows that name their security in words or by a CUSIP, and a coin that trades at weekends. */
  const NAMES = `Run Date,Account,Account Number,Action,Symbol,Description,Type,Price,Quantity,Commission,Fees,Accrued Interest,Amount,Settlement Date
06/10/2026,Example exchange,Z99990002,EXCHANGED MADE UP CORP (99ZZ99108) (Cash),99ZZ99108,MADE UP CORP COM EXCHANGED FOR NEW,Cash,,-10,,,,,
06/10/2026,Example exchange,Z99990002,EXCHANGED NEW CORP (ZZTEST) (Cash),ZZTEST,NEW CORP,Cash,,10,,,,,
06/04/2026,Example exchange,Z99990002,YOU BOUGHT MADE UP COIN (ZZC/USD) (Cash),ZZC/USD,MADE UP COIN,Cash,15,2,,,,-30,06/04/2026
06/03/2026,Example exchange,Z99990002,YOU BOUGHT MADE UP CORP (ZZOLD) (Cash),ZZOLD,MADE UP CORP,Cash,8,10,,,,-80,06/04/2026
06/02/2026,Example exchange,Z99990002,Electronic Funds Transfer Received (Cash),,No Description,Cash,,,,,,1000,
06/01/2026,Example exchange,Z99990002,Contributions,,MU GROWTH FD,Cash,,5,,,,5,
`;
  // The made-up prices are 15.00 and 15.30, and swing by an eighth.
  const HELD = `Account number,Account name,Symbol,Description,Quantity,Last price,Current value,Cost basis total,Type
Z99990002,Example exchange,ZZTEST,NEW CORP,15,$15.00,$225.00,$80.00,Cash
Z99990002,Example exchange,ZZC/USD,MADE UP COIN,2,$15.30,$30.60,$30.00,Cash
Z99990002,Example exchange,SPAXX**,MONEY MARKET,,,$890.00,,Cash

"Date downloaded Aug-14-2026 2:14 p.m ET"
`;

  test('a name is matched only when the history bears it out, and the graph goes back past it', async ({
    page,
  }) => {
    await resetDatabase();
    await signIn(page);
    const call = async (method: 'post' | 'delete' | 'get', path: string, options: object = {}) => {
      const token = (await page.context().cookies()).find((c) => c.name === 'XSRF-TOKEN')?.value;
      const headers = { 'X-XSRF-TOKEN': token ?? '' };
      const r = await page.request[method](`/api/v1${path}`, { ...options, headers });
      return { status: r.status(), body: r.status() === 204 ? null : await r.json() };
    };
    const upload = (path: string, body: string) =>
      call('post', path, {
        multipart: { file: { name: 'f.csv', mimeType: 'text/csv', buffer: Buffer.from(body) } },
      });

    const books = (await call('get', '/entities')).body.find(
      (e: { kind: string }) => e.kind === 'personal',
    ).id;
    const missing = (await upload('/imports', NAMES)).body.unlinkedAccounts[0];
    const account = (
      await call('post', '/accounts', {
        data: {
          name: missing.name,
          accountType: 'brokerage',
          ledgerEntityId: books,
          mask: missing.mask,
          externalId: missing.key,
        },
      })
    ).body.id;
    expect((await upload('/imports', NAMES)).status).toBe(201);
    expect((await upload('/imports/positions', HELD)).status).toBe(201);
    const say = (data: object) =>
      call('post', '/security-names/matches', { data: { accountId: account, ...data } });

    const { unmatched } = (await call('get', '/security-names')).body;
    expect(unmatched.map((u: { cusip: string; name: string }) => u.cusip ?? u.name)).toEqual([
      '99ZZ99108',
      'MU GROWTH FD',
    ]);
    // Ten shares of ZZOLD were held and ten left, so there is no price to wait for.
    const exchange = await say({ cusip: '99ZZ99108', symbol: 'ZZOLD' });
    expect([exchange.status, exchange.body.status]).toEqual([201, 'confirmed']);
    // A dollar a share is not what ZZTEST cost, which only its closes can say.
    expect((await say({ name: 'MU GROWTH FD', symbol: 'ZZTEST' })).body.status).toBe('waiting');

    const refreshed = (await call('post', '/market/quotes/refresh', { data: {} })).body;
    expect(refreshed.warnings.join(' ')).toContain(
      '"MU GROWTH FD" in Example exchange is unmatched',
    );
    await call('post', '/market/quotes/refresh', { data: {} });

    // The coin has a price for now, at a moment, and the account is still worth what its file says.
    const coin = (await call('get', '/market/holdings')).body.find(
      (h: { symbol: string }) => h.symbol === 'ZZC/USD',
    );
    expect(coin.liveValue).toBeGreaterThan(0);
    expect([coin.quoteCloseDate, coin.noPriceNote]).toEqual([null, null]);

    const history = (await call('get', '/reports/net-worth/worked-history')).body;
    expect(history.fillingIn).toBeNull();
    expect(history.investments.startsOn).toBe('2026-06-01');
    expect((await say({ name: 'MU GROWTH FD', symbol: 'ZZTEST' })).status).toBe(422);

    await page.reload();
    const panel = page.locator('[data-line="investments"]');
    await expect(panel.locator('polyline')).toHaveCount(1);
    await expect(panel).toContainText(
      'the name "MU GROWTH FD" in its trade history is waiting to be matched to a symbol',
    );
    await expect(panel).toContainText(
      "A day's price of ZZC/USD is its last one before 1:00 AM New York time the next day.",
    );
    await expect(panel).not.toContainText('99ZZ99108');
  });

  /** A plan whose money is already in the ledger, and whose one fund no price source carries. */
  const PLAN = `Date,Type,Pay Date,Source,Fund,Ticker,Shares,Price,Amount
06/01/2026,Contribution,05/29/2026,Employee,Made Up Trust,PLANTRUST,20,10.00,200.00
07/01/2026,Contribution,06/30/2026,Employee,Made Up Trust,PLANTRUST,10,11.00,110.00
`;
  const PLAN_HELD = `Account number,Account name,Symbol,Description,Quantity,Last price,Current value,Cost basis total,Type
Z99990003,Example plan,PLANTRUST,MADE UP TRUST,30,$11.00,$330.00,$310.00,Cash

"Date downloaded Aug-14-2026 2:14 p.m ET"
`;

  test('a history of shares is imported beside the money, and takes the plan back', async ({
    page,
  }) => {
    await resetDatabase();
    await signIn(page);
    const call = async (method: 'post' | 'get', path: string, options: object = {}) => {
      const token = (await page.context().cookies()).find((c) => c.name === 'XSRF-TOKEN')?.value;
      const headers = { 'X-XSRF-TOKEN': token ?? '' };
      const r = await page.request[method](`/api/v1${path}`, { ...options, headers });
      expect(r.ok(), `${path}: ${await r.text()}`).toBe(true);
      return r.json();
    };
    const positions = () =>
      call('post', '/imports/positions', {
        multipart: {
          file: { name: 'held.csv', mimeType: 'text/csv', buffer: Buffer.from(PLAN_HELD) },
        },
      });

    const books = (await call('get', '/entities')).find(
      (e: { kind: string }) => e.kind === 'personal',
    ).id;
    const missing = (await positions()).unlinkedAccounts[0];
    const account = (
      await call('post', '/accounts', {
        data: {
          name: missing.name,
          accountType: 'brokerage',
          ledgerEntityId: books,
          mask: missing.mask,
          externalId: missing.key,
        },
      })
    ).id;
    await positions();
    const paid = (transactionDate: string, amount: number) =>
      call('post', '/transactions', {
        data: {
          accountId: account,
          transactionDate,
          amount,
          direction: 'credit',
          description: 'Contribution',
        },
      });
    await paid('2026-06-01', 200);
    await paid('2026-07-01', 100);

    await page.goto('/import');
    await page.getByRole('combobox', { name: 'Account' }).click();
    await page.getByRole('option', { name: /^Example plan/ }).click();
    await page.getByLabel('Statement file').setInputFiles({
      name: 'plan.csv',
      mimeType: 'text/csv',
      buffer: Buffer.from(PLAN),
    });
    await page.getByText('A PDF, or a brokerage history').click();
    await page.getByRole('checkbox', { name: 'Shares only' }).check();
    await page.getByRole('button', { name: 'Import', exact: true }).click();
    await expect(page.getByText('2 rows read for shares and prices.')).toBeVisible();
    // Said with the result, and again in the import's own record.
    await expect(
      page.getByText('Jul 2026: this file has $110.00 and the ledger has $100.00.'),
    ).toHaveCount(2);
    await expect(page.getByRole('checkbox', { name: 'Shares only' })).not.toBeChecked();

    await call('post', '/market/quotes/refresh', { data: {} });
    await call('post', '/market/quotes/refresh', { data: {} });
    const { investments } = await call('get', '/reports/net-worth/worked-history');
    const on = (day: string) =>
      investments.points.find((p: { asOf: string }) => p.asOf === day)?.amount;
    // Twenty shares at 10, held at 10 until the next row, then thirty at 11.
    expect(investments.startsOn).toBe('2026-06-01');
    expect([on('2026-06-01'), on('2026-06-30'), on('2026-07-31')]).toEqual([200, 200, 330]);

    await page.goto('/');
    await expect(page.locator('[data-line="investments"]')).toContainText(
      'PLANTRUST is priced only on days its own history traded: 2 days.',
    );
  });
});

/**
 * The investments as a whole, through the real parser and database. The figures by hand are in
 * PortfolioTest. The made-up price source's names say nothing about what a holding is, so a person does.
 */
test.describe('The investments as a whole', () => {
  test.beforeAll(() => resetDatabase());
  test.afterAll(() => resetDatabase());

  // 10,000.00 in all: NVDA is 2,000.00 of it, in two accounts.
  const POSITIONS = `Account number,Account name,Symbol,Description,Quantity,Last price,Current value,Cost basis total,Type
Z99990003,Example taxable,NVDA,NVIDIA CORP,10,$150.00,$1500.00,$900.00,Cash
Z99990003,Example taxable,VTI,VANGUARD TOTAL STOCK MARKET,20,$300.00,$6000.00,$6400.00,Cash
Z99990003,Example taxable,SPAXX**,MONEY MARKET,,,$1000.00,,Cash
Z99990004,Example plan,NVDA,NVIDIA CORP,3.333,$150.00,$500.00,$400.00,Cash
Z99990004,Example plan,BND,VANGUARD TOTAL BOND MARKET,14,$71.43,$1000.00,$1100.00,Cash

"Date downloaded Aug-14-2026 2:14 p.m ET"
`;

  test('three figures, the mix, what a person says one is, and what is below its cost', async ({
    page,
  }) => {
    await signIn(page);
    await page.goto('/investments');
    await expect(page.locator('.nothing')).toContainText('No positions file has been brought in');
    await expect(page.locator('.strip')).toHaveCount(0);

    const post = async (path: string, options: object) => {
      const token = (await page.context().cookies()).find((c) => c.name === 'XSRF-TOKEN')?.value;
      const headers = { 'X-XSRF-TOKEN': token ?? '' };
      const r = await page.request.post(`/api/v1${path}`, { ...options, headers });
      return { ok: r.ok(), body: await r.json() };
    };
    const upload = () =>
      post('/imports/positions', {
        multipart: {
          file: { name: 'positions.csv', mimeType: 'text/csv', buffer: Buffer.from(POSITIONS) },
        },
      });
    const books = (await (await page.request.get('/api/v1/entities')).json()).find(
      (e: { kind: string }) => e.kind === 'personal',
    ).id;
    for (const missing of (await upload()).body.unlinkedAccounts) {
      const made = await post('/accounts', {
        data: {
          name: missing.name,
          accountType: missing.name === 'Example plan' ? 'retirement' : 'brokerage',
          ledgerEntityId: books,
          mask: missing.mask,
          externalId: missing.key,
        },
      });
      expect(made.ok, JSON.stringify(made.body)).toBe(true);
    }
    expect((await upload()).ok).toBe(true);

    await page.reload();
    const strip = page.locator('.strip');
    await expect(strip.locator('.whole .figure')).toHaveText('$10,000.00');
    await expect(strip.locator('.whole')).toContainText('By the positions files of Aug 14, 2026.');
    await expect(strip.locator('.company')).toContainText('No holding is known to be a company.');
    await expect(strip.locator('.cash .figure')).toHaveText('$1,000.00');
    await expect(page.locator('.not-known')).toContainText(
      '3 holdings worth $9,000.00 are not known to be a company or a fund.',
    );

    await page.getByRole('button', { name: 'Say what NVDA is' }).click();
    await page.getByRole('menuitem', { name: 'It is a company' }).click();
    await expect(strip.locator('.company .figure')).toHaveText('NVDA 20.0%');
    await expect(page.locator('[data-holding="NVDA"]')).toContainText('you said');
    await expect(page.locator('.not-known')).toContainText('2 holdings worth $7,000.00');
    // The digest has it, with the same figures.
    const digest = await (await page.request.get('/api/v1/digest/preview')).text();
    expect(digest).toContain(
      "NVDA is 20.0% of the household's investments: $2,000.00 of $10,000.00, by the positions files of Aug 14, 2026.",
    );

    // BND is below its cost too, in an account where that is not a tax matter.
    const below = page.locator('.below');
    await below.locator('summary').click();
    await expect(below.locator('tbody tr')).toHaveCount(1);
    await expect(below).toContainText('-$400.00');
    await expect(below.locator('.caution')).toHaveCount(0);
    await page.locator('.where summary').click();
    await expect(page.locator('.where')).toContainText('$8,500.00');
    await expect(page.locator('.where')).toContainText('$1,500.00');

    // On a phone nothing is wider than the screen, and a holding opens its own page.
    await page.setViewportSize({ width: 390, height: 844 });
    const wider = await page.evaluate(() =>
      [document.documentElement, ...document.querySelectorAll('app-investments mat-card')]
        .filter((e) => e.scrollWidth > e.clientWidth)
        .map((e) => e.className),
    );
    expect(wider).toEqual([]);
    await page.locator('[data-holding="VTI"] a').click();
    await expect(page).toHaveURL(/\/markets\/VTI$/);
  });
});

/**
 * The same money in SPY, through the real parser, database, price path and dividends. The prices are made
 * up, so the figures are only held against each other. The figures by hand are in PerformanceTest.
 */
test.describe('The investments beside the index', () => {
  test.beforeAll(() => resetDatabase());
  test.afterAll(() => resetDatabase());

  const HISTORY = `Run Date,Account,Account Number,Action,Symbol,Description,Type,Price,Quantity,Commission,Fees,Accrued Interest,Amount,Settlement Date
07/15/2026,Example brokerage,Z99990005,Electronic Funds Transfer Paid (Cash),,No Description,Cash,,,,,,-200,
06/12/2026,Example brokerage,Z99990005,DIVIDEND RECEIVED MADE UP CORP (ZZTEST) (Cash),ZZTEST,MADE UP CORP,Cash,,,,,,5,
05/04/2026,Example brokerage,Z99990005,Electronic Funds Transfer Received (Cash),,No Description,Cash,,,,,,500,
03/03/2026,Example brokerage,Z99990005,YOU BOUGHT MADE UP CORP (ZZTEST) (Cash),ZZTEST,MADE UP CORP,Cash,10,50,,,,-500,03/04/2026
03/02/2026,Example brokerage,Z99990005,Electronic Funds Transfer Received (Cash),,No Description,Cash,,,,,,1000,
`;

  test('waits for the index in words, and then answers in dollars', async ({ page }) => {
    await signIn(page);
    const call = async (method: 'post' | 'get', path: string, options: object = {}) => {
      const token = (await page.context().cookies()).find((c) => c.name === 'XSRF-TOKEN')?.value;
      const headers = { 'X-XSRF-TOKEN': token ?? '' };
      const r = await page.request[method](`/api/v1${path}`, { ...options, headers });
      expect(r.ok(), `${path}: ${await r.text()}`).toBe(true);
      return r.json();
    };
    const upload = (path: string, body: string) =>
      call('post', path, {
        multipart: { file: { name: 'f.csv', mimeType: 'text/csv', buffer: Buffer.from(body) } },
      });

    await call('post', '/market/watchlist', { data: { symbol: 'ZZTEST' } });
    await call('post', '/market/quotes/refresh', { data: {} });
    const price = (await call('get', '/market/quotes')).find(
      (q: { symbol: string }) => q.symbol === 'ZZTEST',
    ).price;
    const books = (await call('get', '/entities')).find(
      (e: { kind: string }) => e.kind === 'personal',
    ).id;
    const missing = (await upload('/imports', HISTORY)).unlinkedAccounts[0];
    await call('post', '/accounts', {
      data: {
        name: missing.name,
        accountType: 'brokerage',
        ledgerEntityId: books,
        mask: missing.mask,
        externalId: missing.key,
      },
    });
    await upload('/imports', HISTORY);
    await upload(
      '/imports/positions',
      `Account number,Account name,Symbol,Description,Quantity,Last price,Current value,Cost basis total,Type
Z99990005,Example brokerage,ZZTEST,MADE UP CORP,50,$${price},$${(50 * price).toFixed(2)},$500.00,Cash
Z99990005,Example brokerage,SPAXX**,MONEY MARKET,,,$805.00,,Cash

"Date downloaded Aug-14-2026 2:14 p.m ET"
`,
    );

    // Opening the screen is what leaves the request. It asks nobody itself.
    await page.goto('/investments');
    const card = page.locator('app-performance-card');
    await expect(card.locator('.waiting')).toContainText("SPY's closing prices are not in yet");
    await expect(card.locator('.strip')).toHaveCount(0);

    await call('post', '/market/quotes/refresh', { data: {} });
    await page.reload();
    await expect(card.locator('.cautions')).toContainText('made up');
    await expect(card.locator('.waiting')).toHaveCount(0);
    const dollars = (n: number) =>
      n.toLocaleString('en-US', { style: 'currency', currency: 'USD' });
    await expect(card.locator('.answer')).toContainText(
      `This account is worth ${dollars(50 * price + 805)}. The same money put into the S&P 500 (SPY)`,
    );
    const since = (await call('get', '/portfolio/performance')).periods[0].household;
    // 1,000 and 500 put in, 200 taken out. The dividend and the purchase are neither.
    expect(since.putIn).toBe(1300);
    expect(since.index).toBeGreaterThan(0);
    await expect(card.locator('.strip')).toContainText(dollars(since.index));
    await expect(card.locator('app-lines-chart polyline')).toHaveCount(2);

    await card.locator('details.holdings > summary').click();
    await expect(card.locator('[data-beside="ZZTEST"]')).toContainText('Since Mar 3, 2026');
    await card.getByRole('radio', { name: '5 years' }).click();
    await expect(card.locator('.left-out')).toContainText(
      'Example brokerage is known only from Mar 2, 2026, so it is not in this.',
    );
    await card.getByRole('radio', { name: 'Since known' }).click();

    await page.setViewportSize({ width: 390, height: 844 });
    const wider = await page.evaluate(() =>
      [document.documentElement, ...document.querySelectorAll('app-investments mat-card')]
        .filter((e) => e.scrollWidth > e.clientWidth)
        .map((e) => e.className),
    );
    expect(wider).toEqual([]);
  });
});
