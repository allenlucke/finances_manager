/**
 * The little formatting an answer may have: paragraphs, lists, bold and simple tables.
 *
 * <p>This turns the text into plain data, and the panel draws it through ordinary bindings. Nothing the
 * model wrote is ever treated as HTML, and a link it writes stays the text it is: an answer quotes payee
 * names and notes, and those come from outside.
 */
export interface Span {
  text: string;
  bold: boolean;
}

export type Block =
  | { kind: 'paragraph'; lines: Span[][] }
  | { kind: 'list'; ordered: boolean; items: Span[][] }
  | { kind: 'table'; head: Span[][]; rows: Span[][][]; figures: boolean[] };

const BULLET = /^\s*[-*•]\s+(.*)$/;
const NUMBERED = /^\s*\d+[.)]\s+(.*)$/;
const HEADING = /^#{1,6}\s+(.*)$/;
const TABLE_RULE = /^\s*\|?\s*:?-+:?\s*(\|\s*:?-+:?\s*)*\|?\s*$/;
const FIGURE = /^[-+(]?\$?[\d,]+(\.\d+)?[%)]?$/;

export function spans(text: string): Span[] {
  // Odd pieces are what stood between two pairs of stars. An unclosed pair is left as it was typed.
  const pieces = text.split(/\*\*(.+?)\*\*/);
  return pieces
    .map((piece, i) => ({ text: piece, bold: i % 2 === 1 }))
    .filter((span) => span.text !== '');
}

function cells(line: string): string[] {
  return line
    .trim()
    .replace(/^\|/, '')
    .replace(/\|$/, '')
    .split('|')
    .map((cell) => cell.trim());
}

function isTable(lines: string[], at: number): boolean {
  const rule = lines[at + 1];
  return lines[at].includes('|') && !!rule && rule.includes('-') && TABLE_RULE.test(rule);
}

export function format(answer: string): Block[] {
  const lines = answer.replace(/\r/g, '').split('\n');
  const blocks: Block[] = [];
  let paragraph: Span[][] = [];
  const endParagraph = () => {
    if (paragraph.length) blocks.push({ kind: 'paragraph', lines: paragraph });
    paragraph = [];
  };

  for (let i = 0; i < lines.length; i++) {
    const line = lines[i];
    if (line.trim() === '' || /^\s*(```.*|---+)\s*$/.test(line)) {
      endParagraph();
      continue;
    }
    if (isTable(lines, i)) {
      endParagraph();
      const head = cells(line);
      const rows: string[][] = [];
      for (i += 2; i < lines.length && lines[i].includes('|'); i++) {
        const row = cells(lines[i]);
        rows.push(head.map((_, column) => row[column] ?? ''));
      }
      i--;
      const figures = head.map(
        (_, column) =>
          rows.length > 0 &&
          rows.every((row) => FIGURE.test(row[column].replace(/\*\*/g, '')) || !row[column]),
      );
      blocks.push({
        kind: 'table',
        head: head.map(spans),
        rows: rows.map((row) => row.map(spans)),
        figures,
      });
      continue;
    }
    const numbered = NUMBERED.exec(line);
    const item = BULLET.exec(line) ?? numbered;
    if (item) {
      endParagraph();
      const last = blocks.at(-1);
      const ordered = numbered !== null;
      // A blank line between two items does not start the numbering again.
      if (last?.kind === 'list' && last.ordered === ordered) last.items.push(spans(item[1]));
      else blocks.push({ kind: 'list', ordered, items: [spans(item[1])] });
      continue;
    }
    const heading = HEADING.exec(line);
    if (heading) {
      endParagraph();
      blocks.push({
        kind: 'paragraph',
        lines: [[{ text: heading[1].replace(/\*\*/g, ''), bold: true }]],
      });
      continue;
    }
    paragraph.push(spans(line.trim()));
  }
  endParagraph();
  return blocks;
}
