import { ChangeDetectionStrategy, Component, computed, input, output } from '@angular/core'
import type { ProjectListItem } from '@whoz-oss/agentos-api-client'

/** What the list asks the host to do. */
export type ProjectListAction =
  | { kind: 'select'; projectId: string }
  | { kind: 'namespace' }
  | { kind: 'create' }
  | { kind: 'configure'; projectId: string }

/**
 * ProjectListComponent — the "Projects" group of the sidebar (#2121): a "Namespace" row to go back to namespace level,
 * one row per project of the namespace, and a "New project" action.
 *
 * Every namespace member sees every public project; one the caller is not a member of is a disabled, locked row (the
 * server answers 404 on its content). A private project is listed by the server only to those who can see that it
 * exists, and carries a small "Private" marker: nothing is filtered here. The project in view is highlighted, and its
 * gear opens the settings of the project for a caller who can administer it. Presentational: the host navigates.
 *
 * A project is not related to the Coday local project / worktree.
 */
@Component({
  selector: 'agentos-project-list',
  templateUrl: './project-list.component.html',
  styleUrl: './project-list.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ProjectListComponent {
  /** The projects of the namespace, sorted by the server. */
  readonly projects = input<ProjectListItem[]>([])

  /** The project in view, null at namespace level. */
  readonly selectedProjectId = input<string | null>(null)

  /** Whether the caller can administer the project in view: its row shows the settings gear. */
  readonly canAdministerSelected = input(false)

  /** Whether the caller can create a project here (a namespace member). */
  readonly canCreate = input(true)

  /** Whether the "Namespace" row is offered: not to a guest, who has no access to the namespace level. */
  readonly namespaceRow = input(true)

  /** Compact rows, for the mobile drawer. */
  readonly compact = input(false)

  readonly action = output<ProjectListAction>()

  /** Whether the group has anything to show besides the "Namespace" row. */
  protected readonly hasProjects = computed(() => this.projects().length > 0)

  protected readonly atNamespaceLevel = computed(() => this.selectedProjectId() === null)

  protected readonly lockedHint = 'You are not a member of this project'

  /** Tooltip of the marker of a private project: the list holds one only for those who can see that it exists. */
  protected readonly privateHint = 'Private: only members of the project and namespace admins see that it exists'

  protected select(project: ProjectListItem): void {
    if (!project.accessible) return
    this.action.emit({ kind: 'select', projectId: project.id })
  }
}
