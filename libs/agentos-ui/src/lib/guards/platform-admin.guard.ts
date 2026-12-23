import { inject } from '@angular/core'
import { CanActivateChildFn, Router } from '@angular/router'
import { catchError, firstValueFrom, of, timeout } from 'rxjs'
import { ROLE_LOOKUP_TIMEOUT_MS } from '../services/namespace-role-state.service'
import { UserStateService } from '../services/user-state.service'
import { agentosReadyGuard } from './agentos-ready.guard'

/**
 * Route `data` flag of the two `/admin/...` Inspect pages that namespace pages link to for the PLATFORM rows they
 * list (the server lets any namespace reader read them). Only these routes escape platformAdminGuard.
 */
export const PLATFORM_ROW_INSPECT = 'platformRowInspect'

/**
 * `/admin/*` is for super-admins (the server stays the authority), except the routes flagged PLATFORM_ROW_INSPECT.
 * Waits for AgentOS to be ready, then for the user (shared `loadMe`, so a cold load is not bounced), and fails closed
 * on an error or a timeout: back to the cases home. It is a canActivateChild on `admin`, which sees the child route.
 */
export const platformAdminGuard: CanActivateChildFn = async (childRoute, state) => {
  const userState = inject(UserStateService)
  const router = inject(Router)
  await agentosReadyGuard(childRoute, state)

  if (childRoute.data[PLATFORM_ROW_INSPECT] === true) return true

  const user =
    userState.currentUser() ??
    (await firstValueFrom(
      userState.loadMe().pipe(
        timeout(ROLE_LOOKUP_TIMEOUT_MS),
        catchError(() => of(null))
      ),
      { defaultValue: null }
    ))
  return user?.isAdmin === true || router.createUrlTree(['/home'])
}
