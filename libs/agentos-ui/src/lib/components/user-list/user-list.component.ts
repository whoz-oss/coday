import { ChangeDetectionStrategy, Component, DestroyRef, computed, inject, input, output, signal } from '@angular/core'
import { takeUntilDestroyed, toObservable } from '@angular/core/rxjs-interop'
import { Router } from '@angular/router'
import { Namespace, User } from '@whoz-oss/agentos-api-client'
import {
  ButtonDirective,
  EmptyStateComponent,
  NoticeComponent,
  SpinnerComponent,
  TableDirective,
} from '@whoz-oss/design-system'
import { combineLatest, debounceTime, startWith, Subject } from 'rxjs'
import { UserAdminStateService } from '../../services/user-admin-state.service'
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
 * - Load users one server page at a time ("Load more" appends) and display them in a table (name, email)
 * - Navigate to the create form (/agentos/admin/users/new)
 * - Navigate to the edit form (/agentos/admin/users/:userId/edit)
 * - Delete with an inline two-step confirmation
 *
 * Filtering is server-side ([UserAdminStateService.reset]): a [namespaces] list adds a namespace picker to
 * the toolbar, which restricts the list to that namespace's members, and the filter box searches the users
 * after a short debounce. The host owns the page chrome (title, tabs).
 *
 * Create and edit logic live in UserFormComponent on dedicated routes.
 */
@Component({
  selector: 'agentos-user-list',
  imports: [
    ButtonDirective,
    EmptyStateComponent,
    NoticeComponent,
    SpinnerComponent,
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

  protected readonly deletion = createRowDeletionState()
  /** The text in the filter box, shown at once; the server search follows after the debounce. */
  protected readonly searchText = signal('')
  private readonly search$ = new Subject<string>()

  /** A failed load leaves the message to the footer, which offers the retry. */
  protected readonly emptyMessage = computed(() =>
    this.state.loadError() ? '' : this.state.isFiltered() ? 'No users match the current filter.' : 'No users found.'
  )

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

  protected onSearch(value: string): void {
    this.searchText.set(value)
    this.search$.next(value)
  }

  protected onNamespaceChange(namespaceId: string | null): void {
    this.namespaceFilterChange.emit(namespaceId)
  }

  protected navigateToCreate(): void {
    void this.router.navigate(['/agentos/admin/users/new'])
  }

  protected navigateToEdit(user: User): void {
    void this.router.navigate(['/agentos/admin/users', user.id ?? '', 'edit'])
  }

  protected confirmDelete(user: User): void {
    if (!user.id) return
    this.deletion.execute(user.id, {
      request$: this.state.deleteUser(user.id).pipe(takeUntilDestroyed(this.destroyRef)),
      errorMessage: `Deleting "${this.displayName(user)}" failed. Try again.`,
    })
  }
}
