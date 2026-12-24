import {
  ApplicationConfig,
  provideBrowserGlobalErrorListeners,
  provideZonelessChangeDetection,
} from '@angular/core';
import {
  provideHttpClient,
  withFetch,
  withInterceptors,
  withXsrfConfiguration,
} from '@angular/common/http';
import { provideRouter, withNavigationErrorHandler } from '@angular/router';
import { provideNativeDateAdapter } from '@angular/material/core';
import { MAT_FORM_FIELD_DEFAULT_OPTIONS } from '@angular/material/form-field';
import { authInterceptor } from './core/auth-interceptor';
import { routes } from './app.routes';
import { reloadIfStale } from './core/stale-page';

export const appConfig: ApplicationConfig = {
  providers: [
    provideBrowserGlobalErrorListeners(),
    provideZonelessChangeDetection(),
    // A tab left open across an update: see stale-page.ts.
    provideRouter(
      routes,
      withNavigationErrorHandler((failure) => reloadIfStale(failure)),
    ),
    provideNativeDateAdapter(),
    // A field takes room for a hint or an error only when it has one. The default holds an empty
    // line under every field, which set the buttons beside them low and the gaps by accident.
    { provide: MAT_FORM_FIELD_DEFAULT_OPTIONS, useValue: { subscriptSizing: 'dynamic' } },
    provideHttpClient(
      withFetch(),
      // Matches the server: Spring Security writes XSRF-TOKEN (readable by script on purpose) and
      // expects it echoed in X-XSRF-TOKEN. These names are not Angular's defaults for the header,
      // so setting them explicitly is what makes every write succeed rather than 403.
      withXsrfConfiguration({ cookieName: 'XSRF-TOKEN', headerName: 'X-XSRF-TOKEN' }),
      withInterceptors([authInterceptor]),
    ),
  ],
};
