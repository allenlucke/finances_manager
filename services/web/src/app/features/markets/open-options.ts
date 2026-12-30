import { Component, inject, input, output, signal } from '@angular/core';
import { FormBuilder, ReactiveFormsModule, Validators } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatMenuModule } from '@angular/material/menu';
import { MatTableModule } from '@angular/material/table';
import { ApiClient } from '../../core/api';
import { LoadState } from '../../core/load-state';
import { OpenOption, OpenOptions, OptionEstimate, TradeOrder } from '../../core/models';
import { money, shortDate, shortMoment } from '../../core/money';
import { AskFirst } from '../../shared/ask-first';
import { estimateWords } from './option-words';

/**
 * Options the paper account has sold and still owes something on (M13f), and what became of those that
 * are gone. One is bought back by writing a draft for it, which goes through the same gates.
 */
@Component({
  selector: 'app-open-options',
  imports: [
    ReactiveFormsModule,
    MatButtonModule,
    MatFormFieldModule,
    MatIconModule,
    MatInputModule,
    MatMenuModule,
    MatTableModule,
  ],
  templateUrl: './open-options.html',
  styleUrl: './open-options.scss',
})
export class OpenOptionsComponent {
  readonly sold = input.required<OpenOptions>();
  readonly drafted = output<TradeOrder>();

  private readonly api = inject(ApiClient);
  private readonly askFirst = inject(AskFirst);

  protected readonly closing = signal<OpenOption | null>(null);
  protected readonly estimate = new LoadState<OptionEstimate>('Could not load an estimate.');
  protected readonly busy = signal(false);
  protected readonly refused = signal<string | null>(null);
  protected readonly form = inject(FormBuilder).nonNullable.group({
    contracts: ['', [Validators.required, Validators.pattern(/^[1-9]\d{0,5}$/)]],
    limitPrice: ['', [Validators.required, Validators.pattern(/^(?!0+(\.0+)?$)\d+(\.\d{1,2})?$/)]],
  });

  protected readonly columns = ['what', 'takenIn', 'expires', 'more'];
  protected readonly money = money;
  protected readonly shortDate = shortDate;
  protected readonly shortMoment = shortMoment;
  protected readonly estimateWords = estimateWords;

  protected begin(option: OpenOption): void {
    this.refused.set(null);
    this.form.reset({ contracts: String(option.closable), limitPrice: '' });
    this.closing.set(option);
    this.estimate.run(
      this.api.optionEstimate(option.symbol, option.kind, option.expiresOn, String(option.strike)),
    );
  }

  protected ask(): void {
    const option = this.closing();
    if (!option || this.form.invalid || this.busy()) return;
    const { contracts, limitPrice } = this.form.getRawValue();
    this.askFirst.ask(
      {
        title: 'Write a draft to buy it back?',
        says: [
          `${contracts} of the ${option.description} that expire on ${shortDate(option.expiresOn)}, ` +
            `for at most ${money(Number(limitPrice))} a share.`,
          'Nothing is sent. The draft waits on the list until you confirm it.',
        ],
        verb: 'Write the draft',
        keep: 'Not now',
      },
      () => this.draft(option, contracts, limitPrice),
    );
  }

  private draft(option: OpenOption, contracts: string, limitPrice: string): void {
    this.busy.set(true);
    this.refused.set(null);
    this.api
      .proposeOption({
        symbol: option.symbol,
        intent: 'buy_to_close',
        kind: option.kind,
        expiresOn: option.expiresOn,
        strike: String(option.strike),
        contracts,
        limitPrice,
        proposedBy: 'person',
        rationale: null,
      })
      .subscribe({
        next: (order) => {
          this.busy.set(false);
          this.closing.set(null);
          this.drafted.emit(order);
        },
        error: (error: { error?: { detail?: string | null } | null }) => {
          this.busy.set(false);
          this.refused.set(error?.error?.detail || 'Could not save the draft.');
        },
      });
  }
}
