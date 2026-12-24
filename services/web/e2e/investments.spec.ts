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
});
