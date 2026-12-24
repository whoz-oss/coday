import {
  ChangeDetectionStrategy,
  Component,
  computed,
  DestroyRef,
  effect,
  inject,
  input,
  output,
  signal,
  untracked,
} from '@angular/core'
import { takeUntilDestroyed } from '@angular/core/rxjs-interop'
import { ActivatedRoute } from '@angular/router'
import { ExchangeFileEntry, ExchangeFileEntryScopeEnum, PROJECT_SCOPE } from '@whoz-oss/agentos-api-client'
import { ConfirmDialogComponent, NoticeComponent } from '@whoz-oss/design-system'
import {
  FilePlace,
  FileToMove,
  MoveFileDialogComponent,
  filePlaces,
} from '../move-file-dialog/move-file-dialog.component'
import {
  canViewFile,
  ensureTypedBlob,
  isBlobPreviewFile,
  isEditableFormat,
  isFormatViewable,
} from '../../services/exchange-content.utils'
import { ExchangeSelectionRequestService } from '../../services/exchange-selection-request.service'
import { ProjectStateService } from '../../services/project-state.service'
import {
  ExchangeFileRef,
  ExchangeOpenRequest,
  ExchangeSaveStatus,
  ExchangeScope,
  ExchangeSelectionAction,
  ExchangeStateService,
} from '../../services/exchange-state.service'
import {
  ExchangeDrawerComponent,
  ExchangeManifestStatus,
  ExchangeReferenceToggle,
} from '../exchange-drawer/exchange-drawer.component'

/**
 * Poll only while a visible filter is in use; slow scans may extend this interval. Each poll walks the
 * whole scope on the server, and the agent's own changes already refresh the manifest through events, so
 * polling only has to catch changes made elsewhere.
 */
export const FILTER_REFRESH_INTERVAL_MS = 30000

/**
 * ExchangeShellComponent — smart container for the file-exchange drawer panel.
 *
 * Owns the ExchangeStateService lifecycle. The context comes from one of two sources: the `?ns`/`?case` query params
 * (initializeForCase / clear, the case drawer hosts), or the `namespaceId` input (namespace-only, the query params
 * are then ignored: the namespace settings Files page). The `mode` input picks the layout, relayed to the drawer.
 * Loads file content on selection, saves edits of a text file the user may write, relays "ask an agent about
 * this selection" upward, and routes upload (always CASE) / download / delete
 * (behind ds-confirm-dialog) / retry. Rendered inside the right ds-drawer hosted by
 * case-chat; closing is delegated upward via `closeRequested`.
 *
 * I/O in signals (decision #8).
 */
@Component({
  selector: 'agentos-exchange-shell',
  standalone: true,
  imports: [ExchangeDrawerComponent, ConfirmDialogComponent, MoveFileDialogComponent, NoticeComponent],
  templateUrl: './exchange-shell.component.html',
  styleUrl: './exchange-shell.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
  host: { '[class.exchange-shell--page]': "mode() === 'page'" },
})
export class ExchangeShellComponent {
  private readonly route = inject(ActivatedRoute)
  private readonly destroyRef = inject(DestroyRef)
  protected readonly state = inject(ExchangeStateService)
  private readonly projects = inject(ProjectStateService)
  protected readonly selectionRequests = inject(ExchangeSelectionRequestService)
  /** The agent request about the open file: the viewer shows its highlight, waiting line and proposal. */
  protected readonly request = computed(() => this.selectionRequests.forFile(this.selectedFile()))

  readonly active = input(false)
  /**
   * Namespace whose files to manage, independently of any case. When set, the shell ignores the `?ns`/`?case` query
   * params and stays namespace-only (namespace settings Files page). Unset (both case hosts): unchanged behaviour.
   */
  readonly namespaceId = input<string | null>(null)
  /** Layout, relayed to the drawer: 'drawer' (default) or the full-page split view. */
  readonly mode = input<'drawer' | 'page'>('drawer')
  /** Lets the user check files to put them in the message being written (relayed to the drawer). */
  readonly selectable = input(false)
  /** Files the message references: the drawer checks exactly these. */
  readonly referenced = input<ExchangeFileRef[]>([])
  /** The file to show, asked by the host (the chat's Open buttons). Handled once per `seq`. */
  readonly openRequest = input<ExchangeOpenRequest | null>(null)
  readonly closeRequested = output<void>()
  readonly referenceToggled = output<ExchangeReferenceToggle>()
  /** The user asked an agent to act on a selection of the previewed document. */
  readonly selectionActionRequested = output<ExchangeSelectionAction>()

