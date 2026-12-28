import { expect, test } from '@playwright/test';
import resetDatabase from './reset-database';
import { goTo, signIn } from './helpers';

/** A fund, set from the screen: one that starts with next year, and one that has begun. */
test.describe('Funds that build up', () => {
  test.beforeAll(() => resetDatabase());
  test.afterAll(() => resetDatabase());

  test('are set on the Budget screen, and read back with what was spent', async ({ page }) => {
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
    const entities = await (await page.request.get('/api/v1/entities')).json();
    const books = entities.find((e: { kind: string }) => e.kind === 'personal').id;
    const checking = await post('/accounts', {
      name: 'Everyday checking',
      accountType: 'checking',
      ledgerEntityId: books,
    });
    const computers = await post('/categories', { name: 'Test computers', kind: 'expense' });
    await post('/categories', { name: 'Test vehicles', kind: 'expense' });
    const year = new Date().getFullYear();
    // Last year's is never counted: the fund starts with this one.
    for (const [date, amount] of [
      [`${year - 1}-06-01`, '700.00'],
      [`${year}-01-01`, '250.00'],
    ]) {
      await post('/transactions', {
        accountId: checking.id,
        categoryId: computers.id,
        transactionDate: date,
        amount,
        direction: 'debit',
        description: `Tablet ${date}`,
      });
    }

    await goTo(page, 'Budget', 'Does the plan add up?');
    const card = page.locator('mat-card.categories section.funds');
    await expect(page.getByRole('heading', { name: 'Funds that build up' })).toBeHidden();
    // Nothing here uses vehicles yet, so it is not in the budget, and is where a target can be set.
    await expect(page.locator('mat-card.categories')).not.toContainText('Test vehicles');
    const others = page.locator('mat-card.not-listed');
    await expect(others.locator('summary')).toHaveText(/Categories not listed above\s+1 category/);
    await others.locator('summary').click();
    await expect(
      others.getByRole('button', { name: 'Set the target for Test vehicles' }),
    ).toBeVisible();

    // On the row: this year is its first.
    await page
      .locator('mat-card.categories')
      .getByRole('button', { name: 'Set the target for Test computers' })
      .click();
    await page.getByLabel('Per month or per year, for Test computers').selectOption('yearly');
    await page.getByLabel('Yearly target for Test computers, in dollars').fill('1000');
    await page.getByLabel('Builds up from year to year').check();
    await expect(page.getByText(`Its first year is ${year}: the whole amount`)).toBeVisible();
    await page.getByRole('button', { name: 'Save', exact: true }).click();
    // 1,000 - 250 = 750.
    await expect(card.locator('tr.mat-mdc-row')).toHaveCount(1);
    await expect(card.locator('td.mat-column-left')).toContainText('$750.00');
    await expect(card).toContainText('This is a plan and not an account.');
    // The row went to another table, and the keyboard went with it.
    await expect(card.getByRole('button', { name: /change the target/ })).toBeFocused();

    // From the form: it starts with next year.
    await page.getByText('A weekly or quarterly target, or a later start').click();
    const form = page.locator('#unusual-target');
    await form.getByRole('combobox', { name: 'Category' }).click();
    await page.getByRole('option', { name: 'Test vehicles' }).click();
    await form.getByLabel('Amount').fill('5000');
    await form.getByRole('combobox', { name: 'Per' }).click();
    await page.getByRole('option', { name: 'a year' }).click();
    await form.getByLabel('Builds up from year to year').check();
    await form.getByLabel('Starting').fill(`1/1/${year + 1}`);
    await form.getByLabel('Starting').blur();
    await expect(form.getByText(`Its first year is ${year + 1}: the whole amount`)).toBeVisible();
    await form.getByRole('button', { name: 'Set target' }).click();
    await expect(card.locator('tr.mat-mdc-row')).toHaveCount(2);
    await expect(card).toContainText(`It has not begun. Its first year is ${year + 1}`);
    await expect(others).toBeHidden();

    // A month as it was: this one first in the list, and the one chosen in the budget's own groups.
    await page.getByText('Month by month', { exact: true }).click();
    const months = page.locator('mat-card.by-month');
    await expect(months.locator('.months tr.mat-mdc-row').first()).toContainText('so far');
    await months.locator('button.pick').first().click();
    await expect(months.locator('.shown-month section.funds td.mat-column-left')).toContainText(
      '$750.00',
    );
  });
});
