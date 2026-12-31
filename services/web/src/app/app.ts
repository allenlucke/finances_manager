import { NgTemplateOutlet } from '@angular/common';
import { Component, computed, inject, viewChild } from '@angular/core';
import { toSignal } from '@angular/core/rxjs-interop';
import { NavigationEnd, Router, RouterLink, RouterLinkActive, RouterOutlet } from '@angular/router';
import { filter, map } from 'rxjs';
import { MatButton, MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { MatMenuModule } from '@angular/material/menu';
import { MatProgressBarModule } from '@angular/material/progress-bar';
import { MatToolbarModule } from '@angular/material/toolbar';
import { MatTooltipModule } from '@angular/material/tooltip';
import { Assistant } from './core/assistant';
import { Auth } from './core/auth';
import { UnreadBriefs } from './core/unread-briefs';
import { DueReminders } from './features/reminders/due-reminders';
import { AssistantPanelComponent } from './features/assistant/assistant-panel';

/**
 * Application shell: the toolbar and navigation that persist across routes.
 *
 * <p>Renders nothing but a progress bar while auth state is `unknown`. Showing the chrome first and
 * filling it in afterwards would flash a signed-in-looking layout at someone who is not signed in.
 */
@Component({
  selector: 'app-root',
  imports: [
    NgTemplateOutlet,
    RouterOutlet,
    RouterLink,
    RouterLinkActive,
    MatToolbarModule,
    MatButtonModule,
    MatIconModule,
    MatTooltipModule,
    MatMenuModule,
    MatProgressBarModule,
    AssistantPanelComponent,
  ],
  templateUrl: './app.html',
  styleUrl: './app.scss',
})
export class App {
  private readonly auth = inject(Auth);
  private readonly router = inject(Router);
  protected readonly assistant = inject(Assistant);
  protected readonly unread = inject(UnreadBriefs);
  /** Where the cursor goes back to when the panel closes. */
  protected readonly askButton = viewChild<MatButton>('askButton');

  /** One list for the wide strip and the narrow menu, so the two can never disagree. */
  protected readonly links = [
    { path: '/dashboard', label: 'Dashboard' },
    { path: '/briefs', label: 'Briefs' },
    { path: '/transactions', label: 'Transactions' },
    { path: '/accounts', label: 'Accounts' },
    { path: '/budget', label: 'Budget' },
    { path: '/tithing', label: 'Tithing' },
    { path: '/cashflow', label: 'Cash flow' },
    { path: '/benefits', label: 'Benefits' },
    { path: '/reports', label: 'Year' },
    { path: '/trends', label: 'Over time' },
    { path: '/investments', label: 'Investments' },
    { path: '/markets', label: 'Markets' },
    { path: '/strategies', label: 'Strategies' },
    { path: '/new-files', label: 'New files' },
    { path: '/import', label: 'Import' },
  ];

  private readonly url = toSignal(
    this.router.events.pipe(
      filter((event) => event instanceof NavigationEnd),
      map((event) => event.urlAfterRedirects),
    ),
    { initialValue: this.router.url },
  );

  /** What the narrow menu button says: the page you are on, or "Menu" where no link leads. */
  protected readonly currentLabel = computed(
    () => this.links.find((link) => this.url().startsWith(link.path))?.label ?? 'Menu',
  );

  protected readonly state = this.auth.state;
  protected readonly user = this.auth.user;
  protected readonly showChrome = computed(() => this.auth.state() === 'signed-in');

  constructor() {
    // Asked for so that it exists: it watches for a day with something due.
    inject(DueReminders);
    this.auth.bootstrap();
  }

  protected logout(): void {
    this.auth.logout();
  }
}