  // ── Current selection / viewer content ────────────────────────────────────────
  protected readonly selectedFile = signal<ExchangeFileRef | null>(null)
  protected readonly selectedContent = signal<string | null>(null)
  /**
   * Object URL of the previewed image or PDF, and the typed blob behind it. Owned here so the URL can be revoked
   * when the selection changes.
   */
  protected readonly selectedBlobUrl = signal<string | null>(null)
  protected readonly selectedBlob = signal<Blob | null>(null)
  /** Etag of the loaded content: the save is refused by the server if the file changed since. */
  protected readonly selectedEtag = signal<string | null>(null)
  protected readonly contentStatus = signal<'loading' | 'ready' | 'error'>('loading')
  protected readonly canViewSelected = signal<boolean>(true)
  protected readonly actionError = signal<string | null>(null)
  protected readonly caseManifest = signal<ExchangeFileEntry[] | null>(null)
  protected readonly namespaceManifest = signal<ExchangeFileEntry[] | null>(null)
  protected readonly caseManifestStatus = signal<ExchangeManifestStatus>('idle')
  protected readonly namespaceManifestStatus = signal<ExchangeManifestStatus>('idle')
  private readonly caseQuery = signal('')
  private readonly namespaceQuery = signal('')
  private readonly caseRetry = signal(0)
  private readonly namespaceRetry = signal(0)
  private readonly contextGeneration = signal(0)

  // ── Editing ───────────────────────────────────────────────────────────────────
  protected readonly saveStatus = signal<ExchangeSaveStatus>('idle')
  protected readonly saveError = signal<string | null>(null)
  /** The viewer holds unsaved edits: the content must not be replaced under them. */
  private readonly viewerDirty = signal(false)

  /**
   * The selected file is a text file of a scope the user may write (fail-closed on anything not ready). An entry of a
   * zip archive is never editable: the archive is read-only.
   */
  protected readonly canEditSelected = computed(() => {
    const ref = this.selectedFile()
    if (!ref || ref.archive || !this.canViewSelected() || this.contentStatus() !== 'ready') return false
    const scopeReady = this.state.statusOf(ref.scope) === 'ready'
    const canWrite = this.state.canWriteIn(ref.scope)
    return scopeReady && canWrite && isEditableFormat(ref.path.split('/').pop() ?? ref.path)
  })

  /**
   * Every content request and every deselection bumps it: only the answer to the latest one is
   * applied, so a slow reply can neither resurrect a closed file nor overwrite a newer content.
   */
  private selectionGeneration = 0
  /** Size and modification time of the file in the listing when its content was last requested. */
  private loadedStamp: string | null = null
  /** `seq` of the last open request handled: a request is acted on once, whatever re-renders follow. */
  private handledOpenSeq: number | null = null
  // ── Delete confirmation ─────────────────────────────────────────────────────
  protected readonly pendingDelete = signal<ExchangeFileRef | null>(null)
  /** A folder to delete once the user confirmed, with what it holds (counted by the server). */
  protected readonly pendingFolderDelete = signal<{ ref: ExchangeFileRef; items: number } | null>(null)
  protected readonly confirmOpen = computed(() => this.pendingDelete() !== null || this.pendingFolderDelete() !== null)
  protected readonly confirmTitle = computed(() => (this.pendingFolderDelete() ? 'Delete folder' : 'Delete file'))
  protected readonly deleteMessage = computed(() => {
    const folder = this.pendingFolderDelete()
    if (folder) {
      const name = folder.ref.path.split('/').pop() ?? folder.ref.path
      if (folder.items === 0) return `Delete empty folder "${name}"?`
      const count = folder.items === 1 ? '1 item' : `${folder.items} items`
      return `Delete folder "${name}" and the ${count} it contains? This action cannot be undone.`
    }
    const ref = this.pendingDelete()
    if (!ref) return ''
    const filename = ref.path.split('/').pop() ?? ref.path
    return `Delete "${filename}"? This action cannot be undone.`
  })

  /** The server's reason for the last refused create / rename, shown in the open name form of the drawer. */
  protected readonly nameFormError = signal<string | null>(null)
  /** Bumped when a create / rename went through, so the form closes. */
  protected readonly nameFormClosedSeq = signal(0)

  /** The case currently initialised, so an unrelated query-param change does not re-init. */
  private activeCaseId: string | null = null
  private activeNamespaceId: string | null = null

  protected readonly environmentCaseId = signal<string | null>(null)
  /** Namespace of the case (`?ns`): the viewer's composer suggests the agents of that namespace on `@`. */
  protected readonly activeNamespace = signal<string | null>(null)

