import { ChangeDetectionStrategy, Component, computed, DestroyRef, inject, signal } from '@angular/core'
import { takeUntilDestroyed } from '@angular/core/rxjs-interop'
import { Router } from '@angular/router'
import { NamespaceControllerService, NamespaceListItem } from '@whoz-oss/agentos-api-client'
import {
  ButtonDirective,
  EmptyStateComponent,
  IconButtonDirective,
  NoticeComponent,
  PageComponent,
  SectionHeaderComponent,
  SpinnerComponent,
  TableDirective,
} from '@whoz-oss/design-system'
import { BehaviorSubject, switchMap } from 'rxjs'
import { createRowFilter } from '../../utils/filter-rows'
import { createRowDeletionState } from '../../utils/row-deletion-state'
import { ShellContextService } from '../../services/shell-context.service'
import { UserStateService } from '../../services/user-state.service'
import { RowDeleteActionComponent } from '../row-delete-action/row-delete-action.component'
import { TableFilterComponent } from '../table-filter/table-filter.component'

/** Alphabetical, regardless of case and accents, with numbers in numeric order ("ns 2" before "ns 10"). */
const byName = (a: NamespaceListItem, b: NamespaceListItem): number =>
  a.name.localeCompare(b.name, undefined, { sensitivity: 'base', numeric: true })

/**
 * NamespaceListComponent — table view of the namespaces the user can reach.
 *
 * Responsibilities:
 * - Load and display the namespaces in alphabetical order, with a local filter
 * - Open a namespace (its cases) from its row or its Open action, configure it (its settings shell) or create one
 * - Star or unstar a namespace for the current user, so that one can be added to the short list of the namespace
 *   selector without knowing its name
 * - Delete with the inline two-step confirmation shared by every list
 *
 * Create and edit logic live in NamespaceFormComponent (edit is reached from the namespace settings).
 */
@Component({
  selector: 'agentos-namespace-list',
  imports: [
    ButtonDirective,
    EmptyStateComponent,
    IconButtonDirective,
    NoticeComponent,
    PageComponent,
    SectionHeaderComponent,
    SpinnerComponent,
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
  /** Message of the last refused star request, shown until the next successful one. */
  protected readonly starError = signal<string | null>(null)
  protected readonly rowFilter = createRowFilter(this.namespaces, (ns) =>
    [ns.name, ns.description, ns.defaultAgentName].filter(Boolean).join(' ')
  )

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
    void this.router.navigate(['/agentos', ns.id])
  }

  // --- Star ---

  /**
   * Star or unstar a namespace for the current user. The row is patched at once and put back, with a message, if the
   * server refuses.
   */
  protected toggleStar(ns: NamespaceListItem): void {
    const starred = !ns.favorite
    const patch = (favorite: boolean): void =>
      this.namespaces.update((list) => list.map((item) => (item.id === ns.id ? { ...item, favorite } : item)))
    patch(starred)
    this.starError.set(null)
    const request = starred
      ? this.namespaceController.starNamespace(ns.id)
      : this.namespaceController.unstarNamespace(ns.id)
    request.pipe(takeUntilDestroyed(this.destroyRef)).subscribe({
      error: () => {
        patch(!starred)
        this.starError.set(`Updating the favorite of "${ns.name}" failed. Try again.`)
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
