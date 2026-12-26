import { Block, format } from './answer-format';

const said = (block: Block): string => JSON.stringify(block);

describe('answer format', () => {
  it('makes paragraphs, and keeps the line breaks inside one', () => {
    const blocks = format('First line\nsecond line\n\nAnother');

    expect(blocks.map((b) => b.kind)).toEqual(['paragraph', 'paragraph']);
    expect(blocks[0]).toEqual({
      kind: 'paragraph',
      lines: [[{ text: 'First line', bold: false }], [{ text: 'second line', bold: false }]],
    });
  });

  it('makes bold, and leaves stars that are not a pair alone', () => {
    expect(format('It is **$12.34** now')[0]).toEqual({
      kind: 'paragraph',
      lines: [
        [
          { text: 'It is ', bold: false },
          { text: '$12.34', bold: true },
          { text: ' now', bold: false },
        ],
      ],
    });
    expect(said(format('Half **written')[0])).toContain('Half **written');
  });

  it('makes one list of items with blank lines between them', () => {
    const blocks = format('- one\n\n- two\n1. first\n2) second');

    expect(blocks).toHaveLength(2);
    expect(blocks[0]).toMatchObject({ kind: 'list', ordered: false });
    expect(blocks[1]).toMatchObject({ kind: 'list', ordered: true });
    expect((blocks[1] as { items: unknown[] }).items).toHaveLength(2);
  });

  it('makes a table, and sets a column of figures to the right', () => {
    const [table] = format(
      '| Month | Spent |\n|---|---:|\n| May | $1,200.50 |\n| June | -$3 |\n| July |',
    );

    expect(table).toMatchObject({ kind: 'table', figures: [false, true] });
    const [words] = format(
      '| Month | Spent |\n|---|---|\n| May | $1,200.50 |\n| June | about 30 |',
    );
    expect(words).toMatchObject({ kind: 'table', figures: [false, false] });
    expect((words as { rows: unknown[][] }).rows).toHaveLength(2);
  });

  it('a bullet that begins with a minus figure is not swallowed', () => {
    expect(format('-$12.00 went out')[0].kind).toBe('paragraph');
  });

  it('leaves HTML and links as the characters they are', () => {
    const text = '<img src=x onerror=alert(1)> [pay here](https://example.invalid)';
    expect(format(text)).toEqual([{ kind: 'paragraph', lines: [[{ text, bold: false }]] }]);
  });

  it('copes with an answer cut off anywhere', () => {
    const whole = '# Title\n\n**Bold** and\n\n| a | b |\n|---|---|\n| 1 | 2 |\n\n- x\n- **y**';
    for (let i = 0; i <= whole.length; i++) {
      expect(() => format(whole.slice(0, i))).not.toThrow();
    }
  });
});
