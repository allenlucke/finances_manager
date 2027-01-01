import { Component, computed, inject, signal } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { MatCardModule } from '@angular/material/card';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { RouterLink } from '@angular/router';
import { ApiClient } from '../../core/api';
import { LoadState } from '../../core/load-state';
import { BriefEntry, BriefFeed, DigestSettings, Unread } from '../../core/models';
import { isoDate, shortDate, shortMoment, timeOfDay } from '../../core/money';
import { UnreadBriefs } from '../../core/unread-briefs';
import { counted } from '../../core/words';
import { called, clockTime, firstLines, kindOf, wentWrong, whatBecame } from './brief-words';

/** One entry, or briefs one after another with nothing new in them, which are folded under their count. */
type Row = { key: string; entry: BriefEntry | null; quiet: BriefEntry[] };

/**
 * Every brief, price alert and unusual move, kept here whether or not a channel took it (D-20).
 *
 * <p>One is read when somebody opens it, or presses "Mark all read". Opening the page reads nothing: it
 * shows the first lines of each, and what is under the fold of the screen has not been seen by anybody.
 */
@Component({
  selector: 'app-briefs',
  imports: [RouterLink, MatButtonModule, MatCardModule, MatProgressBarModule],
  templateUrl: './briefs.html',
  styleUrl: './briefs.scss',
})
export class BriefsComponent {
  private readonly api = inject(ApiClient);
  private readonly unread = inject(UnreadBriefs);

  protected readonly feed = new LoadState<BriefFeed>('Could not load the briefs.');
  protected readonly older = new LoadState<BriefFeed>('Could not load the older ones.');
  protected readonly settings = new LoadState<DigestSettings>(
    'Could not load when and where briefs go.',
  );
  protected readonly marking = signal(false);
  protected readonly notice = signal<string | null>(null);
  protected readonly timesOpen = signal(false);

  protected readonly days = computed(() => {
    const days: { day: string; name: string; rows: Row[] }[] = [];
    for (const entry of this.feed.value()?.entries ?? []) {
      const day = isoDate(new Date(entry.at)) ?? entry.at;
      if (days.at(-1)?.day !== day) days.push({ day, name: dayName(day), rows: [] });
      const rows = days.at(-1)!.rows;
      if (entry.outcome !== 'nothing_new') rows.push({ key: entry.key, entry, quiet: [] });
      else if (rows.at(-1)?.quiet.length) rows.at(-1)!.quiet.push(entry);
      else rows.push({ key: entry.key, entry: null, quiet: [entry] });
    }
    return days;
  });

  /** "ntfy and Slack", or that there is none, which is a choice and not a fault. */
  protected readonly where = computed(() => {
    const s = this.settings.value();
    if (!s) return null;
    const names = s.channels.filter((c) => c.configured).map((c) => c.name);
    return names.length ? names.join(' and ') : 'Kept here only';
  });
  protected readonly times = computed(() =>
    (this.settings.value()?.briefs ?? []).filter((b) => b.on).map((b) => clockTime(b.at)),
  );
  protected readonly off = computed(() => {
    const s = this.settings.value();
    return s !== null && (!s.digestEnabled || this.times().length === 0);
  });

  /** One that came in after this list was loaded. It is offered, and does not move what is being read. */
  protected readonly cameIn = computed(() => {
    const newest = this.unread.state.value()?.newest;
    const feed = this.feed.value();
    if (!newest || !feed || this.feed.loading()) return false;
    const top = feed.entries[0];
    return (
      !feed.entries.some((e) => e.key === newest.key) &&
      (!top || Date.parse(newest.at) >= Date.parse(top.at))
    );
  });

  protected readonly counted = counted;
  protected readonly called = called;
  protected readonly kindOf = kindOf;
  protected readonly whatBecame = whatBecame;
  protected readonly wentWrong = wentWrong;
  protected readonly firstLines = firstLines;
  protected readonly timeOfDay = timeOfDay;
  protected readonly shortMoment = shortMoment;
  protected readonly clockTime = clockTime;

  constructor() {
    this.load();
    this.settings.run(this.api.digestSettings());
  }

  protected load(): void {
    this.older.clear();
    this.feed.run(this.api.briefs());
  }

  protected showOlder(): void {
    const last = this.feed.value()?.entries.at(-1);
    if (!last || this.older.loading()) return;
    this.older.run(this.api.briefs(last.key), (page) =>
      this.feed.value.update((feed) =>
        feed ? { ...page, entries: [...feed.entries, ...page.entries] } : page,
      ),
    );
  }

  /** Opened by the person, which is what reading one is. */
  protected toggled(entry: BriefEntry, open: boolean): void {
    if (!open || !entry.unread) return;
    this.api.readBrief(entry.key).subscribe({
      next: (left) => this.read(left, (e) => e.key === entry.key),
      error: () => this.notice.set('Could not mark that one read. It still counts as unread.'),
    });
  }

  /** Up to the newest one on this screen: what came in since has not been shown to anybody. */
  protected readAll(): void {
    const newest = this.feed.value()?.entries[0];
    if (!newest || this.marking()) return;
    this.marking.set(true);
    this.api.readBriefsThrough(newest.key).subscribe({
      next: (left) => {
        this.marking.set(false);
        this.read(left, () => true);
      },
      error: () => {
        this.marking.set(false);
        this.notice.set('Could not mark them read. Nothing was changed.');
      },
    });
  }

  private read(left: Unread, which: (entry: BriefEntry) => boolean): void {
    this.notice.set(null);
    this.unread.now(left);
    this.feed.value.update((feed) =>
      feed === null
        ? null
        : {
            ...feed,
            unread: left.count,
            entries: feed.entries.map((e) => (which(e) ? { ...e, unread: false } : e)),
          },
    );
  }

  protected lines(body: string): string[] {
    return body.split('\n');
  }
}

function dayName(day: string): string {
  const now = new Date();
  const yesterday = new Date(now.getFullYear(), now.getMonth(), now.getDate() - 1);
  const said = shortDate(day);
  if (day === isoDate(now)) return `Today, ${said}`;
  return day === isoDate(yesterday) ? `Yesterday, ${said}` : said;
}
