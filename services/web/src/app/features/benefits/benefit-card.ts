import { Component, ElementRef, Injector, inject, input, output, signal } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { MatMenuModule } from '@angular/material/menu';
import { ApiClient } from '../../core/api';
import { Assistant } from '../../core/assistant';
import { Benefit } from '../../core/models';
import { money } from '../../core/money';
import { focusOnce } from '../../shared/focus';
import { BenefitFormComponent } from './benefit-form';
import { costWords, kindLabel, refusal, whenWords } from './benefit-words';

/** One benefit as it is on record, with its own changing and removing. */
@Component({
  selector: 'app-benefit-card',
  imports: [BenefitFormComponent, MatButtonModule, MatIconModule, MatMenuModule],
  templateUrl: './benefit-card.html',
  styleUrl: './benefit-card.scss',
})
export class BenefitCardComponent {
  private readonly api = inject(ApiClient);
  private readonly host = inject<ElementRef<HTMLElement>>(ElementRef).nativeElement;
  private readonly injector = inject(Injector);
  protected readonly assistant = inject(Assistant);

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

  // The menu gives the keyboard back to its button as it closes, so it is moved on after that.
  protected change(): void {
    this.editing.set(true);
    this.focus('app-benefit-form input');
  }

  /** Nothing was changed, or nothing is to be removed: back to the button that began it. */
  protected keepIt(): void {
    this.editing.set(false);
    this.removing.set(false);
    this.focus('.row-menu');
  }

  private focus(selector: string): void {
    focusOnce(this.injector, () => this.host.querySelector<HTMLElement>(selector));
  }

  protected saved(benefit: Benefit): void {
    this.editing.set(false);
    this.changed.emit(`Saved ${benefit.name}.`);
  }

  protected askToRemove(): void {
    this.problem.set(null);
    this.removing.set(true);
    this.focus('.panel');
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
