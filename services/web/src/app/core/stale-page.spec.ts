import { isMissingScreen, reloadIfStale } from './stale-page';

describe('a page opened before an update', () => {
  const store = () => {
    const kept = new Map<string, string>();
    return {
      getItem: (k: string) => kept.get(k) ?? null,
      setItem: (k: string, v: string) => void kept.set(k, v),
    } as unknown as Storage;
  };
  const missing = new TypeError(
    'Failed to fetch dynamically imported module: http://localhost/chunk-ABC.js',
  );

  it('knows a screen file that is gone from any other failure', () => {
    expect(isMissingScreen(missing)).toBe(true);
    expect(isMissingScreen(new Error('Importing a module script failed.'))).toBe(true);
    expect(isMissingScreen(new Error('Cannot read properties of undefined'))).toBe(false);
  });

  it('loads the address the person clicked, afresh', () => {
    const went: string[] = [];
    reloadIfStale({ url: '/transactions', error: missing }, (u) => went.push(u), store(), 1000);
    expect(went).toEqual(['/transactions']);
  });

  it('tries once, so a screen that is really broken does not reload for ever', () => {
    const went: string[] = [];
    const kept = store();
    reloadIfStale({ url: '/transactions', error: missing }, (u) => went.push(u), kept, 1000);
    reloadIfStale({ url: '/transactions', error: missing }, (u) => went.push(u), kept, 2000);
    expect(went).toEqual(['/transactions']);
    // A different screen, or the same one much later, is a new update to pick up.
    reloadIfStale({ url: '/budget', error: missing }, (u) => went.push(u), kept, 3000);
    reloadIfStale({ url: '/budget', error: missing }, (u) => went.push(u), kept, 90_000);
    expect(went).toEqual(['/transactions', '/budget', '/budget']);
  });

  it('leaves any other failure alone', () => {
    const went: string[] = [];
    reloadIfStale({ url: '/x', error: new Error('boom') }, (u) => went.push(u), store(), 1);
    expect(went).toEqual([]);
  });
});
