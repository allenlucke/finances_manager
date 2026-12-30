import { Component, computed, input } from '@angular/core';
import { MatTableModule } from '@angular/material/table';
import { MatTooltipModule } from '@angular/material/tooltip';
import { AuthorRecord, IdeaScore } from '../../core/notebook-models';
import { counted } from '../../core/words';
import { SURENESS } from './idea-words';
import { WORDS } from './strategy-words';

/** How often one author was right. The other author's is a table of its own and never added to it. */
@Component({
  selector: 'app-idea-record',
  imports: [MatTableModule, MatTooltipModule],
  template: `
    <h3>{{ record().author === 'person' ? 'Yours' : "The AI's" }}</h3>
    <p>{{ record().says }}</p>
    @if (record().all.finished) {
      <table mat-table class="phone-list" [dataSource]="rows()">
        <tr mat-header-row *matHeaderRowDef="columns"></tr>
        <tr mat-row *matRowDef="let row; columns: columns"></tr>
        <ng-container matColumnDef="label">
          <th mat-header-cell *matHeaderCellDef>Finished ideas</th>
          <td mat-cell *matCellDef="let row" class="cell-main">{{ row.label }}</td>
        </ng-container>
        <ng-container matColumnDef="finished">
          <th mat-header-cell *matHeaderCellDef class="amount">How many</th>
          <td mat-cell *matCellDef="let row" class="amount cell-figure">{{ row.finished }}</td>
        </ng-container>
        <ng-container matColumnDef="right">
          <th
            mat-header-cell
            *matHeaderCellDef
            class="amount"
            tabindex="0"
            [matTooltip]="WORDS.wasRight.means"
          >
            Right
          </th>
          <td mat-cell *matCellDef="let row" class="amount" data-label="Right">{{ row.right }}</td>
        </ng-container>
        <ng-container matColumnDef="beat">
          <th
            mat-header-cell
            *matHeaderCellDef
            class="amount"
            tabindex="0"
            [matTooltip]="WORDS.beatIndex.means"
          >
            Beat the index
          </th>
          <td mat-cell *matCellDef="let row" class="amount" data-label="Beat the index">
            {{ row.beat }}
          </td>
        </ng-container>
      </table>
    }
    @if (record().notMeasured; as n) {
      <p class="muted">
        {{ counted(n, 'more has', 'more have') }} passed with no return, because of a split or a
        close still to come. Each says which.
      </p>
    }
    @if (record().noReason; as n) {
      <p class="no-reason">
        Bought with no reason written: {{ n }}. {{ n === 1 ? 'It is' : 'They are' }} in none of the
        counts above.
      </p>
    }
  `,
  styles: `
    h3 {
      margin: 16px 0 4px;
      font: var(--mat-sys-title-medium);
    }
    p {
      margin: 4px 0 8px;
    }
    table {
      width: 100%;
      background: transparent;
    }
  `,
})
export class IdeaRecordComponent {
  readonly record = input.required<AuthorRecord>();

  protected readonly columns = ['label', 'finished', 'right', 'beat'];
  protected readonly WORDS = WORDS;
  protected readonly counted = counted;

  protected readonly rows = computed(() => {
    const { all, bySureness, objected, notObjected } = this.record();
    const row = (label: string, s: IdeaScore) => ({
      label,
      finished: s.finished,
      right: of(s.right, s.finished, s.rightRate),
      beat: of(s.beat, s.beatOf, s.beatRate),
    });
    return [
      row('All', all),
      ...bySureness.map((s) => row(SURENESS[s.sureness], s.score)),
      row('Somebody objected', objected),
      row('Nobody objected', notObjected),
    ];
  });
}

/** "8 of 10, 80%". The server leaves the rate out when there are too few for one. */
function of(some: number, all: number, rate: number | null): string {
  return all ? `${some} of ${all}${rate === null ? '' : `, ${rate}%`}` : '—';
}
