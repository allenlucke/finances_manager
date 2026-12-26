import { provideZonelessChangeDetection } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { CategoryBarsComponent } from './category-bars';

describe('CategoryBarsComponent', () => {
  function draw(bars: unknown[]) {
    TestBed.configureTestingModule({
      providers: [provideZonelessChangeDetection(), provideRouter([])],
    });
    const fixture = TestBed.createComponent(CategoryBarsComponent);
    fixture.componentRef.setInput('label', 'Spending');
    fixture.componentRef.setInput('bars', bars);
    fixture.detectChanges();
    const root = fixture.nativeElement as HTMLElement;
    const rows = [...root.querySelectorAll('li')];
    return { root, rows, words: rows.map((r) => r.textContent?.replace(/\s+/g, ' ').trim()) };
  }

  it('is amber and says by how much past a target, and only then', () => {
    const { root, rows, words } = draw([
      { key: 1, name: 'Groceries', amount: 812.44, target: 700 },
      { key: 2, name: 'Utilities', amount: 350, target: 350 },
      { key: 3, name: 'Fuel', amount: 40 },
    ]);
    expect(words[0]).toContain('$812.44 of $700.00');
    expect(words[0]).toContain('$112.44 over');
    expect(rows[0].querySelector('.bar.over')).not.toBeNull();
    // Exactly on target is not over it.
    expect(words[1]).not.toContain('over');
    expect(rows[1].querySelector('.bar.over')).toBeNull();
    expect(words[2]).toBe('Fuel $40.00');
    expect(rows[2].querySelector('.target')).toBeNull();
    expect(root.textContent).toContain('The line is the target.');
    expect(root.querySelector('.dollars')?.textContent).toContain('$1,000');
  });

  it('draws no bar for a category refunds brought to nothing, and still says its figure', () => {
    const { root, rows, words } = draw([
      { key: 1, name: 'Travel', amount: -80 },
      { key: 2, name: 'Fuel', amount: 40 },
    ]);
    expect(words[0]).toBe('Travel -$80.00');
    expect(rows[0].querySelector('.bar')).toBeNull();
    expect(root.textContent).not.toContain('The line is the target.');
  });

  it('is a link where it leads somewhere, and can be reached by keyboard where it does not', () => {
    const { rows } = draw([
      { key: 1, name: 'Fuel', amount: 40, link: '/transactions', query: { categoryId: 4 } },
      { key: 2, name: 'Other', amount: 20 },
    ]);
    expect(rows[0].querySelector('a')?.getAttribute('href')).toBe('/transactions?categoryId=4');
    expect(rows[1].querySelector('a')).toBeNull();
    expect(rows[1].querySelector('[tabindex="0"]')).not.toBeNull();
  });
});
