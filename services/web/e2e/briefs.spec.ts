import { expect, test } from '@playwright/test';
import resetDatabase from './reset-database';
import { signIn } from './helpers';

/** A brief is kept in the app and read there, with no channel set up, as on this stack. */
test.describe('Briefs', () => {
  test.beforeAll(() => resetDatabase());
  test.afterAll(() => resetDatabase());

  test('kept here, counted until it is opened, and still there after', async ({ page }) => {
    await signIn(page);
    const send = async () => {
      const token = (await page.context().cookies()).find((c) => c.name === 'XSRF-TOKEN')?.value;
      const r = await page.request.post('/api/v1/digest/send', {
        data: {},
        headers: { 'X-XSRF-TOKEN': token ?? '' },
      });
      expect(r.ok(), await r.text()).toBe(true);
    };
    const strip = page.locator('.strip');
    const mark = page.locator('nav.nav .unread-count');

    await page.goto('/briefs');
    await expect(page.getByText('Nothing has been written yet.')).toBeVisible();
    await expect(strip).toContainText('None yet');
    await expect(strip).toContainText('Kept here only');
    await expect(mark).toHaveCount(0);

    await send();
    await send();
    await page.goto('/dashboard');
    await expect(mark).toHaveText('2');
    const line = page.locator('app-unread-line');
    await expect(line).toContainText('Brief sent by hand');
    await line.getByRole('link', { name: 'Read all 2 unread on the Briefs page' }).click();

    // Opening the page has read nothing.
    const entries = page.locator('.entry');
    await expect(entries).toHaveCount(2);
    await expect(strip.locator('.figure').first()).toHaveText('2');
    await expect(page.getByText('That is all 2.')).toBeVisible();

    const newest = entries.first();
    await expect(async () => {
      if (!(await newest.evaluate((d) => (d as HTMLDetailsElement).open))) {
        await newest.locator('summary').click();
      }
      await expect(newest.locator('.said')).toBeVisible({ timeout: 2000 });
    }).toPass();
    await expect(newest).toContainText('Kept here. No channel is set up.');
    await expect(newest.locator('.failed')).toHaveCount(0);
    await expect(newest.locator('.tag')).toHaveCount(0);
    await expect(mark).toHaveText('1');

    await page.reload();
    await expect(strip.locator('.figure').first()).toHaveText('1');
    await page.getByRole('button', { name: 'Mark all read' }).click();
    await expect(page.locator('.entry .tag')).toHaveCount(0);
    await expect(mark).toHaveCount(0);
    await expect(page.getByRole('button', { name: 'Mark all read' })).toHaveCount(0);
    await expect(entries).toHaveCount(2);

    await page.goto('/dashboard');
    await expect(page.locator('.strip')).toBeVisible();
    await expect(page.locator('.unread-line')).toHaveCount(0);

    // On a phone the pages are in a menu, and its button has the mark.
    await send();
    await page.setViewportSize({ width: 390, height: 844 });
    await page.goto('/briefs');
    const menu = page.getByRole('button', { name: 'Pages menu, 1 unread in Briefs' });
    await expect(menu).toBeVisible();
    await expect(entries).toHaveCount(3);
    expect(
      await page.evaluate(
        () => document.documentElement.scrollWidth - document.documentElement.clientWidth,
      ),
    ).toBeLessThanOrEqual(0);
  });

  test('an alert written before its share had a name is followed by it, and a later one has it', async ({
    page,
  }) => {
    await resetDatabase();
    await signIn(page);
    const post = async (path: string, options: object = {}) => {
      const token = (await page.context().cookies()).find((c) => c.name === 'XSRF-TOKEN')?.value;
      const headers = { 'X-XSRF-TOKEN': token ?? '' };
      const r = await page.request.post(`/api/v1${path}`, { ...options, headers });
      expect(r.ok(), `${path}: ${await r.text()}`).toBe(true);
      return r.json();
    };
    const above = (threshold: string) =>
      post('/market/alerts', { data: { symbol: 'MSFT', rule: 'above', threshold } });
    await above('1');
    await post('/market/quotes/refresh');

    const entries = page.locator('.entry');
    await page.goto('/briefs');
    await expect(entries).toHaveCount(1);
    await expect(entries.locator('.first')).toContainText('MSFT is above 1:');
    await expect(page.locator('.names')).toHaveCount(0);

    // The stand-in source's names are made up and never used, so the file is the first to have one.
    const long = 'EXAMPLE SOFTWARE AND SERVICES OF EVERY KIND FOR HOMES AND OFFICES AND SCHOOLS';
    const upload = () =>
      post('/imports/positions', {
        multipart: {
          file: {
            name: 'positions.csv',
            mimeType: 'text/csv',
            buffer: Buffer.from(
              `Account number,Account name,Symbol,Description,Quantity,Last price,Current value,Cost basis total,Type
Z99990003,Example taxable,MSFT,${long} CORP,10,$150.00,$1500.00,$900.00,Cash

"Date downloaded Aug-14-2026 2:14 p.m ET"
`,
            ),
          },
        },
      });
    const books = (await (await page.request.get('/api/v1/entities')).json()).find(
      (e: { kind: string }) => e.kind === 'personal',
    ).id;
    for (const missing of (await upload()).unlinkedAccounts) {
      await post('/accounts', {
        data: {
          name: missing.name,
          accountType: 'brokerage',
          ledgerEntityId: books,
          mask: missing.mask,
          externalId: missing.key,
        },
      });
    }
    await upload();
    await above('2');
    await post('/market/quotes/refresh');

    await page.setViewportSize({ width: 390, height: 844 });
    await page.goto('/briefs');
    await expect(entries).toHaveCount(2);
    await expect(entries.first().locator('.first')).toContainText(`MSFT (${long}) is above 2:`);
    await expect(entries.first().locator('.names')).toHaveCount(0);
    await entries.last().locator('summary').click();
    await expect(entries.last().locator('.said')).toContainText('MSFT is above 1:');
    const names = entries.last().locator('.names');
    await expect(names).toBeVisible();
    await expect(names).toHaveText(`MSFT is ${long}`);
    expect((await names.boundingBox())!.height).toBeGreaterThan(30);
    expect(
      await page.evaluate(
        () => document.documentElement.scrollWidth - document.documentElement.clientWidth,
      ),
    ).toBeLessThanOrEqual(0);
  });
});