  constructor() {
    // An object URL keeps its blob in memory until revoked.
    this.destroyRef.onDestroy(() => this.revokeBlobUrl())
    // The case view is rendered directly by the case-shell (not through a router-outlet with
    // `:namespaceId/cases/:caseId` path params), so the active case/namespace come through query
    // params (`?ns=..&case=..`), mirroring case-chat. Subscribing (not reading the snapshot once)
    // re-initialises the drawer when the user switches case on the reused component instance.
    // In the constructor injection context, takeUntilDestroyed() needs no explicit DestroyRef.
    this.route.queryParams.pipe(takeUntilDestroyed()).subscribe((params) => {
      // Input-driven (namespace-only): the query params are none of our business.
      if (untracked(this.namespaceId)) return
      const namespaceId = params['ns'] as string | undefined
      const caseId = params['case'] as string | undefined
      this.environmentCaseId.set(caseId ?? null)
      this.activeNamespace.set(namespaceId ?? null)
      if (namespaceId && caseId) {
        // Guard on the case actually changing (like case-chat): a re-emission for some other query
        // param must not wipe the open file and double-refetch both manifests.
        if (caseId === this.activeCaseId && namespaceId === this.activeNamespaceId) return
        this.contextGeneration.update((value) => value + 1)
        if (namespaceId !== this.activeNamespaceId) {
          this.namespaceManifest.set(null)
          this.namespaceManifestStatus.set(this.namespaceQuery() ? 'loading' : 'idle')
        }
        this.activeCaseId = caseId
        this.activeNamespaceId = namespaceId
        this.resetSelection()
        this.caseManifest.set(null)
        this.caseManifestStatus.set(this.caseQuery() ? 'loading' : 'idle')
        this.state.initializeForCase(namespaceId, caseId)
      } else if (this.activeCaseId !== null || this.activeNamespaceId !== (namespaceId ?? null)) {
        this.contextGeneration.update((value) => value + 1)
        if (this.activeCaseId !== null) this.state.clear()
        this.activeCaseId = null
        this.activeNamespaceId = namespaceId ?? null
        this.resetSelection()
        this.caseManifest.set(null)
        this.namespaceManifest.set(null)
      }
    })
    // Namespace-only, input-driven: initialise (and re-initialise on a namespace switch) without any case.
    effect(() => {
      const id = this.namespaceId()
      untracked(() => {
        if (!id || (id === this.activeNamespaceId && this.activeCaseId === null)) return
        this.contextGeneration.update((value) => value + 1)
        this.namespaceManifest.set(null)
        this.namespaceManifestStatus.set(this.namespaceQuery() ? 'loading' : 'idle')
        this.caseManifest.set(null)
        this.activeCaseId = null
        this.activeNamespaceId = id
        this.environmentCaseId.set(null)
        this.activeNamespace.set(id)
        this.resetSelection()
        this.state.initializeForNamespace(id)
      })
    })
    // A namespace-only drawer borrows the state from its home composer.
    effect((onCleanup) =>
      onCleanup(() => {
        if (this.activeCaseId !== null) this.state.clear()
      })
    )
    // Revoke only the selected scope; the other scope and its filter remain untouched.
    effect(() => {
      const ref = this.selectedFile()
      if (ref && this.scopeForbidden(ref.scope)) this.clearSelection()
      // A confirmation about a scope that became forbidden must not delete anything.
      const folder = this.pendingFolderDelete()
      if (folder && this.scopeForbidden(folder.ref.scope)) untracked(() => this.pendingFolderDelete.set(null))
    })
    // A file the chat asks to show. Read once per request: the selection it leads to must not re-run this effect.
    effect(() => {
      const request = this.openRequest()
      untracked(() => {
        if (!request || request.seq === this.handledOpenSeq) return
        this.handledOpenSeq = request.seq
        this.openRequestedFile(request.ref)
      })
    })
    for (const scope of [ExchangeFileEntryScopeEnum.CASE, ExchangeFileEntryScopeEnum.NAMESPACE]) {
      const isCase = scope === ExchangeFileEntryScopeEnum.CASE
      const query = isCase ? this.caseQuery : this.namespaceQuery
      const retry = isCase ? this.caseRetry : this.namespaceRetry
      const version = isCase ? this.state.caseManifestVersion : this.state.namespaceManifestVersion
      const files = isCase ? this.caseManifest : this.namespaceManifest
      const status = isCase ? this.caseManifestStatus : this.namespaceManifestStatus
      const accessUnavailable = isCase ? this.state.caseBrowseUnavailable : this.state.namespaceBrowseUnavailable
      const visible = isCase ? this.state.caseSectionVisible : this.state.namespaceSectionVisible
      const pollingEnabled = computed(() => {
        this.contextGeneration()
        return (
          this.active() &&
          !!query() &&
          (visible() || accessUnavailable()) &&
          !!(isCase ? this.activeCaseId : this.activeNamespaceId)
        )
      })
      let inFlight = false
      let backgroundRefresh = false
      effect((onCleanup) => {
        const active = query()
        const generation = version()
        this.contextGeneration()
        retry()
        if (!active || !(isCase ? this.activeCaseId : this.activeNamespaceId)) {
          inFlight = false
          backgroundRefresh = false
          files.set(null)
          status.set('idle')
          return
        }
        // A closed drawer keeps its last result and fetches again when it reopens, not on every change.
        if (!this.active()) {
          inFlight = false
          backgroundRefresh = false
          return
        }
        const background = backgroundRefresh
        backgroundRefresh = false
        // Keep showing the previous result while a refresh is in flight, rather than flashing a spinner.
        // A poll after a failure likewise keeps the error and its Retry button in place.
        if (untracked(files) === null && !(background && untracked(status) === 'error')) status.set('loading')
        inFlight = true
        const subscription = untracked(() => this.state.fileManifest(scope)).subscribe({
          next: (result) => {
            if (version() !== generation || query() !== active) return
            if (untracked(accessUnavailable)) this.state.revalidateBrowse(scope)
            files.set(result)
            status.set('ready')
          },
          error: (error: { status?: number }) => {
            if (version() !== generation || query() !== active) return
            inFlight = false
            files.set(null)
            status.set('error')
            // GET 404 deliberately hides denied access and can also mean a missing entity.
            // Both 403 and 404 make the selected content unsafe to retain; network errors do not.
            if (error?.status === 403 || error?.status === 404) {
              this.state.denyManifestAccess(scope)
              if (untracked(this.selectedFile)?.scope === scope) this.clearSelection()
              if (untracked(this.pendingDelete)?.scope === scope) this.pendingDelete.set(null)
              if (untracked(this.pendingFolderDelete)?.ref.scope === scope) this.pendingFolderDelete.set(null)
            }
          },
          complete: () => {
            inFlight = false
          },
        })
        onCleanup(() => subscription.unsubscribe())
      })
      effect((onCleanup) => {
        const context = this.contextGeneration()
        if (!pollingEnabled()) return
        const timer = setInterval(() => {
          // Recheck synchronously: context/filter changes can precede effect cleanup.
          if (this.contextGeneration() !== context || !pollingEnabled() || inFlight) return
          inFlight = true
          backgroundRefresh = true
          this.state.invalidateSearchManifest(scope)
        }, FILTER_REFRESH_INTERVAL_MS)
        onCleanup(() => clearInterval(timer))
      })
    }
    // The agent edits files during a turn: when the listing reports a new version of the previewed
    // text file, show it. Never under unsaved edits, a save in flight, or while a selection request about the file
    // is pending (the highlighted passage and the proposal must not move under the user); the change is picked up as
    // soon as they end (the stamp still differs then).
    effect(() => {
      const ref = this.selectedFile()
      const stamp = ref ? this.stampOf(ref) : null
      const blocked =
        this.viewerDirty() || this.saveStatus() === 'saving' || this.selectionRequests.hasPending(ref ?? null)
      untracked(() => {
        if (!ref || stamp === null || blocked || stamp === this.loadedStamp) return
        // Only the text endpoint is reloaded here; images and PDFs keep their object URL.
        if (!this.canViewSelected() || isBlobPreviewFile(ref.path) || this.scopeForbidden(ref.scope)) return
        this.loadedStamp = stamp
        this.fetchContent(ref, true)
      })
    })
  }

