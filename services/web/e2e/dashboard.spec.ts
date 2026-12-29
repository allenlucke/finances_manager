import { expect, test } from '@playwright/test';
import resetDatabase from './reset-database';
import { signIn } from './helpers';

/** A made-up month through the real API: the figures at the top are those of the cards under them. */
test.describe('Dashboard', () => {
  test.beforeAll(() => resetDatabase());
  test.afterAll(() => resetDatabase());

  test('three figures, what needs doing, the month, and the rest folded', async ({ page }) => {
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
    const first = `${now.getFullYear()}-${String(now.getMonth() + 1).padStart(2, '0')}-01`;
    const next = new Date(now.getFullYear(), now.getMonth(), now.getDate() + 1);
    const tomorrow = [next.getFullYear(), next.getMonth() + 1, next.getDate()]
      .map((n) => String(n).padStart(2, '0'))
      .join('-');
    const entities = await (await page.request.get('/api/v1/entities')).json();
    const books = entities.find((e: { kind: string }) => e.kind === 'personal').id;
    const kept = await post('/entities', { name: 'Test children', kind: 'held' });
    const account = (name: string, ledgerEntityId: number) =>
      post('/accounts', { name, accountType: 'checking', ledgerEntityId });
    const checking = await account('Everyday checking', books);
    const theirs = await account('Test savings', kept.id);
    await post(`/accounts/${theirs.id}/balance`, { balance: '300.00', asOf: first });

    const spend = async (name: string, amount: string, target: string | null, to = checking) => {
      const category =
        name === '' ? null : (await post('/categories', { name, kind: 'expense' })).id;
      if (target !== null) {
        await post('/targets', {
          categoryId: category,
          ledgerEntityId: books,
          amount: target,
          cadence: 'monthly',
          effectiveFrom: first,
        });
      }
      if (amount === '0') return;
      await post('/transactions', {
        accountId: to.id,
        ...(category === null ? {} : { categoryId: category }),
        transactionDate: first,
        amount,
        direction: 'debit',
        description: `Store ${name}`,
      });
    };
    await spend('Test food', '430.00', '400.00');
    await spend('Test phone', '95.00', '100.00');
    await spend('Test fuel', '20.00', '100.00');
    await spend('Test haircuts', '0', '45.00');
    await spend('Test pets', '0', null);
    await spend('Test swimming', '50.00', null, theirs);
    await spend('', '55.00', null);
    await post('/reminders', {
      title: 'Test renewal',
      notes: null,
      // Nearly due, so it is on the list; due today it would open a dialog over the screen.
      dueOn: tomorrow,
      cadence: 'yearly',
      leadDays: 3,
      amount: null,
    });
    await page.reload();

    // 430 + 95 + 20 + 55 went out, and none of it is what the children's books spent.
    const strip = page.locator('.strip');
    await expect(strip.locator('.worth .figure')).toHaveText('-$600.00');
    await expect(strip.locator('.worth')).toContainText(
      'Held for others: $300.00 in Test children',
    );
    await expect(strip.locator('.month .figure')).toHaveText('$600.00');
    await expect(strip.locator('.month')).toContainText(
      "$545.00 of the household's $645.00 in monthly targets",
    );
    const look = page.locator('app-needs-a-look');
    await expect(strip.locator('.looks .figure')).toHaveText(
      String(await look.locator('.items li').count()),
    );

    const donut = page.locator('app-spending-donut');
    await expect(donut.locator('tbody tr')).toHaveText([
      /Test food\s*\$430\.00\s*71\.7%/,
      /Test phone\s*\$95\.00\s*15\.8%/,
      /Test fuel\s*\$20\.00\s*3\.3%/,
      /Uncategorized\s*\$55\.00\s*9\.2%/,
    ]);
    const budget = page.locator('app-budget-watch');
    await expect(budget.locator('[data-group="over"] li')).toHaveText([
      /Test food\s+this month\s+\$430\.00\s+of \$400\.00/,
    ]);
    await expect(budget.locator('[data-group="near"] li')).toHaveText([
      /Test phone\s+this month\s+\$95\.00\s+of \$100\.00/,
    ]);
    await expect(budget).toContainText('2 other targets are within what was planned.');
    // How far over is said once on the screen, by the server.
    await expect(page.getByText('$30.00 over')).toHaveCount(1);
    await expect(page.locator('app-dashboard')).not.toContainText('Test pets');

    // Another period: the donut and its transactions follow, the headline and the budget do not.
    // The card draws again when a late answer lands, and that closes an open menu: open it again.
    const show = async (period: string) => {
      const option = page.getByRole('option', { name: period });
      await expect(async () => {
        if (!(await option.isVisible())) {
          await page.getByRole('combobox', { name: 'Show' }).click();
        }
        await option.click({ timeout: 2000 });
      }).toPass();
    };
    const before = new Date(now.getFullYear(), now.getMonth() - 1, 10);
    const lastMonth = `${before.getFullYear()}-${String(before.getMonth() + 1).padStart(2, '0')}`;
    await post('/transactions', {
      accountId: checking.id,
      transactionDate: `${lastMonth}-10`,
      amount: '80.00',
      direction: 'debit',
      description: 'Store before',
    });
    await show('Last month');
    await expect(donut.locator('tbody tr')).toHaveText([/Uncategorized\s*\$80\.00\s*100/]);
    await expect(budget).toHaveCount(0);
    await expect(page.locator('.no-budget')).toContainText('held against the month under way');
    await expect(strip.locator('.month .figure')).toHaveText('$600.00');
    await show('Last 3 full months');
    await expect(donut.locator('tbody tr')).toHaveText([/Uncategorized\s*\$80\.00\s*100/]);
    // It is still chosen after leaving the screen and coming back.
    await page.reload();
    await expect(page.locator('.no-budget')).toBeVisible();
    await show('Last year');
    if (before.getFullYear() === now.getFullYear()) {
      await expect(page.locator('.this-month')).toContainText(
        `No spending is on record for ${now.getFullYear() - 1}.`,
      );
    }
    await show('This month so far');
    await expect(donut.locator('tbody tr')).toHaveCount(4);
    await expect(budget).toBeVisible();

    // Reminders are folded until the item about one leads there.
    const renewal = page.locator('app-reminders').getByText('Test renewal', { exact: true });
    await expect(renewal).toBeHidden();
    await look.getByRole('button', { name: 'Go to the reminders on this screen' }).first().click();
    await expect(renewal).toBeVisible();
    await expect(page.getByRole('link', { name: 'Everyday checking' })).toBeHidden();
    await page.getByRole('heading', { name: 'Accounts', exact: true }).click();
    await expect(page.getByRole('link', { name: 'Everyday checking' })).toBeVisible();

    // On a phone, folds open and all, nothing is wider than the screen.
    await page.setViewportSize({ width: 390, height: 844 });
    await page.evaluate(() =>
      document
        .querySelectorAll('app-dashboard details')
        .forEach((d) => ((d as HTMLDetailsElement).open = true)),
    );
    const wider = await page.evaluate(() =>
      [document.documentElement, ...document.querySelectorAll('app-dashboard .table-scroll')]
        .filter((e) => e.scrollWidth > e.clientWidth)
        .map((e) => e.className),
    );
    expect(wider).toEqual([]);

    await donut.getByRole('button', { name: 'Test food', exact: true }).last().click();
    await expect(page).toHaveURL(new RegExp(`/transactions\\?categoryId=\\d+&from=${first}`));
  });

  test('net worth comes first, and how far back it goes is chosen and kept', async ({ page }) => {
    await resetDatabase();
    await signIn(page);
    const token = (await page.context().cookies()).find((c) => c.name === 'XSRF-TOKEN')?.value;
    const post = async (path: string, data: unknown) => {
      const r = await page.request.post(`/api/v1${path}`, {
        data,
        headers: { 'X-XSRF-TOKEN': token ?? '' },
      });
      expect(r.ok(), `${path}: ${await r.text()}`).toBe(true);
      return r.json();
    };
    const books = (await (await page.request.get('/api/v1/entities')).json()).find(
      (e: { kind: string }) => e.kind === 'personal',
    ).id;
    const checking = await post('/accounts', {
      name: 'Everyday checking',
      accountType: 'checking',
      ledgerEntityId: books,
    });
    // Known for 200 days: past six months, and short of a year.
    const back = new Date(Date.now() - 200 * 86_400_000).toISOString().slice(0, 10);
    await post(`/accounts/${checking.id}/balance`, { balance: '1000.00', asOf: back });
    await page.reload();

    await expect(page.locator('app-dashboard h2')).toContainText([
      'Net worth over time',
      'Needs a look',
      'Where the money went',
      'Accounts',
      'Reminders',
    ]);
    const card = page.locator('.net-worth');
    const range = card.getByRole('radiogroup', { name: 'How far back to show' });
    await range.getByRole('radio', { name: '6 months' }).click();
    await expect(card.locator('.reaches-past')).toHaveCount(0);
    await range.getByRole('radio', { name: '1 year' }).click();
    await expect(card.locator('.reaches-past')).toContainText('It is drawn from there.');

    // On a phone the same choices are a menu, and the choice made is still the one shown.
    await page.setViewportSize({ width: 390, height: 844 });
    await page.reload();
    await expect(range).toHaveCount(0);
    const menu = card.getByRole('combobox', { name: 'How far back' });
    await expect(menu).toContainText('1 year');
    await menu.click();
    await page.getByRole('option', { name: 'All' }).click();
    await expect(card.locator('.reaches-past')).toHaveCount(0);
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(
      390,
    );
  });
});
