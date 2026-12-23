import {
  ChangeDetectionStrategy,
  Component,
  DestroyRef,
  effect,
  ElementRef,
  inject,
  input,
  output,
  signal,
  untracked,
  viewChild,
} from '@angular/core'
import { HttpErrorResponse } from '@angular/common/http'
import { takeUntilDestroyed } from '@angular/core/rxjs-interop'
import type { Project, ProjectVisibility } from '@whoz-oss/agentos-api-client'
import { ButtonDirective } from '@whoz-oss/design-system'
import { ProjectStateService } from '../../services/project-state.service'
import { ProjectVisibilityToggleComponent } from '../project-visibility-toggle/project-visibility-toggle.component'

/** The limits the server enforces: the dialog only spares a round trip for the obvious. */
export const PROJECT_NAME_MAX = 100
export const PROJECT_DESCRIPTION_MAX = 1000

/** Message to show for a name or description that is not acceptable, or null. */
export function validateProjectFields(name: string, description: string): string | null {
  const trimmed = name.trim()
  if (!trimmed) return 'Enter a name for the project.'
  if (trimmed.length > PROJECT_NAME_MAX) return `The name is limited to ${PROJECT_NAME_MAX} characters.`
  if (description.length > PROJECT_DESCRIPTION_MAX) {
    return `The description is limited to ${PROJECT_DESCRIPTION_MAX} characters.`
  }
  return null
}

/** What the creator is told when the server refused or failed the creation. */
export function projectCreateErrorMessage(err: unknown): string {
  if (err instanceof HttpErrorResponse) {
    // Generic on purpose: the name may be taken by a private project the creator is not allowed to know about.
    if (err.status === 409) return 'This project name is not available in this namespace.'
    if (err.status === 400) return err.error?.message ?? 'This name or description is not valid.'
    if (err.status === 403) return 'You cannot create a project in this namespace.'
  }
  return 'The project could not be created. Please try again.'
}

/**
 * NewProjectDialogComponent — asks for the name (required), the description (optional) and the visibility (a "Private"
 * toggle, off, so public, by default; #2160) of a project of the namespace (#2121). The creator becomes its admin. A name not available (409) is shown
 * inline and the dialog stays open.
 *
 * Visibility is controlled by the host through [open]; it closes the dialog on [created] and on [cancelled].
 */
@Component({
  selector: 'agentos-new-project-dialog',
  imports: [ButtonDirective, ProjectVisibilityToggleComponent],
  templateUrl: './new-project-dialog.component.html',
  styleUrl: './new-project-dialog.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class NewProjectDialogComponent {
  private readonly projects = inject(ProjectStateService)
  private readonly destroyRef = inject(DestroyRef)

  readonly open = input(false)
  /** The namespace the project is created in. */
  readonly namespaceId = input<string | null>(null)
  /** Name of that namespace, to say who sees a public project. Null when not known. */
  readonly namespaceName = input<string | null>(null)
  /** That namespace is the personal one of the caller. */
  readonly namespacePersonal = input(false)

  readonly created = output<Project>()
  readonly cancelled = output<void>()

  protected readonly name = signal('')
  protected readonly description = signal('')
  protected readonly visibility = signal<ProjectVisibility>('PUBLIC')
  protected readonly submitting = signal(false)
  protected readonly error = signal<string | null>(null)

  protected readonly maxName = PROJECT_NAME_MAX
  protected readonly maxDescription = PROJECT_DESCRIPTION_MAX

  private readonly nameInput = viewChild<ElementRef<HTMLInputElement>>('nameInput')

  constructor() {
    let wasOpen = false
    effect(() => {
      const isOpen = this.open()
      if (isOpen && !wasOpen) untracked(() => this.reset())
      wasOpen = isOpen
    })
    // The input is rendered with the dialog: the focus goes to the first thing to fill.
    effect(() => this.nameInput()?.nativeElement.focus())
  }

  private reset(): void {
    this.name.set('')
    this.description.set('')
    this.visibility.set('PUBLIC')
    this.error.set(null)
    this.submitting.set(false)
  }

  protected onNameInput(event: Event): void {
    this.name.set((event.target as HTMLInputElement).value)
    this.error.set(null)
  }

  protected onDescriptionInput(event: Event): void {
    this.description.set((event.target as HTMLTextAreaElement).value)
    this.error.set(null)
  }

  protected onVisibilityChange(visibility: ProjectVisibility): void {
    this.visibility.set(visibility)
  }

  protected onSubmit(): void {
    if (this.submitting()) return
    const namespaceId = this.namespaceId()
    if (!namespaceId) return
    const invalid = validateProjectFields(this.name(), this.description())
    if (invalid) {
      this.error.set(invalid)
      return
    }
    this.submitting.set(true)
    this.error.set(null)
    this.projects
      .create(namespaceId, this.name().trim(), this.description().trim(), this.visibility())
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (project) => {
          this.submitting.set(false)
          this.created.emit(project)
        },
        error: (err: unknown) => {
          this.submitting.set(false)
          this.error.set(projectCreateErrorMessage(err))
        },
      })
  }

  protected onCancel(): void {
    if (this.submitting()) return
    this.cancelled.emit()
  }

  protected onBackdropClick(event: MouseEvent): void {
    if (event.target === event.currentTarget) this.onCancel()
  }
}
