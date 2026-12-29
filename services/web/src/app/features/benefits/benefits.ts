import { Component, computed, inject, signal } from '@angular/core';
import { FormControl, FormGroup, ReactiveFormsModule } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatInputModule } from '@angular/material/input';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { ApiClient } from '../../core/api';
import { LoadState } from '../../core/load-state';
import { Benefit, BenefitReport } from '../../core/models';
import { money, shortDate } from '../../core/money';
import { CategoryBarsComponent } from '../../shared/category-bars';
import { BenefitCardComponent } from './benefit-card';
import { BenefitFormComponent } from './benefit-form';
import { KINDS, kindLabel, refusal } from './benefit-words';

/**
 * Benefits and insurance, as a person wrote them down (D-28). It opens on what is in effect; adding
 * one and what has ended are folded away. What starts later is not folded: next year's plans are
 * written down before next year.
 */
@Component({
  selector: 'app-benefits',
  imports: [
    BenefitCardComponent,
    BenefitFormComponent,
    CategoryBarsComponent,
    MatButtonModule,
    MatCardModule,
    MatFormFieldModule,
    MatInputModule,
    MatProgressBarModule,
    ReactiveFormsModule,
  ],
  templateUrl: './benefits.html',
  styleUrl: './benefits.scss',
})
export class BenefitsComponent {
  private readonly api = inject(ApiClient);

  protected readonly report = new LoadState<BenefitReport>('Could not load your benefits.');
  /** What the last change did. */
  protected readonly notice = signal<string | null>(null);
  protected readonly adding = signal(false);

  protected readonly changingPaychecks = signal(false);
  protected readonly paychecks = new FormGroup({
    count: new FormControl('', { nonNullable: true }),
  });
  protected readonly savingPaychecks = signal(false);
  protected readonly paychecksProblem = signal<string | null>(null);

  protected readonly money = money;
  protected readonly shortDate = shortDate;
  protected readonly current = computed(() => this.having('current'));
  protected readonly groups = computed(() => {
    const current = this.current();
    return KINDS.map((k) => ({ ...k, benefits: current.filter((b) => b.kind === k.kind) })).filter(
      (group) => group.benefits.length > 0,
    );
  });
  protected readonly upcoming = computed(() => this.having('upcoming'));
  protected readonly firstLater = computed(
    () =>
      this.upcoming()
        .map((b) => b.startsOn)
        .sort()[0],
  );
  /** The largest first. One with no cost on record is not a bar of nothing: the strip counts it. */
  protected readonly costs = computed(() =>
    this.current()
      .filter((b) => b.yearlyCost !== null)
      .map((b) => ({ key: b.id, name: b.name, note: kindLabel(b.kind), amount: b.yearlyCost! }))
      .sort((a, b) => b.amount - a.amount),
  );
  /** The latest to end first. */
  protected readonly ended = computed(() =>
    this.having('ended').sort((a, b) => (b.endsOn ?? '').localeCompare(a.endsOn ?? '')),
  );

  /** What the total leaves out, or null when it leaves out nothing. */
  protected readonly leftOut = computed(() => {
    const r = this.report.value();
    if (!r || r.yearlyTotal === null || r.withoutCost === 0) return null;
    return r.withoutCost === 1
      ? '1 of them has no cost on record and is not in that.'
      : `${r.withoutCost} of them have no cost on record and are not in that.`;
  });

  constructor() {
    this.load();
  }

  protected changed(what: string): void {
    this.notice.set(what);
    this.load();
  }

  protected added(benefit: Benefit): void {
    this.adding.set(false);
    this.changed(`Added ${benefit.name}.`);
  }

  protected changePaychecks(now: number): void {
    this.paychecks.setValue({ count: String(now) });
    this.paychecksProblem.set(null);
    this.changingPaychecks.set(true);
  }

  protected savePaychecks(): void {
    if (this.savingPaychecks()) return;
    const typed = this.paychecks.getRawValue().count.trim();
    if (!/^\d{1,3}$/.test(typed)) {
      this.paychecksProblem.set('Paychecks in a year is a whole number from 1 to 53.');
      return;
    }
    this.savingPaychecks.set(true);
    this.paychecksProblem.set(null);
    this.api.setPaychecksPerYear(Number(typed)).subscribe({
      next: () => {
        this.savingPaychecks.set(false);
        this.changingPaychecks.set(false);
        this.changed(`Counting ${typed} paychecks a year.`);
      },
      error: (error: unknown) => {
        this.savingPaychecks.set(false);
        this.paychecksProblem.set(refusal(error, 'Could not save the number of paychecks.'));
      },
    });
  }

  private load(): void {
    this.report.run(this.api.benefits());
  }

  private having(status: Benefit['status']): Benefit[] {
    return (this.report.value()?.benefits ?? []).filter((b) => b.status === status);
  }
}
