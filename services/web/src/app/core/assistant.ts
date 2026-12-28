import { HttpErrorResponse } from '@angular/common/http';
import { Injectable, computed, effect, inject, signal, untracked } from '@angular/core';
import { Subscription } from 'rxjs';
import { ApiClient } from './api';
import {
  AskKind,
  AskedAbout,
  AssistantConversation,
  AssistantEvent,
  AssistantMessage,
  AssistantStatus,
  AssistantThread,
} from './assistant-models';
import { Auth } from './auth';
import { LoadState } from './load-state';
import { ScreenContext } from './screen-context';

export const CUT_OFF = 'The answer stopped before it was finished. Try again.';

/** The longest thing "Ask about this" sends of what it is about. The server bounds the whole. */
const WHAT_LIMIT = 1200;

/** What "Ask about this" puts in the box for each kind of thing. Always there to be edited. */
const QUESTIONS: Record<AskKind, (what: string) => string> = {
  finding: (what) => `What is behind this, and what should I do about it? "${what}"`,
  transaction: (what) => `What can you tell me about this transaction? "${what}"`,
  backtest: (what) => `What did this test show, and what should I doubt about it? "${what}"`,
  recurring: (what) => `What do you know about this recurring charge? "${what}"`,
  category: (what) => `How is ${what} going, compared with its budget and with other months?`,
  import: (what) => `What do these notes from the import mean, and is anything missing? "${what}"`,
  benefit: (what) => `What does the record say about this benefit? "${what}"`,
};

/** The answer being written now. */
export interface Live {
  text: string;
  status: string;
}

/**
 * The assistant's conversation, kept apart from the panel that shows it (D-27).
 *
 * <p>Closing the panel or changing screens does not lose an answer that is on its way. Signing out does.
 */
@Injectable({ providedIn: 'root' })
export class Assistant {
  private readonly api = inject(ApiClient);
  private readonly auth = inject(Auth);
  private readonly screen = inject(ScreenContext);
  private asking: Subscription | null = null;

  readonly status = new LoadState<AssistantStatus>(
    'Could not check whether the assistant is ready.',
  );
  readonly past = new LoadState<AssistantConversation[]>('Could not load past conversations.');
  readonly thread = new LoadState<AssistantThread>('Could not load that conversation.');

  readonly open = signal(false);
  readonly draft = signal('');
  readonly about = signal<AskedAbout | null>(null);
  readonly conversationId = signal<number | null>(null);
  readonly messages = signal<AssistantMessage[]>([]);
  readonly live = signal<Live | null>(null);
  /** Why the last question was not taken. It is back in the box. */
  readonly refusal = signal<string | null>(null);
  /** Goes up when the box should be given the cursor. */
  readonly wanted = signal(0);

  readonly ready = computed(() => this.status.value()?.state === 'ready');
  readonly answering = computed(() => this.live() !== null);

  constructor() {
    effect(() => {
      if (this.auth.state() !== 'signed-in') untracked(() => this.forgetEverything());
    });
  }

  show(): void {
    this.open.set(true);
    this.wanted.update((n) => n + 1);
    if (!this.answering()) this.check();
  }

  close(): void {
    this.open.set(false);
  }

  check(): void {
    this.status.run(this.api.assistantStatus());
  }

  /** Opens with a question about one thing already typed. Nothing is sent until the person sends it. */
  askAbout(kind: AskKind, id: string | number, what: string): void {
    const said = what.replace(/\s+/g, ' ').trim();
    const short = said.length > WHAT_LIMIT ? said.slice(0, WHAT_LIMIT - 1) + '…' : said;
    // One subject, one conversation. While an answer is coming, it waits in the box.
    if (!this.answering()) this.startAgain();
    this.about.set({ kind, id, what: short });
    this.draft.set(QUESTIONS[kind](short));
    this.show();
  }

  startAgain(): void {
    this.leaveConversation();
    this.wanted.update((n) => n + 1);
  }

  /** The same without moving the cursor, for a person who is doing something else in the panel. */
  leaveConversation(): void {
    this.stop();
    this.thread.clear();
    this.conversationId.set(null);
    this.messages.set([]);
    this.refusal.set(null);
    this.about.set(null);
    this.draft.set('');
  }

  loadPast(): void {
    this.past.run(this.api.assistantConversations());
  }

  openPast(id: number): void {
    this.startAgain();
    this.conversationId.set(id);
    this.thread.run(this.api.assistantConversation(id), (thread) =>
      this.messages.set(thread.messages),
    );
  }

  send(): void {
    const message = this.draft().trim();
    if (!message || this.answering()) return;
    const about = this.about();
    const context = { ...this.screen.now(), ...(about ? { about } : {}) };
    const before = this.messages();
    this.refusal.set(null);
    this.draft.set('');
    this.about.set(null);
    this.messages.set([
      ...before,
      { role: 'person', text: message, tools: [], outcome: null, error: null },
    ]);
    this.live.set({ text: '', status: 'Asking' });
    let started = false;
    this.asking = this.api
      .askAssistant({ conversationId: this.conversationId(), message, context })
      .subscribe({
        next: (event) => {
          started = true;
          this.on(event);
        },
        error: (error: unknown) => {
          if (started) {
            this.finish('failed', CUT_OFF);
            return;
          }
          // Refused before it was asked: nothing was kept, so the question goes back in the box.
          this.live.set(null);
          this.messages.set(before);
          this.draft.set(message);
          this.about.set(about);
          this.refusal.set(reason(error));
        },
        complete: () => this.finish('failed', CUT_OFF),
      });
  }

  stop(): void {
    this.asking?.unsubscribe();
    this.finish('stopped', null);
  }

  private on(event: AssistantEvent): void {
    switch (event.type) {
      case 'started':
        this.conversationId.set(event.conversationId);
        break;
      case 'status':
        this.live.update((live) => live && { ...live, status: event.text });
        break;
      case 'text':
        this.live.update((live) => live && { ...live, text: live.text + event.text });
        break;
      case 'done':
        this.finish('answered', null, event.tools);
        break;
      case 'error':
        this.finish('failed', event.message);
        break;
    }
  }

  /** Turns the answer under way into one that is over. Does nothing if there is none. */
  private finish(
    outcome: 'answered' | 'failed' | 'stopped',
    error: string | null,
    tools: string[] = [],
  ): void {
    const live = this.live();
    if (!live) return;
    this.live.set(null);
    this.messages.update((all) => [
      ...all,
      { role: 'assistant', text: live.text, tools, outcome, error },
    ]);
  }

  private forgetEverything(): void {
    this.leaveConversation();
    this.open.set(false);
    this.status.clear();
    this.past.clear();
  }
}

/** The server's own sentence. The answer is read as text, so a refusal's body is text as well. */
function reason(error: unknown): string {
  const fallback = 'Could not send that. Try again.';
  if (!(error instanceof HttpErrorResponse) || typeof error.error !== 'string') return fallback;
  try {
    const said = JSON.parse(error.error) as { detail?: string; fields?: Record<string, string> };
    return said.detail || said.fields?.['message'] || fallback;
  } catch {
    return fallback;
  }
}
