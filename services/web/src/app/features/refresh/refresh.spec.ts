import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideZonelessChangeDetection } from '@angular/core';
import { provideRouter } from '@angular/router';
import { RefreshComponent } from './refresh';

describe('RefreshComponent', () => {
  let backend: HttpTestingController;
  let fixture: ReturnType<typeof TestBed.createComponent<RefreshComponent>>;

  const account = {
    accountId: 1,
    name: 'Everyday Checking',
    mask: '1234',
    accountType: 'checking',
    lastChecked: '2026-12-01',
    daysSince: 10,
    everyDays: 7,
    due: true,
    ask: 'Everyday Checking (ending 1234): download the transactions…',
  };
  const plan = {
    due: true,
    summary:
      '1 account is due for new files: Everyday Checking was last brought up to date 10 days ago. The request to paste is ready.',
    accounts: [
      account,
      { ...account, accountId: 2, name: 'Home Loan', mask: '9012', daysSince: 0, due: false },
      {
        ...account,
        accountId: 3,
        name: 'Wallet',
        mask: null,
        lastChecked: null,
        daysSince: null,
        due: false,
      },
    ],
    prompt: 'Please collect new financial files for me.\nSTAY SIGNED IN.',
  };

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        provideZonelessChangeDetection(),
        provideHttpClient(),
        provideHttpClientTesting(),
        provideRouter([]),
      ],
    });
    fixture = TestBed.createComponent(RefreshComponent);
    backend = TestBed.inject(HttpTestingController);
  });

  afterEach(() => backend.verify());

  const text = () =>
    ((fixture.nativeElement as HTMLElement).textContent ?? '').replace(/\s+/g, ' ');
  const row = (name: string) =>
    [...(fixture.nativeElement as HTMLElement).querySelectorAll('tbody tr')]
      .find((r) => r.textContent?.includes(name))
      ?.textContent?.replace(/\s+/g, ' ') ?? '';

  it('says what is due, holds the request, and gives each account its standing', () => {
    backend.expectOne('/api/v1/refresh').flush(plan);
    fixture.detectChanges();

    expect(text()).toContain('1 account is due for new files: Everyday Checking');
    const prompt = (fixture.nativeElement as HTMLElement).querySelector('textarea');
    expect(prompt?.value).toBe(plan.prompt);
    expect(row('Everyday Checking')).toContain('ending 1234');
    expect(row('Everyday Checking')).toContain('10 days ago (Dec 1, 2026)');
    expect(row('Everyday Checking')).toContain('due');
    expect(row('Home Loan')).toContain('today');
    expect(row('Home Loan')).toContain('up to date');
    expect(row('Home Loan')).not.toContain('due');
    expect(row('Wallet')).toContain('never');
    expect(row('Wallet')).toContain('nothing brought in yet');
    expect(row('Wallet')).not.toContain('ending');
  });

  const tiles = () =>
    [...(fixture.nativeElement as HTMLElement).querySelectorAll('.strip > div')].map((d) => [
      d.className,
      d.textContent?.trim(),
    ]);

  it('counts every account once, and lists what is due first', () => {
    const [due, ...rest] = plan.accounts;
    backend.expectOne('/api/v1/refresh').flush({ ...plan, accounts: [...rest, due] });
    fixture.detectChanges();
    expect(tiles()).toEqual([
      ['warn', 'Due for a new file1'],
      ['kept', 'Up to date1'],
      ['looks', 'Nothing brought in yet1'],
    ]);
    const names = [...(fixture.nativeElement as HTMLElement).querySelectorAll('tbody th')].map(
      (th) => th.firstChild?.textContent?.trim(),
    );
    expect(names).toEqual(['Everyday Checking', 'Home Loan', 'Wallet']);
  });

  it('is no caution when nothing is due', () => {
    backend
      .expectOne('/api/v1/refresh')
      .flush({ ...plan, due: false, accounts: plan.accounts.slice(1) });
    fixture.detectChanges();
    expect(tiles()[0]).toEqual(['looks', 'Due for a new file0']);
  });

  it('copies the request and says so, and says so when the browser refuses', async () => {
    backend.expectOne('/api/v1/refresh').flush(plan);
    fixture.detectChanges();
    expect(text()).not.toContain('Copied');
    const request = (fixture.nativeElement as HTMLElement).querySelector('details')!;
    expect(request.open).toBe(false);

    const writeText = vi.fn().mockResolvedValue(undefined);
    Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true });
    (fixture.nativeElement as HTMLElement)
      .querySelector<HTMLButtonElement>('.copy-row button')
      ?.click();
    await Promise.resolve();
    fixture.detectChanges();
    expect(writeText).toHaveBeenCalledWith(plan.prompt);
    expect(text()).toContain('Copied. Paste it into Cowork.');

    writeText.mockRejectedValue(new Error('denied'));
    (fixture.nativeElement as HTMLElement)
      .querySelector<HTMLButtonElement>('.copy-row button')
      ?.click();
    await Promise.resolve();
    await Promise.resolve();
    fixture.detectChanges();
    expect(text()).toContain('would not copy it');
    // The text it says to select is in sight.
    expect(request.open).toBe(true);
    expect(text()).not.toContain('Copied.');
  });

  it('with no accounts there is no request, only where to start', () => {
    backend.expectOne('/api/v1/refresh').flush({
      due: false,
      summary: 'There are no accounts to bring up to date.',
      accounts: [],
      prompt: null,
    });
    fixture.detectChanges();
    expect(text()).toContain('There are no accounts to bring up to date.');
    expect(text()).toContain('which accounts are due for a new statement');
    expect(text()).toContain('Add an account');
    expect((fixture.nativeElement as HTMLElement).querySelector('textarea')).toBeNull();
    expect(text()).not.toContain('Copy the request');
    expect(tiles()).toEqual([]);
  });

  it('a failed request is an error, never "nothing is due"', () => {
    backend.expectOne('/api/v1/refresh').flush('', { status: 500, statusText: 'Server Error' });
    fixture.detectChanges();
    expect(text()).toContain('Could not work out what is due.');
    expect(text()).not.toContain('up to date');
    expect(tiles()).toEqual([]);
    expect(text()).not.toContain('Copy the request');
  });
});
