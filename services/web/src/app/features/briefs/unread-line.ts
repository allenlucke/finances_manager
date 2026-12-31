import { Component, computed, inject } from '@angular/core';
import { RouterLink } from '@angular/router';
import { shortMoment } from '../../core/money';
import { UnreadBriefs } from '../../core/unread-briefs';
import { firstLines, kindOf } from './brief-words';

/** The Dashboard's one line about briefs: the newest nobody has read, and nothing when there is none. */
@Component({
  selector: 'app-unread-line',
  imports: [RouterLink],
  template: `
    @if (unread.state.error(); as error) {
      <p class="state-error-inline" role="alert">{{ error }}</p>
    } @else if (newest(); as entry) {
      <div class="unread-line">
        <p class="which">
          <strong>{{ kindOf(entry) }}</strong>
          <span class="muted"> {{ shortMoment(entry.at) }}, unread</span>
        </p>
        <p class="first">{{ firstLines(entry.body) }}</p>
        <a routerLink="/briefs">{{
          unread.state.value()!.count === 1
            ? 'Read it on the Briefs page'
            : 'Read all ' + unread.state.value()!.count + ' unread on the Briefs page'
        }}</a>
      </div>
    }
  `,
  styles: `
    .unread-line {
      margin: 0 0 16px;
      padding: 12px 16px;
      border-left: 4px solid var(--mat-sys-primary);
      border-radius: 8px;
      background: var(--mat-sys-surface-container-low);
    }
    p {
      margin: 0 0 4px;
    }
    .first {
      display: -webkit-box;
      overflow: hidden;
      overflow-wrap: anywhere;
      -webkit-box-orient: vertical;
      -webkit-line-clamp: 2;
    }
  `,
})
export class UnreadLineComponent {
  protected readonly unread = inject(UnreadBriefs);
  protected readonly newest = computed(() => this.unread.state.value()?.newest ?? null);
  protected readonly kindOf = kindOf;
  protected readonly firstLines = firstLines;
  protected readonly shortMoment = shortMoment;
}
