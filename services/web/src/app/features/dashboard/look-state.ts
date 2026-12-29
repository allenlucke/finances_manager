import { inject, Injectable } from '@angular/core';
import { ApiClient } from '../../core/api';
import { LoadState } from '../../core/load-state';
import { DigestItem, HiddenItem } from '../../core/models';

/**
 * What needs a look, asked for once for everything on the dashboard that reads it: the count at the
 * top, the card, and the reminders, which change it. The sentences are the server's (D-20).
 */
@Injectable()
export class LookState {
  private readonly api = inject(ApiClient);

  readonly items = new LoadState<DigestItem[]>('Could not work out what needs a look.');
  readonly hidden = new LoadState<HiddenItem[]>('Could not load what is hidden.');

  load(): void {
    this.items.run(this.api.digestPreview());
    this.hidden.run(this.api.hiddenItems());
  }
}
