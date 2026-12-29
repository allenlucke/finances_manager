import { expect, test } from '@playwright/test';
import resetDatabase from './reset-database';
import { goTo, signIn } from './helpers';

/**
 * Six months of a made-up family, through the real parsers, rules and database, against totals
 * worked out by hand. Every unit suite was green while the checking balance ignored its starting
 * money and card payments counted as spending; only a scenario with known answers showed it.
 * Change a figure here only when the family's own arithmetic changes.
 */
test.describe('A family with known totals', () => {
  test.beforeAll(() => resetDatabase());
  test.afterAll(() => resetDatabase());

  test('balances, spending and transfers come out to the cent', async ({ page }) => {
    await signIn(page);
    const family = sixMonths();
    const csrf = async () =>
      (await page.context().cookies()).find((c) => c.name === 'XSRF-TOKEN')?.value ?? '';
    const post = async (path: string, data: unknown) => {
      const r = await page.request.post(`/api/v1${path}`, {
        data,
        headers: { 'X-XSRF-TOKEN': await csrf() },
      });
      expect(r.ok(), `${path}: ${await r.text()}`).toBe(true);
      return r.json();
    };
    const get = async (path: string) => (await page.request.get(`/api/v1${path}`)).json();
    const upload = async (accountId: number, name: string, body: string) => {
      const r = await page.request.post('/api/v1/imports', {
        multipart: {
          accountId: String(accountId),
          file: { name, mimeType: 'text/csv', buffer: Buffer.from(body) },
        },
        headers: { 'X-XSRF-TOKEN': await csrf() },
      });
      expect(r.ok(), await r.text()).toBe(true);
      return r.json();
    };

    const books = (await get('/entities')).find((e: { kind: string }) => e.kind === 'personal').id;
    const add = async (name: string, accountType: string) =>
      (await post('/accounts', { name, accountType, ledgerEntityId: books })).id as number;
    const checking = await add('Family checking', 'checking');
    const card = await add('Family card', 'credit_card');
    // The card's file has no balance in it, so its start is stated: $600 owed the day before.
    await post(`/accounts/${card}/balance`, { balance: '-600.00', asOf: '2025-06-30' });

    // Checking has no last four typed in: choosing it is enough.
    const first = await upload(checking, 'checking.csv', family.checking);
    expect(first.appliedCount).toBe(36);
    const second = await upload(card, 'card.csv', family.card);
    expect(second.appliedCount).toBe(54); // the second identical coffee each month included
    expect(second.duplicateCount).toBe(0);
    expect((await upload(card, 'card.csv', family.card)).appliedCount).toBe(0);

    const balances = await get('/accounts');
    const balanceOf = (id: number) => balances.find((a: { id: number }) => a.id === id).balance;
    expect(balanceOf(checking)).toBe(25705.05);
    expect(balanceOf(card)).toBe(-610.99);

    const months = (await get('/reports/monthly-totals?from=2025-07-01&to=2025-12-31')).filter(
      (m: { ledgerEntityId: number | null }) => m.ledgerEntityId === null,
    );
    const cents = months.reduce(
      (sum: number, m: { moneyOut: number }) => sum + Math.round(m.moneyOut * 100),
      0,
    );
    expect(cents).toBe(1530594);

    const mismatches = (await get('/reports/reconciliation')).filter(
      (r: { difference: number }) => r.difference !== 0,
    );
    expect(mismatches).toEqual([]);

    await goTo(page, 'Accounts', 'Add an account');
    await expect(page.getByText('$25,094.06').first()).toBeVisible();
    await page.getByRole('button', { name: 'More for Family card' }).click();
    await page.getByRole('menuitem', { name: 'Edit it, or set its balance' }).click();
    await expect(page.getByLabel('Amount owed')).toBeVisible();

    // The card's own page: 600.00 owed at the start and 10.99 more since is the 610.99 above.
    await page.getByRole('link', { name: 'Family card', exact: true }).click();
    await expect(page.getByRole('heading', { name: 'Family card' })).toBeVisible();
    await expect(page.getByText('-$610.99').first()).toBeVisible();
    await expect(page.getByText('The 54 transactions since then take off $10.99.')).toBeVisible();
    await expect(page.getByText('card.csv').first()).toBeVisible();
  });
});

function sixMonths(): { checking: string; card: string } {
  const checking: string[] = [];
  const card: string[] = [];
  let balance = 800000;
  let owed = 60000;
  let id = 1000;
  const money = (c: number) => (c / 100).toFixed(2);
  for (let m = 7; m <= 12; m++) {
    const d = (day: number) => `${String(m).padStart(2, '0')}/${String(day).padStart(2, '0')}/2025`;
    const bank = (day: number, what: string, memo: string, c: number) => {
      balance += c;
      const [out, into] = c < 0 ? [money(c), ''] : ['', money(c)];
      checking.unshift(
        `"${++id}",${d(day)},"${what}","${memo}",${out},${into},"${money(balance)}",,`,
      );
    };
    const charge = (day: number, what: string, type: string, c: number) =>
      card.unshift(`${d(day)},${d(day)},${what},,${type},${money(c)},`);
    bank(1, 'Descriptive Deposit Payroll', 'ACME DIRECT DEP', 300000);
    bank(2, 'ACH PAYMENT WATERSTONE MORTGAGE', 'LOAN PMT', -180000);
    bank(5, 'ACH PAYMENT EVERGY METRO', 'EVERGY AUTOPAY', -14000);
    bank(8, 'ACH PAYMENT FID BKG SVC LLC', 'MONEYLINE', -50000);
    bank(10, 'ACH PAYMENT CHASE CREDIT CRD', 'AUTOPAY', -owed);
    charge(10, 'AUTOMATIC PAYMENT - THANK', 'Payment', owed);
    bank(15, 'Descriptive Deposit Payroll', 'ACME DIRECT DEP', 300000);
    owed = 0;
    const buys: [number, string, number][] = [
      [3, 'KROGER #4521', 21010],
      [17, 'KROGER #4521', 19040],
      [6, 'SHELL OIL 574833', 5200],
      [9, 'NETFLIX.COM', 2299],
      [12, 'GITHUB INC', 4400],
      [14, 'CORNER COFFEE', 575],
      [14, 'CORNER COFFEE', 575],
      [18, 'THE HOME DEPOT #2201', 8000],
    ];
    for (const [day, what, c] of buys) {
      charge(day, what, 'Sale', -c);
      owed += c;
    }
  }
  return {
    checking: [
      '"Account Name : Free Checking"',
      '"Account Number : 1234567K8901"',
      '"Date Range : 07/01/2025-12/31/2025"',
      'Transaction Number,Date,Description,Memo,Amount Debit,Amount Credit,Balance,Check Number,Fees  ',
      ...checking,
    ].join('\n'),
    card: ['Transaction Date,Post Date,Description,Category,Type,Amount,Memo', ...card].join('\n'),
  };
}
