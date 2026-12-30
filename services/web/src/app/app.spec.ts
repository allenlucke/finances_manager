import { TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { provideHttpClient } from '@angular/common/http';
import { provideHttpClientTesting, HttpTestingController } from '@angular/common/http/testing';
import { App } from './app';

describe('App', () => {
  beforeEach(async () => {
    await TestBed.configureTestingModule({
      imports: [App],
      providers: [provideRouter([]), provideHttpClient(), provideHttpClientTesting()],
    }).compileComponents();
  });

  it('creates the root component', () => {
    const fixture = TestBed.createComponent(App);
    expect(fixture.componentInstance).toBeTruthy();
  });

  it('primes CSRF on startup, before anything tries to write', () => {
    TestBed.createComponent(App);
    const httpMock = TestBed.inject(HttpTestingController);

    // Without this the very first POST — including login — would be rejected for want of a token.
    httpMock.expectOne('/api/v1/auth/csrf');
  });

  it('offers every page in the narrow-screen menu that the wide strip has', () => {
    // On a phone the strip showed three overlapping links of twelve. The menu and the strip are
    // drawn from one list, and this is what holds them to it.
    const fixture = TestBed.createComponent(App);
    const httpMock = TestBed.inject(HttpTestingController);
    httpMock.expectOne('/api/v1/auth/csrf').flush({});
    httpMock
      .expectOne('/api/v1/auth/me')
      .flush({ id: 1, email: 'owner@finances.invalid', displayName: 'Owner' });
    fixture.detectChanges();
    const root = fixture.nativeElement as HTMLElement;

    const strip = [...root.querySelectorAll('nav.nav a')].map((a) => a.textContent?.trim());
    expect(strip).toContain('Dashboard');
    expect(strip).toContain('New files');
    expect(strip).toContain('Tithing');
    expect(strip).not.toContain('Giving');
    expect(strip).toContain('Benefits');
    expect(strip.indexOf('Investments')).toBe(strip.indexOf('Markets') - 1);
    expect(strip.length).toBe(14);

    (root.querySelector('button.nav-menu') as HTMLButtonElement).click();
    fixture.detectChanges();
    const menu = [...document.querySelectorAll('.mat-mdc-menu-panel a')].map((a) =>
      a.textContent?.trim(),
    );
    expect(menu).toEqual(strip);
  });

  it('opens the assistant from the Ask button, and only for somebody signed in', async () => {
    const fixture = TestBed.createComponent(App);
    const httpMock = TestBed.inject(HttpTestingController);
    const root = fixture.nativeElement as HTMLElement;
    fixture.detectChanges();
    expect(root.querySelector('[mattooltip="Ask a question about your finances"]')).toBeNull();

    httpMock.expectOne('/api/v1/auth/csrf').flush({});
    httpMock
      .expectOne('/api/v1/auth/me')
      .flush({ id: 1, email: 'owner@finances.invalid', displayName: 'Owner' });
    fixture.detectChanges();
    const button = root.querySelector<HTMLButtonElement>(
      '[mattooltip="Ask a question about your finances"]',
    )!;
    expect(button.textContent).toContain('Ask');
    expect(root.querySelector('app-assistant-panel')).toBeNull();

    button.click();
    fixture.detectChanges();
    httpMock.expectOne('/api/v1/assistant/status').flush({ state: 'ready', message: 'Ready.' });
    expect(root.querySelector('app-assistant-panel textarea')).not.toBeNull();

    root.querySelector<HTMLButtonElement>('[aria-label="Close the assistant"]')!.click();
    fixture.detectChanges();
    expect(root.querySelector('app-assistant-panel')).toBeNull();
  });
});
