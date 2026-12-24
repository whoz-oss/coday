import {
  afterNextRender,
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
  Signal,
  untracked,
  viewChild,
  WritableSignal,
} from '@angular/core'
import { NgTemplateOutlet } from '@angular/common'
import { filterFileTree, MAX_FILTER_MATCHES } from '../../services/exchange-file-filter.utils'
import { deletedFilesInDirectory, indexGitChanges } from '../../services/exchange-git-tree.utils'
import { EnvironmentScope, ExchangeEnvironment } from '../../services/exchange-environment.service'
import { ExchangeEnvironmentComponent } from '../exchange-environment/exchange-environment.component'
import {
  ExchangeDirectoryEntry,
  ExchangeFileEntry,
  ExchangeFileEntryScopeEnum,
  PROJECT_SCOPE,
} from '@whoz-oss/agentos-api-client'
import { ExchangePathSegment, ExchangeSortOrder, parentEntryPath } from '../../services/exchange-state.service'
import {
  ExchangeFileRef,
  ExchangeSaveStatus,
  ExchangeScope,
  ExchangeScopeStatus,
  ExchangeSelectionAction,
  extractFolderName,
  isZipPath,
  validateEntryName,
} from '../../services/exchange-state.service'
import {
  ButtonDirective,
  ControlDirective,
  EmptyStateComponent,
  IconButtonComponent,
  IconButtonDirective,
  KebabMenuComponent,
  KebabMenuItem,
  NoticeComponent,
  PanelSectionComponent,
  SearchFieldComponent,
  SidePanelComponent,
  SpinnerComponent,
  SurfaceDirective,
} from '@whoz-oss/design-system'
import { ExchangeContentViewerComponent } from '../exchange-content-viewer/exchange-content-viewer.component'
import { ExchangeSelectionRequest } from '../../services/exchange-selection-request.service'
import { ExchangeFileListComponent } from '../exchange-file-list/exchange-file-list.component'
import { ExchangeFolderNavComponent } from '../exchange-folder-nav/exchange-folder-nav.component'
import { ExchangeFileRow, ExchangeItemComponent } from '../exchange-item/exchange-item.component'
import { FilteredFileTree } from '../../services/exchange-file-filter.utils'
import {
  dropVerdict,
  ExchangeDragSource,
  ExchangeDropTarget,
  isOsFileDrag,
  normalizeFolderPath,
  validateFolderPath,
} from '../../services/exchange-drag-drop.utils'
import { ExchangeDraggableDirective } from '../exchange-drag-drop/exchange-draggable.directive'
import {
  ExchangeDropTargetDirective,
  ExchangeFilesDrop,
  ExchangeMoveDrop,
} from '../exchange-drag-drop/exchange-drop-target.directive'

export type ExchangeManifestStatus = 'idle' | 'loading' | 'ready' | 'error'

/** The parent owns the referenced-file selection. */
export interface ExchangeReferenceToggle {
  ref: ExchangeFileRef
  referenced: boolean
}

/** The inline form that asks for the name of a new folder, the new name of an item, or where to move it. */
interface ExchangeNameForm {
  scope: ExchangeScope
  mode: 'create' | 'rename' | 'move'
  /** Path of the item being renamed or moved. */
  path?: string
  /** The item being moved is a folder. */
  directory?: boolean
  value: string
  /** Local validation message. */
  error: string | null
  /** The name last sent to the parent: the server's answer applies to that name only. */
  submitted?: string
}

/**
 * ExchangeDrawerComponent — presentational panel content for the file-exchange drawer.
 *
 * Two scopes are rendered as sections:
 *   - Case files      — read + (when canWriteCase) upload / delete.
 *   - Namespace files — read + (when canWriteNamespace, i.e. namespace admin or maintainer) upload / delete.
 *
 * Selecting a file swaps the list for the content viewer (narrow drawer); the viewer's back
 * button returns to the lists. In `page` mode (namespace settings) the lists and the viewer sit side by side, with no
 * header and no case section. A section is hidden entirely when not visible (forbidden →
 * zero disclosure). Per-section states: loading / preparing (spinner and explanation) / error (notice with Retry) / empty
 * (empty-state) / ready (list).
 *
 * Kept presentational, OnPush, I/O in signals (decision #8).
 */
