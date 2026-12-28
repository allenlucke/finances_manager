import {
  Component,
  ElementRef,
  effect,
  inject,
  input,
  output,
  signal,
  viewChild,
} from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { MatTooltipModule } from '@angular/material/tooltip';
import { ApiClient } from '../../core/api';
import { Benefit } from '../../core/models';
import { money } from '../../core/money';
import { AskAboutComponent } from '../../shared/ask-about';
import { BenefitFormComponent } from './benefit-form';
import { costWords, kindLabel, refusal, whenWords } from './benefit-words';

/** One benefit as it is on record, with its own changing and removing. */
@Component({
  selector: 'app-benefit-card',
  imports: [
    AskAboutComponent,
    BenefitFormComponent,
    MatButtonModule,
    MatIconModule,
    MatTooltipModule,
  ],
  templateUrl: './benefit-card.html',
  styleUrl: './benefit-card.scss',
})
export class BenefitCardComponent {
  private readonly api = inject(ApiClient);
  private readonly removePanel = viewChild<ElementRef<HTMLElement>>('removePanel');
  private readonly form = viewChild<BenefitFormComponent, ElementRef<HTMLElement>>(
    BenefitFormComponent,
    {
      read: ElementRef,
    },
  );

  readonly benefit = input.required<Benefit>();
  /** Where no heading above says what kind it is. */
  readonly showKind = input(false);
  /** Saved or removed: what is on show is out of date. */
  readonly changed = output<string>();

  protected readonly editing = signal(false);
  protected readonly removing = signal(false);
  protected readonly busy = signal(false);
  protected readonly problem = signal<string | null>(null);

  protected readonly money = money;
  protected readonly kindLabel = kindLabel;
  protected readonly costWords = costWords;
  protected readonly whenWords = whenWords;

  constructor() {
    // The button that was pressed is gone, so the cursor goes to what took its place.
    effect(() => this.removePanel()?.nativeElement.focus());
    effect(() => this.form()?.nativeElement.querySelector<HTMLElement>('input')?.focus());
  }

  protected saved(benefit: Benefit): void {
    this.editing.set(false);
    this.changed.emit(`Saved ${benefit.name}.`);
  }

  protected askToRemove(): void {
    this.problem.set(null);
    this.removing.set(true);
  }

  protected remove(): void {
    if (this.busy()) return;
    this.busy.set(true);
    this.problem.set(null);
    this.api.removeBenefit(this.benefit().id).subscribe({
      next: () => {
        this.busy.set(false);
        this.removing.set(false);
        this.changed.emit(`Removed ${this.benefit().name}.`);
      },
      error: (error: unknown) => {
        this.busy.set(false);
        this.problem.set(refusal(error, 'Could not remove the benefit.'));
      },
    });
  }
}
