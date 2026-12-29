import { expect, test } from '@playwright/test';
import resetDatabase from './reset-database';
import { signIn } from './helpers';

/** One menu to a row: what it does is what the buttons did, and the keyboard is never lost. */
test.describe('Transactions', () => {
  test.beforeAll(() => resetDatabase());
  test.afterAll(() => resetDatabase());

  test('a row is sorted, noted, moved and removed without losing the keyboard', async ({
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
    const now = new Date();
    const today = [now.getFullYear(), now.getMonth() + 1, now.getDate()]
      .map((n) => String(n).padStart(2, '0'))
      .join('-');
    const entities = await (await page.request.get('/api/v1/entities')).json();
    const checking = await post('/accounts', {
      name: 'Everyday checking',
      accountType: 'checking',
      ledgerEntityId: entities.find((e: { kind: string }) => e.kind === 'personal').id,
    });
    await post('/categories', { name: 'Test food', kind: 'expense' });
    for (const [description, amount] of [
      ['Corner bakery', '12.50'],
      ['Fuel stop', '40.00'],
      ['A store with quite a long name 00482 Springfield', '1212.40'],
    ]) {
      await post('/transactions', {
        accountId: checking.id,
        transactionDate: today,
        amount,
        direction: 'debit',
        description,
      });
    }
    await page.goto('/transactions');
    const row = (name: string) => page.locator('.ledger tbody tr', { hasText: name });
    const more = (name: string) => page.getByRole('button', { name: `More for ${name}` });
    await expect(row('Corner bakery').getByRole('button')).toHaveCount(1);

    // The daily one, on the row itself.
    await page.getByRole('combobox', { name: 'Category for Corner bakery' }).click();
    await page.getByRole('option', { name: 'Test food' }).click();
    await expect(page.locator('app-spending-donut tbody')).toContainText('$12.50');

    await more('Fuel stop').focus();
    await page.keyboard.press('Enter');
    await page.getByRole('menuitem', { name: 'Add a note, or set aside' }).press('Enter');
    await expect(page.getByLabel('Note for Fuel stop')).toBeFocused();
    await page.keyboard.type('Ask about this one');
    await page.getByLabel('Set aside to come back to').check();
    await page.getByRole('button', { name: 'Save note' }).press('Enter');
    await expect(row('Fuel stop')).toContainText('set aside');
    await expect(row('Fuel stop')).toContainText('Note: Ask about this one');
    await expect(more('Fuel stop')).toBeFocused();

    await page.keyboard.press('Enter');
    await page.getByRole('menuitem', { name: "It's a transfer, not spending" }).press('Enter');
    await expect(row('Fuel stop')).toContainText('not spending');
    await expect(more('Fuel stop')).toBeFocused();
    await page.keyboard.press('Enter');
    await page.getByRole('menuitem', { name: 'Not a transfer' }).press('Enter');
    await expect(row('Fuel stop')).toContainText('Uncategorized');

    await more('Fuel stop').press('Enter');
    await page.getByRole('menuitem', { name: 'Remove' }).press('Enter');
    await expect(row('Fuel stop')).toHaveCount(0);
    await expect(page.locator('.ledger .more:focus')).toHaveCount(1);
    await page.locator('.deleted summary').click();
    await page.locator('.deleted').getByRole('button', { name: 'Restore' }).click();
    await expect(row('Fuel stop')).toHaveCount(1);

    // On a phone every amount is on the screen, and nothing scrolls sideways.
    await page.setViewportSize({ width: 390, height: 844 });
    const amounts = page.locator('.ledger td.mat-column-amount');
    await expect(amounts).toHaveCount(3);
    for (const box of await amounts.all()) {
      const b = (await box.boundingBox())!;
      expect(b.x).toBeGreaterThan(0);
      expect(b.x + b.width).toBeLessThanOrEqual(390);
    }
    const wider = await page.evaluate(() =>
      [document.documentElement, ...document.querySelectorAll('app-transactions .table-scroll')]
        .filter((e) => e.scrollWidth > e.clientWidth)
        .map((e) => e.className),
    );
    expect(wider).toEqual([]);
  });
});
