import { Component, computed, inject, input, output, signal } from '@angular/core';
import { FormBuilder, ReactiveFormsModule } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatInputModule } from '@angular/material/input';
import { MatSelectModule } from '@angular/material/select';
import { Observable } from 'rxjs';
import { ApiClient } from '../../core/api';
import { shortDate } from '../../core/money';
import { WaitingPurchase } from '../../core/notebook-models';
import { priceOf } from '../markets/price-words';
import { why } from './idea-words';

/** One purchase and the one line it asks for. */
@Component({
  selector: 'app-purchase-reason',
  imports: [
    MatButtonModule,
    MatFormFieldModule,
    MatInputModule,
    MatSelectModule,
    ReactiveFormsModule,
  ],
  template: `
    <p>
      <strong>{{ purchase().symbol }}</strong
      >, {{ shortDate(purchase().boughtOn) }}
      <span class="muted small">{{ about() }}</span>
    </p>
    <form [formGroup]="form" (ngSubmit)="save()">
      <mat-form-field appearance="outline" subscriptSizing="dynamic" class="why">
        <mat-label>Why did you buy it?</mat-label>
        <input matInput formControlName="why" maxlength="2000" />
      </mat-form-field>
      <mat-form-field appearance="outline" subscriptSizing="dynamic">
        <mat-label>How sure were you?</mat-label>
        <mat-select formControlName="sureness">
          <mat-option value="hunch">A hunch</mat-option>
          <mat-option value="fairly">Fairly sure</mat-option>
          <mat-option value="very">Very sure</mat-option>
        </mat-select>
      </mat-form-field>
      <mat-form-field appearance="outline" subscriptSizing="dynamic">
        <mat-label>Judge it on</mat-label>
        <input matInput type="date" formControlName="horizon" />
        <mat-hint>Empty is one year on</mat-hint>
      </mat-form-field>
      <button mat-stroked-button type="submit" [disabled]="busy()">Save the reason</button>
      <button mat-button type="button" [disabled]="busy()" (click)="none()">
        No particular reason
      </button>
    </form>
    @if (refused(); as said) {
      <p class="state-error-inline" role="alert">{{ said }}</p>
    }
  `,
  styles: `
    :host {
      display: block;
      padding: 8px 0;
      border-bottom: 1px solid var(--mat-sys-outline-variant);
      overflow-wrap: anywhere;
    }
    p {
      margin: 0 0 8px;
    }
    .small {
      font: var(--mat-sys-body-small);
    }
    form {
      display: flex;
      flex-wrap: wrap;
      gap: 8px 12px;
      align-items: center;
    }
    mat-form-field {
      flex: 1 1 160px;
      min-width: 0;
      max-width: 220px;
    }
    .why {
      flex: 1 1 100%;
      max-width: none;
    }
  `,
})
export class PurchaseReasonComponent {
  private readonly api = inject(ApiClient);
  private readonly forms = inject(FormBuilder);

  readonly purchase = input.required<WaitingPurchase>();
  /** Answered: with a reason, or with none. */
  readonly answered = output<'reason' | 'none'>();

  protected readonly busy = signal(false);
  protected readonly refused = signal<string | null>(null);
  protected readonly form = this.forms.nonNullable.group({ why: '', sureness: '', horizon: '' });
  protected readonly shortDate = shortDate;

  protected readonly about = computed(() => {
    const { quantity, price, account, paper } = this.purchase();
    const shares = `${Number(quantity)} ${Number(quantity) === 1 ? 'share' : 'shares'}`;
    return [
      price === null ? shares : `${shares} at ${priceOf(price)}`,
      account ?? (paper ? 'on paper' : 'placed by hand'),
    ].join(', ');
  });

  protected save(): void {
    const { why: text, sureness, horizon } = this.form.getRawValue();
    const body = { why: text, sureness, horizon: horizon || null };
    this.send(this.api.reasonForPurchase(this.purchase().key, body), 'reason');
  }

  protected none(): void {
    this.send(this.api.noReasonForPurchase(this.purchase().key), 'none');
  }

  private send(asked: Observable<unknown>, as: 'reason' | 'none'): void {
    if (this.busy()) return;
    this.busy.set(true);
    this.refused.set(null);
    asked.subscribe({
      next: () => {
        this.busy.set(false);
        this.answered.emit(as);
      },
      error: (error) => {
        this.busy.set(false);
        this.refused.set(why(error, 'That could not be saved.'));
      },
    });
  }
}
