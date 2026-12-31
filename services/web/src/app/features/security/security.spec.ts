import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { provideRouter } from '@angular/router';
import { SecurityComponent } from './security';
import { answerAsked, asked as question } from '../../shared/ask-first.testing';

/**
 * The security page states, in its own voice, how the account signs in. It must never say
 * "passphrase only" without having checked — not on a failed request, and not in the moment
 * before the answer lands. Every assertion here reads the DOM.
 */
describe('SecurityComponent', () => {
  let backend: HttpTestingController;
  let fixture: ReturnType<typeof TestBed.createComponent<SecurityComponent>>;

  const settle = () => new Promise((resolve) => setTimeout(resolve));
  const component = () => fixture.componentInstance as unknown as Record<string, any>;
  const text = () => (fixture.nativeElement as HTMLElement).textContent ?? '';

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        provideZonelessChangeDetection(),
        provideHttpClient(),
        provideHttpClientTesting(),
        provideRouter([]),
      ],
    });
    fixture = TestBed.createComponent(SecurityComponent);
    backend = TestBed.inject(HttpTestingController);
  });

  afterEach(() => {
    // The notification card is a child; its one request is not this spec's concern.
    backend
      .match((r) => r.url.startsWith('/api/v1/digest') || r.url.startsWith('/api/v1/system'))
      .forEach((r) => r.flush(null, { status: 500, statusText: 'Error' }));
    backend.verify();
  });

  it('does not claim "passphrase only" before the list has arrived', () => {
    fixture.detectChanges();

    expect(text()).toContain('Checking');
    expect(text()).not.toContain('Passphrase only');
    backend.expectOne('/api/v1/passkeys').flush([]);
  });

  it('does not claim "passphrase only" when it could not check', async () => {
    backend.expectOne('/api/v1/passkeys').flush(null, { status: 500, statusText: 'Error' });
    await settle();
    fixture.detectChanges();

    // Once: the card used to say it as its subtitle and again underneath.
    expect(text().split('Could not check which passkeys are registered')).toHaveLength(2);
    expect(text()).not.toContain('Passphrase only');
    expect(text()).not.toContain('No passkeys registered');
  });

  it('says "passphrase only" once it knows there are none', async () => {
    backend.expectOne('/api/v1/passkeys').flush([]);
    await settle();
    fixture.detectChanges();

    expect(text()).toContain('Passphrase only');
    expect(text()).toContain('No passkeys registered');
  });

  it('says both factors are required, and whether a passkey survives losing the device', async () => {
    backend.expectOne('/api/v1/passkeys').flush([
      {
        credentialId: 'abc',
        label: 'MacBook Touch ID',
        created: '2026-09-01T00:00:00Z',
        lastUsed: null,
        backedUp: false,
      },
    ]);
    await settle();
    fixture.detectChanges();

    expect(text()).toContain('Passphrase and a passkey are both required');
    // As text, not a tooltip: the answer to "will I lose this" must reach keyboard and
    // screen-reader users too.
    expect(text()).toContain('bound to this device');
  });

  const fold = (name: string) =>
    [...(fixture.nativeElement as HTMLElement).querySelectorAll('details')].find(
      (d) => d.querySelector('h2')?.textContent?.trim() === name,
    )!;

  it('opens the form for a first passkey, and folds it once there is one', async () => {
    fixture.detectChanges();
    expect(fold('Add a passkey').open).toBe(false);
    backend.expectOne('/api/v1/passkeys').flush([]);
    await settle();
    fixture.detectChanges();
    expect(fold('Add a passkey').open).toBe(true);
    expect(fold('Passphrase').open).toBe(false);

    component()['items'].set([{ credentialId: 'abc', label: 'Laptop', created: '2026-09-01' }]);
    fixture.detectChanges();
    expect(fold('Add a passkey').open).toBe(false);
  });

  it('a passkey is removed from its menu', async () => {
    const one = { created: '2026-09-01T00:00:00Z', lastUsed: null, backedUp: true };
    backend.expectOne('/api/v1/passkeys').flush([
      { ...one, credentialId: 'abc', label: 'Laptop' },
      { ...one, credentialId: 'def', label: 'Phone' },
    ]);
    await settle();
    fixture.detectChanges();
    (fixture.nativeElement as HTMLElement)
      .querySelector<HTMLButtonElement>('[aria-label="More for Phone"]')!
      .click();
    fixture.detectChanges();
    const items = [...document.querySelectorAll<HTMLButtonElement>('.mat-mdc-menu-panel button')];
    expect(items.map((b) => b.textContent?.trim())).toEqual(['Remove this passkey']);
    items[0].click();
    expect(question()).toContain('Remove the passkey "Phone"? Added');
    expect(question()).toContain('You can still sign in with the other one');
    expect(question()).not.toContain('only passkey');
    answerAsked('keep');
    backend.expectNone((r) => r.method === 'DELETE');

    component()['askToRemove'](component()['items']()[1]);
    answerAsked('yes');
    backend.expectOne({ method: 'DELETE', url: '/api/v1/passkeys/def' }).flush(null);
    await settle();
    backend.expectOne('/api/v1/passkeys').flush([{ ...one, credentialId: 'abc', label: 'Laptop' }]);
    await settle();
    fixture.detectChanges();
    expect(text()).not.toContain('Phone');

    // The last one changes how the account signs in, and says so.
    component()['askToRemove'](component()['items']()[0]);
    expect(question()).toContain(
      'This is your only passkey. Without it this account signs in with the passphrase alone.',
    );
    answerAsked('keep');
    backend.expectNone((r) => r.method === 'DELETE');
  });

  it('a mismatched new passphrase is said in text, and nothing is sent', () => {
    backend.expectOne('/api/v1/passkeys').flush([]);
    fixture.detectChanges();
    const component = fixture.componentInstance as unknown as Record<string, any>;
    component['passphraseForm'].setValue({
      current: 'the-current-passphrase',
      next: 'a-new-passphrase-that-is-long',
      confirm: 'a-different-one-entirely',
    });
    fixture.detectChanges();

    component['changePassphrase']();
    fixture.detectChanges();

    expect(text()).toContain('The two new passphrases do not match.');
    backend.expectNone('/api/v1/auth/password');
  });

  it('a refused change shows the server’s sentence; a good one clears it', () => {
    backend.expectOne('/api/v1/passkeys').flush([]);
    fixture.detectChanges();
    const component = fixture.componentInstance as unknown as Record<string, any>;
    component['passphraseForm'].setValue({
      current: 'wrong-current-passphrase',
      next: 'a-new-passphrase-that-is-long',
      confirm: 'a-new-passphrase-that-is-long',
    });

    component['changePassphrase']();
    backend
      .expectOne('/api/v1/auth/password')
      .flush(
        { detail: 'The current passphrase was not accepted.' },
        { status: 422, statusText: 'Unprocessable' },
      );
    fixture.detectChanges();
    expect(text()).toContain('The current passphrase was not accepted.');

    component['passphraseForm'].setValue({
      current: 'the-right-current-one',
      next: 'a-new-passphrase-that-is-long',
      confirm: 'a-new-passphrase-that-is-long',
    });
    component['changePassphrase']();
    const request = backend.expectOne('/api/v1/auth/password');
    expect(request.request.body).toEqual({
      currentPassword: 'the-right-current-one',
      newPassword: 'a-new-passphrase-that-is-long',
    });
    request.flush(null, { status: 204, statusText: 'No Content' });
    fixture.detectChanges();
    expect(text()).not.toContain('was not accepted');
  });
});
