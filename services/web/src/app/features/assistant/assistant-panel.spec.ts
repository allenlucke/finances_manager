import { Component, inject, signal } from '@angular/core';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { HttpEventType, provideHttpClient } from '@angular/common/http';
import {
  HttpTestingController,
  TestRequest,
  provideHttpClientTesting,
} from '@angular/common/http/testing';
import { Router, provideRouter } from '@angular/router';
import { Assistant, CUT_OFF } from '../../core/assistant';
import { Auth } from '../../core/auth';
import { ScreenContext } from '../../core/screen-context';
import { AssistantPanelComponent } from './assistant-panel';
import { answerAsked, asked as question } from '../../shared/ask-first.testing';

@Component({ template: '' })
class ScreenStub {}

describe('AssistantPanelComponent', () => {
  let http: HttpTestingController;
  let fixture: ComponentFixture<AssistantPanelComponent>;
  let assistant: Assistant;
  let root: HTMLElement;
  let sent: string;
  let authState: ReturnType<typeof signal<string>>;

  beforeEach(async () => {
    authState = signal('signed-in');
    TestBed.configureTestingModule({
      providers: [
        { provide: Auth, useValue: { state: authState } },
        provideRouter([
          { path: 'strategies', title: 'Strategies · Finances', component: ScreenStub },
          { path: 'budget', title: 'Budget · Finances', component: ScreenStub },
        ]),
        provideHttpClient(),
        provideHttpClientTesting(),
      ],
    });
    http = TestBed.inject(HttpTestingController);
    assistant = TestBed.inject(Assistant);
    await TestBed.inject(Router).navigateByUrl('/budget');
    fixture = TestBed.createComponent(AssistantPanelComponent);
    root = fixture.nativeElement as HTMLElement;
    sent = '';
  });

  afterEach(() => http.verify());

  const settle = async () => {
    await fixture.whenStable();
    fixture.detectChanges();
  };

  const opened = async (state = 'ready', message = 'Ready.') => {
    assistant.show();
    await settle();
    http.expectOne('/api/v1/assistant/status').flush({ state, message });
    await settle();
  };

  const button = (name: string) =>
    [...root.querySelectorAll('button')].find(
      (b) => b.textContent?.trim() === name || b.getAttribute('aria-label') === name,
    );

  const ask = async (question: string): Promise<TestRequest> => {
    const box = root.querySelector('textarea')!;
    box.value = question;
    box.dispatchEvent(new Event('input'));
    await settle();
    button('Send')!.click();
    await settle();
    return http.expectOne('/api/v1/assistant/ask');
  };

  /** What the browser is given: everything so far, each time more arrives. */
  const arrives = async (request: TestRequest, ...parts: string[]) => {
    for (const part of parts) {
      sent += part;
      request.event({
        type: HttpEventType.DownloadProgress,
        loaded: sent.length,
        partialText: sent,
      } as never);
    }
    await settle();
  };

  const line = (event: object) => JSON.stringify(event) + '\n';
  const STARTED = line({ type: 'started', conversationId: 4 });

  it.each([
    ['not-configured', 'The assistant is not set up yet. Run make assistant-token.'],
    ['not-running', 'The assistant is not running. Start it with make assistant.'],
    ['not-signed-in', 'Claude Code is not signed in on this Mac. Run: claude auth login'],
    ['no-claude', 'Claude Code was not found on this Mac.'],
    ['problem', 'The assistant did not answer.'],
  ])('says what is wrong when it is %s, and offers to look again', async (state, message) => {
    await opened(state, message);

    expect(root.textContent).toContain(message);
    expect(button('Send')!.disabled).toBe(true);
    expect(root.querySelector('.starters')).toBeNull();

    button('Check again')!.click();
    http.expectOne('/api/v1/assistant/status').flush({ state: 'ready', message: 'Ready.' });
    await settle();
    expect(root.textContent).not.toContain(message);
    expect(root.querySelector('.not-ready')).toBeNull();
  });

  it('a status that could not be had is an error, and not "not ready"', async () => {
    assistant.show();
    await settle();
    expect(root.textContent).toContain('Checking whether the assistant is ready');
    http
      .expectOne('/api/v1/assistant/status')
      .flush('', { status: 500, statusText: 'Server Error' });
    await settle();

    expect(root.querySelector('[role=alert]')!.textContent).toContain(
      'Could not check whether the assistant is ready.',
    );
    expect(root.querySelector('.not-ready')).toBeNull();
  });

  it('offers questions for the screen, and changes them with it', async () => {
    await opened();
    expect(root.textContent).toContain('Which categories are over their budget this month?');

    await TestBed.inject(Router).navigateByUrl('/strategies');
    await settle();
    expect(root.textContent).toContain('What have we tested and what did we learn?');
    expect(root.textContent).toContain('What would be worth testing next, and why?');
    expect(root.textContent).not.toContain('over their budget');
  });

  it('shows what it is doing, then the words as they come, then the finished answer', async () => {
    await TestBed.inject(Router).navigateByUrl('/strategies');
    TestBed.runInInjectionContext(() =>
      inject(ScreenContext).describe(() => ({ 'backtest shown': 7, search: '' })),
    );
    await opened();
    const request = await ask('What did we learn?');

    expect(request.request.body).toEqual({
      conversationId: null,
      message: 'What did we learn?',
      context: { route: '/strategies', screen: 'Strategies', filters: { 'backtest shown': '7' } },
    });
    expect(root.querySelector('.person')!.textContent).toContain('What did we learn?');
    expect(root.querySelector('.status')!.textContent).toContain('Asking…');

    await arrives(request, STARTED, line({ type: 'status', text: 'Reading a backtest' }));
    expect(root.querySelector('.status')!.textContent).toContain('Reading a backtest…');
    expect(button('Stop')).toBeTruthy();
    expect(button('Send')).toBeUndefined();

    // A line cut in two is not read until the rest of it is there.
    await arrives(request, line({ type: 'text', text: 'It made **4.1%**' }), '{"type":"te');
    expect(root.querySelector('app-answer-text strong')!.textContent).toBe('4.1%');
    await arrives(request, 'xt","text":", and holding made 9%."}\n', line({ type: 'ping' }));
    expect(root.querySelector('app-answer-text')!.textContent).toContain('and holding made 9%.');

    const done = { type: 'done', conversationId: 4, tools: ['backtest_detail', 'giving'] };
    request.flush(sent + line(done));
    await settle();
    expect(root.querySelector('.status')).toBeNull();
    expect(root.textContent).toContain('Read from: backtest detail, tithing');
    expect(root.querySelector('.answer [role=alert]')).toBeNull();

    const next = await ask('And before that?');
    expect(next.request.body.conversationId).toBe(4);
    next.flush(line(done));
  });

  it('never makes markup of what an answer says', async () => {
    await opened();
    const request = await ask('Hello');
    const text = '<b id="bad">x</b> [here](javascript:alert(1)) https://example.invalid';
    await arrives(request, STARTED, line({ type: 'text', text }));

    expect(root.querySelector('#bad')).toBeNull();
    expect(root.querySelector('.answer a')).toBeNull();
    expect(root.querySelector('.answer')!.textContent).toContain(text);
    request.flush(sent + line({ type: 'done', conversationId: 4, tools: [] }));
  });

  it('keeps what had arrived when it fails, and says why', async () => {
    await opened();
    const request = await ask('Hello');
    request.flush(
      STARTED +
        line({ type: 'text', text: 'So far' }) +
        line({ type: 'error', message: 'That took too long and was stopped.' }),
    );
    await settle();

    const answer = root.querySelector('.answer')!;
    expect(answer.textContent).toContain('So far');
    expect(answer.querySelector('[role=alert]')!.textContent).toBe(
      'That took too long and was stopped.',
    );
  });

  it('an answer that just ends is not passed off as a whole one', async () => {
    await opened();
    const request = await ask('Hello');
    request.flush(STARTED + line({ type: 'text', text: 'So' }));
    await settle();

    expect(root.querySelector('.answer [role=alert]')!.textContent).toBe(CUT_OFF);
  });

  it('a refusal says why and gives the question back', async () => {
    await opened();
    const request = await ask('One more?');
    const detail = 'That is 30 questions in an hour. You can ask again in 12 minutes.';
    request.flush(JSON.stringify({ detail }), { status: 429, statusText: 'Too Many Requests' });
    await settle();

    expect(root.querySelector('footer [role=alert]')!.textContent).toBe(detail);
    expect(root.querySelector('textarea')!.value).toBe('One more?');
    expect(root.querySelector('.person')).toBeNull();
  });

  it('Stop hangs up, and says so', async () => {
    await opened();
    const request = await ask('Everything?');
    await arrives(request, STARTED, line({ type: 'text', text: 'Half' }));

    button('Stop')!.click();
    await settle();

    expect(request.cancelled).toBe(true);
    expect(root.querySelector('.answer')!.textContent).toContain('Half');
    expect(root.textContent).toContain('You stopped this answer.');
    expect(button('Send')).toBeTruthy();
  });

  it('"Ask about this" opens with the question typed, and sends nothing by itself', async () => {
    assistant.askAbout('finding', 'budget:3', 'Groceries is $40.00 over.');
    await settle();
    http.expectOne('/api/v1/assistant/status').flush({ state: 'ready', message: 'Ready.' });
    await settle();

    const box = root.querySelector('textarea')!;
    expect(box.value).toBe(
      'What is behind this, and what should I do about it? "Groceries is $40.00 over."',
    );
    http.expectNone('/api/v1/assistant/ask');

    const request = await ask('Is that normal?');
    expect(request.request.body.context.about).toEqual({
      kind: 'finding',
      id: 'budget:3',
      what: 'Groceries is $40.00 over.',
    });
    request.flush(line({ type: 'done', conversationId: 4, tools: [] }));
  });

  it('lists past conversations, opens one, and goes on with it', async () => {
    await opened();
    button('Past')!.click();
    await settle();
    http.expectOne('/api/v1/assistant/conversations').flush([
      {
        id: 9,
        title: 'Groceries',
        createdAt: '2026-01-02T00:00:00Z',
        updatedAt: '2026-01-02T00:00:00Z',
      },
    ]);
    await settle();
    (root.querySelector('.past .plain') as HTMLButtonElement).click();
    await settle();
    http.expectOne('/api/v1/assistant/conversations/9').flush({
      id: 9,
      title: 'Groceries',
      messages: [
        { role: 'person', text: 'How much?', tools: [], outcome: null, error: null },
        { role: 'assistant', text: 'A lot.', tools: [], outcome: 'answered', error: null },
      ],
    });
    await settle();

    expect(root.querySelector('.person')!.textContent).toContain('How much?');
    expect(root.querySelector('app-answer-text')!.textContent).toContain('A lot.');
    const request = await ask('Why?');
    expect(request.request.body.conversationId).toBe(9);
    request.flush(line({ type: 'done', conversationId: 9, tools: [] }));
    await settle();

    // Deleting the one on the screen leaves the person in the list, where they were.
    button('Past')!.click();
    await settle();
    http.expectOne('/api/v1/assistant/conversations').flush([
      {
        id: 9,
        title: 'Groceries',
        createdAt: '2026-01-02T00:00:00Z',
        updatedAt: '2026-01-02T00:00:00Z',
      },
    ]);
    await settle();
    button('Delete Groceries')!.click();
    await settle();
    answerAsked('yes');
    http.expectOne({ method: 'DELETE', url: '/api/v1/assistant/conversations/9' }).flush(null);
    http.expectOne('/api/v1/assistant/conversations').flush([]);
    await settle();
    expect(root.textContent).toContain('No past conversations yet.');
    expect(assistant.conversationId()).toBeNull();
  });

  it('no past conversations and a list that failed are different things', async () => {
    await opened();
    button('Past')!.click();
    await settle();
    http.expectOne('/api/v1/assistant/conversations').flush([]);
    await settle();
    expect(root.textContent).toContain('No past conversations yet.');

    button('Back')!.click();
    await settle();
    button('Past')!.click();
    await settle();
    http
      .expectOne('/api/v1/assistant/conversations')
      .flush('', { status: 500, statusText: 'Server Error' });
    await settle();
    expect(root.textContent).toContain('Could not load past conversations.');
    expect(root.textContent).not.toContain('No past conversations yet.');
  });

  it('asks before deleting a conversation', async () => {
    await opened();
    button('Past')!.click();
    await settle();
    const list = [
      {
        id: 9,
        title: 'Groceries',
        createdAt: '2026-01-02T00:00:00Z',
        updatedAt: '2026-01-02T00:00:00Z',
      },
    ];
    http.expectOne('/api/v1/assistant/conversations').flush(list);
    await settle();
    button('Delete Groceries')!.click();
    await settle();
    expect(question()).toContain('Delete this conversation? "Groceries"');
    expect(question()).toContain('keeps its own copy');
    answerAsked('keep');
    http.expectNone((r) => r.method === 'DELETE');

    button('Delete Groceries')!.click();
    answerAsked('yes');
    http.expectOne({ method: 'DELETE', url: '/api/v1/assistant/conversations/9' }).flush(null);
    http.expectOne('/api/v1/assistant/conversations').flush([]);
    await settle();
    expect(root.textContent).toContain('No past conversations yet.');
  });

  it('signing out stops the answer and forgets the conversation', async () => {
    await opened();
    const request = await ask('Private');
    authState.set('anonymous');
    await settle();

    expect(request.cancelled).toBe(true);
    expect(assistant.messages()).toEqual([]);
    expect(assistant.open()).toBe(false);
  });
});
