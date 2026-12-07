import { ChangeDetectionStrategy, Component, computed, input, output } from '@angular/core'
import { Case, CaseStatusEnum, NamespaceListItem } from '@whoz-oss/agentos-api-client'
import { SegmentedComponent, SegmentedOption } from '@whoz-oss/design-system'
import { WorkspaceView } from '../../../services/case-workspace.service'
import { CaseListMode } from '../../../services/case-state.service'
import { CaseDrawerComponent } from '../../case-drawer/case-drawer.component'
import { SHARED_WITH_ME_LABEL, SHARED_WITH_ME_NS } from '../../../services/shared-with-me'
import { LIST_MODE_HINT, LIST_MODE_OPTIONS } from '../list-mode-options'
import { namespaceInitials } from './namespace-order'
import { searchQueryOf, sectionMatches } from './namespace-sections'

/** What the sections component draws for one namespace. Built by the shell, which owns the data. */
export interface NamespaceSectionView {
  namespace: NamespaceListItem
  /** A divider is drawn above: this section opens a new group (personal / starred / others). */
  separatorBefore: boolean
  expanded: boolean
  /** The namespace of the URL (`?ns`): marked, and always expanded. */
  active: boolean
  /** Null: not loaded (collapsed, or first load in flight). */
  cases: Case[] | null
  /** The git workspaces of the cases; the active section only, empty otherwise. */
  workspaces: Record<string, WorkspaceView>
  /** Whether the caller may open the settings of this namespace. */
  canConfigure: boolean
  /** Whether the Mine / All switch is offered (an administrator of a namespace set to SWITCH). */
  canSwitchListMode: boolean
  listMode: CaseListMode
}

/** Everything a click in a section can ask the shell for, in one typed event. */
export type NamespaceSectionAction =
  | { kind: 'select-shared-view' }
  | { kind: 'select-shared-case'; caseId: string }
  | { kind: 'star-shared-case'; caseId: string; starred: boolean }
  | { kind: 'rename-shared-case'; caseId: string; title: string }
  | { kind: 'delete-shared-case'; caseId: string }
  | { kind: 'kill-shared-case'; caseId: string }
  | { kind: 'toggle'; namespaceId: string }
  | { kind: 'create'; namespaceId: string }
  | { kind: 'star-namespace'; namespaceId: string; starred: boolean }
  | { kind: 'configure'; namespaceId: string }
  | { kind: 'list-mode'; namespaceId: string; mode: CaseListMode }
  | { kind: 'select-case'; namespaceId: string; caseId: string }
  | { kind: 'create-sub-case'; namespaceId: string; parentCaseId: string }
  | { kind: 'star-case'; namespaceId: string; caseId: string; starred: boolean }
  | { kind: 'rename-case'; namespaceId: string; caseId: string; title: string }
  | { kind: 'delete-case'; namespaceId: string; caseId: string }
  | { kind: 'kill-case'; namespaceId: string; caseId: string }

/**
 * NamespaceSectionsComponent — every namespace at once, as collapsible sections each listing its cases (the "All at
 * once" sidebar mode, like the channel groups of Slack).
 *
 * The sections share the height they are given: every header stays on screen, and an expanded section scrolls inside
 * its own body (see the stylesheet). The header has three targets: the chevron folds the section, the name and the +
 * open the new case page of the namespace.
 *
 * Presentational: it draws the sections it is given, in the order it is given, and reports every click as one
 * {@link NamespaceSectionAction}. The shell owns the data, the navigation and the mutations.
 */
