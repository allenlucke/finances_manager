import { allBooksLabel, booksLabel } from './books';
import { LedgerEntity } from './models';

describe('booksLabel', () => {
  const home: LedgerEntity = { id: 1, name: 'Personal', kind: 'personal', active: true };
  const held: LedgerEntity = { id: 2, name: 'Children', kind: 'held', active: true };

  it('says when books are held for someone else, and only then', () => {
    expect(booksLabel(held)).toBe('Children · Held for someone else');
    expect(booksLabel(home)).toBe('Personal');
  });

  it('"All" says what it leaves out, when it leaves anything out', () => {
    expect(allBooksLabel([home, held])).toBe('All but held for others');
    expect(allBooksLabel([home])).toBe('All');
    expect(allBooksLabel(null)).toBe('All');
  });
});
