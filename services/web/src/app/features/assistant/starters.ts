const COMMON = ['What needs my attention right now?', 'Where did the money go last month?'];

/** Questions to begin with, for the screen the person is on. By the first part of the address. */
const STARTERS: Record<string, string[]> = {
  dashboard: [
    'What changed this week?',
    'What needs my attention right now?',
    'How has my net worth moved, and why?',
  ],
  transactions: [
    'Where did the money go last month?',
    'What were my largest purchases this month?',
    'What is still waiting for a category?',
  ],
  accounts: [
    'Which accounts are out of date?',
    'Do my statements agree with the ledger?',
    'How much of what I have is cash?',
  ],
  budget: [
    'Which categories are over their budget this month?',
    'What would a realistic budget look like, from what I really spend?',
    'Which category grew the most lately?',
  ],
  tithing: [
    'How is my tithing worked out?',
    'Am I behind on tithing, and by how much?',
    'What counts toward tithing, and what does not?',
  ],
  cashflow: [
    'What bills are coming up?',
    'Which subscriptions am I paying for?',
    'How long would my cash last?',
  ],
  benefits: [
    'What is our deductible?',
    'What do our benefits cost each paycheck?',
    'Which benefits start or end soon?',
  ],
  reports: [
    'What stands out about this year?',
    'What did the business bring in and spend this year?',
    'How does this year compare with last year?',
  ],
  trends: [
    'What is spending trending toward?',
    'How much do I keep in a typical month?',
    'Which months were unusual, and why?',
  ],
  investments: [
    'How much of our investments is in single companies?',
    'Which taxable holdings are worth less than was paid for them?',
    'How much cash is sitting in our investment accounts?',
  ],
  markets: [
    'How are my holdings doing at the latest prices?',
    'Which holdings have no price, and why?',
    'Have any of my alerts fired?',
  ],
  strategies: [
    'What have we tested and what did we learn?',
    'What would be worth testing next, and why?',
    'Has anything beaten holding?',
  ],
  'new-files': ['Which accounts need new files?', 'What have I not brought in for a while?'],
  import: [
    'Did my last imports miss anything?',
    'What is still waiting for a category?',
    'Do my statements agree with the ledger?',
  ],
};

export function startersFor(route: string): string[] {
  return STARTERS[route.split('/')[1] ?? ''] ?? COMMON;
}
