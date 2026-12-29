import { Account, LedgerEntity } from '../../core/models';
import { groupAccounts } from './account-groups';

const account = (id: number, accountType: string, balance: number, ledgerEntityId = 1) =>
  ({ id, name: `A${id}`, accountType, balance, ledgerEntityId, active: true }) as Account;
const books = (id: number, name: string, kind: string) => ({ id, name, kind }) as LedgerEntity;

/** The household's money and somebody else's are never in one total. */
describe('groupAccounts', () => {
  const entities = [books(1, 'Home', 'personal'), books(2, 'Shop', 'business')];

  it('adds what is owned and what is owed apart, the household and the business together', () => {
    const groups = groupAccounts(
      [
        account(1, 'loan', -10),
        account(2, 'checking', 0.1),
        account(3, 'cash', 0.2, 2),
        account(4, 'something new', 7),
      ],
      entities,
    );
    expect(groups.map((g) => [g.key, g.total, g.owed])).toEqual([
      ['cash', 0.3, false],
      ['loans', -10, true],
      ['other', 7, false],
    ]);
  });

  it('keeps each set of books held for someone else to itself, whatever kind its accounts are', () => {
    const held = [...entities, books(3, 'Robin', 'held'), books(4, 'Lee', 'held')];
    const groups = groupAccounts(
      [
        account(1, 'savings', 5),
        account(2, 'savings', 40, 3),
        account(3, 'brokerage', 60, 3),
        account(4, 'savings', 9, 4),
      ],
      held,
    );
    expect(groups.map((g) => [g.name, g.total, g.held])).toEqual([
      ['Checking, savings and cash', 5, false],
      ['Robin, held for someone else', 100, true],
      ['Lee, held for someone else', 9, true],
    ]);
  });

  it('has no total without the books, and no group for a kind nobody has', () => {
    const groups = groupAccounts([account(1, 'checking', 5)], null);
    expect(groups.map((g) => [g.key, g.total])).toEqual([['cash', null]]);
    expect(groupAccounts([], entities)).toEqual([]);
  });
});
