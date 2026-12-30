import { Author, IdeaMark, ReplyKind, Sureness } from '../../core/notebook-models';

/** How the notebook words what is stored as a code, the same on every part of the screen. */

export const SURENESS: Record<Sureness, string> = {
  hunch: 'A hunch',
  fairly: 'Fairly sure',
  very: 'Very sure',
};

export const REPLIES: Record<ReplyKind, string> = {
  agreement: 'Agrees',
  objection: 'Objects',
  evidence: 'New evidence',
};

export const MARKS: Record<IdeaMark['mark'], string> = {
  month_1: 'After 1 month',
  months_3: 'After 3 months',
  year_1: 'After 1 year',
  horizon: 'At its horizon',
};

/** The AI's words carry this wherever they are shown, so that none is taken for the person's. */
export const WHOSE: Record<Author, string> = { person: 'yours', assistant: "the AI's" };

type Refusal = { error?: { detail?: string | null } | null };

/** The server's own sentence, or this one when it sent none. */
export function why(error: Refusal, otherwise: string): string {
  return error?.error?.detail || otherwise;
}