  protected onFilterChanged(event: { scope: ExchangeScope; query: string }): void {
    // The project section has no recursive filter: only the case and the namespace ones emit.
    if (event.scope === PROJECT_SCOPE) return
    const query = event.scope === ExchangeFileEntryScopeEnum.CASE ? this.caseQuery : this.namespaceQuery
    query.set(event.query)
  }

  protected onFilterRetry(scope: ExchangeScope): void {
    if (scope === PROJECT_SCOPE) return
    const retry = scope === ExchangeFileEntryScopeEnum.CASE ? this.caseRetry : this.namespaceRetry
    retry.update((n) => n + 1)
  }

  // ── View ──────────────────────────────────────────────────────────────────────
  /** Navigate the drawer into a folder, or back to a breadcrumb level. Inside a zip archive, [archive] is its path. */
  protected onFolderOpened(event: { scope: ExchangeScope; path: string; archive?: string }): void {
    if (event.scope === ExchangeFileEntryScopeEnum.CASE) {
      this.state.browseCase(event.path, event.archive ?? null)
    } else if (event.scope === PROJECT_SCOPE) {
      // The project files are never browsed inside an archive: a zip there opens as a file.
      this.state.browseProject(event.path)
    } else {
      this.state.browseNamespace(event.path, event.archive ?? null)
    }
  }

  protected onFileSelected(ref: ExchangeFileRef): void {
    this.selectFile(ref, false)
  }

  /**
   * Show a file the host asked for. Refused quietly on a forbidden scope, a no-op on the file already open, and refused
   * with a message while another file holds unsaved edits: nothing the user typed is ever dropped.
   */
  private openRequestedFile(ref: ExchangeFileRef): void {
    if (this.scopeForbidden(ref.scope) || this.isStillSelected(ref)) return
    if (this.viewerDirty()) {
      this.actionError.set('Save or discard your changes before opening another file.')
      return
    }
    this.actionError.set(null)
    this.selectFile(ref, true)
  }

