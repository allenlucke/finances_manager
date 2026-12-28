import { NgTemplateOutlet } from '@angular/common';
import { Component, computed, inject, input, model, output, signal } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { MatMenuModule } from '@angular/material/menu';
import { MatSnackBar } from '@angular/material/snack-bar';
import { MatTableModule } from '@angular/material/table';
import { ApiClient } from '../../core/api';
import { Assistant } from '../../core/assistant';
import { Category } from '../../core/models';
import { firstOfThisMonth, money, monthLabel, shortDate } from '../../core/money';
import { cadenceLabel } from '../../core/targets';
import { BudgetBarComponent } from './budget-bar';
import { BudgetGroup, BudgetRow, BudgetTable, GroupKey, NoTarget } from './budget-groups';
import { SavedTarget, TargetCellComponent } from './target-cell';

/** A target saved on a row, and whose it is. */
export interface SavedOnRow {
  row: { categoryId: number; ledgerEntityId: number; name: string; income: boolean };
  set: SavedTarget;
}

/**
 * One set of books' categories by the kind of target each has, for one month: the budget itself, and
 * any month before it. A finished month is only read, so it has no figure to press and no menu.
 */
@Component({
  selector: 'app-budget-table',
  imports: [
    NgTemplateOutlet,
    MatButtonModule,
    MatIconModule,
    MatMenuModule,
    MatTableModule,
    BudgetBarComponent,
    TargetCellComponent,
  ],
  templateUrl: './budget-table.html',
  styleUrl: './budget-table.scss',
})
export class BudgetTableComponent {
  private readonly api = inject(ApiClient);
  private readonly snackBar = inject(MatSnackBar);
  protected readonly assistant = inject(Assistant);

  readonly table = input.required<BudgetTable>();
  readonly noTarget = input<NoTarget>({ spent: [], rest: [], said: '', restSaid: '' });
  /** The first day of the month the figures are for. */
  readonly month = input(firstOfThisMonth());
  /** The set of books a target typed here is for. */
  readonly books = input<number | null>(null);
  readonly readOnly = input(false);
  /** Whether the targets are known, so one can be offered. */
  readonly settable = input(true);
  /** Every category, for what one can be put under. */
  readonly categories = input<Category[]>([]);
  readonly note = input<(category: Category) => string | null>(() => null);
  readonly noTargetTitle = input('No target');
  /** Two when the groups are under a heading of their own. */
  readonly level = input(3);
  readonly noTargetOpen = model(false);
  readonly saved = output<SavedOnRow>();
  /** A category was renamed or moved. */
  readonly changed = output<void>();

  protected readonly money = money;
  protected readonly shortDate = shortDate;
  private readonly year = computed(() => this.month().slice(0, 4));
  private readonly monthName = computed(() => monthLabel(this.month()).split(' ')[0]);
  protected readonly planned = computed(() => this.table().startsOn !== null);
  /** Side by side while there is only a target to a row. */
  protected readonly pairs = computed(
    () => this.planned() || this.table().groups.some((g) => g.key.startsWith('idle')),
  );

  protected readonly saving = signal(false);
  /** The category being edited, and what has been typed or chosen so far. */
  protected readonly editing = signal<number | null>(null);
  protected readonly draft = signal<{ name: string; parentId: number | null }>({
    name: '',
    parentId: null,
  });

  // Rows are kept through a reload, so saving one figure does not close a box open on another.
  protected readonly byKey = (_: number, row: BudgetRow) => row.key;

  protected groupTitle(key: GroupKey): string {
    return {
      monthly: 'Every month',
      yearly: 'Over the year',
      funds: 'Funds that build up',
      income: 'Income',
      none: this.noTargetTitle(),
      unknown: 'Categories',
      idle: 'Spending',
      idleIncome: 'Income',
    }[key];
  }

  /** The one figure of a group: what is left of it, or before it begins what it comes to. */
  protected groupSum(group: BudgetGroup): { figure: string; rest: string } | null {
    if (group.total === 0) {
      return null;
    }
    const total = money(group.total);
    const per = cadenceLabel(group.per);
    if (group.left === null) {
      return { figure: total, rest: group.key === 'income' ? `expected ${per}` : per };
    }
    const how = group.left < 0 ? 'over' : 'left';
    const when =
      group.per !== 'yearly'
        ? `for ${this.monthName()}`
        : `for ${this.year()}${this.readOnly() ? `, at the end of ${this.monthName()}` : ''}`;
    return {
      figure: `${money(Math.abs(group.left))} ${how}`,
      rest: group.key === 'funds' ? `with ${total} added ${when}` : `of ${total} ${when}`,
    };
  }

