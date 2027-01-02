import { Component, WritableSignal, computed, inject, signal } from '@angular/core';
import { FormBuilder, ReactiveFormsModule } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatMenuModule } from '@angular/material/menu';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { MatSelectModule } from '@angular/material/select';
import { RouterLink } from '@angular/router';
import { Observable } from 'rxjs';
import { ApiClient } from '../../core/api';
import {
  EventSet,
  EventSetDetail,
  EventStudy,
  KeptEventStudy,
  MarketEvent,
  NewEvent,
  RefusedEvent,
} from '../../core/event-models';
import { LoadState } from '../../core/load-state';
import { shortDate } from '../../core/money';
import { counted } from '../../core/words';
import { AskFirst } from '../../shared/ask-first';
import { EventStudyResultComponent } from './event-study-result';
import { InsiderWatchCard } from './insider-watch-card';
import { pastedEvents } from './pasted-events';

type Refusal = { error?: { detail?: string | null; refused?: RefusedEvent[] } | null };

const TIMINGS = {
  before: 'before the open',
  during: 'during the session',
  after: 'after the close',
};

/** Dated events, the sets they are in, and what shares did after them (D-19). */
@Component({
  selector: 'app-event-studies',
  imports: [
    EventStudyResultComponent,
    InsiderWatchCard,
    MatButtonModule,
    MatCardModule,
    MatFormFieldModule,
    MatIconModule,
    MatInputModule,
    MatMenuModule,
    MatProgressBarModule,
    MatSelectModule,
    ReactiveFormsModule,
    RouterLink,
  ],
  templateUrl: './event-studies.html',
  styleUrl: './event-studies.scss',
})
export class EventStudiesComponent {
  private readonly api = inject(ApiClient);
  private readonly askFirst = inject(AskFirst);
  private readonly forms = inject(FormBuilder);

  protected readonly sets = new LoadState<EventSet[]>('Could not load the sets of events.');
  protected readonly kept = new LoadState<KeptEventStudy[]>('Could not load the studies.');
  protected readonly study = new LoadState<EventStudy>('Could not load that study.');
  protected readonly opened = new LoadState<EventSetDetail>('Could not load those events.');

  protected readonly openSet = signal<number | null>(null);
  protected readonly busy = signal(false);
  protected readonly adding = signal(false);
  /** What a set or a study could not do. Kept until the next try. */
  protected readonly notice = signal<string | null>(null);
  /** Why nothing was saved, one line each, under the form that was refused. Kept until the next try. */
  protected readonly oneRefused = signal<string[]>([]);
  protected readonly listRefused = signal<string[]>([]);
  protected readonly added = signal<string | null>(null);

  protected readonly allEvents = computed(() =>
    (this.sets.value() ?? []).reduce((sum, set) => sum + set.events, 0),
  );

  protected readonly where = this.forms.nonNullable.group({ set: '', kind: '' });
  protected readonly one = this.forms.nonNullable.group({
    symbol: '',
    day: '',
    timing: '',
    who: '',
    direction: '',
    link: '',
  });
  protected readonly list = this.forms.nonNullable.group({ text: '' });
  protected readonly results = this.forms.nonNullable.group({ companies: '' });

  protected readonly counted = counted;
  protected readonly shortDate = shortDate;

  constructor() {
    this.loadSets();
    this.loadKept(true);
  }

  private loadSets(): void {
    this.sets.run(this.api.eventSets());
  }

  private loadKept(openNewest = false): void {
    this.kept.run(this.api.eventStudies(), (all) => {
      if (openNewest && all.length) this.open(all[0].id);
    });
  }

  protected open(id: number): void {
    this.study.run(this.api.eventStudy(id));
  }

  protected days(set: EventSet): string {
    if (!set.firstDay) return 'No events in it';
    const from = shortDate(set.firstDay);
    return set.firstDay === set.lastDay ? from : `${from} to ${shortDate(set.lastDay)}`;
  }

  protected aboutEvent(event: MarketEvent): string {
    return [
      event.kind,
      event.who,
      event.timing ? TIMINGS[event.timing] : 'time of day not known',
      event.direction ? `said ${event.direction}` : null,
    ]
      .filter(Boolean)
      .join(', ');
  }

  protected toggle(set: EventSet): void {
    if (this.openSet() === set.id) {
      this.openSet.set(null);
      return;
    }
    this.openSet.set(set.id);
    this.opened.clear();
    this.opened.run(this.api.eventSet(set.id));
  }

  // --- running ---

  protected runSet(set: EventSet): void {
    this.run(this.api.runEventStudy({ setId: set.id }));
  }