@Component({
  selector: 'agentos-namespace-sections',
  imports: [CaseDrawerComponent, SegmentedComponent],
  templateUrl: './namespace-sections.component.html',
  styleUrl: './namespace-sections.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class NamespaceSectionsComponent {
  readonly sections = input.required<NamespaceSectionView[]>()
  /** Cases shared with the current user, shown in a dedicated global section below the namespaces. */
  readonly sharedCases = input<Case[]>([])
  /** Whether the global "Shared with me" view is selected in the namespace picker. */
  readonly sharedView = input(false)
  /** Whether a case or sub-case can be started from this drawer. */
  readonly canCreate = input(true)
  readonly activeCaseId = input<string | null>(null)
  /** The sidebar filter. Applied to every expanded section; a section that matches by its name shows all its cases. */
  readonly filterQuery = input('')
  /** Ids of the cases with an unread notification: their title is shown in bold. */
  readonly unreadCaseIds = input<ReadonlySet<string>>(new Set<string>())
  /** Ids of the namespaces with an unread case, loaded or not: their name is shown in bold. */
  readonly unreadNamespaceIds = input<ReadonlySet<string>>(new Set<string>())
  /** The lists of the namespaces a search reaches are still loading: no match yet is not "no match". */
  readonly searching = input(false)
  /** The namespaces left out of the sections (a platform admin's): counted on the "N more namespaces" line. */
  readonly hiddenNamespaces = input<NamespaceListItem[]>([])

  readonly action = output<NamespaceSectionAction>()
  /** The "N more namespaces" line was clicked: a hidden namespace is reached by typing its name in the search. */
  readonly moreRequested = output<void>()

  protected readonly listModeOptions: ReadonlyArray<SegmentedOption<CaseListMode>> = LIST_MODE_OPTIONS
  protected readonly listModeHint = LIST_MODE_HINT

  /**
   * The search the sections apply: the text of the sidebar once it is long enough (see [searchQueryOf]). Under it, no
   * section is hidden and no list is filtered, like the shell, which loads nothing for it either.
   */
  private readonly query = computed(() => searchQueryOf(this.filterQuery()))

  /** The sections that stay under the search. Without a search: all of them. */
  protected readonly visibleSections = computed(() => {
    if (this.sharedView()) return []
    const query = this.query()
    return this.sections().filter((section) => sectionMatches(section.namespace, section.cases, query))
  })

  protected readonly filtering = computed(() => this.query() !== '')

  protected readonly sharedSectionVisible = computed(() => {
    const query = this.query()
    const cases = this.sharedCases()
    if (!cases.length && !this.sharedView()) return false
    if (!query) return true
    return sectionMatches({ id: SHARED_WITH_ME_NS, name: SHARED_WITH_ME_LABEL } as NamespaceListItem, cases, query)
  })

  protected readonly sharedRootCount = computed(() => this.sharedCases().filter((item) => !item.parentCaseId).length)

  protected readonly sharedLabel = SHARED_WITH_ME_LABEL

  protected sharedDrawerQuery(): string {
    const query = this.query()
    return query && SHARED_WITH_ME_LABEL.toLowerCase().includes(query.toLowerCase()) ? '' : query
  }

  /** One of the hidden namespaces has an unread case: the "more" line says so, so that nothing slips by unseen. */
  protected readonly hiddenHasUnread = computed(() => {
    const unread = this.unreadNamespaceIds()
    return this.hiddenNamespaces().some((namespace) => unread.has(namespace.id))
  })

  protected initials(name: string): string {
    return namespaceInitials(name)
  }

  protected sectionId(section: NamespaceSectionView): string {
    return `namespace-section-${section.namespace.id}`
  }

  /** Root cases of the section, once loaded. */
  protected count(section: NamespaceSectionView): number | null {
    return section.cases ? section.cases.filter((item) => !item.parentCaseId).length : null
  }

  protected hasRunningCase(section: NamespaceSectionView): boolean {
    return section.cases?.some((item) => item.status === CaseStatusEnum.RUNNING) ?? false
  }

  /**
   * The filter handed to the case list of a section: none when the namespace name itself matches, so that the section
   * shows all its cases instead of an empty list.
   */
  protected drawerQuery(section: NamespaceSectionView): string {
    const query = this.query()
    return query && section.namespace.name.toLowerCase().includes(query.toLowerCase()) ? '' : query
  }

  protected emit(action: NamespaceSectionAction): void {
    this.action.emit(action)
  }
}
