import { ChangeDetectionStrategy, Component, DestroyRef, computed, inject, input, output } from '@angular/core'
import { takeUntilDestroyed, toObservable } from '@angular/core/rxjs-interop'
import { Router } from '@angular/router'
import { Namespace, User } from '@whoz-oss/agentos-api-client'
import { ButtonDirective, TableDirective } from '@whoz-oss/design-system'
import { combineLatest, debounceTime, startWith, Subject } from 'rxjs'
import { UserAdminStateService } from '../../services/user-admin-state.service'
import { createRowFilter } from '../../utils/filter-rows'
import { createRowDeletionState } from '../../utils/row-deletion-state'
import { ListFooterComponent } from '../list-footer/list-footer.component'
import { NamespaceSelectComponent } from '../namespace-select/namespace-select.component'
import { RowDeleteActionComponent } from '../row-delete-action/row-delete-action.component'
import { TableFilterComponent } from '../table-filter/table-filter.component'

const SEARCH_DEBOUNCE_MS = 300

/**
 * UserListComponent — admin table of all users.
 *
 * Embedded in the admin Users & Groups console (/agentos/admin/users). Responsibilities:
 * - Load users one server page at a time ("Load more" appends) and display them via ds-entity-list * - Navigate to the create form (/agentos/admin/users/new)
 * - Navigate to the edit form (/agentos/admin/users/:userId/edit)
 * - Delete with an inline two-step confirmation
 *
 * When embedded in the admin Users & Groups console, a [namespaces] list adds a namespace picker to
 * the toolbar and the list is filtered server-side to that namespace's members; the search box is server-side too; the back button and title can be
 * hidden so the host owns the chrome.
 *
 * Create and edit logic live in UserFormComponent on dedicated routes.
 */
@Component({
  selector: 'agentos-user-list',
  imports: [
    ButtonDirective,
    TableDirective,
    TableFilterComponent,
    NamespaceSelectComponent,
    RowDeleteActionComponent,
    ListFooterComponent,
  ],
  templateUrl: './user-list.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class UserListComponent {
  private readonly router = inject(Router)
  private readonly destroyRef = inject(DestroyRef)
  protected readonly state = inject(UserAdminStateService)

  /** When provided (admin console), a namespace `<select>` is shown in the toolbar. */
  readonly namespaces = input<Namespace[] | undefined>(undefined)
  /** Namespace to filter by; null = all namespaces. */
  readonly selectedNamespaceId = input<string | null>(null)

  readonly namespaceFilterChange = output<string | null>()

  protected readonly isLoading = this.userAdminState.isLoading
  protected readonly deletion = createRowDeletionState()
  protected readonly search$ = new Subject<string>()

  /** Ids of the users belonging to the selected namespace, or null when unfiltered. */
  private readonly namespaceUserIds = toSignal(
    toObservable(this.selectedNamespaceId).pipe(
      switchMap((namespaceId) =>
        namespaceId
          ? this.namespaceMembership.getMembersNamespaceMembership(namespaceId).pipe(
              map((members: MemberItem[]) => new Set(members.map((m) => m.id))),
              // catchError on the inner observable so a failed load does not terminate the
              // outer stream (which would freeze the signal in an error state for the session);
              // fall back to unfiltered and log so the failure stays diagnosable (#1076).
              catchError((err) => {
                console.error('[UserList] Failed to load namespace users', err)
                return of(null)
              })
            )
          : of(null)
      )
    ),
    { initialValue: null as Set<string> | null }
  )

  /** Users of the selected namespace (or all users when unfiltered). */
  protected readonly users = computed<User[]>(() => {
    const filterIds = this.namespaceUserIds()
    return this.userAdminState.users().filter((u) => filterIds === null || filterIds.has(u.id ?? ''))
  })

  protected readonly rowFilter = createRowFilter(this.users, (user) =>
    [this.displayName(user), user.email, user.externalId].filter(Boolean).join(' ')
  )
  /** Mapped to EntityListItem[] for ds-entity-list. */
  protected readonly userItems = computed<EntityListItem[]>(() =>
    this.state.users().map(
      (u): EntityListItem => ({
        id: u.id ?? '',
        name: [u.firstname, u.lastname].filter(Boolean).join(' ') || u.email || '—',
        description: u.email,
      })
    )
  )

  protected readonly emptyMessage = computed(() =>
    this.state.loadError() ? '' : this.state.isFiltered() ? 'No users match the current filter.' : 'No users found.'
  )

  /** Full user objects indexed by id — used to resolve itemTemplate events. */
  private get usersById(): Map<string, User> {
    return new Map(this.state.users().map((u) => [u.id ?? '', u]))
  }

  constructor() {
    // Namespace changes load at once, search edits after the debounce; the first emission is the single initial load.
    combineLatest([
      toObservable(this.selectedNamespaceId),
      this.search$.pipe(debounceTime(SEARCH_DEBOUNCE_MS), startWith('')),
    ])
      .pipe(takeUntilDestroyed())
      .subscribe(([namespaceId, fullText]) => this.state.reset(namespaceId, fullText))
  }

  protected displayName(user: User): string {
    return [user.firstname, user.lastname].filter(Boolean).join(' ') || user.email || '—'
  }

  protected onNamespaceChange(namespaceId: string | null): void {
    this.namespaceFilterChange.emit(namespaceId)
  }

  protected navigateToCreate(): void {
    void this.router.navigate(['/agentos/admin/users/new'])
  }

  protected navigateToEdit(user: User): void {
    void this.router.navigate(['/agentos/admin/users', user.id ?? '', 'edit'])
    this.router.navigate(['/agentos/admin/users', user.id ?? '', 'edit'])
  }

  protected deleteUser(user: User): void {
    this.state
      .deleteUser(user.id ?? '')
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe()
  }

  protected confirmDelete(user: User): void {
    if (!user.id) return
    this.deletion.execute(user.id, {
      request$: this.userAdminState.deleteUser(user.id).pipe(takeUntilDestroyed(this.destroyRef)),
      errorMessage: `Deleting "${this.displayName(user)}" failed. Try again.`,
    })
  }
}
