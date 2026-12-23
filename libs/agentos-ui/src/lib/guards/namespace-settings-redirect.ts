import { inject } from '@angular/core'
import { PartialMatchRouteSnapshot } from '@angular/router'
import { landingFor } from '../components/namespace-settings-layout/namespace-settings-access'
import { awaitNamespaceRole, NamespaceRoleStateService } from '../services/namespace-role-state.service'

/** Landing page of the namespace settings (`/:namespaceId` alone): the first page the role may open. */
export async function namespaceSettingsRedirect(route: PartialMatchRouteSnapshot): Promise<string> {
  const role$ = inject(NamespaceRoleStateService).role$(route.params['namespaceId'] ?? '')
  return landingFor(await awaitNamespaceRole(role$))
}
