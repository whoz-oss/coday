import { inject, InjectionToken, Signal } from '@angular/core'
import { DsThemeService, ThemeState } from '@whoz-oss/design-system'

/**
 * Abstraction over theme state. agentos-ui components consume this port — never a concrete host
 * service — so the lib keeps no dependency on app-level services from apps/client.
 */
export interface ThemePort {
  readonly theme: Signal<ThemeState>
  setTheme(state: ThemeState): void
}

/**
 * Theme port token. By default it is the shared `DsThemeService` (libs/design-system), so the host app, Welcome and the
 * AgentOS UI share one instance and one writer of `document.documentElement[data-theme]`. A host may still override it.
 */
export const THEME_PORT = new InjectionToken<ThemePort>('agentos.theme-port', {
  providedIn: 'root',
  factory: () => inject(DsThemeService),
})
