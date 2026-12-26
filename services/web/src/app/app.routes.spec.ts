import { Component, provideZonelessChangeDetection } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { Router, provideRouter } from '@angular/router';
import { routes } from './app.routes';

@Component({ template: '' })
class Blank {}

/** The real table, with every screen swapped for an empty one: only the addresses are under test. */
describe('routes', () => {
  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        provideZonelessChangeDetection(),
        provideRouter(
          routes.map((route) =>
            route.loadComponent ? { ...route, canActivate: [], loadComponent: () => Blank } : route,
          ),
        ),
      ],
    });
  });

  it('the tithing screen is at /tithing, and its old address still leads there', async () => {
    const router = TestBed.inject(Router);
    await router.navigateByUrl('/giving');
    expect(router.url).toBe('/tithing');
    expect(routes.find((r) => r.path === 'tithing')?.title).toBe('Tithing · Finances');
  });

  it('an account has an address of its own', async () => {
    const router = TestBed.inject(Router);
    await router.navigateByUrl('/accounts/12');
    expect(router.url).toBe('/accounts/12');
  });

  it("a symbol has one too, and a crypto pair's slash stays inside it", async () => {
    const router = TestBed.inject(Router);
    for (const [symbol, url] of [
      ['AAPL', '/markets/AAPL'],
      ['BTC/USD', '/markets/BTC%2FUSD'],
    ]) {
      await router.navigate(['/markets', symbol]);
      expect(router.url).toBe(url);
      expect(router.routerState.snapshot.root.firstChild?.paramMap.get('symbol')).toBe(symbol);
      expect(router.routerState.snapshot.root.firstChild?.title).toBe(`${symbol} · Finances`);
    }
  });
});
