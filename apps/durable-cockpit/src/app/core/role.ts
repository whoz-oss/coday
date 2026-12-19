import { Injectable, inject, signal } from '@angular/core'
import { CanMatchFn, Router } from '@angular/router'
import { Observable, catchError, map, of, shareReplay, tap } from 'rxjs'
import { CockpitRole } from './activity'
import { DurableApiService } from './durable-api.service'

/**
 * The role of whoever opened the cockpit, asked once to the service (`/api/durable/me`). A read-only viewer
 * (management, `durable.security.viewers`) only sees the Activity page. The service enforces it on every call; this
 * only spares the viewer pages that would answer 403. A service that does not know `/me` yet means an operator.
 */
@Injectable({ providedIn: 'root' })
export class RoleService {
  private readonly api = inject(DurableApiService)
  readonly role = signal<CockpitRole | null>(null)
  readonly role$: Observable<CockpitRole> = this.api.me().pipe(
    map((me) => (me.role === 'VIEWER' ? 'VIEWER' : 'OPERATOR') as CockpitRole),
    catchError(() => of('OPERATOR' as CockpitRole)),
    tap((role) => this.role.set(role)),
    shareReplay(1)
  )
}

/** On the routes of the operators: sends a viewer to the Activity page. */
export const operatorOnly: CanMatchFn = () => {
  const router = inject(Router)
  return inject(RoleService).role$.pipe(map((role) => (role === 'VIEWER' ? router.parseUrl('/activity') : true)))
}
