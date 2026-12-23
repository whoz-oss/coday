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
import type { CaseMovePreview, CaseWithProject, ProjectListItem } from '@whoz-oss/agentos-api-client'
import { ProjectApiService } from '@whoz-oss/agentos-api-client'
import { ButtonDirective } from '@whoz-oss/design-system'

/** The destination of a move: a project id, or null for the namespace level. */
export type MoveDestination = string | null

/** A place a case can be moved to, as the dialog lists it. */
export interface MoveDestinationOption {
  /** Project id, null for the namespace level. */
  id: MoveDestination
  label: string
  /** The case is already there: shown, not selectable. */
  current: boolean
}

/**
 * The places offered by the move dialog: the namespace level first, then the projects the caller can read. The place
 * the case already is in is listed but disabled, so the dialog says where the case is. An archived project is not offered
 * as a destination: it is out of the way, and a case is not sent there by accident (the server would still accept it). A
 * case that is in an archived project still sees it as its current place.
 */
export function moveDestinations(
  projects: ReadonlyArray<Pick<ProjectListItem, 'id' | 'name' | 'accessible' | 'archived'>>,
  currentProjectId: string | null
): MoveDestinationOption[] {
  return [
    { id: null, label: 'Namespace level', current: currentProjectId === null },
    ...projects
      .filter((project) => project.accessible && (project.archived !== true || project.id === currentProjectId))
      .map((project) => ({ id: project.id, label: project.name, current: project.id === currentProjectId })),
  ]
}

/** What the server answered to a preview or a move, as a sentence for the dialog. */
export function moveErrorMessage(err: unknown): string {
  if (err instanceof HttpErrorResponse) {
    const serverMessage = err.error?.message as string | undefined
    switch (err.status) {
      case 403:
        return 'Only an admin of the namespace can move a case.'
      case 404:
        return 'This case or project no longer exists.'
      case 409:
        return 'This case is running. Stop it, then move it.'
      case 400:
        return serverMessage ?? 'This case cannot be moved there.'
    }
  }
  return 'The case could not be moved. Please try again.'
}

/**
 * MoveCaseDialogComponent — moves a root case, with its sub-cases, between the namespace and a project (#2121).
 *
 * Choosing a place asks the server for a preview, which changes nothing: it lists the warnings, who would lose access to
 * the case and who would stay on it as a case guest. Only then can the case be moved. A case that is running cannot be
 * moved (409): the dialog says so. Visibility is controlled by the host through [open]; it closes the dialog on
 * [moved] and on [cancelled].
 */
@Component({
  selector: 'agentos-move-case-dialog',
  imports: [ButtonDirective],
  templateUrl: './move-case-dialog.component.html',
  styleUrl: './move-case-dialog.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class MoveCaseDialogComponent {
  private readonly api = inject(ProjectApiService)
  private readonly destroyRef = inject(DestroyRef)

  readonly open = input(false)
  /** The root case to move. */
  readonly caseId = input<string | null>(null)
  /** Title of the case, for the heading. */
  readonly caseTitle = input<string>('')
  /** The project the case is in now, null at namespace level. */
  readonly currentProjectId = input<string | null>(null)
  /** The projects of the namespace. */
  readonly projects = input<ProjectListItem[]>([])

  readonly moved = output<CaseWithProject>()
  readonly cancelled = output<void>()

  protected readonly options = computed(() => moveDestinations(this.projects(), this.currentProjectId()))

  /** The place chosen; `undefined` while none is. */
  protected readonly choice = signal<MoveDestination | undefined>(undefined)
  protected readonly preview = signal<CaseMovePreview | null>(null)
  protected readonly previewing = signal(false)
  protected readonly moving = signal(false)
  protected readonly error = signal<string | null>(null)

  /** Bumped at each choice: only the answer to the latest preview is applied. */
  private previewSeq = 0

  protected readonly canMove = computed(
    () => this.choice() !== undefined && this.preview() !== null && !this.previewing() && !this.moving()
  )

  private readonly firstOption = viewChild<ElementRef<HTMLInputElement>>('firstOption')

  constructor() {
    let wasOpen = false
    effect(() => {
      const isOpen = this.open()
      if (isOpen && !wasOpen) untracked(() => this.reset())
      wasOpen = isOpen
    })
    effect(() => this.firstOption()?.nativeElement.focus())
  }

  private reset(): void {
    this.choice.set(undefined)
    this.preview.set(null)
    this.previewing.set(false)
    this.moving.set(false)
    this.error.set(null)
    this.previewSeq++
  }

  protected isChosen(option: MoveDestinationOption): boolean {
    return this.choice() !== undefined && this.choice() === option.id
  }

  protected onChoose(option: MoveDestinationOption): void {
    const caseId = this.caseId()
    if (option.current || this.moving() || !caseId) return
    const seq = ++this.previewSeq
    this.choice.set(option.id)
    this.preview.set(null)
    this.error.set(null)
    this.previewing.set(true)
    this.api
      .previewCaseMove(caseId, { targetProjectId: option.id })
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (preview) => {
          if (seq !== this.previewSeq) return
          this.previewing.set(false)
          this.preview.set(preview)
        },
        error: (err: unknown) => {
          if (seq !== this.previewSeq) return
          this.previewing.set(false)
          this.error.set(moveErrorMessage(err))
        },
      })
  }

  protected onMove(): void {
    const caseId = this.caseId()
    const target = this.choice()
    if (!this.canMove() || !caseId || target === undefined) return
    this.moving.set(true)
    this.error.set(null)
    this.api
      .moveCase(caseId, { targetProjectId: target })
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (moved) => {
          this.moving.set(false)
          this.moved.emit(moved)
        },
        error: (err: unknown) => {
          this.moving.set(false)
          this.error.set(moveErrorMessage(err))
        },
      })
  }

  protected onCancel(): void {
    if (this.moving()) return
    this.cancelled.emit()
  }

  protected onBackdropClick(event: MouseEvent): void {
    if (event.target === event.currentTarget) this.onCancel()
  }

  /** Who is named in a preview list: their name, else their email. */
  protected who(member: { firstname?: string; lastname?: string; email?: string; externalId?: string }): string {
    const name = [member.firstname, member.lastname].filter(Boolean).join(' ').trim()
    return name || member.email || member.externalId || ''
  }
}