  /**
   * Select [ref] and load it. With [trustName] (a file an agent just wrote, usually deeper than the directory being
   * browsed) an unlisted file is judged viewable by its name in both scopes; a list click keeps the stricter rule.
   */
  private selectFile(ref: ExchangeFileRef, trustName: boolean): void {
    if (this.scopeForbidden(ref.scope)) return
    const generation = ++this.selectionGeneration
    this.selectedFile.set(ref)
    this.selectedContent.set(null)
    this.revokeBlobUrl()
    this.selectedEtag.set(null)
    this.resetEditing()
    const file = this.findFile(ref)
    // A file reached through the filter lives deeper than the directory being browsed: judge it by its
    // manifest entry, or by its name alone when even that is unknown.
    const viewable = file ? canViewFile(file) : this.canViewUnlisted(ref, trustName)
    this.canViewSelected.set(viewable)
    if (!viewable) {
      this.selectionGeneration++
      this.contentStatus.set('ready')
      return
    }
    this.contentStatus.set('loading')
    if (isBlobPreviewFile(ref.path)) {
      this.loadBlob(ref, generation)
      return
    }
    this.loadedStamp = this.stampOf(ref)
    this.fetchContent(ref, false)
  }

  /**
   * Load the text content of [ref]. A [background] load (the file changed in the listing, or a reload after
   * a conflict) keeps what is shown until the answer comes, and drops it when it is the version already shown.
   */
  private fetchContent(ref: ExchangeFileRef, background: boolean): void {
    const generation = ++this.selectionGeneration
    // The archive is passed only for an entry of a zip: a real file keeps the two-argument call.
    const content$ = ref.archive
      ? this.state.getContent(ref.scope, ref.path, ref.archive)
      : this.state.getContent(ref.scope, ref.path)
    content$.pipe(takeUntilDestroyed(this.destroyRef)).subscribe({
      next: (content) => {
        if (generation !== this.selectionGeneration || !this.isStillSelected(ref) || this.scopeForbidden(ref.scope))
          return
        if (background && content.etag != null && content.etag === this.selectedEtag()) return
        this.selectedContent.set(content.content)
        this.selectedEtag.set(content.etag ?? null)
        this.contentStatus.set('ready')
      },
      error: () => {
        if (generation !== this.selectionGeneration || !this.isStillSelected(ref) || this.scopeForbidden(ref.scope))
          return
        // A failed background reload keeps what is shown.
        if (!background) this.contentStatus.set('error')
      },
    })
  }

  /** Version of a file in the listing being browsed, null when it is not listed. */
  private stampOf(ref: ExchangeFileRef): string | null {
    const file = this.findFile(ref)
    return file ? `${file.size ?? ''}:${file.lastModified ?? ''}` : null
  }

  // ── Edit ──────────────────────────────────────────────────────────────────────
  protected async onSaveRequested(event: { ref: ExchangeFileRef; content: string }): Promise<void> {
    const { ref, content } = event
    if (this.saveStatus() === 'saving' || !this.isStillSelected(ref)) return
    this.saveStatus.set('saving')
    this.saveError.set(null)
    const result = await this.state.saveContent(ref.scope, ref.path, content, this.selectedEtag() ?? undefined)
    if (!this.isStillSelected(ref)) return
    if (result.success) {
      // The viewer leaves its edit mode once the content it is given is the text it saved.
      this.selectedContent.set(content)
      this.selectedEtag.set(result.etag ?? null)
      this.saveStatus.set('idle')
    } else {
      this.saveStatus.set(result.conflict ? 'conflict' : 'error')
      this.saveError.set(result.error ?? 'Save failed')
    }
  }

  /** After a conflict: drop the stale edits and load the file as the server now has it. */
  protected onReloadRequested(): void {
    const ref = this.selectedFile()
    this.resetEditing()
    if (!ref) return
    this.loadedStamp = this.stampOf(ref)
    this.fetchContent(ref, false)
  }

  protected onDirtyChanged(dirty: boolean): void {
    this.viewerDirty.set(dirty)
  }

  private resetEditing(): void {
    this.saveStatus.set('idle')
    this.saveError.set(null)
    this.viewerDirty.set(false)
  }

  // ── Upload (case or namespace, per the drawer section's scope) ────────────────
  protected async onUpload(payload: { scope: ExchangeScope; files: File[]; directory?: string }): Promise<void> {
    if (this.scopeForbidden(payload.scope)) return
    this.actionError.set(null)
    // The folder is read once: a batch goes where the user was when choosing the files, even if they browse on
    // while it uploads. Files dropped on a folder go to that folder.
    const directory = payload.directory ?? this.state.currentDirectory(payload.scope)
    // Upload every selected file even if one fails, then report all failures together — a leading
    // failure (e.g. a duplicate) must not silently skip the rest of the batch.
    const failures: { name: string; error: string }[] = []
    for (const file of payload.files) {
      const result = await this.state.uploadFile(payload.scope, file, directory)
      if (!result.success) failures.push({ name: file.name, error: result.error ?? 'Upload failed' })
    }
    if (failures.length === 1) {
      this.actionError.set(failures[0]?.error ?? 'Upload failed')
    } else if (failures.length > 1) {
      this.actionError.set(
        `${failures.length} of ${payload.files.length} files failed to upload: ${failures.map((f) => f.name).join(', ')}`
      )
    }
  }

