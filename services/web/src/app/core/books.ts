import { EntityKind, LedgerEntity } from './models';

/** What each kind of books is called, in the order they are offered. */
export const BOOKS_KINDS: { value: EntityKind; label: string }[] = [
  { value: 'personal', label: 'Personal' },
  { value: 'business', label: 'Business' },
  { value: 'held', label: 'Held for someone else' },
];

/**
 * A set of books by name, wherever one is chosen. Books held for someone else say so beside the
 * name: choosing them takes money out of every household total, and a name alone does not warn of it.
 */
export function booksLabel(entity: LedgerEntity): string {
  return entity.kind === 'held' ? `${entity.name} · Held for someone else` : entity.name;
}

/** The choice that means every set of books, saying what it leaves out when it leaves any out. */
export function allBooksLabel(entities: LedgerEntity[] | null | undefined): string {
  return (entities ?? []).some((entity) => entity.kind === 'held')
    ? 'All but held for others'
    : 'All';
}
