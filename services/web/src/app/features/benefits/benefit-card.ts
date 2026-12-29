import { Component, ElementRef, Injector, inject, input, output, signal } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { MatMenuModule } from '@angular/material/menu';
import { ApiClient } from '../../core/api';
import { Assistant } from '../../core/assistant';
import { Benefit } from '../../core/models';
import { money } from '../../core/money';
import { counted } from '../../core/words';
import { AskFirst } from '../../shared/ask-first';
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
  private readonly askFirst = inject(AskFirst);
  protected readonly assistant = inject(Assistant);

  readonly benefit = input.required<Benefit>();
  /** Where no heading above says what kind it is. */
  readonly showKind = input(false);
  /** Saved or removed: what is on show is out of date. */
  readonly changed = output<string>();

  protected readonly editing = signal(false);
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

  /** Nothing was changed: back to the button that began it. */
  protected keepIt(): void {
    this.editing.set(false);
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
    const b = this.benefit();
    this.problem.set(null);
    const goes = [
      ...(b.figures.length ? [`${counted(b.figures.length, 'figure')}`] : []),
      ...(b.notes ? ['its notes'] : []),
    ].join(' and ');
    this.askFirst.ask(
      {
        title: `Remove ${b.name}?`,
        says: [
          `${kindLabel(b.kind)}. ${costWords(b)}. ${whenWords(b)}.`,
          (goes ? `This also removes ${goes}. ` : '') + 'This cannot be undone.',
          'If it has only ended, keep it, choose "Change it" and give it a last day. It then stays on record.',
        ],
        verb: 'Remove it',
      },
      () => this.remove(),
    );
  }

  private remove(): void {
    if (this.busy()) return;
    this.busy.set(true);
    this.problem.set(null);
    this.api.removeBenefit(this.benefit().id).subscribe({
      next: () => {
        this.busy.set(false);
        this.changed.emit(`Removed ${this.benefit().name}.`);
      },
      error: (error: unknown) => {
        this.busy.set(false);
        this.problem.set(refusal(error, 'Could not remove the benefit.'));
      },
    });
  }
}