  // ── Download ──────────────────────────────────────────────────────────────────
  protected async onDownload(ref: ExchangeFileRef): Promise<void> {
    if (this.scopeForbidden(ref.scope)) return
    this.actionError.set(null)
    const result = await (ref.archive
      ? this.state.downloadFile(ref.scope, ref.path, ref.archive)
      : this.state.downloadFile(ref.scope, ref.path))
    if (!result.success) this.actionError.set(result.error ?? 'Download failed')
  }

  /** Extract a zip archive into the folder next to it. The listing then shows that folder. */
  protected async onExtract(ref: ExchangeFileRef): Promise<void> {
    if (this.scopeForbidden(ref.scope)) return
    this.actionError.set(null)
    const result = await this.state.extract(ref.scope, ref.path)
    if (!result.success) this.actionError.set(result.error ?? 'The archive could not be extracted.')
    // The archive may have been the one the viewer is showing an entry of: it is left behind either way.
    else if (this.selectedFile()?.archive === ref.path) this.clearSelection()
  }

  protected async onDownloadAll(scope: ExchangeScope): Promise<void> {
    if (this.scopeForbidden(scope)) return
    this.actionError.set(null)
    const result = await this.state.downloadAll(scope)
    if (result.failedCount > 0) {
      this.actionError.set(
        result.error ??
          (result.failedCount === 1 ? 'A file failed to download.' : `${result.failedCount} files failed to download.`)
      )
    }
  }

  // ── Delete (confirmed, case or namespace) ──────────────────────────────────────
  protected onDeleteRequest(ref: ExchangeFileRef): void {
    if (this.scopeForbidden(ref.scope)) return
    this.pendingDelete.set(ref)
  }

  protected async onConfirmDelete(): Promise<void> {
    const folder = this.pendingFolderDelete()
    if (folder) {
      this.pendingFolderDelete.set(null)
      if (this.scopeForbidden(folder.ref.scope)) return
      const result = await this.state.deleteFolder(folder.ref.scope, folder.ref.path)
      if (result.success) {
        if (this.isSelectedWithin(folder.ref)) this.clearSelection()
      } else {
        this.actionError.set(result.error ?? 'Delete failed')
      }
      return
    }
    const ref = this.pendingDelete()
    this.pendingDelete.set(null)
    if (ref && !this.scopeForbidden(ref.scope)) {
      const result = await this.state.deleteFile(ref.scope, ref.path)
      if (result.success) {
        // Close the viewer if the file being previewed is the one just deleted, or an entry of the zip just deleted.
        if (this.isSelectedWithin(ref)) this.clearSelection()
      } else {
        this.actionError.set(result.error ?? 'Delete failed')
      }
    }
  }

  protected onCancelDelete(): void {
    this.pendingDelete.set(null)
    this.pendingFolderDelete.set(null)
  }

  // ── File manager: new folder, rename, delete a folder ──────────────────────────────────────────
  protected async onFolderCreate(event: { scope: ExchangeScope; name: string }): Promise<void> {
    if (this.scopeForbidden(event.scope)) return
    this.actionError.set(null)
    this.nameFormError.set(null)
    const result = await this.state.createFolder(event.scope, event.name)
    if (result.success) this.nameFormClosedSeq.update((n) => n + 1)
    else this.nameFormError.set(result.error ?? 'The folder could not be created.')
  }

  protected async onRename(event: { ref: ExchangeFileRef; newName: string }): Promise<void> {
    const { ref, newName } = event
    if (this.scopeForbidden(ref.scope)) return
    this.actionError.set(null)
    this.nameFormError.set(null)
    const result = await this.state.rename(ref.scope, ref.path, newName)
    if (!result.success) {
      this.nameFormError.set(result.error ?? 'The item could not be renamed.')
      return
    }
    this.nameFormClosedSeq.update((n) => n + 1)
    // The file shown in the viewer, or one inside the renamed folder, has a new path: the viewer closes.
    if (this.isSelectedWithin(ref)) this.clearSelection()
  }

  /** Move an item into a folder of its scope, dropped on it or typed in the "Move to…" form. */
  protected async onMove(event: { ref: ExchangeFileRef; toDirectory: string; source: 'drag' | 'form' }): Promise<void> {
    const { ref, toDirectory, source } = event
    if (this.scopeForbidden(ref.scope)) return
    this.actionError.set(null)
    this.nameFormError.set(null)
    const result = await this.state.move(ref.scope, ref.path, toDirectory)
    if (!result.success) {
      const message = result.error ?? 'The item could not be moved.'
      // The form shows its own answer; a drop has no form, so the alert of the drawer says it.
      if (source === 'form') this.nameFormError.set(message)
      else this.actionError.set(message)
      return
    }
    if (source === 'form') this.nameFormClosedSeq.update((n) => n + 1)
    // The file shown in the viewer, or one inside the moved folder, has a new path: the viewer closes.
    if (this.isSelectedWithin(ref)) this.clearSelection()
  }

