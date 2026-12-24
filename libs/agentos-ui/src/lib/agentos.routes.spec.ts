import { Route } from '@angular/router'
import { MemberItemRoleEnum } from '@whoz-oss/agentos-api-client'
import { ROUTE_MINIMUM_ROLE } from './components/namespace-settings-layout/namespace-settings-access'
import { AGENTOS_ROUTES } from './agentos.routes'
import { PLATFORM_ROW_INSPECT, platformAdminGuard } from './guards/platform-admin.guard'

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

const adminRoute = (): Route => {
  const layout = AGENTOS_ROUTES.find((route) => route.path === '')?.children?.find((route) => route.path === '')
  const admin = layout?.children?.find((route) => route.path === 'admin')
  if (!admin) throw new Error('admin route not found')
  return admin
}

describe('AGENTOS_ROUTES admin shell', () => {
  it('guards every /admin child with platformAdminGuard', () => {
    expect(adminRoute().canActivateChild).toEqual([platformAdminGuard])
  })

  it('opens exactly the three platform row Inspect pages to every authenticated user', () => {
    const open = (adminRoute().children ?? []).filter((route) => route.data?.[PLATFORM_ROW_INSPECT] === true)

    expect(open.map((route) => route.path).sort()).toEqual([
      'agent-configs/:agentConfigId/inspect',
      'prompts/:promptId/inspect',
      'skills/:skillId/inspect',
    ])
  })

  it('carries the flag on no other data key of an admin child', () => {
    const flagged = (adminRoute().children ?? []).filter((route) => route.data && PLATFORM_ROW_INSPECT in route.data)

    expect(flagged).toHaveLength(3)
  })
})

describe('AGENTOS_ROUTES namespace settings shell', () => {
  const namespaceChildren = (): Route[] =>
    layoutChildren().find((route) => route.path === ':namespaceId')?.children ?? []
  const minimumOf = (route: Route) => route.data?.[ROUTE_MINIMUM_ROLE]

  const ofSections = () =>
    namespaceChildren().filter((route) => /^(agent-configs|prompts|skills)(\/|$)/.test(route.path ?? ''))
  const isForm = (route: Route) => /\/(new|edit|launch)$/.test(route.path ?? '')

  it('asks a Maintainer for every form of agents, prompts and skills, and for the agent launch', () => {
    const forms = ofSections().filter(isForm)

    expect(forms.length).toBeGreaterThan(0)
    for (const route of forms) expect(minimumOf(route)).toBe(MemberItemRoleEnum.MAINTAINER)
  })

  it('serves the prompt Inspect page under the namespace, to the minimum of its section (every role)', () => {
    const inspect = namespaceChildren().find((route) => route.path === 'prompts/:promptId/inspect')

    expect(inspect).toBeDefined()
    expect(minimumOf(inspect!)).toBeUndefined()
    expect(inspect!.data?.[PLATFORM_ROW_INSPECT]).toBeUndefined()
  })

  it('leaves the lists and the read-only Inspect pages to the minimum of their section', () => {
    const open = ofSections().filter((route) => !isForm(route))

    expect(open.length).toBeGreaterThan(0)
    for (const route of open) expect(minimumOf(route)).toBeUndefined()
  })
})
