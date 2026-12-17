import { inject } from '@angular/core'
import { RedirectFunction, Route, Router, UrlMatchResult, UrlSegment } from '@angular/router'
import { setupGuard, welcomeGuard } from './welcome/setup.guard'

/**
 * Temporary compatibility shim: the AgentOS UI used to live under `/agentos` and `libs/agentos-ui`
 * still navigates to absolute `/agentos/...` URLs (and old bookmarks use them). Strip that prefix and
 * redirect to the same path at the root. Remove once `libs/agentos-ui` no longer references `/agentos`.
 *
 * A redirect, not a guard (#2231): redirects are applied while the URL is recognised, before any guard runs. A guard
 * returning a UrlTree would let the canDeactivate guards of the current page run once for the `/agentos` URL and once
 * more for the redirected one, so the unsent-prompt confirmation was asked twice.
 */
const legacyAgentosPrefixMatcher = (segments: UrlSegment[]): UrlMatchResult | null =>
  segments[0]?.path === 'agentos' ? { consumed: segments } : null

// `url` holds the segments consumed by the matcher: the first one is `agentos`, the rest is the path to keep.
const stripLegacyAgentosPrefix: RedirectFunction = ({ url, queryParams, fragment }) =>
  inject(Router).createUrlTree(['/', ...url.slice(1).map((segment) => segment.path)], {
    queryParams,
    fragment: fragment ?? undefined,
  })

export const legacyAgentosPrefixRoute: Route = {
  matcher: legacyAgentosPrefixMatcher,
  redirectTo: stripLegacyAgentosPrefix,
}

export const appRoutes: Route[] = [
  legacyAgentosPrefixRoute,
  {
    // First-run wizard. Lazy: it is only ever loaded once per install.
    path: 'welcome',
    canActivate: [welcomeGuard],
    loadComponent: () => import('./welcome/welcome.component').then((m) => m.WelcomeComponent),
  },
  {
    // The root has no page of its own: the welcome page decides where the user lands (wizard, or straight to their
    // personal namespace once the services are up).
    path: '',
    pathMatch: 'full',
    redirectTo: 'welcome',
  },
  {
    // agentos-ui is lazy — a static import would bloat the eager bundle.
    // setupGuard redirects everything to /welcome until the first-run setup is done.
    path: '',
    canActivate: [setupGuard],
    loadChildren: () => import('@whoz-oss/agentos-ui').then((m) => m.AGENTOS_ROUTES),
  },
  { path: '**', redirectTo: '' },
]
