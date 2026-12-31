import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { provideRouter } from '@angular/router';
import { MatSnackBar } from '@angular/material/snack-bar';
import { NotificationSettingsComponent } from './notification-settings';

/** The settings arrive before the form claims anything, save as numbers, and a missing channel is said. */
describe('NotificationSettingsComponent', () => {
  let backend: HttpTestingController;
  let fixture: ReturnType<typeof TestBed.createComponent<NotificationSettingsComponent>>;
  let component: Record<string, any>;

  const text = () =>
    ((fixture.nativeElement as HTMLElement).textContent ?? '').replace(/\s+/g, ' ');
  const settings = {
    digestEnabled: true,
    briefs: [
      { slot: 1, at: '08:30:00', on: true },
      { slot: 2, at: '12:00:00', on: true },
      { slot: 3, at: '16:30:00', on: false },
    ],
    staleAfterDays: 35,
    draftWaitHours: 24,
    quietWhenEmpty: true,
    alertCap: 3,
    notifierConfigured: true,
    channels: [
      { name: 'ntfy', configured: false },
      { name: 'Slack', configured: true },
    ],
  };
  const none = settings.channels.map((c) => ({ ...c, configured: false }));
  const element = () => fixture.nativeElement as HTMLElement;

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        provideZonelessChangeDetection(),
        provideHttpClient(),
        provideHttpClientTesting(),
        provideRouter([]),
      ],
    });
    fixture = TestBed.createComponent(NotificationSettingsComponent);
    component = fixture.componentInstance as unknown as Record<string, any>;
    backend = TestBed.inject(HttpTestingController);
  });

  afterEach(() => backend.verify());

  it('fills the form from the saved settings and saves them back as numbers', () => {
    backend.expectOne('/api/v1/digest/settings').flush(settings);
    fixture.detectChanges();

    expect(component['form'].getRawValue()).toEqual({
      digestEnabled: true,
      briefs: [
        { slot: 1, at: '08:30', on: true },
        { slot: 2, at: '12:00', on: true },
        { slot: 3, at: '16:30', on: false },
      ],
      staleAfterDays: '35',
      draftWaitHours: '24',
      quietWhenEmpty: true,
      alertCap: '3',
    });
    // Read off the screen: three times, each with its switch, the third one off.
    const times = [...element().querySelectorAll<HTMLInputElement>('input[type="time"]')];
    expect(times.map((t) => t.value)).toEqual(['08:30', '12:00', '16:30']);
    const switches = [
      ...element().querySelectorAll<HTMLButtonElement>('.brief-time [role="switch"]'),
    ];
    expect(switches.map((s) => s.getAttribute('aria-checked'))).toEqual(['true', 'true', 'false']);
    expect(text()).toContain('Price alerts on their own');

    switches[1].click();
    times[0].value = '06:15';
    times[0].dispatchEvent(new Event('input'));
    component['form'].patchValue({ staleAfterDays: '45', alertCap: '5' });
    component['save']();

    const request = backend.expectOne('/api/v1/digest/settings');
    expect(request.request.method).toBe('PUT');
    expect(request.request.body).toEqual({
      digestEnabled: true,
      briefs: [
        { slot: 1, at: '06:15', on: true },
        { slot: 2, at: '12:00', on: false },
        { slot: 3, at: '16:30', on: false },
      ],
      staleAfterDays: 45,
      draftWaitHours: 24,
      quietWhenEmpty: true,
      alertCap: 5,
    });
    request.flush(settings);
  });

  it('a refusal to save is said in the server’s words, and gone after a save that works', () => {
    backend.expectOne('/api/v1/digest/settings').flush(settings);
    fixture.detectChanges();
    expect(element().querySelector('[role="alert"]')).toBeNull();

    component['save']();
    backend
      .expectOne('/api/v1/digest/settings')
      .flush(
        { detail: 'Two briefs are set for 12:00 PM.' },
        { status: 422, statusText: 'Unprocessable' },
      );
    fixture.detectChanges();
    expect(element().querySelector('[role="alert"]')?.textContent).toContain(
      'Two briefs are set for 12:00 PM.',
    );

    component['save']();
    backend.expectOne('/api/v1/digest/settings').flush(settings);
    fixture.detectChanges();
    expect(element().querySelector('[role="alert"]')).toBeNull();
  });

  it('a test send with no channel set up any more says it is kept here, and not as a failure', () => {
    const said = vi.spyOn(TestBed.inject(MatSnackBar), 'open');
    backend.expectOne('/api/v1/digest/settings').flush(settings);
    fixture.detectChanges();

    component['sendTest']();
    backend.expectOne('/api/v1/digest/send').flush({
      id: 1,
      forDate: '2026-09-26',
      ranAt: '2026-09-26T12:00:00Z',
      manual: true,
      items: 0,
      sent: false,
      deliveryError: null,
      noChannel: true,
      body: 'All quiet: nothing needs a look.',
    });
    fixture.detectChanges();

    backend.expectOne('/api/v1/briefs/unread').flush({ count: 1, newest: null });
    expect(said.mock.calls[0][0]).toBe('Kept on the Briefs page. No channel is set up.');
    expect(element().querySelector('[role="alert"]')).toBeNull();
  });

  it('a brief one channel took and another did not says both, and the unread are counted again', () => {
    backend.expectOne('/api/v1/digest/settings').flush(settings);
    fixture.detectChanges();

    component['sendTest']();
    backend.expectOne('/api/v1/digest/send').flush({
      sent: true,
      deliveryError: 'Slack answered 500; ntfy took it',
    });
    fixture.detectChanges();

    expect(element().querySelector('[role="alert"]')?.textContent).toContain(
      'Sent, but Slack answered 500; ntfy took it',
    );
    backend.expectOne('/api/v1/briefs/unread').flush({ count: 1, newest: null });
  });

  it('with no channel it says so, says what would set one up, and offers no test', () => {
    backend
      .expectOne('/api/v1/digest/settings')
      .flush({ ...settings, notifierConfigured: false, channels: none });
    fixture.detectChanges();

    expect(text()).toContain('No channel is set up');
    expect(text()).toContain('Nothing is sent anywhere, and nothing is lost');
    expect(element().querySelector('a[href="/briefs"]')?.textContent).toBe('Briefs page');
    expect(text()).toContain('NTFY_URL');
    expect(text()).toContain('SLACK_WEBHOOK_URL');
    expect(text()).toMatch(/ntfy: ?not set up.*Slack: ?not set up/);
    expect(text()).not.toContain('Send a test now');
    expect(text()).not.toContain('sent through');
    // What counts as stale still shapes the dashboard's list, so it can still be changed.
    expect(text()).toContain('Account is stale after');
  });

  it('with a channel it names it, offers a test and says nothing about setting one up', () => {
    backend.expectOne('/api/v1/digest/settings').flush(settings);
    fixture.detectChanges();

    expect(text()).toContain('Send a test now');
    expect(text()).toContain('up to three briefs a day, sent through Slack');
    expect(text()).toMatch(/ntfy: ?not set up.*Slack: ?set up/);
    expect(text()).not.toContain('No channel is set up');
    expect(text()).not.toContain('NTFY_URL');
    expect(text()).not.toContain('SLACK_WEBHOOK_URL');
  });

  it('says nothing about channels before it knows of any', () => {
    fixture.detectChanges();
    expect(text()).not.toContain('sent through');
    expect(text()).not.toContain('No channel is set up');
    backend.expectOne('/api/v1/digest/settings').flush(settings);
  });

  it('a failed load is a sentence, not a form of defaults', () => {
    backend.expectOne('/api/v1/digest/settings').flush(null, { status: 500, statusText: 'Error' });
    fixture.detectChanges();

    expect(text()).toContain('Could not load the notification settings');
    expect((fixture.nativeElement as HTMLElement).querySelector('details')!.open).toBe(true);
    expect((fixture.nativeElement as HTMLElement).querySelector('form')).toBeNull();
  });
});
