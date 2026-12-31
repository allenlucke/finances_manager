import { Routes } from '@angular/router';
import { signedInGuard } from './core/signed-in-guard';
import { signedOutGuard } from './core/signed-out-guard';

/**
 * Feature routes are lazily loaded. It keeps the initial bundle to the shell plus the login screen,
 * which is all an unauthenticated visitor can use anyway.
 *
 * <p>Every route carries a `title`, which Angular's TitleStrategy writes to the document. Every
 * page used to share the tab title "finances_manager"; for someone with six of these open, or
 * using a screen reader, the title is how you tell them apart.
 */
export const routes: Routes = [
  { path: '', pathMatch: 'full', redirectTo: 'dashboard' },
  {
    path: 'login',
    title: 'Sign in · Finances',
    canActivate: [signedOutGuard],
    loadComponent: () => import('./features/login/login').then((m) => m.LoginComponent),
  },
  {
    path: 'dashboard',
    title: 'Dashboard · Finances',
    canActivate: [signedInGuard],
    loadComponent: () => import('./features/dashboard/dashboard').then((m) => m.DashboardComponent),
  },
  {
    path: 'briefs',
    title: 'Briefs · Finances',
    canActivate: [signedInGuard],
    loadComponent: () => import('./features/briefs/briefs').then((m) => m.BriefsComponent),
  },
  {
    path: 'transactions',
    title: 'Transactions · Finances',
    canActivate: [signedInGuard],
    loadComponent: () =>
      import('./features/transactions/transactions').then((m) => m.TransactionsComponent),
  },
  {
    path: 'accounts',
    title: 'Accounts · Finances',
    canActivate: [signedInGuard],
    loadComponent: () => import('./features/accounts/accounts').then((m) => m.AccountsComponent),
  },
  {
    path: 'accounts/:id',
    title: 'Account · Finances',
    canActivate: [signedInGuard],
    loadComponent: () => import('./features/account/account').then((m) => m.AccountComponent),
  },
  {
    path: 'budget',
    title: 'Budget · Finances',
    canActivate: [signedInGuard],
    loadComponent: () => import('./features/budget/budget').then((m) => m.BudgetComponent),
  },
  {
    path: 'investments',
    title: 'Investments · Finances',
    canActivate: [signedInGuard],
    loadComponent: () =>
      import('./features/investments/investments').then((m) => m.InvestmentsComponent),
  },
  {
    path: 'markets',
    title: 'Markets · Finances',
    canActivate: [signedInGuard],
    loadComponent: () => import('./features/markets/markets').then((m) => m.MarketsComponent),
  },
  {
    // A crypto pair's slash arrives encoded, as /markets/BTC%2FUSD, and is one part of the address.
    path: 'markets/:symbol',
    title: (route) => `${route.paramMap.get('symbol')} · Finances`,
    canActivate: [signedInGuard],
    loadComponent: () => import('./features/markets/symbol').then((m) => m.SymbolComponent),
  },
  {
    path: 'reports',
    title: 'Year in review · Finances',
    canActivate: [signedInGuard],
    loadComponent: () => import('./features/reports/reports').then((m) => m.ReportsComponent),
  },
  {
    path: 'trends',
    title: 'Over time · Finances',
    canActivate: [signedInGuard],
    loadComponent: () => import('./features/trends/trends').then((m) => m.TrendsComponent),
  },
  {
    path: 'tithing',
    title: 'Tithing · Finances',
    canActivate: [signedInGuard],
    loadComponent: () => import('./features/giving/giving').then((m) => m.GivingComponent),
  },
  // Its address before the owner's word for it was the app's. Bookmarks still work.
  { path: 'giving', pathMatch: 'full', redirectTo: 'tithing' },
  {
    path: 'cashflow',
    title: 'Cash flow · Finances',
    canActivate: [signedInGuard],
    loadComponent: () => import('./features/cashflow/cashflow').then((m) => m.CashflowComponent),
  },
  {
    path: 'benefits',
    title: 'Benefits · Finances',
    canActivate: [signedInGuard],
    loadComponent: () => import('./features/benefits/benefits').then((m) => m.BenefitsComponent),
  },
  {
    path: 'strategies',
    title: 'Strategies · Finances',
    canActivate: [signedInGuard],
    loadComponent: () =>
      import('./features/strategies/strategies').then((m) => m.StrategiesComponent),
  },
  {
    path: 'strategies/events',
    title: 'Event studies · Finances',
    canActivate: [signedInGuard],
    loadComponent: () =>
      import('./features/strategies/event-studies').then((m) => m.EventStudiesComponent),
  },
  {
    path: 'strategies/notebook',
    title: 'Notebook · Finances',
    canActivate: [signedInGuard],
    loadComponent: () => import('./features/strategies/notebook').then((m) => m.NotebookComponent),
  },
  {
    path: 'new-files',
    title: 'New files · Finances',
    canActivate: [signedInGuard],
    loadComponent: () => import('./features/refresh/refresh').then((m) => m.RefreshComponent),
  },
  {
    path: 'import',
    title: 'Import · Finances',
    canActivate: [signedInGuard],
    loadComponent: () => import('./features/import/import').then((m) => m.ImportComponent),
  },
  {
    path: 'security',
    title: 'Security · Finances',
    canActivate: [signedInGuard],
    loadComponent: () => import('./features/security/security').then((m) => m.SecurityComponent),
  },
  { path: '**', redirectTo: 'dashboard' },
];
