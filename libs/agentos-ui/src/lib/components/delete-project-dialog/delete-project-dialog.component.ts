import {
  ChangeDetectionStrategy,
  Component,
  computed,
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
import type { ProjectDeletionPreview } from '@whoz-oss/agentos-api-client'
import {
  ButtonDirective,
  ControlDirective,
  DialogComponent,
  NoticeComponent,
  SpinnerComponent,
} from '@whoz-oss/design-system'
import { ProjectStateService } from '../../services/project-state.service'
import {
  confirmsProjectName,
  DELETION_UNAFFECTED,
  deleteErrorMessage,
  deletionConsequences,
  type DeletionConsequence,
} from './delete-project-dialog.utils'

/**
 * DeleteProjectDialogComponent — deletes a project with its cases, its members and its files (#2121).
 *
 * It first asks the server what the deletion would remove, and shows it under a clear warning: the cases (gone for every
 * member, not restorable from Coday), the members and guests (who lose their place, a guest their only access), the files
 * (deleted for good, the memory included). It stays out of the way of nothing else: the agents and the integrations of the
 * namespace are not touched, and the dialog says so.
 *
 * A project with a running or pending case cannot be deleted: the dialog names those cases and offers no delete until they
 * are stopped ("Check again" reloads the preview). Otherwise the danger button stays disabled until the name of the project
 * is typed exactly. A 409 at the moment of confirming (a case started meanwhile) reloads the preview rather than failing.
 *
 * Visibility is controlled by the host through [open]; it closes the dialog on [deleted] and on [cancelled].
 * The dialog is drawn by `ds-dialog` (`alertdialog`), described by the warning block.
 */
@Component({
  selector: 'agentos-delete-project-dialog',
  imports: [ButtonDirective, ControlDirective, DialogComponent, NoticeComponent, SpinnerComponent],
  templateUrl: './delete-project-dialog.component.html',
  styleUrl: './delete-project-dialog.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class DeleteProjectDialogComponent {
  private readonly projects = inject(ProjectStateService)
  private readonly destroyRef = inject(DestroyRef)

  readonly open = input(false)
  /** The project to delete. */
  readonly projectId = input<string | null>(null)
  /** Its name: the heading, and what the user types to confirm. */
  readonly projectName = input<string>('')

  /** The project is gone: the host leaves its page when it was the one in view. */
  readonly deleted = output<string>()
  readonly cancelled = output<void>()

  protected readonly preview = signal<ProjectDeletionPreview | null>(null)
  protected readonly loading = signal(false)
  protected readonly deleting = signal(false)
  protected readonly typed = signal('')
  protected readonly error = signal<string | null>(null)

  /** Bumped at each load: only the answer to the latest preview is applied. */
  private loadSeq = 0

  /** Cases that stop the delete, named so that the user knows what to stop. */
  protected readonly running = computed(() => this.preview()?.runningCases ?? [])
  protected readonly blocked = computed(() => (this.preview()?.runningCaseCount ?? 0) > 0)

  /** How many running cases the list does not name (the server names at most 20). */
  protected readonly unnamedRunning = computed(() =>
    Math.max(0, (this.preview()?.runningCaseCount ?? 0) - this.running().length)
  )

  protected readonly consequences = computed<DeletionConsequence[]>(() => {
    const preview = this.preview()
    return preview ? deletionConsequences(preview) : []
  })

  protected readonly unaffected = DELETION_UNAFFECTED

  protected readonly nameMatches = computed(() => confirmsProjectName(this.typed(), this.projectName()))
  protected readonly canDelete = computed(
    () => this.preview() !== null && !this.blocked() && this.nameMatches() && !this.loading() && !this.deleting()
  )

  private readonly nameField = viewChild<ElementRef<HTMLInputElement>>('nameField')

  constructor() {
    let wasOpen = false
    effect(() => {
      const isOpen = this.open()
      if (isOpen && !wasOpen) untracked(() => this.start())
      wasOpen = isOpen
    })
    effect(() => this.nameField()?.nativeElement.focus())
  }

  private start(): void {
    this.typed.set('')
    this.error.set(null)
    this.deleting.set(false)
    this.load()
  }

  /** Asks the server what deleting would remove: at the opening, and again after a refusal or a click on "Check again". */
  protected load(): void {
    const id = this.projectId()
    if (!id) return
    const seq = ++this.loadSeq
    this.preview.set(null)
    this.loading.set(true)
    this.projects
      .deletionPreview(id)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (preview) => {
          if (seq !== this.loadSeq) return
          this.loading.set(false)
          this.preview.set(preview)
        },
        error: (err: unknown) => {
          if (seq !== this.loadSeq) return
          this.loading.set(false)
          this.error.set(deleteErrorMessage(err))
        },
      })
  }

  protected onTyped(event: Event): void {
    this.typed.set((event.target as HTMLInputElement).value)
  }

  protected onDelete(): void {
    const id = this.projectId()
    if (!this.canDelete() || !id) return
    this.deleting.set(true)
    this.error.set(null)
    this.projects
      .delete(id)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: () => {
          this.deleting.set(false)
          this.deleted.emit(id)
        },
        error: (err: unknown) => {
          this.deleting.set(false)
          if (err instanceof HttpErrorResponse && err.status === 409) {
            // A case started since the preview: show which, rather than only failing.
            this.load()
            this.error.set(deleteErrorMessage(err))
          } else {
            this.error.set(deleteErrorMessage(err))
          }
        },
      })
  }

  protected onCancel(): void {
    if (this.deleting()) return
    this.cancelled.emit()
  }
}