  protected runResults(): void {
    const names = this.results.controls.companies.value.split(/[\s,]+/).filter(Boolean);
    if (!names.length) {
      this.notice.set('Name at least one company, such as AAPL.');
      return;
    }
    this.run(this.api.runEventStudy({ resultsOf: names }));
  }

  private run(asked: Observable<EventStudy>): void {
    if (this.busy()) return;
    this.busy.set(true);
    this.notice.set(null);
    asked.subscribe({
      next: (study) => {
        this.busy.set(false);
        this.study.clear();
        this.study.value.set(study);
        this.loadKept();
      },
      error: (error: Refusal) => {
        this.busy.set(false);
        this.notice.set(error?.error?.detail || 'The study could not be run.');
      },
    });
  }

  // --- entering ---

  protected addOne(): void {
    const event = { ...this.one.getRawValue(), kind: this.where.controls.kind.value };
    this.add(
      [event],
      this.oneRefused,
      (r) => (r.symbol ? `${r.symbol}: ${r.reason}` : r.reason),
      () => this.one.reset(),
    );
  }

  protected addList(): void {
    const { events, lines } = pastedEvents(
      this.list.controls.text.value,
      this.where.controls.kind.value,
    );
    if (!events.length) {
      this.added.set(null);
      this.listRefused.set(['There is no event in the list yet.']);
      return;
    }
    const line = (r: RefusedEvent) =>
      `Line ${lines[r.row - 1] ?? r.row}${r.symbol ? ` (${r.symbol})` : ''}: ${r.reason}`;
    this.add(events, this.listRefused, line, () => this.list.reset());
  }

  private add(
    events: NewEvent[],
    refused: WritableSignal<string[]>,
    worded: (r: RefusedEvent) => string,
    then: () => void,
  ): void {
    if (this.adding()) return;
    this.added.set(null);
    refused.set([]);
    const set = this.where.controls.set.value.trim();
    if (!set) {
      refused.set(['Give the set a name, such as "TV picks 2026".']);
      return;
    }
    this.adding.set(true);
    this.api.addEvents(set, events).subscribe({
      next: (saved) => {
        this.adding.set(false);
        this.added.set(
          `Added ${counted(events.length, 'event')}. "${saved.name}" has ${counted(saved.events, 'event')} now.`,
        );
        then();
        this.loadSets();
        if (this.openSet() === saved.id) this.opened.run(this.api.eventSet(saved.id));
      },
      error: (error: Refusal) => {
        this.adding.set(false);
        const rows = error?.error?.refused;
        refused.set(
          rows?.length
            ? rows.map(worded)
            : [error?.error?.detail || 'The events could not be saved.'],
        );
      },
    });
  }

  // --- removing ---

  protected askToRemoveEvent(event: MarketEvent): void {
    this.askFirst.ask(
      {
        title: `Remove ${event.symbol} on ${shortDate(event.day)}?`,
        says: [
          `${this.aboutEvent(event)}.`,
          'The other events in the set stay, and so do the studies already kept. This cannot be undone.',
        ],
        verb: 'Remove the event',
      },
      () =>
        this.remove(this.api.removeEvent(event.id), 'Could not remove that event.', () => {
          this.loadSets();
          const open = this.openSet();
          if (open !== null) this.opened.run(this.api.eventSet(open));
        }),
    );
  }

  protected askToRemoveSet(set: EventSet): void {
    this.askFirst.ask(
      {
        title: `Remove the set "${set.name}"?`,
        says: [
          `${counted(set.events, 'event')} on ${counted(set.symbols, 'symbol')}. ${this.days(set)}.`,
          'Its events go with it, and this cannot be undone. What its studies found stays.',
        ],
        verb: 'Remove the set',
      },
      () =>
        this.remove(this.api.removeEventSet(set.id), 'Could not remove that set.', () => {
          if (this.openSet() === set.id) this.openSet.set(null);
          this.loadSets();
          this.loadKept();
        }),
    );
  }

  protected askToRemoveStudy(row: KeptEventStudy): void {
    this.askFirst.ask(
      {
        title: `Remove the study of ${row.name}?`,
        says: [
          `${counted(row.events, 'event')}, studied ${row.runs === 1 ? 'once' : `${row.runs} times`}, last on ${shortDate(row.ranAt)}.`,
          'Every run of it goes, and this cannot be undone. The events stay, and a brief no longer quotes it.',
        ],
        verb: 'Remove the study',
      },
      () =>
        this.remove(this.api.removeEventStudy(row.id), 'Could not remove that study.', () => {
          if (this.study.value()?.id === row.id) this.study.clear();
          this.loadKept();
        }),
    );
  }

  private remove(asked: Observable<void>, failed: string, then: () => void): void {
    this.notice.set(null);
    asked.subscribe({ next: then, error: () => this.notice.set(failed) });
  }
}
