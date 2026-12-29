import { Account, LedgerEntity } from '../../core/models';
import { sumMoney } from '../../core/money';

/** Accounts of one kind, or of one set of books that is held for someone else. */
export interface AccountGroup {
  key: string;
  name: string;
  /** Whether what is in it is owed. */
  owed: boolean;
  /** Not the household's, and so in none of its totals. */
  held: boolean;
  /** The open ones first, as the server lists them. */
  accounts: Account[];
  /** Null while it is not known whose the accounts are. */
  total: number | null;
}

const KINDS = [
  {
    key: 'cash',
    name: 'Checking, savings and cash',
    types: ['checking', 'savings', 'cash'],
    owed: false,
  },
  { key: 'investments', name: 'Investments', types: ['brokerage'], owed: false },
  { key: 'retirement', name: 'Retirement', types: ['retirement'], owed: false },
  { key: 'property', name: 'Property', types: ['property'], owed: false },
  { key: 'cards', name: 'Credit cards', types: ['credit_card'], owed: true },
  { key: 'loans', name: 'Loans and mortgages', types: ['loan'], owed: true },
];

/**
 * What is owned and then what is owed, by kind, and after them each set of books held for someone
 * else. A total never has both the household's money and somebody else's in it, so without the sets of
 * books, which say whose an account is, there is no total. A closed account is in its group and its
 * total, because net worth has it too.
 */
export function groupAccounts(
  accounts: Account[],
  entities: LedgerEntity[] | null,
): AccountGroup[] {
  const held = (entities ?? []).filter((e) => e.kind === 'held');
  const theirs = new Set(held.map((e) => e.id));
  const ours = accounts.filter((a) => !theirs.has(a.ledgerEntityId));
  const known = new Set(KINDS.flatMap((k) => k.types));
  const group = (from: Omit<AccountGroup, 'total'>): AccountGroup => ({
    ...from,
    total: entities === null ? null : sumMoney(from.accounts.map((a) => a.balance)),
  });
  return [
    ...KINDS.map((k) =>
      group({
        key: k.key,
        name: k.name,
        owed: k.owed,
        held: false,
        accounts: ours.filter((a) => k.types.includes(a.accountType)),
      }),
    ),
    group({
      key: 'other',
      name: 'Other accounts',
      owed: false,
      held: false,
      accounts: ours.filter((a) => !known.has(a.accountType)),
    }),
    ...held.map((e) =>
      group({
        key: `held-${e.id}`,
        name: `${e.name}, held for someone else`,
        owed: false,
        held: true,
        accounts: accounts.filter((a) => a.ledgerEntityId === e.id),
      }),
    ),
  ].filter((g) => g.accounts.length > 0);
}
