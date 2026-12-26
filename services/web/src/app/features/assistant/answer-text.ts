import { Component, computed, input } from '@angular/core';
import { NgTemplateOutlet } from '@angular/common';
import { format } from '../../core/answer-format';

/** An answer, drawn from plain data. See answer-format.ts for why it is never HTML. */
@Component({
  selector: 'app-answer-text',
  imports: [NgTemplateOutlet],
  template: `
    <ng-template #line let-spans>
      @for (span of spans; track $index) {
        @if (span.bold) {
          <strong>{{ span.text }}</strong>
        } @else {
          {{ span.text }}
        }
      }
    </ng-template>

    @for (block of blocks(); track $index) {
      @switch (block.kind) {
        @case ('paragraph') {
          <p>
            @for (words of block.lines; track $index) {
              @if ($index > 0) {
                <br />
              }
              <ng-container [ngTemplateOutlet]="line" [ngTemplateOutletContext]="on(words)" />
            }
          </p>
        }
        @case ('list') {
          @if (block.ordered) {
            <ol>
              @for (item of block.items; track $index) {
                <li>
                  <ng-container [ngTemplateOutlet]="line" [ngTemplateOutletContext]="on(item)" />
                </li>
              }
            </ol>
          } @else {
            <ul>
              @for (item of block.items; track $index) {
                <li>
                  <ng-container [ngTemplateOutlet]="line" [ngTemplateOutletContext]="on(item)" />
                </li>
              }
            </ul>
          }
        }
        @case ('table') {
          <div class="table-scroll">
            <table>
              <thead>
                <tr>
                  @for (cell of block.head; track $index) {
                    <th [class.amount]="block.figures[$index]">
                      <ng-container
                        [ngTemplateOutlet]="line"
                        [ngTemplateOutletContext]="on(cell)"
                      />
                    </th>
                  }
                </tr>
              </thead>
              <tbody>
                @for (row of block.rows; track $index) {
                  <tr>
                    @for (cell of row; track $index) {
                      <td [class.amount]="block.figures[$index]">
                        <ng-container
                          [ngTemplateOutlet]="line"
                          [ngTemplateOutletContext]="on(cell)"
                        />
                      </td>
                    }
                  </tr>
                }
              </tbody>
            </table>
          </div>
        }
      }
    }
  `,
  preserveWhitespaces: false,
  styles: `
    :host {
      display: block;
      overflow-wrap: anywhere;
    }
    p,
    ul,
    ol {
      margin: 0 0 10px;
    }
    ul,
    ol {
      padding-left: 20px;
    }
    li {
      margin-bottom: 4px;
    }
    .table-scroll {
      margin-bottom: 10px;
    }
    table {
      border-collapse: collapse;
      font-size: 0.8125rem;
    }
    th,
    td {
      padding: 4px 12px 4px 0;
      border-bottom: 1px solid var(--mat-sys-outline-variant);
      text-align: left;
      vertical-align: top;
      overflow-wrap: normal;
    }
    th.amount,
    td.amount {
      text-align: right;
    }
  `,
})
export class AnswerTextComponent {
  readonly text = input.required<string>();
  protected readonly blocks = computed(() => format(this.text()));

  protected on(words: unknown): { $implicit: unknown } {
    return { $implicit: words };
  }
}
