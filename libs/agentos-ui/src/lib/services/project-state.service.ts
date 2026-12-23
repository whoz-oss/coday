import { computed, inject, Injectable, Injector, signal } from '@angular/core'
import {
  ProjectApiService,
  type MemberItem,
  type MyProjectItem,
  type CaseWithProject,
  type Project,
  type ProjectCreateRequest,
  type ProjectDeletionPreview,
  type ProjectListItem,
  type ProjectVisibility,
} from '@whoz-oss/agentos-api-client'
import { Observable, tap } from 'rxjs'

/** Why the selected project could not be loaded: it is hidden from the caller (404) or the request failed. */
export type ProjectSelectionError = 'not-found' | 'error'

/**
 * ProjectStateService — reactive state of the projects of the namespace in view (#2121).
 *
 * - `projects`: every project of the current namespace, those the caller is not a member of included (their
 *   `accessible` flag says whether the content can be opened);
 * - `myProjects`: the projects the caller holds a direct relation on, in any namespace (the entry point of the
 *   guests, who see no namespace);
 * - `selectedProject`: the project of the `project` query parameter, with the caller's rights on it.
 *
 * A project is not related to the Coday local project / worktree.
 */
@Injectable({ providedIn: 'root' })
export class ProjectStateService {
  private readonly injector = inject(Injector)

  /**
   * Resolved on first use: the HTTP client is only needed once a project is actually loaded, so the components that
   * merely read this state (and their specs) do not depend on it.
   */
  private get api(): ProjectApiService {
    return this.injector.get(ProjectApiService)
  }

  /** Projects of [listedNamespaceId], sorted by the server. Empty until [loadProjects] completes. */
  readonly projects = signal<ProjectListItem[]>([])

  /** Namespace whose projects [projects] holds; null before the first load and while a switch is loading. */
  readonly listedNamespaceId = signal<string | null>(null)

  /** The caller's own projects in every namespace. */
  readonly myProjects = signal<MyProjectItem[]>([])

  /** The project in view with the caller's rights, null when none is selected or while it loads. */
  readonly selectedProject = signal<Project | null>(null)

  /** Id of the selected project as asked for, even while it loads or when it cannot be read. */
  readonly selectedProjectId = signal<string | null>(null)

  /**
   * The members of the selected project, guests included (the avatars and the read-only panel of its landing page).
   * Empty until they arrive, and when none is selected or the caller cannot read them.
   */
  readonly selectedMembers = signal<MemberItem[]>([])

  /** Set when the selected project could not be loaded; null otherwise. */
  readonly selectionError = signal<ProjectSelectionError | null>(null)

  /**
   * Whether the caller administers the namespace in view, and its name: published by the shell, which reads the namespace
   * list. The file drawer needs both to offer "Move to another place…" without knowing the namespace itself.
   */
  readonly isNamespaceAdmin = signal(false)
  readonly namespaceName = signal<string | null>(null)

  /** Ids of the projects the caller administers: their role on them is ADMIN (a namespace admin has it on every one). */
  readonly administeredProjectIds = computed(
    () =>
      new Set(
        this.projects()
          .filter((project) => project.role === 'ADMIN')
          .map((project) => project.id)
      )
  )

  /** True when the caller can create cases and write files in the selected project (a member who is no guest). */
  readonly canContribute = computed(() => this.selectedProject()?.canContribute ?? false)

  /** True when the caller can edit the selected project and manage its members. */
  readonly canAdminister = computed(() => this.selectedProject()?.canAdminister ?? false)

  private currentNamespaceId: string | null = null
  private listRequest = 0
  private mineRequest = 0
  private selectRequest = 0
  private membersRequest = 0

