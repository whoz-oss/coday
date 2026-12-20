import { NgTemplateOutlet } from '@angular/common'
import { ChangeDetectionStrategy, Component, computed, input, output, signal } from '@angular/core'
import type { Case, ProjectListItem } from '@whoz-oss/agentos-api-client'
import { KebabMenuComponent, type KebabMenuItem } from '@whoz-oss/design-system'
import { WorkspaceView } from '../../../services/case-workspace.service'
import { CaseDrawerComponent, caseMatchesQuery } from '../../case-drawer/case-drawer.component'
import { CaseItemComponent } from '../../case-item/case-item.component'
import {
  buildProjectGroups,
  isProjectMenuKey,
  menuTargetOf,
  projectMenuItems,
  type ProjectMenuKey,
} from '../../project-menu/project-menu'
import { searchQueryOf } from '../namespace-sections/namespace-sections'
import { isProjectExpanded, sortProjectsByActivity } from './project-order'

/** What a click on a case row asks the host to do. `projectId` is the place of the case: null for the namespace level. */
export type PlaceCaseAction =
  | { kind: 'select-case'; projectId: string | null; caseId: string }
  | { kind: 'create-sub-case'; projectId: string | null; parentCaseId: string }
  | { kind: 'star-case'; projectId: string | null; caseId: string; starred: boolean }
  | { kind: 'rename-case'; projectId: string | null; caseId: string; title: string }
  | { kind: 'delete-case'; projectId: string | null; caseId: string }
  | { kind: 'kill-case'; projectId: string | null; caseId: string }
  | { kind: 'move-case'; projectId: string | null; caseId: string }

/** What the tree asks the host to do. Every case action carries the project of its node. */
export type ProjectTreeAction =
  | { kind: 'toggle'; projectId: string }
  | { kind: 'open-project'; projectId: string }
  | { kind: 'create-project' }
  | { kind: 'project-menu'; projectId: string; key: ProjectMenuKey }
  | PlaceCaseAction

/**
 * ProjectTreeComponent — the "Projects" section of the sidebar (#2121): every project of the namespace is a node, and
 * its cases sit under it, in the case list the rest of the sidebar uses (sub-cases nested, status glyphs, row actions),
 * newest first and without the Favorites / recency groups (a project is a group already). There is no "Namespace" row:
 * the cases that belong to no project are the "Recent" section below.
 *
 * Starred projects are pinned at the top, by name, with a small star. The others follow in the order of
 * [sortProjectsByActivity]. An archived project leaves the tree for an "Archives" folder at the bottom: folded by default,
 * it opens by itself when the project in view is archived, and a click on it is the user's explicit choice from then on.
 *
 * Every project the caller can open has a 3-dot menu (never the locked ones). Its entries are those of [projectMenuItems],
 * the same function as the toolbar of the project, so the two cannot disagree; the tree only reports the key picked.
 *
 * Projects are folded by default. The project in view is unfolded (unless the user folded it), and an explicit choice of
 * the user always wins. The name of a node opens the landing page of the project and unfolds it; the chevron only folds
 * or unfolds. A project the caller is not a member of is a locked, disabled row: the server answers 404 on its content.
 * The order is the one of [sortProjectsByActivity]. A private project is listed by the server only to those who can see
 * that it exists, and carries a small "Private" marker: nothing is filtered here.
 *
 * Presentational: it draws the projects and the case lists it is given, and reports every click as one
 * [ProjectTreeAction]. The host owns the data (the list of the project in view is live, the others are held by
 * ProjectCasesStateService) and the navigation.
 *
 * A project is not related to the Coday local project / worktree.
 */
