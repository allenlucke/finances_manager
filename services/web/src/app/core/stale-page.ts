/**
 * A page opened before the app was updated asks for screen files that no longer exist.
 *
 * Each screen is fetched the first time it is opened, by a name that changes with every build.
 * After an update, a tab that was already open asks for the old name, the fetch fails, and the
 * click does nothing at all: no error, no movement. Loading the address afresh picks up the new
 * build. It is tried once per address in a short while, so a screen that is really broken shows
 * its failure and does not reload for ever.
 */
const MISSING_SCREEN =
  /dynamically imported module|importing a module script failed|loading chunk|ChunkLoadError/i;
const KEY = 'stale-page-reload';
const AGAIN_AFTER_MS = 30_000;

export function isMissingScreen(error: unknown): boolean {
  const message = error instanceof Error ? `${error.name} ${error.message}` : String(error);
  return MISSING_SCREEN.test(message);
}

/** True when the address should be loaded afresh; records that it was, so it happens once. */
export function shouldReload(url: string, store: Storage, now: number): boolean {
  const last = store.getItem(KEY);
  if (last) {
    const [lastUrl, at] = last.split('|');
    if (lastUrl === url && now - Number(at) < AGAIN_AFTER_MS) {
      return false;
    }
  }
  store.setItem(KEY, `${url}|${now}`);
  return true;
}

export function reloadIfStale(
  failure: { url: string; error: unknown },
  go: (url: string) => void = (url) => window.location.assign(url),
  store: Storage = window.sessionStorage,
  now: number = Date.now(),
): void {
  if (isMissingScreen(failure.error) && shouldReload(failure.url, store, now)) {
    go(failure.url);
  }
}