  /** A drag of an item ended on a target that refused it. */
  protected onDragRefused(reason: string): void {
    this.actionError.set(reason)
  }

  /** Count what the folder holds, then ask the user to confirm: the dialog says how many items will go. */
  protected async onFolderDeleteRequest(ref: ExchangeFileRef): Promise<void> {
    if (this.scopeForbidden(ref.scope)) return
    this.actionError.set(null)
    const summary = await this.state.folderSummary(ref.scope, ref.path)
    if (!summary.success) {
      this.actionError.set(summary.error ?? 'The folder could not be inspected.')
      return
    }
    if (this.scopeForbidden(ref.scope)) return
    this.pendingFolderDelete.set({ ref, items: (summary.files ?? 0) + (summary.directories ?? 0) })
  }

  /**
   * Whether the open file is [ref] itself or lies under it (when [ref] is a folder). An entry of the zip archive [ref]
   * is under it too: deleting, renaming or moving the archive closes the viewer.
   */
  private isSelectedWithin(ref: ExchangeFileRef): boolean {
    const current = this.selectedFile()
    if (current === null || current.scope !== ref.scope) return false
    if (current.archive) return current.archive === ref.path || current.archive.startsWith(`${ref.path}/`)
    return current.path === ref.path || current.path.startsWith(`${ref.path}/`)
  }

  // ── Misc ──────────────────────────────────────────────────────────────────────
  protected onRetry(): void {
    this.state.refreshManifest()
    if (this.state.caseBrowseUnavailable()) this.state.revalidateBrowse(ExchangeFileEntryScopeEnum.CASE)
    if (this.state.namespaceBrowseUnavailable()) this.state.revalidateBrowse(ExchangeFileEntryScopeEnum.NAMESPACE)
    if (this.state.projectBrowseUnavailable()) this.state.revalidateBrowse(PROJECT_SCOPE)
  }

  protected onClose(): void {
    this.closeRequested.emit()
  }

  /** Without a case in the route, only the namespace is browsed: the case section has nothing to show. */
  protected readonly caseSectionVisible = computed(() => this.state.caseSectionVisible() && !!this.environmentCaseId())

  /** Viewer back button: clear the active file so the drawer returns to the list. */
  protected onViewerClosed(): void {
    this.clearSelection()
  }

  /**
   * Images and PDFs cannot go through the text endpoint: fetch the raw bytes via the download endpoint and
   * preview them from an object URL.
   */
  private loadBlob(ref: ExchangeFileRef, generation: number): void {
    const blob$ = ref.archive
      ? this.state.getBlob(ref.scope, ref.path, ref.archive)
      : this.state.getBlob(ref.scope, ref.path)
    blob$.pipe(takeUntilDestroyed(this.destroyRef)).subscribe({
      next: (blob) => {
        if (generation !== this.selectionGeneration || !this.isStillSelected(ref) || this.scopeForbidden(ref.scope))
          return
        const typed = ensureTypedBlob(blob instanceof Blob ? blob : new Blob([blob]), ref.path)
        this.revokeBlobUrl()
        this.selectedBlob.set(typed)
        this.selectedBlobUrl.set(URL.createObjectURL(typed))
        this.contentStatus.set('ready')
      },
      error: () => {
        if (generation !== this.selectionGeneration || !this.isStillSelected(ref) || this.scopeForbidden(ref.scope))
          return
        this.contentStatus.set('error')
      },
    })
  }

  private revokeBlobUrl(): void {
    const url = this.selectedBlobUrl()
    if (url) URL.revokeObjectURL(url)
    this.selectedBlobUrl.set(null)
    this.selectedBlob.set(null)
  }

  private clearSelection(): void {
    this.selectionGeneration++
    this.selectedFile.set(null)
    this.selectedContent.set(null)
    this.revokeBlobUrl()
    this.selectedEtag.set(null)
    this.loadedStamp = null
    this.resetEditing()
    this.contentStatus.set('loading')
    this.canViewSelected.set(true)
  }

  private resetSelection(): void {
    this.clearSelection()
    // A confirmation opened in the previous context would otherwise delete the same path in the new one.
    this.pendingDelete.set(null)
    this.pendingFolderDelete.set(null)
    this.nameFormError.set(null)
    this.actionError.set(null)
  }