@Component({
  selector: 'agentos-exchange-drawer',
  standalone: true,
  imports: [
    ButtonDirective,
    ControlDirective,
    ExchangeEnvironmentComponent,
    IconButtonComponent,
    IconButtonDirective,
    KebabMenuComponent,
    NoticeComponent,
    PanelSectionComponent,
    SearchFieldComponent,
    SidePanelComponent,
    SpinnerComponent,
    SurfaceDirective,
    EmptyStateComponent,
    ExchangeFileListComponent,
    ExchangeFolderNavComponent,
    ExchangeContentViewerComponent,
    ExchangeItemComponent,
    ExchangeDraggableDirective,
    ExchangeDropTargetDirective,
    NgTemplateOutlet,
  ],
  templateUrl: './exchange-drawer.component.html',
  styleUrl: './exchange-drawer.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ExchangeDrawerComponent {
  /**
   * 'drawer' (default): narrow panel, both scopes, the viewer replaces the lists. 'page': namespace only, no header,
   * lists and viewer side by side, no selection composer (no case to receive it).
   */
  readonly mode = input<'drawer' | 'page'>('drawer')
  protected readonly pageMode = computed(() => this.mode() === 'page')
  readonly caseId = input<string | null>(null)
  readonly environmentActive = input(false)
  // ── Case scope ──────────────────────────────────────────────────────────────
  readonly caseFiles = input<ExchangeDirectoryEntry[]>([])
  readonly caseFolders = input<ExchangeDirectoryEntry[]>([])
  readonly caseBreadcrumb = input<ExchangePathSegment[]>([])
  readonly caseHasMore = input<boolean>(false)
  readonly caseLoadingMore = input<boolean>(false)
  readonly caseStatus = input.required<ExchangeScopeStatus>()
  readonly caseSectionVisible = input<boolean>(false)
  readonly canWriteCase = input<boolean>(false)
  readonly caseUploading = input<boolean>(false)
  readonly caseSort = input<ExchangeSortOrder>('NAME')
  /** The zip archive browsed as a folder, or null. Inside it the section is read-only. */
  readonly caseArchive = input<string | null>(null)
  /** Why the archive was left on its own (corrupt, renamed or deleted meanwhile). */
  readonly caseArchiveError = input<string | null>(null)

  // ── Namespace scope ──────────────────────────────────────────────────────────
  readonly namespaceFiles = input<ExchangeDirectoryEntry[]>([])
  readonly namespaceFolders = input<ExchangeDirectoryEntry[]>([])
  readonly namespaceBreadcrumb = input<ExchangePathSegment[]>([])
  readonly namespaceHasMore = input<boolean>(false)
  readonly namespaceLoadingMore = input<boolean>(false)
  readonly namespaceStatus = input.required<ExchangeScopeStatus>()
  readonly namespaceSectionVisible = input<boolean>(false)
  readonly canWriteNamespace = input<boolean>(false)
  readonly namespaceUploading = input<boolean>(false)
  readonly namespaceSort = input<ExchangeSortOrder>('NAME')
  readonly namespaceArchive = input<string | null>(null)
  readonly namespaceArchiveError = input<string | null>(null)
  readonly caseManifest = input<ExchangeFileEntry[] | null>(null)
  readonly namespaceManifest = input<ExchangeFileEntry[] | null>(null)
  readonly caseManifestStatus = input<ExchangeManifestStatus>('idle')
  readonly namespaceManifestStatus = input<ExchangeManifestStatus>('idle')

  // ── Project scope (#2121): shown while a project is in view. No recursive filter: browse, upload, folders. ──
  readonly projectName = input<string | null>(null)
  readonly projectFiles = input<ExchangeDirectoryEntry[]>([])
  readonly projectFolders = input<ExchangeDirectoryEntry[]>([])
  readonly projectBreadcrumb = input<ExchangePathSegment[]>([])
  readonly projectHasMore = input<boolean>(false)
  readonly projectLoadingMore = input<boolean>(false)
  readonly projectStatus = input<ExchangeScopeStatus>('loading')
  readonly projectSectionVisible = input<boolean>(false)
  readonly canWriteProject = input<boolean>(false)
  readonly projectUploading = input<boolean>(false)
  readonly projectSort = input<ExchangeSortOrder>('NAME')
  /** Offers "Move to another place…" on the files of the namespace: the caller is an admin of the namespace. */
  readonly canTransferNamespaceFiles = input<boolean>(false)
  /** Offers it on the files of the project: an admin of the namespace, or of the project. */
  readonly canTransferProjectFiles = input<boolean>(false)

  // ── Current selection / viewer ────────────────────────────────────────────────
  readonly activeFile = input<ExchangeFileRef | null>(null)
  readonly selectedContent = input<string | null>(null)
  readonly blobUrl = input<string | null>(null)
  readonly blob = input<Blob | null>(null)
  readonly selectable = input<boolean>(false)
  readonly referenced = input<ExchangeFileRef[]>([])
  readonly contentStatus = input<'loading' | 'ready' | 'error'>('loading')
  readonly canViewSelected = input<boolean>(true)
  /** The selected file can be edited (writable scope, text format): relayed to the viewer. */
  readonly canEditSelected = input<boolean>(false)
  readonly saveStatus = input<ExchangeSaveStatus>('idle')
  readonly saveError = input<string | null>(null)
  /** Namespace of the case, for the agents the viewer's composer suggests on `@`. */
  readonly namespaceId = input<string>('')
  /** The agent request about the open file, if any. */
  readonly request = input<ExchangeSelectionRequest | null>(null)
  /** Why the last create / rename was refused (the server's answer), shown in the open name form. */
  readonly nameFormError = input<string | null>(null)
  /** Bumped by the parent when a create / rename went through: the name form closes. */
  readonly nameFormClosedSeq = input<number>(0)

  readonly fileSelected = output<ExchangeFileRef>()
  readonly referenceToggled = output<ExchangeReferenceToggle>()
  /** The viewer's edited text to write to the file. */
  readonly saveRequested = output<{ ref: ExchangeFileRef; content: string }>()
  readonly reloadRequested = output<void>()
  /** The viewer's selection to run an agent on. */
  readonly selectionActionRequested = output<ExchangeSelectionAction>()
  /** The request about the open file was settled in the viewer. */
  readonly requestCleared = output<string>()
  /** Whether the viewer holds unsaved edits. */
  readonly dirtyChanged = output<boolean>()
  /** A directory was opened, or a breadcrumb level was clicked. Empty path means the scope root (or archive root). */
  readonly folderOpened = output<{ scope: ExchangeScope; path: string; archive?: string }>()
  readonly loadMoreRequested = output<ExchangeScope>()
  /** The user switched the order of a section's listing. */
  readonly sortChanged = output<{ scope: ExchangeScope; sort: ExchangeSortOrder }>()
  readonly uploadRequested = output<{ scope: ExchangeScope; files: File[]; directory?: string }>()
  readonly downloadRequested = output<ExchangeFileRef>()
  readonly downloadAllRequested = output<ExchangeScope>()
  /** The zip archive [ExchangeFileRef.path] is to be extracted into a folder next to it. */
  readonly extractRequested = output<ExchangeFileRef>()
  readonly deleteRequested = output<ExchangeFileRef>()
  /** A new folder was named, in the folder being browsed of [scope]. */
  readonly folderCreateRequested = output<{ scope: ExchangeScope; name: string }>()
  /** A file or folder was given a new name (same parent). */
  readonly renameRequested = output<{ ref: ExchangeFileRef; newName: string }>()
  /** An item was dropped on a folder, or given a destination folder in the "Move to…" form. */
  readonly moveRequested = output<{ ref: ExchangeFileRef; toDirectory: string; source: 'drag' | 'form' }>()
  /** A drag of an item ended on a target that refused it: the reason. */
  readonly dragRefused = output<string>()
  /** "Move to another place…" chosen on a file of the namespace or of a project: the shell opens the dialog. */
  readonly transferRequested = output<ExchangeFileRef>()
  /** The delete button of a folder was pressed: the parent confirms it with the user. */
  readonly folderDeleteRequested = output<ExchangeFileRef>()
  readonly retryRequested = output<void>()
  readonly filterChanged = output<{ scope: ExchangeScope; query: string }>()
  readonly filterRetry = output<ExchangeScope>()
  readonly closeRequested = output<void>()
  /** Emitted when the viewer's back button is pressed; the parent clears the active file. */
  readonly viewerClosed = output<void>()

  private readonly host = inject<ElementRef<HTMLElement>>(ElementRef)
  private readonly injector = inject(Injector)
  private readonly fileInput = viewChild<ElementRef<HTMLInputElement>>('fileInput')
  private readonly timers = new Map<ExchangeScope, ReturnType<typeof setTimeout>>()
  protected readonly caseInput = signal('')
  protected readonly namespaceInput = signal('')
  protected readonly caseQuery = signal('')
  protected readonly namespaceQuery = signal('')
  /** Keep an active query accessible even if the current directory becomes empty. */
  protected readonly showNamespaceFilter: Signal<boolean> = computed(
    () =>
      !this.namespaceInArchive() &&
      (!!this.namespaceInput() ||
        !!this.namespaceQuery() ||
        this.namespaceFiles().length > 0 ||
        this.namespaceFolders().length > 0 ||
        this.namespaceBreadcrumb().length > 0)
  )
  /** Browsing inside a zip archive: read-only, and not a repository path. */
  protected readonly caseInArchive = computed(() => !!this.caseArchive())
  protected readonly namespaceInArchive = computed(() => !!this.namespaceArchive())
  /** The zip archive browsed in a scope, or null. The project files never hold one. */
  protected archiveOf(scope: ExchangeScope): string | null {
    if (scope === this.CASE) return this.caseArchive() || null
    if (scope === this.NAMESPACE) return this.namespaceArchive() || null
    return null
  }
  /** Label of the Extract button of an archive: the folder it would create. */
  protected extractTitle(archive: string | null): string {
    return archive ? `Extract to "${extractFolderName(archive)}/"` : 'Extract'
  }
  protected onExtract(scope: ExchangeScope, archive: string | null): void {
    if (archive) this.extractRequested.emit({ scope, path: archive })
  }
  protected readonly maxFilterMatches = MAX_FILTER_MATCHES
  protected readonly caseTree = computed(() => this.tree(this.caseManifest(), this.caseQuery(), true))
  protected readonly namespaceTree = computed(() => this.tree(this.namespaceManifest(), this.namespaceQuery(), false))
  private readonly caseReturnedToList: WritableSignal<boolean> = signal(false)
  private readonly namespaceReturnedToList: WritableSignal<boolean> = signal(false)
  protected readonly caseAnnouncement: Signal<string> = computed(() =>
    this.announcement({
      scope: 'Case',
      query: this.caseQuery(),
      status: this.caseManifestStatus(),
      tree: this.caseTree(),
      returned: this.caseReturnedToList(),
    })
  )
  protected readonly namespaceAnnouncement: Signal<string> = computed(() =>
    this.announcement({
      scope: 'Namespace',
      query: this.namespaceQuery(),
      status: this.namespaceManifestStatus(),
      tree: this.namespaceTree(),
      returned: this.namespaceReturnedToList(),
    })
  )

  constructor() {
    inject(DestroyRef).onDestroy(() => this.timers.forEach((timer) => clearTimeout(timer)))
    // The parent bumps the counter when its create / rename succeeded.
    effect(() => {
      if (this.nameFormClosedSeq() > 0) untracked(() => this.nameForm.set(null))
    })
    // Another section's form, or one left behind by a scope that became read-only, must not stay open.
    effect(() => {
      const form = this.nameForm()
      if (!form) return
      const canWrite = this.canWriteScope(form.scope)
      if (!canWrite) untracked(() => this.nameForm.set(null))
    })
  }

  /** Whether the caller can write in a scope, as the server computed it (the section read-only badge follows it). */
  protected canWriteScope(scope: ExchangeScope): boolean {
    if (scope === ExchangeFileEntryScopeEnum.CASE) return this.canWriteCase()
    if (scope === PROJECT_SCOPE) return this.canWriteProject()
    return this.canWriteNamespace()
  }

  /** Breadcrumb of a scope: where a new folder goes. */
  private breadcrumbOf(scope: ExchangeScope): ExchangePathSegment[] {
    if (scope === ExchangeFileEntryScopeEnum.CASE) return this.caseBreadcrumb()
    if (scope === PROJECT_SCOPE) return this.projectBreadcrumb()
    return this.namespaceBreadcrumb()
  }

  // ── Name form (new folder, rename) ────────────────────────────────────────────
  protected readonly nameForm = signal<ExchangeNameForm | null>(null)
  /** Local message first, then what the server answered about the name as it was sent. */
  protected readonly nameFormMessage = computed(() => {
    const form = this.nameForm()
    if (!form) return null
    return form.error ?? (form.submitted === form.value ? this.nameFormError() : null)
  })

  protected openCreateForm(scope: ExchangeScope): void {
    // A zip archive is read-only: nothing is created inside it.
    if (this.archiveOf(scope)) return
    this.nameForm.set({ scope, mode: 'create', value: '', error: null })
    this.focusNameInput()
  }

  protected openRenameForm(ref: ExchangeFileRef): void {
    const name = ref.path.split('/').pop() ?? ref.path
    this.nameForm.set({ scope: ref.scope, mode: 'rename', path: ref.path, value: name, error: null })
    this.focusNameInput()
  }

  protected openMoveForm(ref: ExchangeFileRef, directory: boolean): void {
    this.nameForm.set({
      scope: ref.scope,
      mode: 'move',
      path: ref.path,
      directory,
      value: parentEntryPath(ref.path),
      error: null,
    })
    this.focusNameInput()
  }

  protected onNameInput(event: Event): void {
    const value = (event.target as HTMLInputElement).value
    this.nameForm.update((form) => (form ? { ...form, value, error: null } : form))
  }

  protected onNameKeydown(event: KeyboardEvent): void {
    if (event.key === 'Enter') {
      event.preventDefault()
      this.submitNameForm()
    } else if (event.key === 'Escape') {
      // The panel closes on Escape: this one only cancels the form.
      event.stopPropagation()
      event.preventDefault()
      this.cancelNameForm()
    }
  }

  protected submitNameForm(): void {
    const form = this.nameForm()
    if (!form) return
    if (form.mode === 'move') {
      this.submitMoveForm(form)
      return
    }
    const error = validateEntryName(form.value)
    if (error) {
      this.nameForm.set({ ...form, error })
      return
    }
    const name = form.value.trim()
    if (form.mode === 'create') {
      this.nameForm.set({ ...form, submitted: form.value })
      this.folderCreateRequested.emit({ scope: form.scope, name })
    } else if (form.path !== undefined) {
      // Same name: nothing to change.
      if (name === (form.path.split('/').pop() ?? form.path)) {
        this.nameForm.set(null)
        return
      }
      this.nameForm.set({ ...form, submitted: form.value })
      this.renameRequested.emit({ ref: { scope: form.scope, path: form.path }, newName: name })
    }
  }

  /** The destination typed in the "Move to…" form: checked here as it is for a drop, then sent to the parent. */
  private submitMoveForm(form: ExchangeNameForm): void {
    if (form.path === undefined) return
    const error = validateFolderPath(form.value)
    if (error) {
      this.nameForm.set({ ...form, error })
      return
    }
    const toDirectory = normalizeFolderPath(form.value)
    const verdict = dropVerdict(
      { scope: form.scope, path: form.path, directory: !!form.directory },
      { scope: form.scope, folderPath: toDirectory }
    )
    if (verdict.kind === 'noop') {
      this.nameForm.set(null)
    } else if (verdict.kind === 'refused') {
      this.nameForm.set({ ...form, error: verdict.reason })
    } else {
      this.nameForm.set({ ...form, submitted: form.value })
      this.moveRequested.emit({
        ref: { scope: form.scope, path: form.path },
        toDirectory,
        source: 'form',
      })
    }
  }

  protected cancelNameForm(): void {
    this.nameForm.set(null)
  }

  private focusNameInput(): void {
    // The menu that opened the form gives focus back to its trigger as it closes, which can land after the
    // render: the focus is deferred once more so that the name input keeps it.
    afterNextRender(
      () => {
        setTimeout(() => {
          const input = this.host.nativeElement.querySelector<HTMLInputElement>('.exchange-drawer__name-input')
          input?.focus()
          input?.select()
        }, 0)
      },
      { injector: this.injector }
    )
  }

  protected onFolderRename(scope: ExchangeScope, path: string): void {
    this.openRenameForm({ scope, path })
  }

  protected onFolderDelete(scope: ExchangeScope, path: string): void {
    this.folderDeleteRequested.emit({ scope, path })
  }

  protected onFolderMove(scope: ExchangeScope, path: string): void {
    this.openMoveForm({ scope, path }, true)
  }

  /** The menu of a folder row (writers only): move, rename, delete. The tracks are those of the former buttons. */
  protected folderMenuItems(scope: ExchangeScope, path: string): KebabMenuItem[] {
    const track = (action: string) => `ExchangeDrawer-${action}_${scope}:${path}`
    return [
      { key: 'move', label: 'Move to folder…', icon: 'drive_file_move', track: track('folderMove') },
      { key: 'rename', label: 'Rename', icon: 'drive_file_rename_outline', track: track('folderRename') },
      { key: 'sep', label: '', variant: 'separator' },
      { key: 'delete', label: 'Delete', icon: 'delete', variant: 'danger', track: track('folderDelete') },
    ]
  }

  protected onFolderMenuAction(scope: ExchangeScope, path: string, key: string): void {
    switch (key) {
      case 'move':
        this.onFolderMove(scope, path)
        break
      case 'rename':
        this.onFolderRename(scope, path)
        break
      case 'delete':
        this.onFolderDelete(scope, path)
        break
    }
  }

  /** Create folder (writers) and Download all (a scope with something in it), behind the section's menu. */
  protected readonly caseMenuItems = computed(() =>
    this.sectionMenuItems(
      'case',
      this.canWriteCase(),
      this.caseFiles().length > 0 || this.caseFolders().length > 0 || this.caseBreadcrumb().length > 0,
      this.caseInArchive()
    )
  )
  protected readonly namespaceMenuItems = computed(() =>
    this.sectionMenuItems(
      'namespace',
      this.canWriteNamespace(),
      this.namespaceFiles().length > 0 || this.namespaceFolders().length > 0 || this.namespaceBreadcrumb().length > 0,
      this.namespaceInArchive()
    )
  )

  protected readonly projectMenuItems = computed(() =>
    this.sectionMenuItems(
      'project',
      this.canWriteProject(),
      this.projectFiles().length > 0 || this.projectFolders().length > 0 || this.projectBreadcrumb().length > 0,
      false
    )
  )

  /**
   * Inside a zip archive the menu has nothing: no folder can be created there, and Download all acts on the whole
   * scope, not on the archive.
   */
  private sectionMenuItems(
    prefix: 'case' | 'namespace' | 'project',
    canWrite: boolean,
    hasContent: boolean,
    inArchive: boolean
  ): KebabMenuItem[] {
    const items: KebabMenuItem[] = []
    if (inArchive) return items
    if (canWrite) {
      items.push({
        key: 'create',
        label: 'Create folder',
        icon: 'create_new_folder',
        track: `ExchangeDrawer-${prefix}NewFolder`,
      })
    }
    if (hasContent) {
      items.push({
        key: 'downloadAll',
        label: 'Download all',
        icon: 'download',
        track: `ExchangeDrawer-${prefix}DownloadAll`,
      })
    }
    return items
  }

  protected onSectionMenuAction(scope: ExchangeScope, key: string): void {
    if (key === 'create') this.openCreateForm(scope)
    else if (key === 'downloadAll') this.downloadAllRequested.emit(scope)
  }

  /** Last segment of a path: the name shown in the move form. */
  protected entryName(path: string | undefined): string {
    return path?.split('/').pop() ?? path ?? ''
  }

  /** Says where a new folder goes: the folder being browsed, or the root. */
  protected createPlaceholder(scope: ExchangeScope): string {
    const directory = this.breadcrumbOf(scope).at(-1)?.path
    return directory ? `New folder in ${directory}` : 'New folder at root'
  }

  // ── Drag & drop ────────────────────────────────────────────────────────────────
  /** What a folder row is dragged as: null for a reader, and inside a zip archive. */
  protected folderSource(scope: ExchangeScope, path: string): ExchangeDragSource | null {
    const canWrite = this.canWriteScope(scope)
    return canWrite && !this.archiveOf(scope) ? { scope, path, directory: true } : null
  }

  /** The folder row [path] takes drops, except inside a zip archive. */
  protected folderTarget(scope: ExchangeScope, path: string): ExchangeDropTarget | null {
    return this.archiveOf(scope) ? null : { scope, folderPath: path }
  }

  /** The listing of a section takes drops into the folder being browsed, unless it shows no listing. */
  protected readonly caseBodyTarget = computed<ExchangeDropTarget | null>(() =>
    this.caseStatus() === 'ready' && !this.caseQuery() && !this.caseInArchive()
      ? { scope: this.CASE, folderPath: this.caseBreadcrumb().at(-1)?.path ?? '' }
      : null
  )
  protected readonly namespaceBodyTarget = computed<ExchangeDropTarget | null>(() =>
    this.namespaceStatus() === 'ready' && !this.namespaceQuery() && !this.namespaceInArchive()
      ? { scope: this.NAMESPACE, folderPath: this.namespaceBreadcrumb().at(-1)?.path ?? '' }
      : null
  )

  protected readonly projectBodyTarget = computed<ExchangeDropTarget | null>(() =>
    this.projectStatus() === 'ready'
      ? { scope: this.PROJECT, folderPath: this.projectBreadcrumb().at(-1)?.path ?? '' }
      : null
  )

  protected onMoveDropped(event: ExchangeMoveDrop): void {
    this.moveRequested.emit({
      ref: { scope: event.source.scope, path: event.source.path },
      toDirectory: event.toDirectory,
      source: 'drag',
    })
  }

  protected onFilesDropped(event: ExchangeFilesDrop): void {
    this.uploadRequested.emit({ scope: event.scope, files: event.files, directory: event.directory })
  }

  /**
   * Files dropped on no folder of the drawer (its header, for instance) must not make the browser open them: the
   * drag is not accepted (no preventDefault), so the cursor says no-drop and nothing is dropped.
   */
  protected onStrayDragOver(event: DragEvent): void {
    if (event.dataTransfer && isOsFileDrag(event.dataTransfer.types)) event.dataTransfer.dropEffect = 'none'
  }

  protected onStrayDrop(event: DragEvent): void {
    if (isOsFileDrag(event.dataTransfer?.types)) event.preventDefault()
  }

  private tree(
    files: ExchangeFileEntry[] | null,
    query: string,
    isCase: boolean
  ): Omit<FilteredFileTree, 'rows'> & { rows: Array<FilteredFileTree['rows'][number] & { row?: ExchangeFileRow }> } {
    const byPath = new Map((files ?? []).map((file) => [file.path.replace(/^\/+/, ''), file]))
    const tree = filterFileTree([...byPath.keys()], query)
    return {
      ...tree,
      rows: tree.rows.map((node) => {
        if (node.kind === 'folder') return { ...node, row: undefined }
        const file = byPath.get(node.path)
        return {
          ...node,
          row: {
            ...ExchangeItemComponent.toRow({
              path: node.path,
              name: node.name,
              directory: false,
              size: file?.size,
              lastModified: file?.lastModified,
            }),
            gitStatus: isCase ? this.gitTree().files.get(node.path)?.status : undefined,
          },
        }
      }),
    }
  }

  /** Describes results without counting ancestor folders. */
  private announcement({
    scope,
    query,
    status,
    tree,
    returned,
  }: {
    scope: string
    query: string
    status: ExchangeManifestStatus
    tree: FilteredFileTree
    returned: boolean
  }): string {
    if (!query) return returned ? `${scope} files: back to file list.` : ''
    if (status === 'error') return '' // The visible error is already an alert.
    if (status !== 'ready') return `Searching ${scope.toLowerCase()} files for "${query}".`
    const count = tree.matchCount
    const limit = tree.truncated ? ` Showing first ${MAX_FILTER_MATCHES}.` : ''
    return `${scope} files: ${count} ${count === 1 ? 'match' : 'matches'} for "${query}".${limit}`
  }

  protected onFilterInput(scope: ExchangeScope, event: Event): void {
    const value = (event.target as HTMLInputElement).value
    const current = scope === this.CASE ? this.caseInput : this.namespaceInput
    current.set(value)
    clearTimeout(this.timers.get(scope))
    if (!value.trim()) {
      this.clearFilter(scope)
      return
    }
    this.timers.set(
      scope,
      setTimeout(() => this.applyFilter(scope, value), 150)
    )
  }

  protected onFilterKeydown(scope: ExchangeScope, event: KeyboardEvent): void {
    if (event.key !== 'Escape' || !(scope === this.CASE ? this.caseInput() : this.namespaceInput())) return
    event.stopPropagation()
    event.preventDefault()
    this.clearFilterAndFocus(scope, event.target as HTMLInputElement)
  }

  protected clearFilter(scope: ExchangeScope): void {
    clearTimeout(this.timers.get(scope))
    const query = scope === this.CASE ? this.caseQuery : this.namespaceQuery
    if (query()) (scope === this.CASE ? this.caseReturnedToList : this.namespaceReturnedToList).set(true)
    ;(scope === this.CASE ? this.caseInput : this.namespaceInput).set('')
    this.applyFilter(scope, '')
  }

  protected clearFilterAndFocus(scope: ExchangeScope, input: HTMLInputElement): void {
    this.clearFilter(scope)
    if (scope === this.NAMESPACE && !this.showNamespaceFilter()) {
      this.host.nativeElement.querySelector<HTMLElement>('[data-track="ExchangeDrawer-namespaceSection"] h3')?.focus()
    } else {
      input.focus()
    }
  }

  private applyFilter(scope: ExchangeScope, value: string): void {
    const query = value.trim()
    const current = scope === this.CASE ? this.caseQuery : this.namespaceQuery
    if (query === current()) return
    current.set(query)
    this.filterChanged.emit({ scope, query })
  }

  protected openFilteredFolder(scope: ExchangeScope, path: string): void {
    this.clearFilter(scope)
    this.onFolderOpen(scope, path)
    queueMicrotask(() => this.focusScope(scope))
  }

  /** Restore focus to the filter, or the section heading if it is not currently rendered. */
  private focusScope(scope: ExchangeScope): void {
    const section = this.host.nativeElement.querySelector<HTMLElement>(
      scope === ExchangeFileEntryScopeEnum.CASE
        ? '[data-track="ExchangeDrawer-caseSection"]'
        : scope === PROJECT_SCOPE
          ? '[data-track="ExchangeDrawer-projectSection"]'
          : '[data-track="ExchangeDrawer-namespaceSection"]'
    )
    const target =
      section?.querySelector<HTMLElement>('input[type="search"]') ?? section?.querySelector<HTMLElement>('h3')
    target?.focus()
  }

  /** Scope enums exposed to the template. */
  protected readonly CASE = ExchangeFileEntryScopeEnum.CASE
  protected readonly NAMESPACE = ExchangeFileEntryScopeEnum.NAMESPACE
  protected readonly PROJECT = PROJECT_SCOPE

  private readonly environmentPanel = viewChild(ExchangeEnvironmentComponent)
  private readonly environment = signal<{ scope: EnvironmentScope; view: ExchangeEnvironment | null } | null>(null)
  protected onEnvironmentChanged(snapshot: { scope: EnvironmentScope; view: ExchangeEnvironment | null }): void {
    this.environment.set(snapshot)
  }
  private readonly changes = computed(() => {
    const snapshot = this.environment()
    if (snapshot?.scope.id !== this.caseId() || this.caseStatus() !== 'ready') return []
    const view = snapshot?.view
    return view?.equipped && view.status === 'READY' && !view.error ? (view.changes?.files ?? []) : []
  })
  protected readonly gitTree = computed(() => indexGitChanges(this.changes()))
  protected readonly caseRows = computed(() => {
    // The paths of an archive are not repository paths: no Git status, and nothing deleted to merge in.
    if (this.caseInArchive())
      return this.caseFiles().map((file) => ({ ...ExchangeItemComponent.toRow(file), missing: false }))
    const rows = this.caseFiles().map((file) => ({
      ...ExchangeItemComponent.toRow(file),
      gitStatus: this.gitTree().files.get(file.path)?.status,
      missing: false,
    }))
    const directory = this.caseBreadcrumb().at(-1)?.path ?? ''
    const deleted = deletedFilesInDirectory(
      this.changes(),
      directory,
      this.caseFiles().map((f) => f.path),
      this.caseFolders().map((f) => f.path)
    ).map((file) => ({
      path: file.path,
      filename: file.name,
      meta: 'Deleted · view diff',
      icon: 'description',
      gitStatus: file.status,
      missing: true,
    }))
    // By name, the deleted files are placed among the others. By date they have none: the server's order
    // is kept for the listed files and the deleted ones follow.
    if (!deleted.length) return rows
    return this.caseSort() === 'MODIFIED'
      ? [...rows, ...deleted]
      : [...rows, ...deleted].sort((a, b) => a.filename.localeCompare(b.filename))
  })
  protected openFileDiff(ref: ExchangeFileRef): void {
    if (ref.scope === this.CASE && ref.path.startsWith('repo/')) {
      this.environmentPanel()?.openDiff(ref.path.slice('repo/'.length))
    }
  }

  protected onFolderOpen(scope: ExchangeScope, path: string, archive?: string): void {
    this.folderOpened.emit(archive ? { scope, path, archive } : { scope, path })
  }

  /** Icon of the sort button: the current order. */
  protected sortIcon(sort: ExchangeSortOrder): string {
    return sort === 'MODIFIED' ? 'schedule' : 'sort_by_alpha'
  }

  /** Accessible name of the sort button: the current order, then the action. */
  protected sortTitle(sort: ExchangeSortOrder): string {
    return sort === 'MODIFIED' ? 'Sorted by last modified. Sort by name' : 'Sorted by name. Sort by last modified'
  }

  protected toggleSort(scope: ExchangeScope, current: ExchangeSortOrder): void {
    this.sortChanged.emit({ scope, sort: current === 'MODIFIED' ? 'NAME' : 'MODIFIED' })
  }
  protected readonly namespaceRows = computed(() => this.namespaceFiles().map(ExchangeItemComponent.toRow))
  protected readonly projectRows = computed(() => this.projectFiles().map(ExchangeItemComponent.toRow))
  protected readonly referencedCount = computed(() => this.referenced().length)
  protected readonly referencedCasePaths = computed(() => this.referencedPathsOf(this.CASE))
  protected readonly referencedNamespacePaths = computed(() => this.referencedPathsOf(this.NAMESPACE))
  protected readonly referencedProjectPaths = computed(() => this.referencedPathsOf(this.PROJECT))

  protected toggleReference(ref: ExchangeFileRef): void {
    const referenced = !this.referencedPathsOf(ref.scope).has(ref.path)
    this.referenceToggled.emit({ ref, referenced })
  }

  protected clearReferences(): void {
    for (const ref of this.referenced()) this.referenceToggled.emit({ ref, referenced: false })
  }

  private referencedPathsOf(scope: ExchangeScope): ReadonlySet<string> {
    return new Set(
      this.referenced()
        .filter((ref) => ref.scope === scope)
        .map((ref) => ref.path)
    )
  }

  /** Scope and path of the row that opened the viewer, for focus restoration. */
  private lastSelectedFile: ExchangeFileRef | null = null

  protected onFileSelected(ref: ExchangeFileRef): void {
    const archive = this.archiveOf(ref.scope)
    // A zip file of the listing opens as a read-only folder instead of a preview. A zip inside an archive is a plain
    // file: the viewer shows it as one (no preview, a download). The project files are not browsed inside archives.
    if (!ref.archive && !archive && ref.scope !== this.PROJECT && isZipPath(ref.path)) {
      this.folderOpened.emit({ scope: ref.scope, path: '', archive: ref.path })
      return
    }
    // The rows of an archive know the entry path only: the archive it belongs to is the one being browsed.
    const full = archive && !ref.archive ? { ...ref, archive } : ref
    // Opening the viewer destroys the row; identify its replacement by both scope and path.
    this.lastSelectedFile = full
    this.fileSelected.emit(full)
  }

  protected onViewerClose(): void {
    this.viewerClosed.emit()
    const ref = this.lastSelectedFile
    if (!ref) return
    // Restore focus only to the same scope and path once the list is re-rendered.
    afterNextRender(
      () => {
        if (this.activeFile() || this.lastSelectedFile !== ref) return
        const rows = this.host.nativeElement.querySelectorAll<HTMLElement>('[data-exchange-path][data-exchange-scope]')
        for (const el of Array.from(rows)) {
          if (
            el.getAttribute('data-exchange-path') === ref.path &&
            el.getAttribute('data-exchange-scope') === ref.scope
          ) {
            el.focus()
            return
          }
        }
        this.focusScope(ref.scope)
      },
      { injector: this.injector }
    )
  }

  /** Scope of the section whose upload button was last clicked (one hidden input is shared). */
  private pendingUploadScope: ExchangeScope = ExchangeFileEntryScopeEnum.CASE

  protected triggerUpload(scope: ExchangeScope): void {
    this.pendingUploadScope = scope
    this.fileInput()?.nativeElement.click()
  }

  protected onFileInputChange(event: Event): void {
    const input = event.target as HTMLInputElement
    const files = input.files ? Array.from(input.files) : []
    if (files.length > 0) {
      this.uploadRequested.emit({ scope: this.pendingUploadScope, files })
    }
    // Reset so re-selecting the same file fires (change) again.
    input.value = ''
  }
}