  /**
   * Load (or reload) the projects of a namespace. On a namespace switch the previous list is cleared first, so a
   * failed load cannot leave another namespace's projects showing; on a reload it stays until the new one arrives.
   */
  loadProjects(namespaceId: string): void {
    if (namespaceId !== this.currentNamespaceId) {
      this.currentNamespaceId = namespaceId
      this.projects.set([])
      this.listedNamespaceId.set(null)
    }
    const request = ++this.listRequest
    this.api.listByNamespace(namespaceId).subscribe({
      next: (list) => {
        if (request !== this.listRequest || namespaceId !== this.currentNamespaceId) return
        this.projects.set(list)
        this.listedNamespaceId.set(namespaceId)
      },
      error: (err) => console.error(`[ProjectState] Failed to load the projects of namespace ${namespaceId}:`, err),
    })
  }

  /** Forget the projects of the namespace left (a guest has no namespace: the list is not loaded for them). */
  clearProjects(): void {
    this.currentNamespaceId = null
    this.listRequest++
    this.projects.set([])
    this.listedNamespaceId.set(null)
  }

  /** Load the projects the caller belongs to, in any namespace. */
  loadMine(): void {
    const request = ++this.mineRequest
    this.api.listMine().subscribe({
      next: (list) => {
        if (request === this.mineRequest) this.myProjects.set(list)
      },
      error: (err) => console.error('[ProjectState] Failed to load my projects:', err),
    })
  }

  /**
   * Select the project in view, null for none. Selecting the project already in view keeps it as it is (call
   * [refreshSelected] to reload). A project the caller cannot read answers 404: the error is exposed, never a
   * half-loaded project.
   */
  select(projectId: string | null): void {
    if (projectId === this.selectedProjectId()) return
    this.selectedProjectId.set(projectId)
    this.selectedProject.set(null)
    this.selectedMembers.set([])
    this.selectionError.set(null)
    this.selectRequest++
    this.membersRequest++
    if (projectId) {
      this.loadSelected(projectId)
      this.loadSelectedMembers(projectId)
    }
  }

  /** Reload the selected project (after a rename or a member change), keeping the previous value while it loads. */
  refreshSelected(): void {
    const id = this.selectedProjectId()
    if (id) {
      this.loadSelected(id)
      this.loadSelectedMembers(id)
    }
  }

  private loadSelectedMembers(projectId: string): void {
    const request = ++this.membersRequest
    this.api.getMembers(projectId).subscribe({
      next: (members) => {
        if (request === this.membersRequest) this.selectedMembers.set(members)
      },
      // A caller who cannot read the members (or a failure) simply sees none: the bar still works without them.
      error: (err) => {
        if (request !== this.membersRequest) return
        this.selectedMembers.set([])
        console.error(`[ProjectState] Failed to load the members of project ${projectId}:`, err)
      },
    })
  }

  private loadSelected(projectId: string): void {
    const request = ++this.selectRequest
    this.api.getById(projectId).subscribe({
      next: (project) => {
        if (request !== this.selectRequest) return
        this.selectedProject.set(project)
        this.selectionError.set(null)
      },
      error: (err) => {
        if (request !== this.selectRequest) return
        this.selectedProject.set(null)
        this.selectionError.set(err?.status === 404 ? 'not-found' : 'error')
      },
    })
  }

  /**
   * Create a project; the creator becomes its admin. The list of the namespace is reloaded on success. Returns the
   * request so that the dialog can show a 409 (name already used) or a 400 inline.
   */
  create(
    namespaceId: string,
    name: string,
    description?: string | null,
    visibility: ProjectVisibility = 'PUBLIC'
  ): Observable<Project> {
    const body: ProjectCreateRequest = { namespaceId, name, ...(description ? { description } : {}), visibility }
    return this.api.create(body).pipe(
      tap(() => {
        if (namespaceId === this.currentNamespaceId) this.loadProjects(namespaceId)
        this.loadMine()
      })
    )
  }

  /**
   * Create a case in a project (the body carries its `projectId`). Cases of a namespace-level composer keep going
   * through the generated client; this is only for the project composer.
   */
  createCaseInProject(body: CaseWithProject): Observable<CaseWithProject> {
    return this.api.createCaseInProject(body)
  }

