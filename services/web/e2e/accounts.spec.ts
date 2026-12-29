import { expect, test } from '@playwright/test';
import resetDatabase from './reset-database';
import { signIn } from './helpers';

/** Made-up accounts of several kinds. What is owned less what is owed is the server's net worth. */
test.describe('Accounts', () => {
  test.beforeAll(() => resetDatabase());
  test.afterAll(() => resetDatabase());

  test('grouped by kind, each with one menu, and a page that opens on its main thing', async ({
    page,
  }) => {
    await signIn(page);
    const send = async (path: string, data: unknown) => {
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
    const home = entities.find((e: { kind: string }) => e.kind === 'personal').id;
    const kept = await send('/entities', { name: 'Test children', kind: 'held' });
    const account = async (name: string, accountType: string, balance: string, books = home) => {
      const made = await send('/accounts', { name, accountType, ledgerEntityId: books });
      await send(`/accounts/${made.id}/balance`, { balance, asOf: '2026-01-31' });
      return made.id as number;
    };
    await account('Test checking', 'checking', '1000.10');
    await account('Test savings', 'savings', '500.20');
    await account('Test house', 'property', '300000.00');
    const card = await account('Test card', 'credit_card', '-200.00');
    await account('Test mortgage', 'loan', '-100000.00');
    await account('Test kept', 'savings', '75.00', kept.id);
    const food = await send('/categories', { name: 'Test food', kind: 'expense' });
    await send('/transactions', {
      accountId: card,
      categoryId: food.id,
      transactionDate: today,
      amount: '50.25',
      direction: 'debit',
      description: 'Test market',
    });

    await page.goto('/accounts');
    await expect(page.locator('.group-head')).toHaveText([
      'Checking, savings and cash$1,500.30',
      'Property$300,000.00',
      'Credit cards-$250.25',
      'Loans and mortgages-$100,000.00',
      'Test children, held for someone else$75.00',
    ]);
    // 1,500.30 + 300,000.00 owned, 250.25 + 100,000.00 owed, and the server's own net worth.
    const strip = page.locator('.strip');
    await expect(strip.locator('.owned .figure')).toHaveText('$301,500.30');
    await expect(strip.locator('.owed .figure')).toHaveText('$100,250.25');
    await expect(strip.locator('.worth .figure')).toHaveText('$201,250.05');
    await expect(strip.locator('.worth')).toContainText('$75.00 held for someone else');

    // A debt is in the colour of any other figure.
    const colour = (of: string) =>
      page
        .locator(of)
        .evaluate((e) => [getComputedStyle(e).color, getComputedStyle(document.body).color]);
    const [debt, words] = await colour(`[data-account="${card}"] .cell-figure`);
    expect(debt).toBe(words);

    // By keyboard: into the form, and back to the row it was opened from.
    const more = page.getByRole('button', { name: 'More for Test card' });
    await more.focus();
    await page.keyboard.press('Enter');
    await page.getByRole('menuitem', { name: 'Edit it, or set its balance' }).press('Enter');
    await expect(page.getByLabel('Amount owed')).toBeFocused();
    await page.getByRole('button', { name: 'Cancel' }).press('Enter');
    await expect(more).toBeFocused();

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
    await narrow('app-accounts');

    await page.getByRole('link', { name: 'Test card', exact: true }).click();
    await expect(page.locator('.balance .figure')).toHaveText('-$250.25');
    await expect(page.locator('.balance')).toContainText(
      'It was -$200.00 at the end of Jan 31, 2026',
    );
    await expect(page.locator('.strip .out .figure')).toHaveText('$50.25');
    await expect(page.locator('.spending tbody tr')).toHaveText([/Test food\s*\$50\.25\s*100\.0%/]);
    await expect(page.locator('.recent')).toContainText('Test market');
    // The rows and where it went, then the line, then the records, folded.
    const top = async (of: string) => (await page.locator(of).boundingBox())!.y;
    expect(await top('.recent')).toBeLessThan(await top('.over-time'));
    expect(await top('.over-time')).toBeLessThan(await top('.checkpoints'));
    await expect(page.locator('.checkpoints table')).toBeHidden();
    await page.getByRole('heading', { name: 'Balances on record' }).click();
    await expect(page.locator('.checkpoints table')).toContainText('-$200.00');
    await narrow('app-account');
  });
});
