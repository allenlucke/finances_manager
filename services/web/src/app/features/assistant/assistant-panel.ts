import {
  Component,
  ElementRef,
  computed,
  effect,
  inject,
  output,
  signal,
  viewChild,
} from '@angular/core';
import { toSignal } from '@angular/core/rxjs-interop';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { MatTooltipModule } from '@angular/material/tooltip';
import { NavigationEnd, Router } from '@angular/router';
import { filter } from 'rxjs';
import { ApiClient } from '../../core/api';
import { Assistant } from '../../core/assistant';
import { AssistantConversation } from '../../core/assistant-models';
import { shortMoment } from '../../core/money';
import { ScreenContext } from '../../core/screen-context';
import { AskFirst } from '../../shared/ask-first';
import { AnswerTextComponent } from './answer-text';
import { startersFor } from './starters';

/**
 * Asking a question from any screen (D-27): beside the page on a desk, over the lower part of it on a
 * phone. The conversation itself is in {@link Assistant}, so closing this loses nothing.
 */
@Component({
  selector: 'app-assistant-panel',
  imports: [
    MatButtonModule,
    MatIconModule,
    MatProgressBarModule,
    MatTooltipModule,
    AnswerTextComponent,
  ],
  templateUrl: './assistant-panel.html',
  styleUrl: './assistant-panel.scss',
  host: { '(keydown.escape)': 'close()' },
})
export class AssistantPanelComponent {
  private readonly api = inject(ApiClient);
  private readonly askFirst = inject(AskFirst);
  private readonly screen = inject(ScreenContext);
  protected readonly assistant = inject(Assistant);

  /** After it has closed, so the shell can put the cursor back where it was. */
  readonly closed = output<void>();

  private readonly box = viewChild<ElementRef<HTMLTextAreaElement>>('box');
  private readonly talk = viewChild<ElementRef<HTMLElement>>('talk');
  private readonly moved = toSignal(
    inject(Router).events.pipe(filter((event) => event instanceof NavigationEnd)),
  );

  protected readonly shortMoment = shortMoment;
  protected readonly showingPast = signal(false);
  /** The conversation being asked about before it is deleted. */
  protected readonly deleteError = signal<string | null>(null);

  protected readonly starters = computed(() => {
    this.moved();
    return startersFor(this.screen.route());
  });
  protected readonly empty = computed(
    () =>
      this.assistant.messages().length === 0 &&
      !this.assistant.answering() &&
      this.assistant.conversationId() === null,
  );

  constructor() {
    effect(() => {
      this.assistant.wanted();
      this.showingPast.set(false);
    });
    // Apart from the one above, because showing past conversations takes the box away.
    effect(() => {
      this.assistant.wanted();
      this.box()?.nativeElement.focus();
    });
    // Follows the answer down as it is written, unless the person has gone back up to read.
    effect(() => {
      const live = this.assistant.live();
      this.assistant.messages();
      const talk = this.talk()?.nativeElement;
      if (!talk) return;
      const near = talk.scrollHeight - talk.scrollTop - talk.clientHeight < 160;
      if (near || live?.text === '') setTimeout(() => (talk.scrollTop = talk.scrollHeight));
    });
  }

  protected close(): void {
    this.assistant.close();
    this.closed.emit();
  }

  protected use(question: string): void {
    this.assistant.draft.set(question);
    this.assistant.send();
  }

  /** Enter sends. Shift and Enter is a new line, and so is Enter while a word is being composed. */
  protected entered(event: Event): void {
    const key = event as KeyboardEvent;
    if (key.shiftKey || key.isComposing) return;
    key.preventDefault();
    if (this.assistant.ready()) this.assistant.send();
  }

  protected togglePast(): void {
    this.showingPast.update((showing) => !showing);
    this.deleteError.set(null);
    if (this.showingPast()) this.assistant.loadPast();
  }

  protected openPast(conversation: AssistantConversation): void {
    this.assistant.openPast(conversation.id);
  }

  protected askToDelete(conversation: AssistantConversation): void {
    this.askFirst.ask(
      {
        title: 'Delete this conversation?',
        says: [
          `"${conversation.title}", last written in ${shortMoment(conversation.updatedAt)}. ` +
            'Its questions and answers go from this app, and this cannot be undone.',
          'Claude Code keeps its own copy on this Mac until it clears out old ones. Nothing else in the app changes.',
        ],
        verb: 'Delete it',
      },
      () => this.remove(conversation),
    );
  }

  private remove(conversation: AssistantConversation): void {
    this.api.deleteAssistantConversation(conversation.id).subscribe({
      next: () => {
        this.deleteError.set(null);
        if (this.assistant.conversationId() === conversation.id) {
          this.assistant.leaveConversation();
        }
        this.assistant.loadPast();
      },
      error: () => this.deleteError.set('Could not delete that conversation.'),
    });
  }

  /** What an answer was read from, in words. The app's word for one of them is not the tool's. */
  protected readFrom(tools: string[]): string {
    return tools
      .map((tool) => (tool === 'giving' ? 'tithing' : tool.replace(/_/g, ' ')))
      .join(', ');
  }
}
