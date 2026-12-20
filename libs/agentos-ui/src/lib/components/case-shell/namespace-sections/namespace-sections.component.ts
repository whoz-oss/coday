import {
  ChangeDetectionStrategy,
  Component,
  computed,
  effect,
  ElementRef,
  input,
  output,
  signal,
  viewChild,
} from '@angular/core'
import { Case, CaseStatusEnum, NamespaceListItem } from '@whoz-oss/agentos-api-client'
import type { ProjectListItem } from '@whoz-oss/agentos-api-client'
import { SegmentedComponent, SegmentedOption } from '@whoz-oss/design-system'
import { WorkspaceView } from '../../../services/case-workspace.service'
import { CaseListMode } from '../../../services/case-state.service'
import { CaseDrawerComponent } from '../../case-drawer/case-drawer.component'
import { CaseStatusGlyphComponent } from '../../case-status-glyph/case-status-glyph.component'
import { recencyWindowStart } from '../../case-drawer/case-visibility'
import { LIST_MODE_HINT, LIST_MODE_OPTIONS } from '../list-mode-options'
import { ProjectTreeAction, ProjectTreeComponent } from '../project-tree/project-tree.component'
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
  /**
   * The projects this section lists, already narrowed by the shell to those the caller can open: null while they are not
   * loaded (the section then draws none and counts none). An archived one is listed under Archives and not counted.
   */
  projects: ProjectListItem[] | null
}

/** Everything a click in a section can ask the shell for, in one typed event. */
export type NamespaceSectionAction =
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
  | { kind: 'move-case'; namespaceId: string; caseId: string }
  | { kind: 'project'; namespaceId: string; action: ProjectTreeAction }

/**
 * NamespaceSectionsComponent — every namespace at once, as collapsible sections each listing its cases (the "All at
 * once" sidebar mode, like the channel groups of Slack).
 *
 * The sections share the height they are given: every header stays on screen, and an expanded section scrolls inside
 * its own body (see the stylesheet). The header has three targets: the chevron folds the section, the name and the +
 * open the new case page of the namespace.
 *
 * With `mobile` (the drawer of a phone, no hover) the header is one button that folds the section, the + and a ...
 * button are always visible, and the ... button opens a bottom sheet with the other actions (new case, favorite,
 * configure, collapse).
 *
 * Presentational: it draws the sections it is given, in the order it is given, and reports every click as one
 * {@link NamespaceSectionAction}. The shell owns the data, the navigation and the mutations.
 */
@Component({
  selector: 'agentos-namespace-sections',
  imports: [CaseDrawerComponent, CaseStatusGlyphComponent, ProjectTreeComponent, SegmentedComponent],
  templateUrl: './namespace-sections.component.html',
  styleUrl: './namespace-sections.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
  host: { '[class.namespace-sections--mobile]': 'mobile()' },
})
export class NamespaceSectionsComponent {
  readonly sections = input.required<NamespaceSectionView[]>()
  /** The mobile flavour: touch-sized rows, header folds the section, actions in a bottom sheet. Desktop by default. */
  readonly mobile = input(false)
  /** The caller can move cases of the active namespace (a namespace admin): their rows offer "Move to…" (#2121). */
  readonly canMoveCases = input(false)

  // Projects (#2121, #2158): each section carries its own projects. The active one is the full tree; another expanded
  // namespace lists its projects to browse (the name opens the project), its cases being not loaded there.
  /** The cases of each unfolded project, by project id (null while they load). */
  readonly projectCases = input<Readonly<Record<string, Case[] | null>>>({})
  /** The explicit fold / unfold choices of the user on the project nodes, by project id. */
  readonly projectNodeOverrides = input<Readonly<Record<string, boolean>>>({})
  /** The project in view, null at namespace level. */
  readonly selectedProjectId = input<string | null>(null)
  /** Whether the active section shows the projects group (the caller reads the active namespace). */
  readonly showProjects = input(false)
  /** The caller reads projects but not the namespace (a guest): no "Namespace" row, no "New project". */
  readonly projectOnly = input(false)
  readonly activeCaseId = input<string | null>(null)
  /** The sidebar filter. Applied to every expanded section; a section that matches by its name shows all its cases. */
  readonly filterQuery = input('')
  /** Ids of the cases with an unread notification: their title is shown in bold. */
  readonly unreadCaseIds = input<ReadonlySet<string>>(new Set<string>())
  /** Ids of the cases where an agent waits for the user: a yellow marker on their row. */
  readonly waitingCaseIds = input<ReadonlySet<string>>(new Set<string>())
  /** Ids of the namespaces with an unread case, loaded or not: their name is shown in bold. */
  readonly unreadNamespaceIds = input<ReadonlySet<string>>(new Set<string>())
  /** Ids of the namespaces where an agent waits for the user: their marker is the yellow ring, over the loader and the dot. */
  readonly waitingNamespaceIds = input<ReadonlySet<string>>(new Set<string>())
  /** The lists of the namespaces a search reaches are still loading: no match yet is not "no match". */
  readonly searching = input(false)
  /** The namespaces the visibility rule hides, counted on the "Show N more" line. */
  readonly hiddenNamespaces = input<NamespaceListItem[]>([])
  /** The list is expanded and above the threshold: the line offers "Show less". */
  readonly canShowLess = input(false)

