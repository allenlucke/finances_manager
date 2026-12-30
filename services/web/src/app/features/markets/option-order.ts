import { Component, inject, output, signal } from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { FormBuilder, FormGroupDirective, ReactiveFormsModule, Validators } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatInputModule } from '@angular/material/input';
import { MatSelectModule } from '@angular/material/select';
import { distinctUntilChanged, startWith, skip } from 'rxjs';
import { ApiClient } from '../../core/api';
import { clearAfterSave } from '../../core/forms';
import { LoadState } from '../../core/load-state';
import {
  OptionEstimate,
  OptionExpirations,
  OptionIntent,
  OptionKind,
  OptionStrikes,
  TradeOrder,
} from '../../core/models';
import { money, shortDate, shortMoment } from '../../core/money';
import { estimateWords } from './option-words';

const TICKER = /^[A-Za-z][A-Za-z0-9.\-]{0,15}$/;

/**
 * Writes down an option to sell on paper (M13f): a covered call or a cash-secured put, and nothing else.
 * The contract is picked from the broker's list, never typed. What it means is worked out by the server
 * and said on the draft, before anybody confirms it.
 */
@Component({
  selector: 'app-option-order',
  imports: [
    ReactiveFormsModule,
    MatButtonModule,
    MatFormFieldModule,
    MatInputModule,
    MatSelectModule,
  ],
  templateUrl: './option-order.html',
  styleUrl: './option-order.scss',
})
export class OptionOrderComponent {
  readonly drafted = output<TradeOrder>();

  private readonly api = inject(ApiClient);
  private readonly forms = inject(FormBuilder);

  protected readonly expirations = new LoadState<OptionExpirations>(
    'Could not load the expirations.',
  );
  protected readonly strikes = new LoadState<OptionStrikes>('Could not load the strikes.');
  protected readonly estimate = new LoadState<OptionEstimate>('Could not load an estimate.');
  protected readonly busy = signal(false);
  /** The last refusal, under the form until the next try. */
  protected readonly refused = signal<string | null>(null);

  protected readonly form = this.forms.nonNullable.group({
    intent: ['covered_call' as OptionIntent, Validators.required],
    symbol: ['', [Validators.required, Validators.pattern(TICKER)]],
    expiresOn: ['', Validators.required],
    strike: ['', Validators.required],
    contracts: ['1', [Validators.required, Validators.pattern(/^[1-9]\d{0,5}$/)]],
    limitPrice: ['', [Validators.required, Validators.pattern(/^(?!0+(\.0+)?$)\d+(\.\d{1,2})?$/)]],
    rationale: [''],
  });

  protected readonly money = money;
  protected readonly shortDate = shortDate;
  protected readonly shortMoment = shortMoment;
  protected readonly estimateWords = estimateWords;

  constructor() {
    const { intent, expiresOn, strike } = this.form.controls;
    // Emptying the form after a save sets the same intent again, which asks for nothing.
    intent.valueChanges
      .pipe(startWith(intent.value), distinctUntilChanged(), skip(1), takeUntilDestroyed())
      .subscribe(() => this.loadExpirations());
    expiresOn.valueChanges.pipe(takeUntilDestroyed()).subscribe(() => this.loadStrikes());
    strike.valueChanges.pipe(takeUntilDestroyed()).subscribe(() => this.loadEstimate());
  }

  protected get kind(): OptionKind {
    return this.form.controls.intent.value === 'covered_call' ? 'call' : 'put';
  }

  private get symbol(): string {
    return this.form.controls.symbol.value.trim().toUpperCase();
  }

  /** Another share, or the other kind: nothing picked before is about it. */
  protected loadExpirations(): void {
    this.form.controls.expiresOn.setValue('');
    this.expirations.clear();
    if (this.form.controls.symbol.valid) {
      this.expirations.run(this.api.optionExpirations(this.symbol, this.kind));
    }
  }

  private loadStrikes(): void {
    this.form.controls.strike.setValue('');
    this.strikes.clear();
    const expiresOn = this.form.controls.expiresOn.value;
    if (expiresOn) {
      this.strikes.run(this.api.optionStrikes(this.symbol, this.kind, expiresOn));
    }
  }

  private loadEstimate(): void {
    this.estimate.clear();
    const { expiresOn, strike } = this.form.getRawValue();
    if (strike) {
      this.estimate.run(this.api.optionEstimate(this.symbol, this.kind, expiresOn, strike));
    }
  }

  protected save(directive?: FormGroupDirective): void {
    if (this.form.invalid || this.busy()) return;
    const value = this.form.getRawValue();
    this.busy.set(true);
    this.refused.set(null);
    this.api
      .proposeOption({
        symbol: this.symbol,
        intent: value.intent,
        kind: this.kind,
        expiresOn: value.expiresOn,
        strike: value.strike,
        contracts: value.contracts,
        limitPrice: value.limitPrice,
        proposedBy: 'person',
        rationale: value.rationale || null,
      })
      .subscribe({
        next: (order) => {
          this.busy.set(false);
          clearAfterSave(this.form, directive, {
            intent: value.intent,
            symbol: '',
            expiresOn: '',
            strike: '',
            contracts: '1',
            limitPrice: '',
            rationale: '',
          });
          this.expirations.clear();
          this.drafted.emit(order);
        },
        error: (error: { error?: { detail?: string | null } | null }) => {
          this.busy.set(false);
          this.refused.set(error?.error?.detail || 'Could not save the draft.');
        },
      });
  }
}
