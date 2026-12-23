import {
  ChangeDetectionStrategy,
  Component,
  computed,
  DestroyRef,
  effect,
  ElementRef,
  inject,
  Injector,
  input,
  output,
  signal,
  untracked,
  viewChild,
} from '@angular/core'
import { HttpErrorResponse } from '@angular/common/http'
import { takeUntilDestroyed } from '@angular/core/rxjs-interop'
import {
  ProjectApiService,
  type ExchangeFileMovePreview,
  type ExchangeFileMoveRequest,
  type ExchangeLocation,
  type ProjectListItem,
} from '@whoz-oss/agentos-api-client'
import { ButtonDirective } from '@whoz-oss/design-system'

/** Where a file lives, or can go: the namespace files, or the files of one project. */
export interface FilePlace {
  scope: 'NAMESPACE' | 'PROJECT'
  /** The namespace id for NAMESPACE, the project id for PROJECT. */
  ownerId: string
  label: string
}

/** The file to move: where it is, and its path there. */
export interface FileToMove {
  from: FilePlace
  path: string
}

/**
 * The places a file can be moved to, from where it is. The rule is the server's, which enforces it: a namespace admin
 * moves a file anywhere in the namespace; anyone else only between two projects, and only when they administer both.
 * A file of the namespace files is therefore only ever moved by a namespace admin. A project the caller cannot open is
 * never listed, nor is an archived one (out of the way, so nothing is sent there by accident), nor the place the file is in.
 */
export function filePlaces(options: {
  namespaceId: string
  namespaceName: string
  projects: ReadonlyArray<Pick<ProjectListItem, 'id' | 'name' | 'accessible' | 'archived'>>
  from: Pick<FilePlace, 'scope' | 'ownerId'>
  isNamespaceAdmin: boolean
  /** Ids of the projects the caller administers (a namespace admin administers every one). */
  administeredProjectIds: ReadonlySet<string>
}): FilePlace[] {
  const { namespaceId, namespaceName, projects, from, isNamespaceAdmin, administeredProjectIds } = options
  const places: FilePlace[] = []
  if (from.scope === 'PROJECT' && isNamespaceAdmin) {
    places.push({ scope: 'NAMESPACE', ownerId: namespaceId, label: `Namespace files · ${namespaceName}` })
  }
  const administersSource = isNamespaceAdmin || (from.scope === 'PROJECT' && administeredProjectIds.has(from.ownerId))
  if (!administersSource) return places
  for (const project of projects) {
    if (!project.accessible || project.archived === true) continue
    if (from.scope === 'PROJECT' && project.id === from.ownerId) continue
    if (isNamespaceAdmin || administeredProjectIds.has(project.id)) {
      places.push({ scope: 'PROJECT', ownerId: project.id, label: `Project files · ${project.name}` })
    }
  }
  return places
}

/** The request the two routes take, from the file and the chosen place. The target keeps the name of the file. */
export function fileMoveRequest(file: FileToMove, to: FilePlace): ExchangeFileMoveRequest {
  const source: ExchangeLocation = { scope: file.from.scope, ownerId: file.from.ownerId, path: file.path }
  const target: ExchangeLocation = { scope: to.scope, ownerId: to.ownerId, path: file.path }
  return { source, target }
}

/** What the server answered to a preview or a move, as a sentence for the dialog. */
export function fileMoveErrorMessage(err: unknown): string {
  if (err instanceof HttpErrorResponse) {
    const serverMessage = err.error?.message as string | undefined
    switch (err.status) {
      case 403:
        return 'You cannot move files between these two places.'
      case 404:
        return 'This file or place no longer exists, or you cannot see it.'
      case 409:
        return 'A file with this name already exists there. Nothing was moved.'
      case 400:
        return serverMessage ?? 'This file cannot be moved there.'
    }
  }
  return 'The file could not be moved. Please try again.'
}

/**
 * MoveFileDialogComponent — moves a file between the namespace files and the files of a project, or between two projects
 * (#2121). A file, not a folder.
 *
 * Choosing a place asks the server for a preview, which changes nothing: it lists the cases of the place the file is in
 * whose messages mention it, since the references in them may no longer work once it is moved. Moving is create-only:
 * a file already there is never overwritten (409). Visibility is controlled by the host through [open]; it closes the
 * dialog on [moved] and on [cancelled].
 */
@Component({
  selector: 'agentos-move-file-dialog',
  imports: [ButtonDirective],
  templateUrl: './move-file-dialog.component.html',
  styleUrl: './move-file-dialog.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class MoveFileDialogComponent {
  private readonly injector = inject(Injector)
  private readonly destroyRef = inject(DestroyRef)

  /**
   * Resolved on first use, like in ProjectStateService: the dialog is rendered (closed) by every exchange shell, and
   * only needs the HTTP client once a move is actually previewed, so its hosts (and their specs) do not depend on it.
   */
  private get api(): ProjectApiService {
    return this.injector.get(ProjectApiService)
  }

  readonly open = input(false)
  /** The file to move; null while the dialog is closed. */
  readonly file = input<FileToMove | null>(null)
  /** The places the caller can move it to. */
  readonly places = input<FilePlace[]>([])

  readonly moved = output<{ from: FilePlace; to: FilePlace; path: string }>()
  readonly cancelled = output<void>()

  protected readonly choice = signal<FilePlace | null>(null)
  protected readonly preview = signal<ExchangeFileMovePreview | null>(null)
  protected readonly previewing = signal(false)
  protected readonly moving = signal(false)
  protected readonly error = signal<string | null>(null)

  /** Bumped at each choice: only the answer to the latest preview is applied. */
  private previewSeq = 0

  protected readonly fileName = computed(() => this.file()?.path.split('/').pop() ?? '')
  protected readonly canMove = computed(
    () => this.choice() !== null && this.preview() !== null && !this.previewing() && !this.moving()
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
    this.choice.set(null)
    this.preview.set(null)
    this.previewing.set(false)
    this.moving.set(false)
    this.error.set(null)
    this.previewSeq++
  }

  protected isChosen(place: FilePlace): boolean {
    const chosen = this.choice()
    return chosen !== null && chosen.scope === place.scope && chosen.ownerId === place.ownerId
  }

  protected onChoose(place: FilePlace): void {
    const file = this.file()
    if (!file || this.moving()) return
    const seq = ++this.previewSeq
    this.choice.set(place)
    this.preview.set(null)
    this.error.set(null)
    this.previewing.set(true)
    this.api
      .previewFileMove(fileMoveRequest(file, place))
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
          this.error.set(fileMoveErrorMessage(err))
        },
      })
  }

  protected onMove(): void {
    const file = this.file()
    const place = this.choice()
    if (!this.canMove() || !file || !place) return
    this.moving.set(true)
    this.error.set(null)
    this.api
      .moveFile(fileMoveRequest(file, place))
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: () => {
          this.moving.set(false)
          this.moved.emit({ from: file.from, to: place, path: file.path })
        },
        error: (err: unknown) => {
          this.moving.set(false)
          this.error.set(fileMoveErrorMessage(err))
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
}
