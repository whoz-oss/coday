import { HttpErrorResponse } from '@angular/common/http'
import { ChangeDetectionStrategy, Component, computed, DestroyRef, inject, OnInit, signal } from '@angular/core'
import { takeUntilDestroyed } from '@angular/core/rxjs-interop'
import { ActivatedRoute, Router } from '@angular/router'
import {
  ProjectApiService,
  type Project,
  type ProjectUpdateRequest,
  type ProjectVisibility,
} from '@whoz-oss/agentos-api-client'
import { DS_PAGE_KIT } from '@whoz-oss/design-system'
import { ProjectStateService } from '../../services/project-state.service'
import {
  PROJECT_DESCRIPTION_MAX,
  PROJECT_NAME_MAX,
  validateProjectFields,
} from '../new-project-dialog/new-project-dialog.component'

/**
 * ProjectSettingsComponent — the page of a project at `/agentos/projects/:projectId` (#2121): its name, description and
 * visibility.
 *
 * A project admin (and a namespace admin, who is one of every project of the namespace) edits; any other member reads.
 * The members and the guests are not managed here any more (#2158): they are edited in the Participants panel of the
 * project page, the same one as the case's.
 *
 * A project is not related to the Coday local project / worktree.
 */
@Component({
  selector: 'agentos-project-settings',
  imports: [DS_PAGE_KIT],
  templateUrl: './project-settings.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ProjectSettingsComponent implements OnInit {
  private readonly route = inject(ActivatedRoute)
  private readonly router = inject(Router)
  private readonly destroyRef = inject(DestroyRef)
  private readonly api = inject(ProjectApiService)
  private readonly projects = inject(ProjectStateService)

  protected readonly projectId = this.route.snapshot.params['projectId'] as string

  protected readonly project = signal<Project | null>(null)
  protected readonly isLoading = signal(true)
  /** The project is hidden from the caller (404) or the request failed. */
  protected readonly loadError = signal<string | null>(null)

  protected readonly canAdminister = computed(() => this.project()?.canAdminister === true)

  // ── Details ──
  protected readonly name = signal('')
  protected readonly description = signal('')
  protected readonly visibility = signal<ProjectVisibility>('PUBLIC')
  protected readonly detailsError = signal<string | null>(null)
  protected readonly detailsSaving = signal(false)
  protected readonly maxName = PROJECT_NAME_MAX
  protected readonly maxDescription = PROJECT_DESCRIPTION_MAX
  /** The visibility stored on the project: a project that does not say reads as PUBLIC. */
  private readonly savedVisibility = computed<ProjectVisibility>(() => this.project()?.visibility ?? 'PUBLIC')
  protected readonly visibilityDirty = computed(() => this.visibility() !== this.savedVisibility())
  /** True while a public project is being switched to private: its non-members will stop seeing it. */
  protected readonly switchingToPrivate = computed(() => this.visibilityDirty() && this.visibility() === 'PRIVATE')
  protected readonly detailsDirty = computed(() => {
    const project = this.project()
    return (
      !!project &&
      (this.name() !== project.name || this.description() !== (project.description ?? '') || this.visibilityDirty())
    )
  })

  ngOnInit(): void {
    this.load()
  }

  private load(): void {
    this.isLoading.set(true)
    this.api
      .getById(this.projectId)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (project) => {
          this.applyProject(project)
          this.isLoading.set(false)
        },
        error: (err: HttpErrorResponse) => {
          this.isLoading.set(false)
          this.loadError.set(
            err.status === 404
              ? 'This project does not exist, or you cannot see it.'
              : 'The project could not be loaded.'
          )
        },
      })
  }

  private applyProject(project: Project): void {
    this.project.set(project)
    this.name.set(project.name)
    this.description.set(project.description ?? '')
    this.visibility.set(project.visibility ?? 'PUBLIC')
  }

  protected onNameInput(event: Event): void {
    this.name.set((event.target as HTMLInputElement).value)
    this.detailsError.set(null)
  }

  protected onDescriptionInput(event: Event): void {
    this.description.set((event.target as HTMLTextAreaElement).value)
    this.detailsError.set(null)
  }

  protected onVisibilityChange(event: Event): void {
    this.visibility.set((event.target as HTMLSelectElement).value === 'PRIVATE' ? 'PRIVATE' : 'PUBLIC')
    this.detailsError.set(null)
  }

  protected saveDetails(): void {
    if (this.detailsSaving() || !this.canAdminister()) return
    const invalid = validateProjectFields(this.name(), this.description())
    if (invalid) {
      this.detailsError.set(invalid)
      return
    }
    this.detailsSaving.set(true)
    this.detailsError.set(null)
    // The visibility goes only when it changed: a page that did not touch it never overwrites it.
    const body: ProjectUpdateRequest = {
      name: this.name().trim(),
      description: this.description().trim() || null,
      ...(this.visibilityDirty() ? { visibility: this.visibility() } : {}),
    }
    this.api
      .update(this.projectId, body)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (project) => {
          this.detailsSaving.set(false)
          this.applyProject(project)
          this.projects.refresh()
        },
        error: (err: HttpErrorResponse) => {
          this.detailsSaving.set(false)
          this.detailsError.set(
            err.status === 409
              ? 'This project name is not available in this namespace.'
              : (err.error?.message ?? 'The project could not be saved.')
          )
        },
      })
  }

  protected backToProject(): void {
    const project = this.project()
    if (project)
      void this.router.navigate(['/agentos/home'], { queryParams: { ns: project.namespaceId, project: project.id } })
    else void this.router.navigate(['/agentos/home'])
  }
}