@Component({
  selector: 'agentos-project-tree',
  imports: [CaseDrawerComponent, KebabMenuComponent, NgTemplateOutlet],
  templateUrl: './project-tree.component.html',
  styleUrl: './project-tree.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ProjectTreeComponent {
  /** The projects of the namespace, in any order: the tree sorts them. */
  readonly projects = input<ProjectListItem[]>([])

  /** The cases of each project, by project id; null while they are loading. A locked project has none. */
  readonly projectCases = input<Readonly<Record<string, Case[] | null>>>({})

  /** The explicit fold / unfold choices of the user, by project id. */
  readonly expandedOverrides = input<Readonly<Record<string, boolean>>>({})

  /** The project in view, null at namespace level. */
  readonly selectedProjectId = input<string | null>(null)

  /** Id of the open case. */
  readonly activeCaseId = input<string | null>(null)

  /** Whether the caller can create a project here (a namespace member, not a guest). */
  readonly canCreate = input(true)

  /** Whether a root case offers "Move to…" (an admin of the namespace). */
  readonly canMoveCases = input(false)

  /** The sidebar filter. Long enough, it unfolds the projects that match and hides the others. */
  readonly filterQuery = input('')

  /** Ids of the cases with an unread notification: their title is shown in bold. */
  readonly unreadCaseIds = input<ReadonlySet<string>>(new Set<string>())

  /** Ids of the cases where an agent waits for the user: a yellow marker on their row. */
  readonly waitingCaseIds = input<ReadonlySet<string>>(new Set<string>())

  /** The git workspaces of the cases, by case id. */
  readonly workspaces = input<Record<string, WorkspaceView>>({})

  /** Touch-sized rows, for the mobile drawer. */
  readonly compact = input(false)

  /**
   * Browse only (#2158), for the projects of a namespace that is not the active one: the name of a project opens it, and
   * that is all. No fold chevron (its width is kept for the alignment), no 3-dot menu, and no node is unfolded, since the
   * cases of the project are not loaded there. The Archives folder still works.
   */
  readonly browseOnly = input(false)

  readonly action = output<ProjectTreeAction>()

  protected readonly lockedHint = 'You are not a member of this project'

  /** Tooltip of the marker of a private project: the list holds one only for those who can see that it exists. */
  protected readonly privateHint = 'Private: only members of the project and namespace admins see that it exists'

  /** The search the tree applies: the text of the sidebar once it is long enough (see [searchQueryOf]). */
  private readonly query = computed(() => searchQueryOf(this.filterQuery()))

  private projectMatches(project: ProjectListItem, needle: string): boolean {
    return project.name.toLowerCase().includes(needle)
  }

  private casesMatch(project: ProjectListItem, needle: string): boolean {
    return (this.projectCases()[project.id] ?? []).some((item) =>
      caseMatchesQuery(CaseItemComponent.toListItem(item), needle)
    )
  }

  /** The projects in the order of the tree. Under a search: those whose name or whose cases match. */
  private readonly visibleProjects = computed<ProjectListItem[]>(() => {
    const sorted = sortProjectsByActivity(this.projects())
    const needle = this.query().toLowerCase()
    if (!needle) return sorted
    return sorted.filter(
      (project) => this.projectMatches(project, needle) || (project.accessible && this.casesMatch(project, needle))
    )
  })

  private readonly groups = computed(() => buildProjectGroups(this.visibleProjects()))

  /** The starred projects, then the others: what the tree draws. Archived ones are not part of it. */
  protected readonly activeProjects = computed<ProjectListItem[]>(() => [
    ...this.groups().favorites,
    ...this.groups().others,
  ])

  /** The archived projects, listed under the Archives folder. */
  protected readonly archivedProjects = computed<ProjectListItem[]>(() => this.groups().archived)

  /** Whether the tree has a project to show or to find in its Archives: no "No project yet" line over an archived one. */
  protected readonly hasProjects = computed(() => this.projects().length > 0)

  /** Id of the list of archived projects, for the folder button it controls. */
  protected readonly archivesId = `project-tree-archives-${Math.random().toString(36).slice(2, 8)}`

  /** The user's own choice for the Archives folder, until they navigate: null follows the rule below. */
  private readonly archivesChoice = signal<boolean | null>(null)

  /**
   * Whether the Archives folder is open: the user's choice, else open when the project in view is archived (or a search is
   * under way, to find what it matches), else folded.
   */
  protected readonly archivesOpen = computed(() => {
    const choice = this.archivesChoice()
    if (choice !== null) return choice
    const inView = this.selectedProjectId()
    return this.query() !== '' || (inView !== null && this.archivedProjects().some((project) => project.id === inView))
  })

  protected toggleArchives(): void {
    this.archivesChoice.set(!this.archivesOpen())
  }

  /** The entries of the menu of a project: none for a project the caller cannot open, nor when browsing only. */
  protected menuItemsOf(project: ProjectListItem): KebabMenuItem[] {
    if (this.browseOnly()) return []
    return projectMenuItems(menuTargetOf(project), { inToolbar: false, phone: false })
  }

  protected onMenu(project: ProjectListItem, key: string): void {
    if (isProjectMenuKey(key)) this.emit({ kind: 'project-menu', projectId: project.id, key })
  }

  /** Whether a node is unfolded: a search opens the accessible ones, else the fold rule of [isProjectExpanded]. */
  protected isOpen(project: ProjectListItem): boolean {
    if (!project.accessible || this.browseOnly()) return false
    return this.query() !== '' || isProjectExpanded(project.id, this.selectedProjectId(), this.expandedOverrides())
  }

  /** The cases of an unfolded node: null while they load. */
  protected casesOf(project: ProjectListItem): Case[] | null {
    return this.projectCases()[project.id] ?? null
  }

  /** The filter handed to the case list of a node: none when the name of the project matches, so all its cases show. */
  protected drawerQuery(project: ProjectListItem): string {
    const query = this.query()
    return query && this.projectMatches(project, query.toLowerCase()) ? '' : query
  }

  protected emit(action: ProjectTreeAction): void {
    this.action.emit(action)
  }

  protected open(project: ProjectListItem): void {
    if (project.accessible) this.emit({ kind: 'open-project', projectId: project.id })
  }
}
