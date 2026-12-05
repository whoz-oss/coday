import { Route } from '@angular/router'
import { AGENTOS_ROUTES } from './agentos.routes'

/** Every path of the tree, as the chain of the `path` segments of the route and of its ancestors. */
function collectPaths(routes: Route[], prefix: string[] = []): string[][] {
  return routes.flatMap((route) => {
    const here = route.path ? [...prefix, route.path] : prefix
    return [here, ...(route.children ? collectPaths(route.children, here) : [])]
  })
}

function siblingsOf(routes: Route[], path: string): Route[] | null {
  for (const route of routes) {
    if (routes.some((candidate) => candidate.path === path)) return routes
    const found = route.children ? siblingsOf(route.children, path) : null
    if (found) return found
  }
  return null
}

describe('AGENTOS_ROUTES usage analytics', () => {
  const paths = collectPaths(AGENTOS_ROUTES).map((segments) => segments.join('/'))

  it('registers the three dashboards', () => {
    expect(paths).toContain('me/usage')
    expect(paths).toContain('admin/usage-analytics')
    expect(paths).toContain(':namespaceId/analytics')
  })

  it('keeps the existing namespace usage and cost pages', () => {
    expect(paths).toContain(':namespaceId/usage')
    expect(paths).toContain(':namespaceId/cost')
  })

  it('declares me/usage before me, and both before the parametric namespace shell', () => {
    const siblings = siblingsOf(AGENTOS_ROUTES, 'me/usage')?.map((route) => route.path) ?? []
    expect(siblings.indexOf('me/usage')).toBeGreaterThanOrEqual(0)
    expect(siblings.indexOf('me/usage')).toBeLessThan(siblings.indexOf('me'))
    expect(siblings.indexOf('me')).toBeLessThan(siblings.indexOf(':namespaceId'))
  })
})
