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
});
