import {
  Component,
  ElementRef,
  Injector,
  computed,
  inject,
  input,
  output,
  signal,
} from '@angular/core';
import { FormBuilder, ReactiveFormsModule } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatMenuModule } from '@angular/material/menu';
import { MatSelectModule } from '@angular/material/select';
import { MatTooltipModule } from '@angular/material/tooltip';
import { RouterLink } from '@angular/router';
import { Observable } from 'rxjs';
import { ApiClient } from '../../core/api';
import { LoadState } from '../../core/load-state';
import { TradeOrder } from '../../core/models';
import { shortDate, shortMoment } from '../../core/money';
import { Idea, IdeaMark } from '../../core/notebook-models';
import { focusOnce } from '../../shared/focus';
import { pct } from './figures';
import { MARKS, REPLIES, SURENESS, WHOSE, why } from './idea-words';
import { ReturnBarsComponent, rangeOf } from './return-bars';
import { WORDS } from './strategy-words';

/**
 * One idea: whose it is, the claim, how it stands or how it ended beside SPY, and what was said back. The
 * words of an idea and of a reply are bound as text. The idea's return is blue and SPY's is grey.
 */
@Component({
  selector: 'app-idea-card',
  imports: [
    MatButtonModule,
    MatFormFieldModule,
    MatIconModule,
    MatInputModule,
    MatMenuModule,
    MatSelectModule,
    MatTooltipModule,
    ReactiveFormsModule,
    ReturnBarsComponent,
    RouterLink,
  ],
  templateUrl: './idea-card.html',
  styleUrl: './idea-card.scss',
})
export class IdeaCardComponent {
  private readonly api = inject(ApiClient);
  private readonly forms = inject(FormBuilder);
  private readonly injector = inject(Injector);
  private readonly host = inject<ElementRef<HTMLElement>>(ElementRef);

  readonly idea = input.required<Idea>();
  /** The one this is a change of mind about, when it is. */
  readonly earlier = input<Idea | null>(null);
  readonly changed = output<Idea>();
  readonly changeMind = output<Idea>();

  protected readonly editing = signal<'order' | 'not' | null>(null);
  protected readonly orders = new LoadState<TradeOrder[]>('Could not load the orders.');
  protected readonly busy = signal(false);
  protected readonly refused = signal<string | null>(null);

  protected readonly reply = this.forms.nonNullable.group({ kind: 'agreement', text: '' });
  protected readonly notActed = this.forms.nonNullable.group({ why: '' });

  protected readonly WORDS = WORDS;
  protected readonly SURENESS = SURENESS;
  protected readonly REPLIES = REPLIES;
  protected readonly MARKS = MARKS;
  protected readonly WHOSE = WHOSE;
  protected readonly pct = pct;
  protected readonly shortDate = shortDate;
  protected readonly shortMoment = shortMoment;

  protected readonly checkable = computed(() => {
    const { direction, horizon } = this.idea();
    return [direction && `goes ${direction}`, horizon && `by ${shortDate(horizon)}`]
      .filter(Boolean)
      .join(' ');
  });
  /** The figures drawn: how it stands while it is open, and its outcome once it is over. */
  protected readonly shown = computed(() => {
    const { soFar, outcome } = this.idea();
    const of = soFar ?? (outcome?.notMeasured === null ? outcome : null);
    if (!of) return null;
    const share = Number(of.shareReturn);
    const index = Number(of.indexReturn);
    return {
      share,
      index,
      fake: of.fake,
      on: soFar ? soFar.on : outcome!.measuredOn,
      range: rangeOf([share, index]),
    };
  });
  /** What was written down on the way. The horizon's own is above. */
  protected readonly onTheWay = computed(() =>
    this.idea().marks.filter((m) => m.mark !== 'horizon'),
  );
  protected readonly theirOrders = computed(() =>
    (this.orders.value() ?? []).filter((o) => o.symbol === this.idea().symbol),
  );

  protected outcomeWords(mark: IdeaMark): string {
    const right = mark.right ? 'It was right' : 'It was not right';
    if (mark.beatIndex === null) return `${right}.`;
    if (mark.right === mark.beatIndex)
      return `${right} and it ${mark.beatIndex ? 'beat' : 'did not beat'} the index.`;
    return `${right}, but it ${mark.beatIndex ? 'beat' : 'did not beat'} the index.`;
  }

  protected edit(what: 'order' | 'not'): void {
    this.refused.set(null);
    this.editing.set(what);
    if (what === 'order') this.orders.run(this.api.recentOrders(200));
    focusOnce(this.injector, () =>
      this.host.nativeElement.querySelector<HTMLElement>('.acting input, .acting button'),
    );
  }

  protected close(): void {
    this.editing.set(null);
    focusOnce(this.injector, () => this.host.nativeElement.querySelector<HTMLElement>('.row-menu'));
  }

  protected link(order: TradeOrder): void {
    this.send(this.api.ideaActedOn(this.idea().id, { orderId: order.id }), () => this.close());
  }

  protected saveNotActed(): void {
    const reason = this.notActed.controls.why.value;
    this.send(this.api.ideaActedOn(this.idea().id, { why: reason }), () => {
      this.notActed.reset();
      this.close();
    });
  }

  protected withdraw(): void {
    this.send(this.api.withdrawIdea(this.idea().id));
  }

  protected sendReply(): void {
    const { kind, text } = this.reply.getRawValue();
    this.send(this.api.replyToIdea(this.idea().id, kind, text), () => this.reply.reset());
  }

  private send(asked: Observable<Idea>, then?: () => void): void {
    if (this.busy()) return;
    this.busy.set(true);
    this.refused.set(null);
    asked.subscribe({
      next: (idea) => {
        this.busy.set(false);
        then?.();
        this.changed.emit(idea);
      },
      error: (error) => {
        this.busy.set(false);
        this.refused.set(why(error, 'That could not be saved.'));
      },
    });
  }
}
