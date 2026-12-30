import { Component, computed, input, signal } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { shortDate, shortMoment } from '../../core/money';
import { OptionWatch } from '../../core/symbol-models';
import { counted } from '../../core/words';
import { TimeChartComponent } from '../../shared/time-chart';
import { sourceName } from './price-words';

/** Sessions listed before a person asks for the rest. */
const FEW = 10;
/** Fewer than this is dots and not a line worth reading. */
const TO_DRAW = 5;

/**
 * What a share's options did, as it is kept: the server's sentences, then the sessions. Nothing about
 * options is worded here but what a column and the line are.
 */
@Component({
  selector: 'app-option-watch',
  imports: [MatButtonModule, TimeChartComponent],
  templateUrl: './option-watch.html',
  styleUrl: './option-watch.scss',
})
export class OptionWatchComponent {
  readonly watch = input.required<OptionWatch>();

  protected readonly all = signal(false);
  protected readonly newestFirst = computed(() => [...this.watch().sessions].reverse());
  protected readonly shown = computed(() =>
    this.all() ? this.newestFirst() : this.newestFirst().slice(0, FEW),
  );
  protected readonly line = computed(() => {
    const points = this.watch().sessions.flatMap((s) =>
      s.movePct === null ? [] : [{ asOf: s.day, amount: s.movePct }],
    );
    return points.length >= TO_DRAW ? points : null;
  });
  protected readonly expires = (day: string): string[] => {
    const on = this.watch().sessions.find((s) => s.day === day)?.moveExpiresOn;
    return on ? [`By ${shortDate(on)}`] : [];
  };

  protected readonly shortDate = shortDate;
  protected readonly shortMoment = shortMoment;
  protected readonly sourceName = sourceName;
  protected readonly counted = counted;
}