  private findFile(
    ref: ExchangeFileRef
  ): { name?: string; filename?: string; size?: number; lastModified?: string } | undefined {
    const files = this.state.filesOf(ref.scope)
    const browsed = this.state.browseArchiveOf(ref.scope)
    if (ref.archive) {
      // An entry of an archive is found in the listing of that archive only, and never in the manifest, whose paths are
      // those of the scope.
      return browsed === ref.archive ? files.find((f) => f.path === ref.path) : undefined
    }
    const manifest =
      ref.scope === ExchangeFileEntryScopeEnum.CASE
        ? this.caseManifest()
        : ref.scope === ExchangeFileEntryScopeEnum.NAMESPACE
          ? this.namespaceManifest()
          : null
    // The listing of an archive holds paths of its own: a real file is never looked up there.
    return (browsed ? undefined : files.find((f) => f.path === ref.path)) ?? manifest?.find((f) => f.path === ref.path)
  }

  protected readonly caseBrowseUnavailable = this.state.caseBrowseUnavailable.asReadonly()
  protected readonly namespaceBrowseUnavailable = this.state.namespaceBrowseUnavailable.asReadonly()
  protected readonly projectBrowseUnavailable = this.state.projectBrowseUnavailable.asReadonly()

  /** Name of the project in view, for the heading of its section; null while the list has not arrived. */
  protected readonly projectName = computed(() => {
    const id = this.state.projectId()
    return id ? (this.projects.projects().find((project) => project.id === id)?.name ?? null) : null
  })

  // ── Move a file to another place: the namespace files or a project (#2121) ──
  /** The caller administers the namespace: only they move a file out of the namespace files. */
  protected readonly canTransferNamespaceFiles = computed(() => this.projects.isNamespaceAdmin())

  /** A file of the project in view can move when the caller administers the namespace, or this project. */
  protected readonly canTransferProjectFiles = computed(() => {
    const id = this.state.projectId()
    if (!id) return false
    return this.projects.isNamespaceAdmin() || this.projects.administeredProjectIds().has(id)
  })

  /** The file the "Move to another place…" dialog is open on, or null when it is closed. */
  protected readonly fileToMove = signal<FileToMove | null>(null)

  protected readonly moveFilePlaces = computed<FilePlace[]>(() => {
    const file = this.fileToMove()
    const namespaceId = this.activeNamespace()
    if (!file || !namespaceId) return []
    return filePlaces({
      namespaceId,
      namespaceName: this.projects.namespaceName() ?? 'Namespace',
      projects: this.projects.projects(),
      from: file.from,
      isNamespaceAdmin: this.projects.isNamespaceAdmin(),
      administeredProjectIds: this.projects.administeredProjectIds(),
    })
  })

  protected onTransferRequested(ref: ExchangeFileRef): void {
    const namespaceId = this.activeNamespace()
    const projectId = this.state.projectId()
    if (this.scopeForbidden(ref.scope)) return
    if (ref.scope === PROJECT_SCOPE) {
      if (!projectId) return
      this.fileToMove.set({
        from: { scope: 'PROJECT', ownerId: projectId, label: `Project files · ${this.projectName() ?? 'project'}` },
        path: ref.path,
      })
    } else if (ref.scope === ExchangeFileEntryScopeEnum.NAMESPACE) {
      if (!namespaceId) return
      this.fileToMove.set({
        from: {
          scope: 'NAMESPACE',
          ownerId: namespaceId,
          label: `Namespace files · ${this.projects.namespaceName() ?? 'namespace'}`,
        },
        path: ref.path,
      })
    }
  }

  /** The file moved: the two places it concerns are reloaded, and the viewer closes if it showed that file. */
  protected onFileMoved(event: { from: FilePlace; to: FilePlace; path: string }): void {
    this.fileToMove.set(null)
    for (const place of [event.from, event.to]) {
      if (place.scope === 'PROJECT') this.state.refreshProject()
      else this.state.refreshNamespace()
    }
    const open = this.selectedFile()
    const fromScope = event.from.scope === 'PROJECT' ? PROJECT_SCOPE : ExchangeFileEntryScopeEnum.NAMESPACE
    if (open && open.scope === fromScope && open.path === event.path) this.clearSelection()
  }

  private scopeForbidden(scope: ExchangeScope): boolean {
    return this.state.statusOf(scope) === 'forbidden' || this.state.browseUnavailableOf(scope)
  }

  private canViewUnlisted(ref: ExchangeFileRef, trustName: boolean): boolean {
    // Only the namespace files are viewable by name alone; case and project files must be listed or trusted.
    if (ref.scope !== ExchangeFileEntryScopeEnum.NAMESPACE && !trustName) return false
    return isBlobPreviewFile(ref.path) || isFormatViewable(ref.path)
  }

  private isStillSelected(ref: ExchangeFileRef): boolean {
    const current = this.selectedFile()
    return (
      current !== null &&
      current.scope === ref.scope &&
      current.path === ref.path &&
      (current.archive ?? null) === (ref.archive ?? null)
    )
  }
}
