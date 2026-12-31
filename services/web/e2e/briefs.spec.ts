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
});
