import { inject } from '@angular/core'
import { CanActivateChildFn, Router } from '@angular/router'
import { MemberItemRoleEnum } from '@whoz-oss/agentos-api-client'
import {
  canOpenSection,
  landingFor,
  ROUTE_MINIMUM_ROLE,
} from '../components/namespace-settings-layout/namespace-settings-access'
import { awaitNamespaceRole, NamespaceRoleStateService } from '../services/namespace-role-state.service'
import { agentosReadyGuard } from './agentos-ready.guard'

/**
 * Sends the user back to the landing page of the namespace settings when their role does not open the requested
 * page (the server stays the authority: this only hides). It is the single wait for the role: it settles before any
 * page exists, and warms the cache the layout reads from at its first render.
 *
 * A parent's canActivateChild runs before the children's canActivate, so the ready wait of `agentosReadyGuard`
 * (shared: only the first navigation waits) is awaited here first, otherwise the role call would hit a booting AgentOS.
 */
export const namespaceRoleGuard: CanActivateChildFn = async (childRoute, state) => {
  const router = inject(Router)
  const roleState = inject(NamespaceRoleStateService)
  await agentosReadyGuard(childRoute, state)

  const namespaceId = childRoute.parent?.paramMap.get('namespaceId') ?? ''
  const role = await awaitNamespaceRole(roleState.role$(namespaceId))
  const routeMinimum = childRoute.data[ROUTE_MINIMUM_ROLE] as MemberItemRoleEnum | undefined
  return (
    canOpenSection(role, childRoute.url[0]?.path, routeMinimum) ||
    router.createUrlTree(['/', namespaceId, landingFor(role)])
  )
}
