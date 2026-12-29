import { Component, computed, input } from '@angular/core';
import { MatIconModule } from '@angular/material/icon';
import { RouterLink } from '@angular/router';
import { LoadState } from '../../core/load-state';
import { LedgerEntity, SpendRow } from '../../core/models';
import { money } from '../../core/money';
import { counted } from '../../core/words';
import { BudgetBarComponent } from '../budget/budget-bar';
import { categoryMonth } from '../budget/budget-groups';

/** From this much of it spent, with some still left, a target is nearly used. */
const NEARLY = 0.9;

type Kind = 'monthly' | 'yearly' | 'funds';

const PERIOD: Record<Kind, string> = {
  monthly: 'this month',
  yearly: 'this year',
  funds: 'fund, this year',
};

interface Watched {
  key: string;
  name: string;
  kind: Kind;
  /** "this month", with whose books when they are not the household's. */
  period: string;
  against: number;
  had: number;
  left: number;
}

/**
 * The targets worth opening the budget for: those that are over, and those with less than a tenth
 * left. The rest are one line. A bill that came to exactly its target is neither.
 *
 * <p>Every figure is the server's, by the same reading of a row as the Budget screen. How far over
 * one is, is said in "Needs a look" and not again here.
 */
@Component({
  selector: 'app-budget-watch',
  imports: [BudgetBarComponent, MatIconModule, RouterLink],
  templateUrl: './budget-watch.html',
  styleUrl: './budget-watch.scss',
})
export class BudgetWatchComponent {
  readonly spend = input.required<LoadState<SpendRow[]>>();
  readonly entities = input.required<LoadState<LedgerEntity[]>>();
  /** The first day of the month. */
  readonly month = input.required<string>();

  protected readonly money = money;
  protected readonly counted = counted;

  protected readonly standing = computed(() => {
    const rows = this.spend().value();
    const entities = this.entities().value();
    if (rows === null || entities === null) return null;
    const books = new Map(entities.map((e) => [e.id, e]));
    const all = rows
      .filter((row) => row.month === this.month() && row.categoryKind === 'expense')
      // Books held for someone else are in no figure that speaks for the household.
      .filter((row) => books.get(row.ledgerEntityId)?.kind !== 'held')
      .flatMap((row): Watched[] => {
        const { against, had, left, yearly, carriedIn } = categoryMonth(row, row.month, row.month);
        if (against === null || had === null || left === null) return [];
        const kind = !yearly ? 'monthly' : carriedIn === null ? 'yearly' : 'funds';
        const entity = books.get(row.ledgerEntityId);
        const whose = entity && entity.kind !== 'personal' ? `${entity.name}, ` : '';
        return [
          {
            key: `${row.categoryId}-${row.ledgerEntityId}`,
            name: row.categoryName,
            kind,
            period: whose + PERIOD[kind],
            against,
            had,
            left,
          },
        ];
      });
    const over = all.filter((w) => w.left < 0).sort((a, b) => a.left - b.left);
    const near = all
      .filter((w) => w.left > 0 && w.against >= w.had * NEARLY)
      .sort((a, b) => b.against / b.had - a.against / a.had);
    return {
      total: all.length,
      rest: all.length - over.length - near.length,
      groups: [
        { key: 'over', name: 'Over', rows: over },
        { key: 'near', name: 'Nearly used', rows: near },
      ].filter((group) => group.rows.length),
    };
  });
}