  /**
   * The columns of each group. Worked out once and not on every look at the screen: a new list draws the
   * table again, and closes any box open in it.
   */
  protected readonly columns = computed<Record<GroupKey | 'lately' | 'rest', string[]>>(() => {
    const read = this.readOnly();
    const within = (...middle: string[]) => ['name', ...middle, ...(read ? [] : ['actions'])];
    const target = within('target');
    // Before anything is judged there is a target and no more to say.
    const judged = (...middle: string[]) => (this.planned() ? target : within(...middle));
    return {
      monthly: judged('target', 'used', 'spent', 'left'),
      yearly: judged('target', 'used', 'spent', 'left'),
      funds: judged('target', 'carried', 'spent', 'left'),
      income: judged('target', 'blank', 'received', 'blankLeft'),
      none: target,
      idle: target,
      idleIncome: target,
      unknown: within(),
      lately: read ? within('lately') : within('lately', 'target'),
      rest: read ? within() : target,
    };
  });

  protected targetHead(key: string): string {
    const heads: Record<string, string> = {
      income: 'Expected',
      idleIncome: 'Expected',
      yearly: 'For the year',
      funds: 'Each year',
    };
    return heads[key] ?? 'Target';
  }

  protected spentHead(key: string): string {
    if (key === 'income') {
      return `Received in ${this.monthName()}`;
    }
    if (key === 'monthly') {
      return `Spent in ${this.monthName()}`;
    }
    // Up to a finished month it is not all of the year.
    const to = this.monthName();
    if (!this.readOnly() || to === 'December') {
      return `Spent in ${this.year()}`;
    }
    return to === 'January' ? 'Spent in January' : `Spent Jan to ${to.slice(0, 3)}`;
  }

  /** What a yearly expected amount has received is the year's, under a heading that names a month. */
  protected receivedWhen(): string {
    return this.readOnly() ? `in ${this.year()}` : 'this year';
  }

  protected targetSaved(row: BudgetRow, set: SavedTarget): void {
    this.saved.emit({
      row: {
        categoryId: row.category!.id,
        ledgerEntityId: this.books()!,
        name: row.name,
        income: row.category!.kind === 'income',
      },
      set,
    });
  }

  protected editCategory(row: Category): void {
    this.draft.set({ name: row.name, parentId: row.parentId });
    this.editing.set(row.id);
  }

  protected setDraft(change: { name?: string; parentId?: number | null }): void {
    this.draft.update((draft) => ({ ...draft, ...change }));
  }

  protected hasChildren(row: Category): boolean {
    return this.categories().some((category) => category.parentId === row.id);
  }

  /**
   * What a category can go under: another of its kind, at the top level, still in use. The server
   * holds the same rules; this is so nothing it would refuse is offered. Where the category
   * already is stays in the list whatever its state, or the select would show the wrong answer.
   */
  protected possibleParents(row: Category): Category[] {
    return this.categories().filter(
      (category) =>
        category.id === row.parentId ||
        (category.id !== row.id &&
          category.kind === row.kind &&
          category.parentId === null &&
          category.active),
    );
  }

  /** Sends only what changed, in one request: a rename and a move are both done or neither is. */
  protected saveCategory(row: Category): void {
    const { name, parentId } = this.draft();
    if (!name.trim() || this.saving()) {
      return;
    }
    const body: { name?: string; parentId?: number; topLevel?: true } = {};
    if (name.trim() !== row.name) {
      body.name = name.trim();
    }
    if (parentId !== row.parentId) {
      if (parentId === null) {
        body.topLevel = true;
      } else {
        body.parentId = parentId;
      }
    }
    if (Object.keys(body).length === 0) {
      this.editing.set(null);
      return;
    }
    this.saving.set(true);
    this.api.updateCategory(row.id, body).subscribe({
      next: () => {
        this.saving.set(false);
        this.editing.set(null);
        this.changed.emit();
      },
      error: (error: { error?: { detail?: string | null } | null }) => {
        this.saving.set(false);
        this.snackBar.open(error?.error?.detail || 'Could not change the category.', undefined, {
          duration: 6000,
        });
      },
    });
  }
}
