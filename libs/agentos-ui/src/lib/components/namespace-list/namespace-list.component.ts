import { ChangeDetectionStrategy, Component, computed, DestroyRef, inject, signal } from '@angular/core'
import { takeUntilDestroyed } from '@angular/core/rxjs-interop'
import { Router } from '@angular/router'
import { NamespaceControllerService, NamespaceListItem } from '@whoz-oss/agentos-api-client'
import { ButtonDirective, PageComponent, SectionHeaderComponent, TableDirective } from '@whoz-oss/design-system'
import { BehaviorSubject, finalize, switchMap } from 'rxjs'
import { createRowFilter } from '../../utils/filter-rows'
import { createRowDeletionState } from '../../utils/row-deletion-state'
import { ShellContextService } from '../../services/shell-context.service'
import { UserStateService } from '../../services/user-state.service'
import { FAVORITE_NAMESPACE_LABEL } from '../case-shell/namespace-visibility'
import { RowDeleteActionComponent } from '../row-delete-action/row-delete-action.component'
import { TableFilterComponent } from '../table-filter/table-filter.component'

/** Alphabetical, regardless of case and accents, with numbers in numeric order ("ns 2" before "ns 10"). */
const byName = (a: NamespaceListItem, b: NamespaceListItem): number =>
  a.name.localeCompare(b.name, undefined, { sensitivity: 'base', numeric: true })

/**
 * NamespaceListComponent — table view of the namespaces the user can reach.
 *
 * Responsibilities:
 * - Load and display the namespaces, the favorite one first and the others in alphabetical order, with a local filter
 * - Open a namespace (its cases) from its row or its Open action, configure it (its settings shell) or create one
 * - Make a namespace the favorite of the current user with its star: the favorite is the namespace Coday opens on, there
 *   is exactly one, and it is replaced by starring another one (never cleared)
 * - Delete with the inline two-step confirmation shared by every list
 *
 * Create and edit logic live in NamespaceFormComponent (edit is reached from the namespace settings).
 */
@Component({
  selector: 'agentos-namespace-list',
  imports: [
    ButtonDirective,
    PageComponent,
    SectionHeaderComponent,
    TableDirective,
    TableFilterComponent,
    RowDeleteActionComponent,
  ],
  templateUrl: './namespace-list.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class NamespaceListComponent {
  private readonly router = inject(Router)
  private readonly namespaceController = inject(NamespaceControllerService)
  private readonly shellContext = inject(ShellContextService)
  private readonly userState = inject(UserStateService)
  private readonly destroyRef = inject(DestroyRef)

  /** Trigger to refresh the list (emitting a new value forces re-subscription). */
  private readonly refresh$ = new BehaviorSubject<void>(undefined)

  protected readonly isLoading = signal(true)
  protected readonly deletion = createRowDeletionState()
  protected readonly namespaces = signal<NamespaceListItem[]>([])
  /** The namespaces as listed: the favorite first, the others in the order they were loaded (alphabetical). */
  protected readonly orderedNamespaces = computed(() => {
    const list = this.namespaces()
    const favorite = list.find((ns) => ns.favorite)
    return favorite ? [favorite, ...list.filter((ns) => ns !== favorite)] : list
  })
  protected readonly starLabel = FAVORITE_NAMESPACE_LABEL
  /** Message of the last refused favorite change, shown until the next accepted one. */
  protected readonly starError = signal<string | null>(null)
  protected readonly rowFilter = createRowFilter(this.orderedNamespaces, (ns) =>
    [ns.name, ns.description, ns.defaultAgentName].filter(Boolean).join(' ')
  )

  /** Id of the namespace whose favorite save is in flight; star clicks are ignored meanwhile. */
  private readonly favoriteSavePending = signal<string | null>(null)
  /** Counts the loads of the list, so that a save can tell whether the list was reloaded under it. */
  private listGeneration = 0

  constructor() {
    // Only a Super Admin may create a namespace (the backend answers SUPER_ADMIN only). Load the caller when
    // it is not known yet; until then the button stays hidden (see isSuperAdmin).
    if (!this.userState.currentUser()) {
      this.userState
        .loadMe()
        .pipe(takeUntilDestroyed(this.destroyRef))
        .subscribe({ error: () => undefined })
    }

    this.refresh$
      .pipe(
        switchMap(() => {
          this.isLoading.set(true)
          return this.namespaceController.listAllNamespace()
        }),
        takeUntilDestroyed(this.destroyRef)
      )
      .subscribe({
        next: (namespaces) => {
          this.listGeneration++
          this.namespaces.set([...namespaces].sort(byName))
          this.shellContext.rememberNamespaceNames(namespaces)
          this.isLoading.set(false)
        },
        error: () => this.isLoading.set(false),
      })
  }

  protected readonly isSuperAdmin = computed(() => this.userState.currentUser()?.isAdmin === true)

  // --- Navigation ---

  protected open(ns: NamespaceListItem): void {
    void this.router.navigate(['/agentos/home'], { queryParams: { ns: ns.id } })
  }

  protected openCreateForm(): void {
    void this.router.navigate(['/agentos/namespaces/new'])
  }

  protected configure(ns: NamespaceListItem): void {
    void this.router.navigate(['/agentos', ns.id, 'edit'])
  }

  // --- Star ---

  /**
   * Make a namespace the favorite. The rows are patched at once and put back, with a message, if the server refuses. The
   * current favorite is already it: nothing happens. One save runs at a time. When the list was reloaded meanwhile (a
   * delete), the reloaded list is the truth: a failure does not put the old favorite back, and a success applies again.
   */
  protected setFavorite(ns: NamespaceListItem): void {
    if (this.favoriteSavePending()) return
    const confirmed = this.namespaces().find((item) => item.favorite)?.id ?? null
    if (confirmed === ns.id) return
    const generation = this.listGeneration
    const markFavorite = (id: string | null): void =>
      this.namespaces.update((list) =>
        list.map((item) => (!!item.favorite === (item.id === id) ? item : { ...item, favorite: item.id === id }))
      )
    this.starError.set(null)
    this.favoriteSavePending.set(ns.id)
    markFavorite(ns.id)
    this.namespaceController
      .starNamespace(ns.id)
      .pipe(
        finalize(() => this.favoriteSavePending.set(null)),
        takeUntilDestroyed(this.destroyRef)
      )
      .subscribe({
        complete: () => {
          if (generation !== this.listGeneration && this.namespaces().some((item) => item.id === ns.id)) {
            markFavorite(ns.id)
          }
        },
        error: () => {
          if (generation === this.listGeneration) markFavorite(confirmed)
          this.starError.set(`Changing the default namespace to "${ns.name}" failed. Try again.`)
        },
      })
  }

  // --- Delete ---

  protected confirmDelete(ns: NamespaceListItem): void {
    if (!ns.id) return
    this.deletion.execute(ns.id, {
      request$: this.namespaceController.deleteNamespace(ns.id).pipe(takeUntilDestroyed(this.destroyRef)),
      onSuccess: () => this.refresh$.next(),
      errorMessage: `Deleting "${ns.name}" failed. Try again.`,
    })
  }
}
