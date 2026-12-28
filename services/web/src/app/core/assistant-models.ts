/** The assistant inside the app (D-27). */

/** What the assistant can do right now. `message` is always a sentence. */
export interface AssistantStatus {
  state: 'ready' | 'not-configured' | 'not-running' | 'not-signed-in' | 'no-claude' | 'problem';
  message: string;
}

export interface AssistantConversation {
  id: number;
  title: string;
  createdAt: string;
  updatedAt: string;
}

/** `outcome` is null on the person's own messages. */
export interface AssistantMessage {
  role: 'person' | 'assistant';
  text: string;
  tools: string[];
  outcome: 'answered' | 'failed' | 'stopped' | null;
  error: string | null;
}

export interface AssistantThread {
  id: number;
  title: string;
  messages: AssistantMessage[];
}

/** The one thing on the screen a question is about. */
export interface AskedAbout {
  kind: AskKind;
  id: string | number;
  what: string;
}

export type AskKind =
  'finding' | 'transaction' | 'backtest' | 'recurring' | 'category' | 'import' | 'benefit';

/** What was on the screen, sent with the question and told apart from it. */
export interface AskContext {
  route: string;
  screen: string;
  filters?: Record<string, string>;
  about?: AskedAbout;
}

export interface AskRequest {
  conversationId: number | null;
  message: string;
  context: AskContext;
}

/** One line of an answer as it is being written. */
export type AssistantEvent =
  | { type: 'started'; conversationId: number }
  | { type: 'done'; conversationId: number; tools: string[] }
  | { type: 'status' | 'text'; text: string }
  | { type: 'error'; message: string }
  | { type: 'ping' };