  readonly action = output<NamespaceSectionAction>()
  /** The "Show N more" / "Show less" line was clicked. */
  readonly showAllToggled = output<void>()

  protected readonly listModeOptions: ReadonlyArray<SegmentedOption<CaseListMode>> = LIST_MODE_OPTIONS
  protected readonly listModeHint = LIST_MODE_HINT

  /**
   * The search the sections apply: the text of the sidebar once it is long enough (see [searchQueryOf]). Under it, no
   * section is hidden and no list is filtered, like the shell, which loads nothing for it either.
   */
  private readonly query = computed(() => searchQueryOf(this.filterQuery()))

  /** The sections that stay under the search. Without a search: all of them. */
  protected readonly visibleSections = computed(() => {
    const query = this.query()
    return this.sections().filter((section) => sectionMatches(section.namespace, section.cases, query))
  })

  protected readonly filtering = computed(() => this.query() !== '')

  /**
   * Start of the recency window of the case lists, shared by every section: computed across all the loaded namespaces,
   * not per namespace, so that a quiet namespace does not stretch the window of the others.
   */
  protected readonly windowStart = computed(() =>
    recencyWindowStart(
      this.sections().flatMap((section) => section.cases ?? []),
      new Date()
    )
  )

  /** "Show N more" clicks per namespace id. Kept for the life of the component only, never persisted. */
  private readonly revealed = signal<Readonly<Record<string, number>>>({})

  protected revealedOf(namespaceId: string): number {
    return this.revealed()[namespaceId] ?? 0
  }

  protected showMore(namespaceId: string): void {
    this.revealed.update((state) => ({ ...state, [namespaceId]: (state[namespaceId] ?? 0) + 1 }))
  }

  protected showLess(namespaceId: string): void {
    this.revealed.update((state) => {
      const next = { ...state }
      delete next[namespaceId]
      return next
    })
  }

  /** One of the hidden namespaces has an unread case: the "Show N more" line says so, so that nothing slips by unseen. */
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

  /**
   * What the counter of a section says (#2158): its root cases, and the projects it lists that are not archived (an
   * archived one is not counted, it sits under Archives). Null while the cases are not loaded. The projects not loaded yet
   * count nothing, so that a server that cannot list them never hides the count of the cases.
   */
  protected count(section: NamespaceSectionView): number | null {
    if (!section.cases) return null
    const projects = (section.projects ?? []).filter((project) => !project.archived).length
    return section.cases.filter((item) => !item.parentCaseId).length + projects
  }

  /**
   * Whether the section draws the projects group: the active section for a caller who reads the namespace (even with no
   * project yet, it carries the "New project" action), another one only when it has a project to browse.
   */
  protected showsProjects(section: NamespaceSectionView): boolean {
    if (!section.projects) return false
    return section.active ? this.showProjects() : section.projects.length > 0
  }

  /** The "Recent" title that sits under the projects group: the namespace-level cases, in the same level as "Projects". */
  protected showsRecentTitle(section: NamespaceSectionView): boolean {
    return this.showsProjects(section) && !(section.active && this.projectOnly())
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

  // ── Mobile bottom sheet ──────────────────────────────────────

  /** Id of the namespace whose actions sheet is open. */
  private readonly sheetNamespaceId = signal<string | null>(null)

  /** The section of the open sheet, read from the sections so that its favorite label follows the latest data. */
  protected readonly sheetFor = computed(() => {
    const id = this.sheetNamespaceId()
    return id === null ? null : (this.sections().find((section) => section.namespace.id === id) ?? null)
  })

  private readonly firstSheetItem = viewChild<ElementRef<HTMLElement>>('firstSheetItem')

  constructor() {
    // The sheet is modal: its first action takes the focus when it opens.
    effect(() => {
      this.firstSheetItem()?.nativeElement.focus()
    })
  }

  protected openSheet(section: NamespaceSectionView): void {
    this.sheetNamespaceId.set(section.namespace.id)
  }

  protected closeSheet(): void {
    this.sheetNamespaceId.set(null)
  }

  /** An action of the sheet: closes it, then reports the action. */
  protected sheetAction(action: NamespaceSectionAction): void {
    this.closeSheet()
    this.emit(action)
  }
}
