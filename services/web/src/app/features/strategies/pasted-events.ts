import { NewEvent } from '../../core/event-models';

/** A pasted list as events, and the line each of them was on. */
export interface PastedEvents {
  events: NewEvent[];
  lines: number[];
}

/**
 * One event a line: symbol, day, then when, who, direction and link, each of which can be empty. Commas
 * or tabs. Nothing is judged here: the server refuses what is wrong and says why.
 */
export function pastedEvents(text: string, kind: string): PastedEvents {
  const events: NewEvent[] = [];
  const lines: number[] = [];
  text.split(/\r?\n/).forEach((line, at) => {
    if (!line.trim()) return;
    const by = line.includes('\t') ? '\t' : ',';
    const parts = line.split(by).map((part) => part.trim());
    // The headings of a sheet it was copied from.
    if (!events.length && parts[0].toLowerCase() === 'symbol') return;
    const [symbol, day = '', timing = '', who = '', direction = ''] = parts;
    // A web address can have a comma in it, so the last part is all that is left.
    events.push({ symbol, day, timing, kind, who, direction, link: parts.slice(5).join(by) });
    lines.push(at + 1);
  });
  return { events, lines };
}
