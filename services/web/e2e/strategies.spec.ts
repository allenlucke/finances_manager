import { expect, test } from '@playwright/test';
import resetDatabase from './reset-database';
import { signIn } from './helpers';

/** What only the services together can get wrong: a refusal's own words, and a study removed whole. */
test.describe('Backtests and studies', () => {
  test.beforeAll(() => resetDatabase());
  test.afterAll(() => resetDatabase());

  test('a refused backtest says why on the screen', async ({ page }) => {
    await signIn(page);
    await page.goto('/strategies');
    // The forms are put away until wanted.
    await expect(page.getByRole('button', { name: 'Run backtest' })).toBeHidden();
    await page.getByRole('heading', { name: 'Test something new' }).click();
    await page.getByLabel('Symbol', { exact: true }).fill('T');
    await page.getByLabel('From').first().fill('2026-09-21');
    await page.getByLabel('To', { exact: true }).first().fill('2026-09-25');
    await expect(page.getByRole('alert')).toHaveCount(0);
    await page.getByRole('button', { name: 'Run backtest' }).click();
    await expect(page.getByRole('alert')).toContainText(
      'Only 5 bars for T at 1Day between 2026-09-21 and 2026-09-25; ' +
        'Moving-average crossover needs at least 33.',
    );

    // Refused before the rule is even looked up, which used to arrive without a word.
    const token = (await page.context().cookies()).find((c) => c.name === 'XSRF-TOKEN')?.value;
    const refused = await page.request.post('/api/v1/backtests', {
      headers: { 'X-XSRF-TOKEN': token ?? '' },
      data: {
        kind: 'sma_cross',
        symbol: 'T',
        timeframe: '1Day',
        start: '2026-01-05',
        end: '2026-09-25',
        slippageBps: '501',
      },
    });
    expect(refused.status()).toBe(422);
    expect((await refused.json()).detail).toBe('Slippage must be a number from 0 to 500 bps.');
  });

  test('a study is removed whole, after a question that names it', async ({ page }) => {
    await resetDatabase();
    await signIn(page);
    const token = (await page.context().cookies()).find((c) => c.name === 'XSRF-TOKEN')?.value;
    const started = await page.request.post('/api/v1/studies', {
      headers: { 'X-XSRF-TOKEN': token ?? '' },
      data: {
        kind: 'ibs_dip',
        symbols: ['SPY', 'T'],
        start: '2026-08-03',
        end: '2026-10-30',
      },
    });
    expect(started.status(), await started.text()).toBe(202);
    await expect
      .poll(async () => (await (await page.request.get('/api/v1/studies/current')).json()).state)
      .toBe('finished');

    await page.setViewportSize({ width: 390, height: 844 });
    await page.goto('/strategies');
    await expect(page.locator('td[data-label="Did it beat holding?"]')).toHaveText(
      /^\s*On \d of 2\s*$/,
    );
    await page.getByRole('button', { name: /^Show the results of Buy the dip/ }).click();
    await expect(page.getByText('2 symbols together')).toBeVisible();
    const trash = page.getByRole('button', { name: /^Remove the study of/ });
    await expect(trash).toHaveCount(1);
    await trash.click();
    const question = page.getByRole('alertdialog', { name: /^Remove the study of Buy the dip/ });
    await expect(question).toContainText('on 2 symbols, Aug 3, 2026 to Oct 30, 2026');
    expect(await question.evaluate((d) => d.scrollWidth <= d.clientWidth)).toBe(true);
    await expect(question).toBeInViewport();
    await question.getByRole('button', { name: 'Remove the study' }).click();
    await expect(question).toHaveCount(0);
    await expect(page.getByText('No backtests yet.')).toBeVisible();
    await expect(page.getByText('2 symbols together')).toHaveCount(0);
    expect(await (await page.request.get('/api/v1/backtests')).json()).toEqual([]);
  });

  test('events are entered, studied once their prices are in, and removed after a question', async ({
    page,
  }) => {
    await resetDatabase();
    await signIn(page);
    await page.goto('/strategies');
    await page.getByRole('link', { name: 'Event studies' }).click();
    await expect(page.getByText('No events have been entered yet.')).toBeVisible();

    // The record of insider filings is off on this stack, and says so with nothing in it.
    const insiders = page.locator('app-insider-watch-card');
    await insiders
      .getByRole('heading', { name: 'Insider purchases seen as they were filed' })
      .click();
    await expect(insiders.getByText('No filings have been seen yet.')).toBeVisible();
    await expect(insiders).toContainText('INSIDER_WATCH_ENABLED');
    await expect(insiders.locator('table')).toHaveCount(0);

    // A Wednesday far enough back that 20 sessions have passed.
    const wednesday = new Date();
    wednesday.setDate(wednesday.getDate() - 100);
    while (wednesday.getDay() !== 3) wednesday.setDate(wednesday.getDate() - 1);
    const day = [wednesday.getFullYear(), wednesday.getMonth() + 1, wednesday.getDate()]
      .map((n) => String(n).padStart(2, '0'))
      .join('-');
    const list = page.getByRole('textbox', { name: 'Events' });
    await expect(async () => {
      if (!(await page.locator('details.add').evaluate((d) => (d as HTMLDetailsElement).open))) {
        await page.getByRole('heading', { name: 'Add events' }).click();
      }
      await expect(list).toBeVisible({ timeout: 2000 });
    }).toPass();
    await page.getByLabel('Set', { exact: true }).fill('Made-up picks');
    await page.getByLabel('Kind of event').fill('tv pick');
    await list.fill(`MSFT, ${day}, after, A. Host, up\nAAPL, someday`);
    await page.getByRole('button', { name: 'Add the list' }).click();
    await expect(page.locator('.refused')).toContainText(
      "Line 2 (AAPL): 'someday' is not a day written as 2026-06-02.",
    );
    await expect(page.locator('[data-set]')).toHaveCount(0);
    await list.fill(`MSFT, ${day}, after, A. Host, up\nAAPL, ${day}`);
    await page.getByRole('button', { name: 'Add the list' }).click();
    await expect(page.locator('.refused')).toHaveCount(0);
    await expect(page.locator('[data-set]')).toContainText('2 events on 2 symbols');

    await page.getByRole('button', { name: 'Study Made-up picks' }).click();
    await expect(page.getByText('Waiting for the closing prices of')).toBeVisible();
    await expect(page.locator('.cautions')).toContainText('No event could be counted yet.');

    const token = (await page.context().cookies()).find((c) => c.name === 'XSRF-TOKEN')?.value;
    const refreshed = await page.request.post('/api/v1/market/quotes/refresh', {
      headers: { 'X-XSRF-TOKEN': token ?? '' },
      data: {},
    });
    expect(refreshed.ok(), await refreshed.text()).toBe(true);
    await page.getByRole('button', { name: 'Study Made-up picks' }).click();
    await expect(page.locator('.chart strong')).toHaveCount(3);
    await expect(page.locator('.cautions')).toContainText('These closing prices are fake.');
    await expect(page.locator('.cautions')).toContainText('Too few to say');
    await expect(page.locator('[data-study]')).toContainText('2 runs');

    await page.setViewportSize({ width: 390, height: 844 });
    await page.evaluate(() =>
      document.querySelectorAll('details').forEach((d) => ((d as HTMLDetailsElement).open = true)),
    );
    expect(
      await page.evaluate(
        () => document.documentElement.scrollWidth - document.documentElement.clientWidth,
      ),
    ).toBeLessThanOrEqual(1);

    await page.getByRole('button', { name: 'More for Made-up picks' }).click();
    await page.getByRole('menuitem', { name: 'Remove this set' }).click();
    const question = page.getByRole('alertdialog', { name: 'Remove the set "Made-up picks"?' });
    await expect(question).toContainText('What its studies found stays.');
    await question.getByRole('button', { name: 'Remove the set' }).click();
    await expect(page.locator('[data-set]')).toHaveCount(0);
    await expect(page.locator('[data-study]')).toHaveCount(1);
  });

  test('an idea is kept as it was written, answered, and followed once its prices are in', async ({
    page,
  }) => {
    await resetDatabase();
    await signIn(page);
    const token = (await page.context().cookies()).find((c) => c.name === 'XSRF-TOKEN')?.value;
    const headers = { 'X-XSRF-TOKEN': token ?? '' };
    // The AI's, as Claude Code sends it.
    const kept = await page.request.post('/api/v1/notebook/ideas', {
      headers,
      data: {
        author: 'assistant',
        claim: 'This one falls.',
        hadRead: 'A made-up filing.',
        symbol: 'AAPL',
        direction: 'down',
        horizon: `${new Date().getFullYear() + 1}-12-31`,
        sureness: 'fairly',
      },
    });
    expect(kept.status(), await kept.text()).toBe(201);

    await page.goto('/strategies');
    await page.getByRole('link', { name: 'The notebook' }).click();
    const its = page.locator('[data-idea]').filter({ hasText: 'This one falls.' });
    await expect(its.locator('.whose.ai')).toHaveText("the AI's");
    await expect(its).toContainText('It had read: A made-up filing.');

    const claim = page.getByLabel('The idea, in your own words');
    await expect(async () => {
      if (!(await page.locator('details.add').evaluate((d) => (d as HTMLDetailsElement).open))) {
        await page.getByRole('heading', { name: 'Add an idea' }).click();
      }
      await expect(claim).toBeVisible({ timeout: 2000 });
    }).toPass();
    await claim.fill('Rates come down.');
    await page.getByRole('button', { name: 'Save the idea' }).click();
    await expect(page.locator('details.add').getByRole('alert')).toContainText('Say how sure');
    await page.getByRole('combobox', { name: 'How sure', exact: true }).click();
    await page.getByRole('option', { name: 'A hunch' }).click();
    await page.getByRole('button', { name: 'Save the idea' }).click();
    const own = page.locator('[data-idea]').filter({ hasText: 'Rates come down.' });
    await expect(own).toContainText(
      'Not scoreable: it has no symbol, no direction and no horizon.',
    );
    await expect(own.locator('.ai')).toHaveCount(0);

    await its.getByLabel('Your reply').fill('It is cheap already.');
    await its.getByRole('button', { name: 'Reply' }).click();
    await expect(its.locator('.replies')).toContainText('It is cheap already.');

    await own.getByRole('button', { name: /^More for the idea/ }).click();
    await page.getByRole('menuitem', { name: 'Withdraw it' }).click();
    await expect(page.locator('.open-ideas [data-idea]')).toHaveCount(1);

    await page.setViewportSize({ width: 390, height: 844 });
    await page.evaluate(() =>
      document.querySelectorAll('details').forEach((d) => ((d as HTMLDetailsElement).open = true)),
    );
    await expect(page.locator('.finished [data-idea]')).toContainText('withdrawn');
    await expect(page.locator('[data-record="person"]')).toContainText('Too few to say');
    expect(
      await page.evaluate(
        () => document.documentElement.scrollWidth - document.documentElement.clientWidth,
      ),
    ).toBeLessThanOrEqual(1);
  });
});
