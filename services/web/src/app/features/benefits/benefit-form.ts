import { Component, OnInit, inject, input, output, signal } from '@angular/core';
import { FormArray, FormControl, FormGroup, ReactiveFormsModule } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatSelectModule } from '@angular/material/select';
import { ApiClient } from '../../core/api';
import { Benefit, BenefitFigure, BenefitKind, CostPer, SaveBenefit } from '../../core/models';
import { typedAmount } from '../../core/money';
import { COST_PER, KINDS, refusal } from './benefit-words';

const text = (value = '') => new FormControl(value, { nonNullable: true });
/** An amount on record as a person would type it. */
const asTyped = (amount: number | null | undefined) => amount?.toFixed(2) ?? '';
const figureRow = (f?: BenefitFigure) =>
  new FormGroup({
    label: text(f?.label),
    amount: text(asTyped(f?.amount)),
    text: text(f?.text ?? ''),
  });

/** Adding a benefit, or changing one: the whole record at once, because saving replaces it whole. */
@Component({
  selector: 'app-benefit-form',
  imports: [
    ReactiveFormsModule,
    MatButtonModule,
    MatFormFieldModule,
    MatIconModule,
    MatInputModule,
    MatSelectModule,
  ],
  templateUrl: './benefit-form.html',
  styleUrl: './benefit-form.scss',
})
export class BenefitFormComponent implements OnInit {
  private readonly api = inject(ApiClient);

  /** The one being changed, or null when adding. */
  readonly benefit = input<Benefit | null>(null);
  readonly saved = output<Benefit>();
  readonly cancelled = output<void>();

  protected readonly kinds = KINDS;
  protected readonly costPer = COST_PER;
  protected readonly saving = signal(false);
  /** Why it was not saved, in a sentence. */
  protected readonly problem = signal<string | null>(null);

  protected readonly form = new FormGroup({
    kind: new FormControl<BenefitKind>('medical', { nonNullable: true }),
    name: text(),
    provider: text(),
    covers: text(),
    startsOn: text(),
    endsOn: text(),
    costAmount: text(),
    costPer: new FormControl<CostPer>('paycheck', { nonNullable: true }),
    notes: text(),
    figures: new FormArray([figureRow()]),
  });

  ngOnInit(): void {
    this.fill(this.benefit());
  }

  protected addFigure(): void {
    this.form.controls.figures.push(figureRow());
  }

  protected dropFigure(index: number): void {
    this.form.controls.figures.removeAt(index);
  }

  protected save(): void {
    if (this.saving()) return;
    const body = this.read();
    if (typeof body === 'string') {
      this.problem.set(body);
      return;
    }
    this.problem.set(null);
    this.saving.set(true);
    const was = this.benefit();
    (was ? this.api.saveBenefit(was.id, body) : this.api.addBenefit(body)).subscribe({
      next: (benefit) => {
        this.saving.set(false);
        if (!was) this.fill(null);
        this.saved.emit(benefit);
      },
      error: (error: unknown) => {
        this.saving.set(false);
        this.problem.set(refusal(error, 'Could not save the benefit.'));
      },
    });
  }

  /** What to send, or the sentence that says what is wrong with it. */
  private read(): SaveBenefit | string {
    const v = this.form.getRawValue();
    if (!v.name.trim()) return 'A benefit needs a name.';
    if (!v.startsOn) return 'A benefit needs the day it starts.';
    const cost = amountOf(v.costAmount);
    if (cost === undefined) return notAnAmount(v.costAmount);
    const figures: SaveBenefit['figures'] = [];
    for (const row of v.figures) {
      // A row nobody wrote in is not a figure.
      if (!row.label.trim() && !row.amount.trim() && !row.text.trim()) continue;
      const amount = amountOf(row.amount);
      if (amount === undefined) return notAnAmount(row.amount);
      figures.push({ label: row.label.trim(), amount, text: row.text.trim() || null });
    }
    return {
      kind: v.kind,
      name: v.name.trim(),
      provider: v.provider.trim() || null,
      covers: v.covers.trim() || null,
      startsOn: v.startsOn,
      endsOn: v.endsOn || null,
      costAmount: cost,
      costPer: cost === null ? null : v.costPer,
      notes: v.notes.trim() || null,
      figures,
    };
  }

  private fill(b: Benefit | null): void {
    this.form.setControl('figures', new FormArray((b?.figures ?? [undefined]).map(figureRow)));
    this.form.patchValue({
      kind: b?.kind ?? 'medical',
      name: b?.name ?? '',
      provider: b?.provider ?? '',
      covers: b?.covers ?? '',
      startsOn: b?.startsOn ?? '',
      endsOn: b?.endsOn ?? '',
      costAmount: asTyped(b?.costAmount),
      costPer: b?.costPer ?? 'paycheck',
      notes: b?.notes ?? '',
    });
  }
}

/** The amount as text, null when left blank, undefined when it is not one. */
function amountOf(typed: string): string | null | undefined {
  return typed.trim() ? (typedAmount(typed.trim().replace(/^\$/, '')) ?? undefined) : null;
}

function notAnAmount(typed: string): string {
  return `"${typed.trim()}" is not an amount. Write it like 1,200.50, or put words under "In words".`;
}