  /** Reload the lists after a change made elsewhere (a rename, a member change). */
  refresh(): void {
    if (this.currentNamespaceId) this.loadProjects(this.currentNamespaceId)
    this.refreshSelected()
  }

  /**
   * Stars or unstars a project for the caller. Optimistic: the star shows at once in the tree, the bar and the project in
   * view, and every one of them is put back when the server refuses. Returns the request so that a caller can follow it.
   */
  setFavorite(projectId: string, favorite: boolean): Observable<unknown> {
    const previous = this.flagOf(projectId, 'favorite')
    this.patch(projectId, { favorite })
    return (favorite ? this.api.star(projectId) : this.api.unstar(projectId)).pipe(
      tap({
        error: (err) => {
          console.error(`[ProjectState] Failed to ${favorite ? 'star' : 'unstar'} project ${projectId}:`, err)
          this.patch(projectId, { favorite: previous })
        },
      })
    )
  }

  /**
   * Archives or unarchives a project. Optimistic like [setFavorite]: the project moves to the Archives (or back) at once,
   * and returns to where it was when the server refuses. The project the server sends back replaces the local one, which
   * is how the rights the caller has on it stay the server's.
   */
  setArchived(projectId: string, archived: boolean): Observable<Project> {
    const previous = this.flagOf(projectId, 'archived')
    this.patch(projectId, { archived })
    return (archived ? this.api.archive(projectId) : this.api.unarchive(projectId)).pipe(
      tap({
        next: (updated) => {
          if (this.selectedProjectId() === projectId) this.selectedProject.set(updated)
        },
        error: (err) => {
          console.error(`[ProjectState] Failed to ${archived ? 'archive' : 'unarchive'} project ${projectId}:`, err)
          this.patch(projectId, { archived: previous })
        },
      })
    )
  }

  /** What deleting a project would remove, to show before the caller confirms. Changes nothing. */
  deletionPreview(projectId: string): Observable<ProjectDeletionPreview> {
    return this.api.deletionPreview(projectId)
  }

  /**
   * Deletes a project. On success it is gone from the lists of the namespace and of the caller, and when it was the one in
   * view the selection is cleared (the host then leaves its page). Refused with 409 while a case of it runs: the error is
   * for the caller to show, nothing local changes.
   */
  delete(projectId: string): Observable<void> {
    return this.api.delete(projectId).pipe(
      tap(() => {
        this.projects.update((list) => list.filter((project) => project.id !== projectId))
        this.myProjects.update((list) => list.filter((project) => project.id !== projectId))
        if (this.selectedProjectId() === projectId) {
          this.selectedProjectId.set(null)
          this.selectedProject.set(null)
          this.selectedMembers.set([])
          this.selectRequest++
          this.membersRequest++
        }
        // The server list is the truth: an activity order or a count may have moved with the cases that went.
        if (this.currentNamespaceId) this.loadProjects(this.currentNamespaceId)
        this.loadMine()
      })
    )
  }

  private flagOf(projectId: string, flag: 'favorite' | 'archived'): boolean {
    return (
      this.projects().find((project) => project.id === projectId)?.[flag] ??
      this.myProjects().find((project) => project.id === projectId)?.[flag] ??
      (this.selectedProjectId() === projectId ? this.selectedProject()?.[flag] : undefined) ??
      false
    )
  }

  /** Sets a flag of a project everywhere the state holds it: the namespace list, the caller's own list, the one in view. */
  private patch(projectId: string, change: { favorite?: boolean; archived?: boolean }): void {
    this.projects.update((list) =>
      list.map((project) => (project.id === projectId ? { ...project, ...change } : project))
    )
    this.myProjects.update((list) =>
      list.map((project) => (project.id === projectId ? { ...project, ...change } : project))
    )
    const selected = this.selectedProject()
    if (selected?.id === projectId) this.selectedProject.set({ ...selected, ...change })
  }
}
