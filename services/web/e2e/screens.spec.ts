import { expect, Page, test } from '@playwright/test';
import resetDatabase from './reset-database';
import { signIn } from './helpers';

/**
 * How the screens open: a few figures, one main thing, and the rest folded. The figures are worked
 * out by hand from the few made-up rows entered here, and every screen is then read on a phone with
 * every fold open.
 */
test.describe('What each screen opens on', () => {
  test.beforeAll(() => resetDatabase());
  test.afterAll(() => resetDatabase());

  const now = new Date();
  /** A day of a month counted back from this one, as "2026-11-05". */
  const day = (monthsBack: number, d: number) => {
    const at = new Date(now.getFullYear(), now.getMonth() - monthsBack, d);
    return [at.getFullYear(), at.getMonth() + 1, at.getDate()]
      .map((n) => String(n).padStart(2, '0'))
      .join('-');
  };
  const send = (page: Page) => async (method: 'get' | 'post' | 'put', path: string, data?: any) => {
    const token = (await page.context().cookies()).find((c) => c.name === 'XSRF-TOKEN')?.value;
    const r = await page.request[method](`/api/v1${path}`, {
      headers: { 'X-XSRF-TOKEN': token ?? '' },
      ...(data?.multipart ? data : { data }),
    });
    expect(r.ok(), `${path}: ${await r.text()}`).toBe(true);
    return r.json().catch(() => null);
  };

  /** What is wider than its own box at a phone's width, with everything unfolded. */
  const tooWide = async (page: Page) => {
    await page.setViewportSize({ width: 390, height: 844 });
    await page.evaluate(() =>
      document.querySelectorAll('details').forEach((d) => ((d as HTMLDetailsElement).open = true)),
    );
    const wider = await page.evaluate(() =>
      [document.documentElement, ...document.querySelectorAll('.table-scroll')]
        .filter((e) => e.scrollWidth > e.clientWidth + 1)
        .map((e) => e.className || e.tagName),
    );
    await page.setViewportSize({ width: 1280, height: 900 });
    return wider;
  };

  test('tithing, import, markets, strategies, benefits, an account and the year', async ({
    page,
  }) => {
    test.setTimeout(120_000);
    await signIn(page);
    const call = send(page);
    const home = (await call('get', '/entities')).find((e: any) => e.kind === 'personal').id;
    const account = async (name: string, accountType: string) =>
      (await call('post', '/accounts', { name, accountType, ledgerEntityId: home })).id as number;
    const checking = await account('Test checking', 'checking');
    const house = await account('Test house', 'property');
    const pay = (await call('post', '/categories', { name: 'Test pay', kind: 'income' })).id;
    const tithe = (await call('post', '/categories', { name: 'Test tithe', kind: 'expense' })).id;
    const row = (on: string, amount: string, direction: string, categoryId: number) =>
      call('post', '/transactions', {
        accountId: checking,
        transactionDate: on,
        amount,
        direction,
        categoryId,
        description: `Row of ${on}`,
      });
    // Two finished months: 1,000 and 2,000 came in, and 250 was tithed. A tenth is 300.
    await row(day(3, 5), '1000.00', 'credit', pay);
    await row(day(2, 5), '2000.00', 'credit', pay);
    await row(day(2, 9), '250.00', 'debit', tithe);
    await call('put', '/giving', {
      percent: '10',
      startsOn: day(3, 1),
      givingCategoryId: tithe,
      incomeCategoryIds: [pay],
      countWithdrawals: false,
      exceptions: [],
    });

    await test.step('Tithing: the tithe, what was tithed and the difference', async () => {
      await page.goto('/tithing');
      const tiles = page.locator('.strip > div');
      await expect(tiles).toHaveCount(3);
      await expect(tiles.nth(0)).toContainText('Tithe$300.00');
      await expect(tiles.nth(1)).toContainText('Tithed$250.00');
      await expect(tiles.nth(2)).toContainText('Short$50.00');
      expect(await tooWide(page)).toEqual([]);
    });

    await test.step('Import: a refusal stays, and the rest of a row is in its menu', async () => {
      await page.goto('/import');
      await page.getByRole('combobox', { name: 'Account' }).click();
      await page.getByRole('option', { name: 'Test checking', exact: true }).click();
      const choose = (name: string, text: string) =>
        page
          .getByLabel('Statement file')
          .setInputFiles({ name, mimeType: 'text/csv', buffer: Buffer.from(text) });
      await choose('hello.csv', 'hello\nworld\n');
      await page.getByRole('button', { name: 'Import', exact: true }).click();
      await expect(page.locator('.refused')).toContainText(
        'The columns of this CSV are not ones that can be read here',
      );

      await choose('test.csv', `Date,Description,Amount\n${day(0, 1)},ZQX HARBOR,-41.17\n`);
      await page.getByRole('button', { name: 'Import', exact: true }).click();
      await expect(page.locator('.outcome .strip')).toContainText('Added1');
      await expect(page.locator('.refused')).toHaveCount(0);
      await page.getByRole('button', { name: 'More for ZQX HARBOR' }).click();
      await expect(page.getByRole('menuitem')).not.toHaveCount(0);
      await page.keyboard.press('Escape');
      expect(await tooWide(page)).toEqual([]);

      await page.goto('/new-files');
      await expect(page.locator('.strip')).toContainText('Due for a new file');
      expect(await tooWide(page)).toEqual([]);
    });

    await test.step('Markets: a waiting draft opens Orders, and it is confirmed as before', async () => {
      await call('post', '/market/watchlist', { symbol: 'SPY' });
      await call('post', '/market/quotes/refresh', {});
      await page.goto('/markets');
      await expect(page.locator('.strip')).toContainText('Draft orders0');
      const orders = page.locator('app-orders-card details').first();
      await expect(orders).not.toHaveAttribute('open');
      await call('post', '/orders', { symbol: 'SPY', side: 'buy', quantity: '1' });
      await page.reload();
      await expect(page.locator('.strip')).toContainText('Draft orders1');
      await expect(orders).toHaveAttribute('open');
      await expect(orders.getByRole('button', { name: /^Confirm/ })).toBeVisible();
      await expect(page.locator('.watched')).toContainText('fake');
      expect(await tooWide(page)).toEqual([]);

      // An option to sell: the contract is picked, and what it means comes before the confirmation.
      const chosen = async (label: string, option: string | RegExp) => {
        await orders.getByLabel(label, { exact: true }).click();
        await page.getByRole('option', { name: option }).first().click();
      };
      await expect(orders.getByText(/are never counted/)).toHaveCount(0);
      await chosen('What', 'an option');
      await expect(orders.getByText(/are never counted/)).toBeVisible();
      await chosen('Sell', /cash-secured put/);
      await orders.getByLabel('Share', { exact: true }).fill('AAPL');
      await orders.getByLabel('Share', { exact: true }).press('Tab');
      await chosen('Expires', /20\d\d/);
      await chosen('Strike', '$190.00');
      await expect(orders.getByText(/No estimated bid and ask/)).toBeVisible();
      await orders.getByLabel('Limit, one share', { exact: true }).fill('1.50');
      expect(await tooWide(page)).toEqual([]);
      await orders.getByRole('button', { name: 'Save draft' }).click();
      await orders.getByRole('button', { name: /^Confirm sell 1 cash-secured AAPL/ }).click();
      const confirming = orders.getByRole('region', { name: 'Confirm order' });
      await expect(confirming).toContainText(
        'you buy 100 shares at $190.00 each, $19,000.00 in all',
      );
      await expect(confirming).toContainText('The most that can be lost is $18,850.00');
      await expect(confirming).toContainText('confirming it would cancel it');
      expect(await tooWide(page)).toEqual([]);
      const written = (await call('get', '/orders')).find((o: any) => o.option);
      await call('post', `/orders/${written.id}/cancel`, {});

      await page.goto('/markets/SPY');
      await expect(page.locator('.strip')).toContainText('Latest price');
      await expect(page.locator('.strip')).toContainText('fake');
      // No contact is set on this stack, so the SEC is never asked, and the card says what to set.
      const filings = page.locator('mat-card.filings');
      await expect(async () => {
        if (!(await filings.locator('details').evaluate((d) => (d as HTMLDetailsElement).open))) {
          await filings.locator('summary').click();
        }
        await expect(filings.getByText(/SEC_CONTACT_EMAIL/)).toBeVisible({ timeout: 2000 });
      }).toPass();
      // Nor does this stack have a source of options.
      const options = page.locator('mat-card.options');
      await expect(async () => {
        if (!(await options.locator('details').evaluate((d) => (d as HTMLDetailsElement).open))) {
          await options.locator('summary').click();
        }
        await expect(options.getByText(/The options watch is off/)).toBeVisible({ timeout: 2000 });
      }).toPass();
      await expect(page.locator('.unusual')).toHaveCount(0);
      expect(await tooWide(page)).toEqual([]);
    });

    await test.step('Strategies: the doubts come first and holding is beside the return', async () => {
      await call('post', '/backtests', {
        kind: 'sma_cross',
        symbol: 'T',
        timeframe: '1Day',
        start: '2025-01-02',
        end: '2025-12-30',
      });
      await page.goto('/strategies');
      await expect(page.locator('.page > .strip')).toContainText('Tests kept1');
      await expect(page.locator('.drawn .bar')).toHaveCount(2);
      // A heading says what it means to the keyboard, and the fold says the same to a phone.
      const meaning = 'On how many of its symbols the rule returned more';
      await page.getByRole('columnheader', { name: 'Rule returned' }).focus();
      await page.keyboard.press('Shift+Tab');
      await expect(page.locator('.mat-mdc-tooltip')).toContainText(meaning);
      // The tooltip can sit over the fold below it. Escape puts it away, as it does for a person.
      await page.keyboard.press('Escape');
      await expect(page.locator('.mat-mdc-tooltip')).toHaveCount(0);
      const words = page.locator('app-words').filter({ hasText: 'What the rules and the columns' });
      await words.locator('summary').click();
      await expect(words.getByText(meaning)).toBeVisible();
      await page.getByRole('button', { name: /^Show the results of Moving-average/ }).click();
      const result = page.locator('app-backtest-result');
      await expect(result.locator('.strip')).toContainText('Buy and hold, same bars');
      const said = (await result.innerText()).replace(/\s+/g, ' ');
      expect(said.indexOf('Read these before the numbers')).toBeGreaterThan(-1);
      expect(said.indexOf('Read these before the numbers')).toBeLessThan(
        said.indexOf('Buy and hold, same bars'),
      );
      await expect(result.locator('app-time-chart .line')).toBeVisible();
      expect(await tooWide(page)).toEqual([]);
    });

    await test.step('Benefits: what they cost, and next year is mentioned', async () => {
      const benefit = (kind: string, name: string, more: object) =>
        call('post', '/benefits', { kind, name, startsOn: '2025-01-01', figures: [], ...more });
      await benefit('medical', 'Test plan', { costAmount: '100.00', costPer: 'month' });
      await benefit('dental', 'Test dental', { costAmount: '60.00', costPer: 'year' });
      await benefit('vision', 'Test vision', {});
      await benefit('medical', 'Test next plan', { startsOn: `${now.getFullYear() + 1}-01-01` });
      await page.goto('/benefits');
      const strip = page.locator('.strip');
      await expect(strip).toContainText('$1,260.00');
      await expect(strip).toContainText('1 of them has no cost on record and is not in that.');
      await expect(strip).toContainText('In effect today3');
      await expect(strip).toContainText('Starting later1');
      // The keyboard goes to the button that changes nothing and, when it is pressed, back to the
      // menu it came from. Nothing is gone until the other one is.
      const more = page.getByRole('button', { name: 'More for Test dental' });
      await more.click();
      await page.getByRole('menuitem', { name: 'Remove it' }).click();
      const question = page.getByRole('alertdialog', { name: 'Remove Test dental?' });
      await expect(question).toContainText('$60.00 a year');
      await expect(question).toContainText('This cannot be undone.');
      await expect(question.getByRole('button', { name: 'Keep it' })).toBeFocused();
      expect(await tooWide(page)).toEqual([]);
      await page.keyboard.press('Enter');
      await expect(question).toHaveCount(0);
      await expect(more).toBeFocused();
      await expect(strip).toContainText('In effect today3');
      await more.click();
      await page.getByRole('menuitem', { name: 'Remove it' }).click();
      await question.getByRole('button', { name: 'Remove it' }).click();
      await expect(more).toHaveCount(0);
      await expect(strip).toContainText('In effect today2');
      expect(await tooWide(page)).toEqual([]);
    });

    await test.step('Security: folded, with what to know about said on the fold', async () => {
      await page.goto('/security');
      await expect(page.getByLabel('Device name')).toBeVisible();
      await expect(page.getByLabel('Current passphrase')).toBeHidden();
      await expect(page.locator('.system summary')).toContainText(/\d things? to know about/);
      expect(await tooWide(page)).toEqual([]);

      // Three times a day, each with its switch. No channel is set up on this stack, and it says so.
      const settings = page.locator('.notifications');
      // The cards above it are still arriving and move it, so a click can land on the fold above.
      const unfold = async () => {
        await expect(settings.locator('summary')).toContainText('No channel is set up');
        await expect(async () => {
          if (
            !(await settings.locator('details').evaluate((d) => (d as HTMLDetailsElement).open))
          ) {
            await settings.locator('summary').click();
          }
          await expect(settings.getByRole('switch', { name: 'Second brief' })).toBeVisible({
            timeout: 2000,
          });
        }).toPass();
      };
      await unfold();
      await expect(settings.locator('input[type="time"]')).toHaveCount(3);
      await settings.getByRole('switch', { name: 'Second brief' }).click();
      await settings.getByLabel('First brief at').fill('07:15');
      await settings.getByRole('button', { name: 'Save' }).click();
      await expect(page.getByText('Saved.')).toBeVisible();
      await call('post', '/digest/send', {});
      await page.reload();
      await unfold();
      await expect(settings.getByLabel('First brief at')).toHaveValue('07:15');
      await expect(settings.getByRole('switch', { name: 'Second brief' })).not.toBeChecked();
      // Read in one place, and this leads there.
      await expect(settings.getByRole('link', { name: 'Briefs page' })).toHaveAttribute(
        'href',
        '/briefs',
      );
      expect(await tooWide(page)).toEqual([]);
    });

    await test.step("An account's page: steps for a stated value, and no empty chart", async () => {
      const stated = (on: string, balance: string) =>
        call('post', `/accounts/${house}/balance`, { balance, asOf: on });
      await stated(day(6, 10), '200000.00');
      await stated(day(3, 10), '210000.00');
      await page.goto(`/accounts/${house}`);
      await expect(page.locator('.over-time')).toContainText('holds until the next one');
      const points = await page.locator('.over-time .line').getAttribute('points');
      const at = points!.split(' ').map((p) => p.split(',').map(Number));
      // Every stretch is level or upright.
      expect(at.every(([x, y], i) => !i || x === at[i - 1][0] || y === at[i - 1][1])).toBe(true);

      const still = await account('Test still', 'checking');
      await call('post', '/transactions', {
        accountId: still,
        transactionDate: day(9, 5),
        amount: '10.00',
        direction: 'credit',
        description: 'Long ago',
      });
      await page.setViewportSize({ width: 390, height: 844 });
      await page.goto(`/accounts/${still}`);
      await page.getByRole('heading', { name: 'Month by month' }).click();
      await expect(page.locator('.months')).toContainText('so the drawing ends there');
      await expect(page.locator('.months path.bar').last()).toBeInViewport();
      expect(await tooWide(page)).toEqual([]);
    });

    await test.step('Year in review: only the years on record', async () => {
      await page.goto('/reports');
      await expect(page.locator('.strip .in')).toBeVisible();
      const first = Number(day(9, 5).slice(0, 4));
      const years = Array.from({ length: now.getFullYear() - first + 1 }, (_, i) =>
        String(now.getFullYear() - i),
      );
      await page.getByRole('combobox', { name: 'Year' }).click();
      await expect(page.getByRole('option')).toHaveText(years);
    });
  });
});
