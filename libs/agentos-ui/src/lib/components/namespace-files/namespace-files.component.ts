import { ChangeDetectionStrategy, Component, inject } from '@angular/core'
import { toSignal } from '@angular/core/rxjs-interop'
import { ActivatedRoute } from '@angular/router'
import { DS_PAGE_KIT } from '@whoz-oss/design-system'
import { map } from 'rxjs'
import { ExchangeStateService } from '../../services/exchange-state.service'
import { ExchangeShellComponent } from '../exchange-shell/exchange-shell.component'

/**
 * NamespaceFilesComponent — the namespace document space as a settings page (`/:namespaceId/files`).
 *
 * A thin container: the file manager is the exchange shell + drawer, in `page` mode (namespace only, split view).
 * It gets its own ExchangeStateService so that browsing here never moves the folder of a case drawer open elsewhere,
 * and the namespace from the route path instead of the `?ns` query param. Write actions follow the capability the
 * server computes (namespace admins and maintainers write, members read).
 */
@Component({
  selector: 'agentos-namespace-files',
  imports: [DS_PAGE_KIT, ExchangeShellComponent],
  providers: [ExchangeStateService],
  templateUrl: './namespace-files.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class NamespaceFilesComponent {
  private readonly route = inject(ActivatedRoute)

  /** Followed, not read once: the topbar can switch namespace while this page is reused. */
  protected readonly namespaceId = toSignal(
    this.route.paramMap.pipe(
      map((params) => params.get('namespaceId') ?? this.route.parent?.snapshot.paramMap.get('namespaceId') ?? null)
    ),
    { initialValue: null }
  )
}
