import { expect, test } from '@playwright/test';
import resetDatabase from './reset-database';
import { signIn } from './helpers';

/** Two made-up years and the start of a third, with every total worked out by hand. */
test.describe('Year in review and Over time', () => {
  test.beforeAll(() => resetDatabase());
  test.afterAll(() => resetDatabase());

  test('a year beside the one before, where it went, and months that add up to it', async ({
    page,
  }) => {
    await signIn(page);
    const post = async (path: string, data: unknown) => {
      const token = (await page.context().cookies()).find((c) => c.name === 'XSRF-TOKEN')?.value;
      const r = await page.request.post(`/api/v1${path}`, {
        data,
        headers: { 'X-XSRF-TOKEN': token ?? '' },
      });
      expect(r.ok(), `${path}: ${await r.text()}`).toBe(true);
      return r.json();
    };
    const year = new Date().getFullYear();
    const entities = await (await page.request.get('/api/v1/entities')).json();
    const checking = await post('/accounts', {
      name: 'Everyday checking',
      accountType: 'checking',
      ledgerEntityId: entities.find((e: { kind: string }) => e.kind === 'personal').id,
    });
    const pay = await post('/categories', { name: 'Test pay', kind: 'income' });
    const food = await post('/categories', { name: 'Test food', kind: 'expense' });
    const fuel = await post('/categories', { name: 'Test fuel', kind: 'expense' });
    const row = (on: string, amount: string, direction: string, category: { id: number }) =>
      post('/transactions', {
        accountId: checking.id,
        categoryId: category.id,
        transactionDate: on,
        amount,
        direction,
        description: `Row of ${on}`,
      });
    await row(`${year - 2}-01-05`, '1000.00', 'credit', pay);
    await row(`${year - 2}-01-09`, '200.00', 'debit', food);
    await row(`${year - 1}-03-05`, '1500.00', 'credit', pay);
    await row(`${year - 1}-07-09`, '300.00', 'debit', food);
    await row(`${year - 1}-07-10`, '75.00', 'debit', fuel);
    await row(`${year - 1}-08-02`, '25.00', 'credit', fuel);

    await page.goto('/reports');
    // This year has nothing yet: records go on, and it is under way, so nothing is held against it whole.
    await expect(page.locator('.strip .in')).toContainText(`${year} so far`);
    await page.getByRole('combobox', { name: 'Year' }).click();
    await page.getByRole('option', { name: String(year - 1) }).click();

    // 1500 against 1000; 300 + 75 - 25 against 200; and what is left of each.
    const strip = page.locator('.strip');
    await expect(strip.locator('.in')).toContainText(
      `Came in, ${year - 1}$1,500.00$500.00 more than in ${year - 2}`,
    );
    await expect(strip.locator('.out')).toContainText(
      `Spent, ${year - 1}$350.00$150.00 more than in ${year - 2}`,
    );
    await expect(strip.locator('.kept')).toContainText(
      `Kept, ${year - 1}$1,150.00$350.00 more than in ${year - 2}`,
    );
    await expect(page.locator('.where tbody tr')).toHaveText([
      /Test food\s*\$300\.00\s*85\.7%/,
      /Test fuel\s*\$50\.00\s*14\.3%/,
    ]);
    const months = page.locator('app-money-months');
    await expect(months.locator('tbody tr')).toHaveCount(12);
    await expect(months.locator('tfoot')).toContainText('$1,500.00$350.00$1,150.00');
    await expect(page.locator('.every table')).toBeHidden();

    const narrow = async (screen: string) => {
      await page.setViewportSize({ width: 390, height: 844 });
      const wider = await page.evaluate((s) => {
        document
          .querySelectorAll<HTMLDetailsElement>(`${s} details`)
          .forEach((d) => (d.open = true));
        return [document.documentElement, ...document.querySelectorAll(`${s} .table-scroll`)]
          .filter((e) => e.scrollWidth > e.clientWidth)
          .map((e) => e.className);
      }, screen);
      expect(wider).toEqual([]);
      await page.setViewportSize({ width: 1280, height: 900 });
    };
    await narrow('app-reports');
    await page
      .locator('.where')
      .getByRole('button', { name: 'Test food', exact: true })
      .last()
      .click();
    await expect(page).toHaveURL(
      new RegExp(`categoryId=${food.id}&from=${year - 1}-01-01&to=${year - 1}-12-31`),
    );

    // The same months, over time: the averages at the top are the last line of the table.
    await page.goto('/trends');
    await page.getByRole('combobox', { name: 'Months' }).click();
    await page.getByRole('option', { name: 'All', exact: true }).click();
    await expect(page.locator('.averaged')).toContainText('is not over, so it is left out.');
    await months.getByText('The figures, month by month').click();
    const averages = await strip.locator('.figure').allTextContents();
    expect(averages).toHaveLength(3);
    await expect(months.locator('tfoot')).toContainText(averages.join(''));
    await months.locator('.chart-scroll svg').focus();
    await page.keyboard.press('End');
    await expect(months.locator('.tip')).toContainText('so far');
    await page.keyboard.press('Home');
    await expect(months.locator('.tip')).toContainText(`January ${year - 2}`);
    await expect(months.locator('.tip')).toContainText('$800.00');
    await narrow('app-trends');
  });
});
