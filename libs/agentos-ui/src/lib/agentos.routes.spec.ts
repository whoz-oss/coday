import { Route } from '@angular/router'
import { AGENTOS_ROUTES } from './agentos.routes'

/** The routes of the layout (the children of the shell child that has an empty path and children of its own). */
function layoutChildren(): Route[] {
  const shellChildren = AGENTOS_ROUTES.find((route) => route.path === '')?.children ?? []
  return shellChildren.find((route) => route.path === '' && route.children)?.children ?? []
}

describe('AGENTOS_ROUTES', () => {
  it('redirects the legacy /notifications URL to the user settings, which hold the notification preferences', () => {
    const route = layoutChildren().find((child) => child.path === 'notifications')

    expect(route).toBeDefined()
    expect(route?.redirectTo).toBe('/user')
    expect(route?.pathMatch).toBe('full')
    expect(route?.loadComponent).toBeUndefined()
  })

  it('keeps the legacy redirect before the :namespaceId route, which would swallow it', () => {
    const paths = layoutChildren().map((child) => child.path)

    expect(paths.indexOf('notifications')).toBeGreaterThanOrEqual(0)
    expect(paths.indexOf('notifications')).toBeLessThan(paths.indexOf(':namespaceId'))
  })
})
