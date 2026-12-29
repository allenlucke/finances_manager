import { expect, test } from '@playwright/test';
import resetDatabase from './reset-database';
import { signIn } from './helpers';

/** Made-up pay and charges through the real API, counted from today so the weeks are known by hand. */
test.describe('Cash flow', () => {
  test.beforeAll(() => resetDatabase());
  test.afterAll(() => resetDatabase());

  test('what is expected, what looks wrong, the weeks ahead, and each series once', async ({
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
    const ago = (days: number) => {
      const now = new Date();
      const day = new Date(now.getFullYear(), now.getMonth(), now.getDate() - days);
      return [day.getFullYear(), day.getMonth() + 1, day.getDate()]
        .map((n) => String(n).padStart(2, '0'))
        .join('-');
    };
    const entities = await (await page.request.get('/api/v1/entities')).json();
    const checking = await post('/accounts', {
      name: 'Everyday checking',
      accountType: 'checking',
      ledgerEntityId: entities.find((e: { kind: string }) => e.kind === 'personal').id,
    });
    const rows = async (description: string, amount: string, direction: string, days: number[]) => {
      for (const d of days) {
        await post('/transactions', {
          accountId: checking.id,
          transactionDate: ago(d),
          amount,
          direction,
          description,
        });
      }
    };
    // Every other week, so in 10 and 24 days. Weekly, so in 5, 12, 19 and 26. One due 5 days ago.
    await rows('TESTCO PAYROLL', '1000.00', 'credit', [32, 18, 4]);
    await rows('LAWN AND LEAF', '35.00', 'debit', [16, 9, 2]);
    await rows('SWIM CLASS', '20.00', 'debit', [26, 19, 12]);
    await rows('GARDEN CENTER', '64.20', 'debit', [8, 7]);

    await page.goto('/cashflow');
    const strip = page.locator('.strip');
    await expect(strip.locator('.in .figure')).toHaveText('$2,000.00');
    await expect(strip.locator('.out .figure')).toHaveText('$140.00');
    await expect(strip.locator('.out')).toContainText('$1,860.00 less than comes in.');
    await expect(strip.locator('.looks')).toContainText('1 missing, 1 possible duplicate');

    const wrong = page.locator('.wrong .items li');
    await expect(wrong).toHaveText([
      /SWIM CLASS \(\$20\.00 weekly\) has not appeared since .*; expected around .*seen 3 times/,
      /Possible duplicate: GARDEN CENTER for \$64\.20/,
    ]);
    // The digest has the same sentence, because there is one of it.
    const digest = await (await page.request.get('/api/v1/digest/preview')).text();
    expect(digest).toContain((await wrong.first().locator('strong').textContent())!.trim());

    await expect(page.locator('.weeks tbody tr')).toHaveText([
      /\$0\.00\s*\$35\.00$/,
      /\$1,000\.00\s*\$35\.00$/,
      /\$0\.00\s*\$35\.00$/,
      /\$1,000\.00\s*\$35\.00$/,
      /\$0\.00\s*\$0\.00$/,
    ]);
    await expect(page.locator('.weeks tfoot')).toContainText('$2,000.00');
    await page.locator('.coming .hit').nth(1).hover();
    await expect(page.locator('.coming .tip')).toContainText('TESTCO PAYROLL $1,000.00');

    // The rest are in the fold, and the missing one is not there as well.
    const list = page.locator('.series');
    await expect(list).toBeHidden();
    await page.locator('.all summary').click();
    await expect(list.locator('strong')).toHaveText(['LAWN AND LEAF', 'TESTCO PAYROLL']);

    // By keyboard: into the form, and back to the row it was opened from.
    const more = page.getByRole('button', { name: 'More for SWIM CLASS' });
    await more.focus();
    await page.keyboard.press('Enter');
    await page.getByRole('menuitem', { name: 'It is ending' }).press('Enter');
    await expect(page.locator('app-ending-form input')).toBeFocused();
    await page.getByRole('button', { name: 'Cancel' }).press('Enter');
    await expect(more).toBeFocused();

    // Hidden, it is not counted and is back among the others.
    await wrong
      .first()
      .getByRole('button', { name: /^Seen, hide this/ })
      .click();
    await page.getByRole('button', { name: 'Seen, hide this', exact: true }).click();
    await expect(strip.locator('.looks .figure')).toHaveText('1');
    await expect(list.locator('strong')).toHaveText([
      'LAWN AND LEAF',
      'TESTCO PAYROLL',
      'SWIM CLASS',
    ]);

    // On a phone, ninety days and all, nothing is wider than the screen.
    await page.setViewportSize({ width: 390, height: 844 });
    await page.getByText('90 days', { exact: true }).click();
    await expect(strip.locator('.in')).toContainText('next 90 days');
    const wider = await page.evaluate(() =>
      [
        document.documentElement,
        ...document.querySelectorAll('app-cashflow .table-scroll, app-cashflow .chart-scroll'),
      ]
        .filter((e) => e.scrollWidth > e.clientWidth)
        .map((e) => e.className),
    );
    expect(wider).toEqual([]);
  });
});
