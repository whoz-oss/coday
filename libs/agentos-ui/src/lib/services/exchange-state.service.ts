import { computed, inject, Injectable, Injector, Signal, signal, untracked, WritableSignal } from '@angular/core'
import { toSignal } from '@angular/core/rxjs-interop'
import {
  CaseWorkspaceViewStatusEnum,
  ExchangeControllerService,
  ExchangeFileContent,
  ExchangeFileEntryScopeEnum,
  ExchangeDirectoryEntry,
  ExchangeDirectoryListing,
  ExchangeDirectoryListingCapabilityEnum,
  ExchangeFileEntry,
  ExchangeManifestCapabilityEnum,
  PROJECT_SCOPE,
  ProjectExchangeApiService,
  type ExchangeFolderSummary,
  type ExchangeManifest,
  type ExchangeScopeValue,
} from '@whoz-oss/agentos-api-client'
import {
  BehaviorSubject,
  catchError,
  concatMap,
  defer,
  endWith,
  EMPTY,
  expand,
  filter,
  finalize,
  firstValueFrom,
  ignoreElements,
  map,
  Observable,
  of,
  scan,
  shareReplay,
  startWith,
  switchMap,
  tap,
  take,
  throwError,
  takeWhile,
  timeout,
  TimeoutError,
  timer,
} from 'rxjs'
import { CaseWorkspaceService } from './case-workspace.service'
import { ExchangeArchiveApiService, ExchangeArchiveScope } from './exchange-archive-api.service'

/**
 * Scope of an exchange: the generated `ExchangeFileEntryScopeEnum` (case, namespace) and the project scope, which the
 * generated enum does not know yet (#2121).
 */
export type ExchangeScope = ExchangeScopeValue

/** Order of the entries of a browsed directory: by name (default), or most recently modified first. */
export type ExchangeSortOrder = 'NAME' | 'MODIFIED'

/** localStorage key of the chosen order per scope, kept across sessions. */
export const EXCHANGE_SORT_KEY = 'agentos.exchange.sort'

function isSortOrder(value: unknown): value is ExchangeSortOrder {
  return value === 'NAME' || value === 'MODIFIED'
}

/** Chosen order of a scope as stored; any missing or invalid value gives the default, `NAME`. */
function readStoredSort(scope: ExchangeScope): ExchangeSortOrder {
  try {
    const stored = JSON.parse(localStorage.getItem(EXCHANGE_SORT_KEY) ?? '{}') as Record<string, unknown> | null
    const value = stored?.[scope]
    return isSortOrder(value) ? value : 'NAME'
  } catch {
    return 'NAME'
  }
}

function writeStoredSort(scope: ExchangeScope, sort: ExchangeSortOrder): void {
  try {
    const stored = JSON.parse(localStorage.getItem(EXCHANGE_SORT_KEY) ?? '{}') as Record<string, unknown> | null
    localStorage.setItem(EXCHANGE_SORT_KEY, JSON.stringify({ ...(stored ?? {}), [scope]: sort }))
  } catch {
    // localStorage may be unavailable (e.g. private mode); the order still applies for the session.
  }
}

/** Per-scope load status — drives the fail-closed gating (forbidden ≠ error ≠ ready). */
export type ExchangeScopeStatus = 'loading' | 'preparing' | 'ready' | 'forbidden' | 'error'

/**
 * The calls of one scope, with the same shape for the three: the service picks them once, so no method branches on the
 * scope again. The case and namespace ones are the generated calls, unchanged.
 */
interface ExchangeScopeApi {
  browse(id: string, directory: string, page: number, sort: ExchangeSortOrder): Observable<ExchangeDirectoryListing>
  manifest(id: string): Observable<ExchangeManifest>
  content(id: string, path: string): Observable<ExchangeFileContent>
  download(id: string, path: string): Observable<Blob>
  upload(id: string, file: File, directory: string | undefined): Observable<ExchangeFileEntry>
  createFolder(id: string, path: string): Observable<unknown>
  move(id: string, from: string, to: string): Observable<unknown>
  folderSummary(id: string, path: string): Observable<ExchangeFolderSummary>
  deleteFolder(id: string, path: string): Observable<unknown>
  deleteFile(id: string, path: string): Observable<unknown>
  updateContent(id: string, body: { path: string; content: string; etag?: string }): Observable<ExchangeFileContent>
}

/** Minimal reference to a file, used to address it across components. */
export interface ExchangeFileRef {
  scope: ExchangeScope
  path: string
  /** Path of the zip archive, relative to the scope root, when [path] is an entry inside it. Absent for a real file. */
  archive?: string
}

/** Where a scope is browsed: a folder, and the zip archive it is inside when there is one (then [path] is inside it). */
export interface ExchangeLocation {
  path: string
  archive?: string
}

/** A request from outside the drawer (the chat) to show a file. [seq] makes two clicks on the same file distinct. */
export interface ExchangeOpenRequest {
  ref: ExchangeFileRef
  seq: number
}

/** Save progress of the file being edited in the viewer. `conflict`: the file changed since it was opened. */
export type ExchangeSaveStatus = 'idle' | 'saving' | 'error' | 'conflict'

/** One element of the chain from the common ancestor of an HTML selection up to body: its tag, class and style. */
export interface ExchangeSelectionContextEntry {
  tag: string
  class?: string
  style?: string
}

/**
 * The user asked an agent to act on a part of the previewed document.
 *
 * Lines are 1-based and only known when the selection was made in the editor, where offsets are exact;
 * [unsavedChanges] tells that the selection comes from text that is not saved to the file yet.
 */
export interface ExchangeSelectionAction {
  ref: ExchangeFileRef
  selection: string
  /**
   * The markup of the selection, when it was made in an HTML page (the serialized contents of its range), and the
   * chain of elements around it up to body. Sent to the agent so that its proposal keeps the tags, classes and styles.
   */
  selectionHtml?: string
  selectionContext?: ExchangeSelectionContextEntry[]
  /**
   * The markdown source of the selection, when it was made in the rendered markdown document (turndown on the
   * selected DOM): `# Title\n\nparagraph`, where `selection` is the flattened text. Sent to the agent instead of it.
   */
  selectionMarkdown?: string
  startLine?: number
  endLine?: number
  /** Offsets of the frozen selection in the editable text, to apply a proposal there later. */
  from?: number
  to?: number
  instruction: string
  unsavedChanges: boolean
}

interface ExchangeScopeView {
  status: ExchangeScopeStatus
  /** Entries of the directory currently being browsed: sub-directories first, then files. */
  entries: ExchangeDirectoryEntry[]
  /** Directory currently browsed, relative to the scope root. Empty string is the root. */
  path: string
  /** The zip archive being browsed as a folder, when there is one: then [path] is relative to its root. */
  archive: string | null
  /** Total entries in this directory, which may exceed those loaded so far. */
  totalEntries: number
  hasMore: boolean
  capability: ExchangeDirectoryListingCapabilityEnum
}

/**
 * Client deadline and cooldown bound retries; neither guarantees server-side cancellation. The server walks
 * every file of the scope (dependency folders included), so the deadline only catches a scan that is stuck.
 */
export const MANIFEST_TIMEOUT_MS = 60000
export const MANIFEST_TIMEOUT_COOLDOWN_MS = 15000
export const MANIFEST_ERROR_COOLDOWN_MS = 3000

const NEUTRAL_LOADING: ExchangeScopeView = {
  status: 'loading',
  entries: [],
  path: '',
  archive: null,
  totalEntries: 0,
  hasMore: false,
  capability: ExchangeDirectoryListingCapabilityEnum.NONE,
}

/** Longest name the server accepts for one file or folder. */
export const MAX_ENTRY_NAME_LENGTH = 255

/**
 * Instant feedback on the name of a file or folder: the message to show, or null when the name is acceptable.
 * The server stays the authority (it also refuses reserved names); this only spares a round trip for the obvious.
 */
export function validateEntryName(name: string): string | null {
  const trimmed = name.trim()
  if (!trimmed) return 'Enter a name.'
  if (trimmed === '.' || trimmed === '..') return 'This name is not valid.'
  if (/[/\\]/.test(trimmed)) return 'A name cannot contain / or \\.'
  if (trimmed.length > MAX_ENTRY_NAME_LENGTH) return `A name is limited to ${MAX_ENTRY_NAME_LENGTH} characters.`
  return null
}

/** `dir/name` (just `name` at the root), without doubled separators. */
export function joinEntryPath(directory: string, name: string): string {
  const base = directory.replace(/^\/+|\/+$/g, '')
  return base ? `${base}/${name}` : name
}

/** The folder holding [path] (empty at the root). */
export function parentEntryPath(path: string): string {
  const trimmed = path.replace(/^\/+|\/+$/g, '')
  const slash = trimmed.lastIndexOf('/')
  return slash < 0 ? '' : trimmed.slice(0, slash)
}

/** Result of a write of the file manager. */
export interface ExchangeMutationResult {
  success: boolean
  error?: string
}

/** Shape of the failure of a write, as the HTTP client reports it. */
interface MutationError {
  status?: number
  message?: string
  error?: { message?: string }
}

/** Breadcrumb segment: the label to show and the path to navigate to. */
export interface ExchangePathSegment {
  label: string
  path: string
  /** The zip archive this segment is inside (or is the root of). Absent outside an archive. */
  archive?: string
}

/** Whether [path] names a zip file, by its extension. */
export function isZipPath(path: string): boolean {
  return /\.zip$/i.test(path)
}

/** The name of the folder an extraction of the zip file [path] creates: its name without `.zip`. */
export function extractFolderName(path: string): string {
  const leaf =
    path
      .replace(/^\/+|\/+$/g, '')
      .split('/')
      .pop() ?? path
  return leaf.replace(/\.zip$/i, '')
}

/**
 * Split a directory path into navigable breadcrumb segments, root first.
 *
 * Inside a zip archive, the crumbs are those of the folder holding the archive, then the archive itself (its root),
 * then the folders inside it; every crumb from the archive on carries [archive].
 */
export function toBreadcrumb(path: string, archive?: string | null): ExchangePathSegment[] {
  const trimmed = path.replace(/^\/+|\/+$/g, '')
  const parts = trimmed ? trimmed.split('/') : []
  if (!archive) return parts.map((label, index) => ({ label, path: parts.slice(0, index + 1).join('/') }))
  const archiveLabel =
    archive
      .replace(/^\/+|\/+$/g, '')
      .split('/')
      .pop() ?? archive
  return [
    ...toBreadcrumb(parentEntryPath(archive)),
    { label: archiveLabel, path: '', archive },
    ...parts.map((label, index) => ({ label, path: parts.slice(0, index + 1).join('/'), archive })),
  ]
}

/**
 * ExchangeStateService — reactive state for the case / namespace file-exchange drawer.
 *
 * Source of truth = the server-computed manifest. Capability is **fail-closed**:
 *   - any error maps to capability `NONE`;
 *   - 403/404 → `forbidden` (section hidden, zero disclosure);
 *   - 409 on case files → check the workspace; pending preparation waits and reloads automatically;
 *   - other errors → `error` (retry banner), still `NONE` (no write affordance).
 * We deliberately DO NOT use `multicastRefreshable` (it fail-opens, swallowing 403/404/5xx),
 * so the forbidden / error / ready distinction the gating depends on is preserved.
 *
 * Listings use the generated `ExchangeControllerService`; preparation uses `CaseWorkspaceService`.
 */
@Injectable({ providedIn: 'root' })
export class ExchangeStateService {
  private readonly controller = inject(ExchangeControllerService)
  private readonly workspaces = inject(CaseWorkspaceService)
  private readonly injector = inject(Injector)

  /** Resolved on first use: only the calls that carry an archive need it. */
  private get archiveApi(): ExchangeArchiveApiService {
    return this.injector.get(ExchangeArchiveApiService)
  }

  /**
   * The route tree of the archive calls. Zip archives are browsed in the case and namespace files only: the project
   * files never hold an archive location, so an archive call for them is refused rather than sent to the namespace.
   */
  private archiveScope(scope: ExchangeScope): ExchangeArchiveScope {
    if (scope === ExchangeFileEntryScopeEnum.CASE) return 'cases'
    if (scope === ExchangeFileEntryScopeEnum.NAMESPACE) return 'namespaces'
    throw new Error('Zip archives can only be browsed in the case and namespace files')
  }

  /** The project file calls, resolved on first use: a run with no project never needs them. */
  private get projectApi(): ProjectExchangeApiService {
    return this.injector.get(ProjectExchangeApiService)
  }

  private namespaceId: string | null = null
  private caseId: string | null = null
  /** The project whose files are the third scope; null when none is in view. A signal: the section follows it. */
  private readonly activeProjectId = signal<string | null>(null)

  // Per-scope refresh triggers: the agent only mutates the case scope, so case-driven refreshes
  // don't refetch the (read-only) namespace manifest. refreshManifest() refreshes both.
  private readonly caseRefresh$ = new BehaviorSubject<void>(undefined)
  private readonly namespaceRefresh$ = new BehaviorSubject<void>(undefined)
  private readonly projectRefresh$ = new BehaviorSubject<void>(undefined)

  // Directory currently browsed per scope. Held here rather than in the drawer so it survives the
  // drawer being collapsed and reopened, and so a refresh reloads the level the user is looking at
  // instead of snapping back to the root.
  private casePath = ''
  private namespacePath = ''
  private projectPath = ''
  // The zip archive being browsed as a folder, per scope; null when browsing real folders. None for the project files.
  private caseArchive: string | null = null
  private namespaceArchive: string | null = null
  /** Why the archive was left on its own (corrupt, renamed or deleted meanwhile); cleared by the next navigation. */
  readonly caseArchiveError = signal<string | null>(null)
  readonly namespaceArchiveError = signal<string | null>(null)
  private casePage = 0
  private namespacePage = 0
  private projectPage = 0
  readonly caseLoadingMore = signal(false)
  readonly namespaceLoadingMore = signal(false)
  readonly projectLoadingMore = signal(false)

  private readonly _caseSort = signal<ExchangeSortOrder>(readStoredSort(ExchangeFileEntryScopeEnum.CASE))
  private readonly _namespaceSort = signal<ExchangeSortOrder>(readStoredSort(ExchangeFileEntryScopeEnum.NAMESPACE))
  private readonly _projectSort = signal<ExchangeSortOrder>(readStoredSort(PROJECT_SCOPE))
  /** Order of the case / namespace listings, applied by the server before paging. */
  readonly caseSort = this._caseSort.asReadonly()
  readonly namespaceSort = this._namespaceSort.asReadonly()
  readonly projectSort = this._projectSort.asReadonly()
  private caseManifestCache: { id: string; files$: Observable<ExchangeFileEntry[]> } | null = null
  private namespaceManifestCache: { id: string; files$: Observable<ExchangeFileEntry[]> } | null = null
  private projectManifestCache: { id: string; files$: Observable<ExchangeFileEntry[]> } | null = null
  // A scan remains occupied until the server responds, even when its UI subscriber leaves.
  private readonly manifestInFlight = new Map<ExchangeScope, Observable<ExchangeFileEntry[]>>()
  private readonly manifestRetryAfter = new Map<ExchangeScope, number>()
  private readonly forceBrowseReload = new Set<ExchangeScope>()
  private readonly browseRecoveryInFlight = new Set<ExchangeScope>()
  private readonly browseAccessGeneration = new Map<ExchangeScope, number>()
  readonly caseBrowseUnavailable = signal(false)
  readonly namespaceBrowseUnavailable = signal(false)
  readonly projectBrowseUnavailable = signal(false)
  readonly caseManifestVersion = signal(0)
  readonly namespaceManifestVersion = signal(0)
  readonly projectManifestVersion = signal(0)

  private readonly caseView = this.buildScopeView(
    this.caseRefresh$,
    () => this.caseId,
    () => this.casePath,
    () => this.caseArchive,
    ExchangeFileEntryScopeEnum.CASE,
    (id) =>
      this.loadScope(
        () => this.loadDirectory(ExchangeFileEntryScopeEnum.CASE, id),
        () => this.caseArchive,
        id
      ).pipe(finalize(() => this.caseLoadingMore.set(false)))
  )
  private readonly namespaceView = this.buildScopeView(
    this.namespaceRefresh$,
    () => this.namespaceId,
    () => this.namespacePath,
    () => this.namespaceArchive,
    ExchangeFileEntryScopeEnum.NAMESPACE,
    (id) =>
      this.loadScope(
        () => this.loadDirectory(ExchangeFileEntryScopeEnum.NAMESPACE, id),
        () => this.namespaceArchive
      ).pipe(finalize(() => this.namespaceLoadingMore.set(false)))
  )

  // The project files, the third scope. The project in view is read untracked: the view re-runs on its refresh
  // subject (set by [selectProject]), not on the signal.
  private readonly projectView = this.buildScopeView(
    this.projectRefresh$,
    () => untracked(() => this.activeProjectId()),
    () => this.projectPath,
    () => null,
    PROJECT_SCOPE,
    (id) =>
      this.loadScope(
        () => this.loadDirectory(PROJECT_SCOPE, id),
        () => null
      ).pipe(finalize(() => this.projectLoadingMore.set(false)))
  )

  // Mask all shared consumers until a current browse revalidation succeeds.
  private readonly safeCaseView: Signal<ExchangeScopeView> = computed(() =>
    this.caseBrowseUnavailable() ? { ...NEUTRAL_LOADING, status: 'error' } : this.caseView()
  )
  private readonly safeNamespaceView: Signal<ExchangeScopeView> = computed(() =>
    this.namespaceBrowseUnavailable() ? { ...NEUTRAL_LOADING, status: 'error' } : this.namespaceView()
  )
  private readonly safeProjectView: Signal<ExchangeScopeView> = computed(() =>
    this.projectBrowseUnavailable() ? { ...NEUTRAL_LOADING, status: 'error' } : this.projectView()
  )

  // ── Public derived state (always from the manifest, never inferred from raw roles) ──
  readonly caseStatus = computed(() => this.safeCaseView().status)
  readonly namespaceStatus = computed(() => this.safeNamespaceView().status)
  /** Files at the level currently browsed (directories are exposed separately). */
  readonly caseFiles = computed(() => this.safeCaseView().entries.filter((e) => !e.directory))
  readonly namespaceFiles = computed(() => this.safeNamespaceView().entries.filter((e) => !e.directory))
  readonly caseFolders = computed(() => this.safeCaseView().entries.filter((e) => e.directory))
  readonly namespaceFolders = computed(() => this.safeNamespaceView().entries.filter((e) => e.directory))

  readonly caseBrowsePath = computed(() => this.safeCaseView().path)
  readonly namespaceBrowsePath = computed(() => this.safeNamespaceView().path)
  /** The zip archive browsed as a folder, or null. Browsing inside it is read-only. */
  readonly caseBrowseArchive = computed(() => this.safeCaseView().archive)
  readonly namespaceBrowseArchive = computed(() => this.safeNamespaceView().archive)
  readonly caseBreadcrumb = computed(() => toBreadcrumb(this.safeCaseView().path, this.safeCaseView().archive))
  readonly namespaceBreadcrumb = computed(() =>
    toBreadcrumb(this.safeNamespaceView().path, this.safeNamespaceView().archive)
  )
  readonly caseHasMore = computed(() => this.safeCaseView().hasMore)
  readonly namespaceHasMore = computed(() => this.safeNamespaceView().hasMore)

  // Counts describe the level being browsed, not the whole tree: a recursive count would mean
  // walking a repository on every open, which is what browsing exists to avoid.
  readonly caseFileCount = computed(() => this.safeCaseView().totalEntries)
  readonly namespaceFileCount = computed(() => this.safeNamespaceView().totalEntries)
  readonly fileCount = computed(() => this.caseFileCount() + this.namespaceFileCount())
  readonly canWriteCase = computed(
    () => this.safeCaseView().capability === ExchangeDirectoryListingCapabilityEnum.READ_WRITE
  )
  readonly canWriteNamespace = computed(
    () => this.safeNamespaceView().capability === ExchangeDirectoryListingCapabilityEnum.READ_WRITE
  )
  readonly caseSectionVisible = computed(() => this.safeCaseView().status !== 'forbidden')
  readonly namespaceSectionVisible = computed(() => this.safeNamespaceView().status !== 'forbidden')
  // Tracked per scope: an in-flight upload in one scope must not disable the other scope's upload.
  readonly caseUploading = signal(false)
  readonly namespaceUploading = signal(false)

  // ── Project files, the third scope (#2121). The section exists only while a project is in view. ──
  /** The project whose files are shown, null when none is in view. */
  readonly projectId = this.activeProjectId.asReadonly()
  readonly projectStatus = computed(() => this.safeProjectView().status)
  readonly projectFiles = computed(() => this.safeProjectView().entries.filter((e) => !e.directory))
  readonly projectFolders = computed(() => this.safeProjectView().entries.filter((e) => e.directory))
  readonly projectBrowsePath = computed(() => this.safeProjectView().path)
  readonly projectBreadcrumb = computed(() => toBreadcrumb(this.safeProjectView().path))
  readonly projectHasMore = computed(() => this.safeProjectView().hasMore)
  readonly projectFileCount = computed(() => this.safeProjectView().totalEntries)
  readonly canWriteProject = computed(
    () => this.safeProjectView().capability === ExchangeDirectoryListingCapabilityEnum.READ_WRITE
  )
  /** False when no project is in view, and when the server hides it (403/404): the section is not shown. */
  readonly projectSectionVisible = computed(
    () => this.activeProjectId() !== null && this.safeProjectView().status !== 'forbidden'
  )
  readonly projectUploading = signal(false)

  // ── The three scopes behind one lookup, so a method asks the scope once instead of branching on it ──
  /** Id of the owner of a scope in view: the case, the namespace or the project. Null when none is. */
  private idOf(scope: ExchangeScope): string | null {
    if (scope === ExchangeFileEntryScopeEnum.CASE) return this.caseId
    if (scope === PROJECT_SCOPE) return this.activeProjectId()
    return this.namespaceId
  }

  private pathOf(scope: ExchangeScope): string {
    if (scope === ExchangeFileEntryScopeEnum.CASE) return this.casePath
    if (scope === PROJECT_SCOPE) return this.projectPath
    return this.namespacePath
  }

  private setPath(scope: ExchangeScope, path: string): void {
    if (scope === ExchangeFileEntryScopeEnum.CASE) this.casePath = path
    else if (scope === PROJECT_SCOPE) this.projectPath = path
    else this.namespacePath = path
  }

  /** The zip archive browsed in a scope, null outside one. Always null for the project files. */
  private archiveOf(scope: ExchangeScope): string | null {
    if (scope === ExchangeFileEntryScopeEnum.CASE) return this.caseArchive
    if (scope === ExchangeFileEntryScopeEnum.NAMESPACE) return this.namespaceArchive
    return null
  }

  /** Leave the archive of a scope (back to real folders), telling why when [error] is given. */
  private leaveArchive(scope: ExchangeScope, error: string | null): void {
    if (scope === ExchangeFileEntryScopeEnum.CASE) {
      this.caseArchive = null
      this.caseArchiveError.set(error)
    } else if (scope === ExchangeFileEntryScopeEnum.NAMESPACE) {
      this.namespaceArchive = null
      this.namespaceArchiveError.set(error)
    }
  }

  private pageOf(scope: ExchangeScope): number {
    if (scope === ExchangeFileEntryScopeEnum.CASE) return this.casePage
    if (scope === PROJECT_SCOPE) return this.projectPage
    return this.namespacePage
  }

  private setPage(scope: ExchangeScope, page: number): void {
    if (scope === ExchangeFileEntryScopeEnum.CASE) this.casePage = page
    else if (scope === PROJECT_SCOPE) this.projectPage = page
    else this.namespacePage = page
  }

  private loadingMoreOf(scope: ExchangeScope): WritableSignal<boolean> {
    if (scope === ExchangeFileEntryScopeEnum.CASE) return this.caseLoadingMore
    if (scope === PROJECT_SCOPE) return this.projectLoadingMore
    return this.namespaceLoadingMore
  }

  private uploadingOf(scope: ExchangeScope): WritableSignal<boolean> {
    if (scope === ExchangeFileEntryScopeEnum.CASE) return this.caseUploading
    if (scope === PROJECT_SCOPE) return this.projectUploading
    return this.namespaceUploading
  }

  private sortOf(scope: ExchangeScope): WritableSignal<ExchangeSortOrder> {
    if (scope === ExchangeFileEntryScopeEnum.CASE) return this._caseSort
    if (scope === PROJECT_SCOPE) return this._projectSort
    return this._namespaceSort
  }

  private refreshSubjectOf(scope: ExchangeScope): BehaviorSubject<void> {
    if (scope === ExchangeFileEntryScopeEnum.CASE) return this.caseRefresh$
    if (scope === PROJECT_SCOPE) return this.projectRefresh$
    return this.namespaceRefresh$
  }

  private safeViewOf(scope: ExchangeScope): Signal<ExchangeScopeView> {
    if (scope === ExchangeFileEntryScopeEnum.CASE) return this.safeCaseView
    if (scope === PROJECT_SCOPE) return this.safeProjectView
    return this.safeNamespaceView
  }

  // ── Per-scope reads for the components that gate on a file's scope (never "not case, so namespace") ──
  /** Load status of a scope. */
  statusOf(scope: ExchangeScope): ExchangeScopeStatus {
    return this.safeViewOf(scope)().status
  }

  /** Whether the server lets the caller write in a scope. Fail-closed: false until the scope is ready and writable. */
  canWriteIn(scope: ExchangeScope): boolean {
    return this.safeViewOf(scope)().capability === ExchangeDirectoryListingCapabilityEnum.READ_WRITE
  }

  /** Whether browsing a scope is masked until it is revalidated. */
  browseUnavailableOf(scope: ExchangeScope): boolean {
    return this.browseUnavailable(scope)()
  }

  /** Files at the level being browsed in a scope (directories excluded). */
  filesOf(scope: ExchangeScope): ExchangeDirectoryEntry[] {
    return this.safeViewOf(scope)().entries.filter((e) => !e.directory)
  }

  /** The zip archive whose inside is listed in a scope, or null. Always null for the project files. */
  browseArchiveOf(scope: ExchangeScope): string | null {
    return this.safeViewOf(scope)().archive
  }

  /** Reload one scope after a write, only while the user is still in the place the write was made in. */
  private refreshScope(scope: ExchangeScope): void {
    if (scope === ExchangeFileEntryScopeEnum.CASE) this.refreshCase()
    else if (scope === PROJECT_SCOPE) this.refreshProject()
    else this.refreshNamespace()
  }

  /**
   * The calls of a scope. Case and namespace are the generated calls, as they always were; the project ones are the
   * hand-written client of the project tree, with the same shapes.
   */
  private apiOf(scope: ExchangeScope): ExchangeScopeApi {
    const c = this.controller
    if (scope === ExchangeFileEntryScopeEnum.CASE) {
      return {
        browse: (id, directory, page, sort) => c.browseCaseFilesExchange(id, directory, page, undefined, sort),
        manifest: (id) => c.getCaseFilesManifestExchange(id),
        content: (id, path) => c.getCaseFileContentExchange(id, path),
        download: (id, path) => c.downloadCaseFileExchange(id, path) as unknown as Observable<Blob>,
        upload: (id, file, directory) => c.uploadCaseFileExchange(id, file, directory),
        createFolder: (id, path) => c.createCaseFolderExchange(id, { path }),
        move: (id, from, to) => c.moveCaseFileExchange(id, { from, to }),
        folderSummary: (id, path) => c.getCaseFolderSummaryExchange(id, path),
        deleteFolder: (id, path) => c.deleteCaseFolderExchange(id, path),
        deleteFile: (id, path) => c.deleteCaseFileExchange(id, path),
        updateContent: (id, body) => c.updateCaseFileContentExchange(id, body),
      }
    }
    if (scope === PROJECT_SCOPE) {
      const p = this.projectApi
      return {
        browse: (id, directory, page, sort) => p.browse(id, directory, page, undefined, sort),
        manifest: (id) => p.manifest(id),
        content: (id, path) => p.content(id, path),
        download: (id, path) => p.download(id, path),
        upload: (id, file, directory) => p.upload(id, file, directory),
        createFolder: (id, path) => p.createFolder(id, { path }),
        move: (id, from, to) => p.move(id, { from, to }),
        folderSummary: (id, path) => p.folderSummary(id, path),
        deleteFolder: (id, path) => p.deleteFolder(id, path),
        deleteFile: (id, path) => p.deleteFile(id, path),
        updateContent: (id, body) => p.updateContent(id, body),
      }
    }
    return {
      browse: (id, directory, page, sort) => c.browseNamespaceFilesExchange(id, directory, page, undefined, sort),
      manifest: (id) => c.getNamespaceFilesManifestExchange(id),
      content: (id, path) => c.getNamespaceFileContentExchange(id, path),
      download: (id, path) => c.downloadNamespaceFileExchange(id, path) as unknown as Observable<Blob>,
      upload: (id, file, directory) => c.uploadNamespaceFileExchange(id, file, directory),
      createFolder: (id, path) => c.createNamespaceFolderExchange(id, { path }),
      move: (id, from, to) => c.moveNamespaceFileExchange(id, { from, to }),
      folderSummary: (id, path) => c.getNamespaceFolderSummaryExchange(id, path),
      deleteFolder: (id, path) => c.deleteNamespaceFolderExchange(id, path),
      deleteFile: (id, path) => c.deleteNamespaceFileExchange(id, path),
      updateContent: (id, body) => c.updateNamespaceFileContentExchange(id, body),
    }
  }

  /** Reload the pages already opened, keeping directory refreshes and load-more consistent. */
  private loadDirectory(scope: ExchangeScope, id: string): Observable<ExchangeDirectoryListing> {
    const path = this.pathOf(scope)
    const archive = this.archiveOf(scope) ?? undefined
    const lastPage = this.pageOf(scope)
    this.loadingMoreOf(scope).set(lastPage > 0)
    // Read once per load, so every page of this load uses the same order.
    const sort = this.sortOf(scope)()
    const api = this.apiOf(scope)
    const browseReal = (directory: string, page: number) => api.browse(id, directory, page, sort)
    // Inside a zip archive the listing comes from the hand-written service: the generated client has no `archive`.
    const browse = (directory: string, page: number) =>
      archive
        ? this.archiveApi.browse(this.archiveScope(scope), id, archive, directory, page, sort)
        : browseReal(directory, page)
    return browse(path, 0).pipe(
      expand((listing, index) => (listing.hasMore && index < lastPage ? browse(path, index + 1) : EMPTY)),
      scan(
        (combined: ExchangeDirectoryListing | null, listing) => ({
          ...listing,
          entries: [...(combined?.entries ?? []), ...listing.entries],
        }),
        null
      ),
      filter(
        (listing): listing is ExchangeDirectoryListing =>
          listing !== null && (!listing.hasMore || listing.page >= lastPage)
      ),
      take(1),
      catchError((err: { status?: number }) => {
        if (archive && (err.status === 404 || err.status === 400)) {
          // The archive is gone, renamed or corrupt: back to the scope root, with a message, not a scope error.
          return browseReal('', 0).pipe(
            tap(() => {
              this.setPath(scope, '')
              this.setPage(scope, 0)
              this.leaveArchive(scope, 'This archive could not be opened.')
            })
          )
        }
        if (err.status !== 404 || !path) return throwError(() => err)
        // A missing subdirectory is not a revoked scope. Check the authorized root before
        // restoring navigation; a genuine 403/404 still reaches the fail-closed error path.
        return browse('', 0).pipe(
          tap(() => {
            this.setPath(scope, '')
            this.setPage(scope, 0)
          })
        )
      })
    )
  }

  private loadScope(
    loader: () => Observable<ExchangeDirectoryListing>,
    archiveOf: () => string | null,
    caseId?: string
  ): Observable<ExchangeScopeView> {
    return loader().pipe(
      map((listing) => ({
        status: 'ready' as const,
        // The server already orders directories first, then by the requested order: preserve it
        // rather than re-sorting here, which would break the paging.
        entries: listing.entries ?? [],
        path: listing.path ?? '',
        // Read once the listing is in: the load may have left an archive that could not be opened.
        archive: archiveOf(),
        totalEntries: listing.totalEntries ?? 0,
        hasMore: listing.hasMore ?? false,
        capability: listing.capability ?? ExchangeDirectoryListingCapabilityEnum.NONE,
      })),
      catchError((err: { status?: number }) => {
        // A 409 can also mean failed preparation or cleanup. Only the workspace state
        // can tell us whether waiting is appropriate; never infer it from the HTTP code alone.
        return err?.status === 409 && caseId
          ? this.waitForWorkspace(caseId, loader, archiveOf)
          : of(this.scopeError(err))
      })
    )
  }

  private waitForWorkspace(
    caseId: string,
    loader: () => Observable<ExchangeDirectoryListing>,
    archiveOf: () => string | null
  ): Observable<ExchangeScopeView> {
    return this.workspaces.watch(caseId).pipe(
      takeWhile(
        ({ view }) =>
          !!view?.equipped &&
          (view.status === CaseWorkspaceViewStatusEnum.REQUESTED ||
            view.status === CaseWorkspaceViewStatusEnum.PREPARING),
        true
      ),
      switchMap(({ view: workspace, errorStatus }) => {
        if (!workspace) return of(this.scopeError({ status: errorStatus }))
        if (
          workspace.equipped &&
          (workspace.status === CaseWorkspaceViewStatusEnum.REQUESTED ||
            workspace.status === CaseWorkspaceViewStatusEnum.PREPARING)
        ) {
          return of({ ...NEUTRAL_LOADING, status: 'preparing' as const })
        }
        if (
          !workspace.equipped ||
          workspace.status === CaseWorkspaceViewStatusEnum.READY ||
          workspace.status === CaseWorkspaceViewStatusEnum.REMOVED
        ) {
          // Retry once after the shared state becomes ready; another conflict is a file error.
          return this.loadScope(loader, archiveOf)
        }
        return of(this.scopeError({}))
      }),
      catchError((err: { status?: number }) => of(this.scopeError(err)))
    )
  }

  private scopeError(err: { status?: number }): ExchangeScopeView {
    return {
      ...NEUTRAL_LOADING,
      status: err?.status === 403 || err?.status === 404 ? 'forbidden' : 'error',
    }
  }

  /**
   * Build the reactive view signal for one scope: re-fetch its manifest on every `refresh$`,
   * map to the fail-closed [ExchangeScopeView] via [loadScope], expose as a signal.
   */
  private buildScopeView(
    refresh$: Observable<void>,
    getId: () => string | null,
    getPath: () => string,
    getArchive: () => string | null,
    scope: ExchangeScope,
    load: (id: string) => Observable<ExchangeScopeView>
  ): Signal<ExchangeScopeView> {
    let previousId: string | null = null
    // Folder and archive together: the same path inside another archive is another listing.
    let previousLocation = JSON.stringify([null, ''])
    let latestView = NEUTRAL_LOADING
    const view$ = refresh$.pipe(
      switchMap(() => {
        const id = getId()
        const location = JSON.stringify([getArchive(), getPath()])
        // Updating the directory already on screen must not replace its DOM with a spinner:
        // that collapses the list height and loses the user's scroll position. A new scope or
        // folder still clears immediately; errors and revoked permissions remain fail-closed.
        const forceReload = this.forceBrowseReload.delete(scope)
        // A reused case id in another namespace is still a different context.
        const contextKey = scope === ExchangeFileEntryScopeEnum.CASE ? JSON.stringify([this.namespaceId, id]) : id
        const keepListing =
          !forceReload && contextKey === previousId && location === previousLocation && latestView.status === 'ready'
        previousId = contextKey
        previousLocation = location
        if (!id) return of(NEUTRAL_LOADING)
        const loaded = load(id)
        const accessGeneration = this.browseAccessGeneration.get(scope) ?? 0
        const revalidated = forceReload
          ? loaded.pipe(
              tap((view) => {
                if (view.status === 'ready' && (this.browseAccessGeneration.get(scope) ?? 0) === accessGeneration) {
                  this.browseUnavailable(scope).set(false)
                }
              }),
              finalize(() => this.browseRecoveryInFlight.delete(scope))
            )
          : loaded
        return keepListing ? revalidated : revalidated.pipe(startWith(NEUTRAL_LOADING))
      }),
      tap((view) => {
        latestView = view
        if (view.status === 'ready') previousLocation = JSON.stringify([view.archive, view.path])
      }),
      shareReplay({ bufferSize: 1, refCount: true })
    )
    return toSignal(view$, { initialValue: NEUTRAL_LOADING })
  }

  // ── Lifecycle ─────────────────────────────────────────────────────────────────
  initializeForCase(namespaceId: string, caseId: string): void {
    const namespaceChanged = this.namespaceId !== namespaceId
    if (namespaceChanged) this.resetBrowseAccess(ExchangeFileEntryScopeEnum.NAMESPACE)
    if (namespaceChanged || this.caseId !== caseId) this.resetBrowseAccess(ExchangeFileEntryScopeEnum.CASE)
    if (namespaceChanged) {
      this.namespacePath = ''
      this.namespaceArchive = null
      this.namespaceArchiveError.set(null)
    }
    if (this.caseId !== caseId) {
      this.casePath = ''
      this.caseArchive = null
      this.caseArchiveError.set(null)
    }
    this.namespaceId = namespaceId
    this.caseId = caseId
    this.casePage = 0
    if (namespaceChanged) this.namespacePage = 0
    this.invalidateManifest(ExchangeFileEntryScopeEnum.CASE)
    if (namespaceChanged) this.invalidateManifest(ExchangeFileEntryScopeEnum.NAMESPACE)
    this.caseRefresh$.next()
    this.namespaceRefresh$.next()
  }

  /**
   * Namespace-only initialisation for composers rendered outside any case (home screen):
   * loads the namespace manifest so `canWriteNamespace()` gating works before a case exists.
   */
  initializeForNamespace(namespaceId: string): void {
    if (this.namespaceId !== namespaceId) {
      this.namespacePath = ''
      this.namespaceArchive = null
      this.namespaceArchiveError.set(null)
      this.resetBrowseAccess(ExchangeFileEntryScopeEnum.NAMESPACE)
    }
    this.resetBrowseAccess(ExchangeFileEntryScopeEnum.CASE)
    this.namespaceId = namespaceId
    this.caseId = null
    this.casePath = ''
    this.caseArchive = null
    this.caseArchiveError.set(null)
    this.casePage = 0
    this.namespacePage = 0
    this.invalidateManifest(ExchangeFileEntryScopeEnum.CASE)
    this.invalidateManifest(ExchangeFileEntryScopeEnum.NAMESPACE)
    this.caseRefresh$.next()
    this.namespaceRefresh$.next()
  }

  clear(): void {
    this.resetBrowseAccess(ExchangeFileEntryScopeEnum.CASE)
    this.resetBrowseAccess(ExchangeFileEntryScopeEnum.NAMESPACE)
    this.namespaceId = null
    this.caseId = null
    this.casePath = ''
    this.namespacePath = ''
    this.caseArchive = null
    this.namespaceArchive = null
    this.caseArchiveError.set(null)
    this.namespaceArchiveError.set(null)
    this.refreshManifest()
  }

  /**
   * The project whose files are the third scope, null for none (namespace level). It follows the `project` of the URL
   * and nothing else: leaving a case or a namespace does not clear it, [selectProject] does. Selecting the project
   * already in view reloads nothing. A new project starts at its root, and the old one is forgotten at once, so its
   * files can never show under the new one.
   */
  selectProject(projectId: string | null): void {
    if (this.activeProjectId() === projectId) return
    this.resetBrowseAccess(PROJECT_SCOPE)
    this.activeProjectId.set(projectId)
    this.projectPath = ''
    this.projectPage = 0
    this.invalidateManifest(PROJECT_SCOPE)
    this.projectRefresh$.next()
  }

  /**
   * Browse into a directory of the case scope, or back to a breadcrumb level.
   *
   * Passing the empty string returns to the scope root. With [archive] (the path of a zip file of the scope), [path] is
   * a folder inside that archive, browsed read-only; a call without it leaves any archive.
   */
  browseCase(path: string, archive: string | null = null): void {
    this.casePath = path.replace(/^\/+|\/+$/g, '')
    this.caseArchive = archive
    this.caseArchiveError.set(null)
    this.casePage = 0
    this.caseRefresh$.next()
  }

  /** Browse into a directory of the namespace scope, or back to a breadcrumb level. See [browseCase]. */
  browseNamespace(path: string, archive: string | null = null): void {
    this.namespacePath = path.replace(/^\/+|\/+$/g, '')
    this.namespaceArchive = archive
    this.namespaceArchiveError.set(null)
    this.namespacePage = 0
    this.namespaceRefresh$.next()
  }

  /** Browse into a directory of the project scope, or back to a breadcrumb level. */
  browseProject(path: string): void {
    this.projectPath = path.replace(/^\/+|\/+$/g, '')
    this.projectPage = 0
    this.projectRefresh$.next()
  }

  /**
   * Change the order of a scope's listing. The directory being browsed is reloaded from its first page, in the
   * new order; the recursive manifest does not depend on the order, so it is kept.
   */
  setSort(scope: ExchangeScope, sort: ExchangeSortOrder): void {
    const current = this.sortOf(scope)
    if (current() === sort) return
    current.set(sort)
    writeStoredSort(scope, sort)
    this.setPage(scope, 0)
    this.refreshSubjectOf(scope).next()
  }

  /** Refresh every scope manifest (user-driven actions, init). */
  refreshManifest(): void {
    this.casePage = 0
    this.namespacePage = 0
    this.projectPage = 0
    this.invalidateManifest(ExchangeFileEntryScopeEnum.CASE)
    this.invalidateManifest(ExchangeFileEntryScopeEnum.NAMESPACE)
    this.invalidateManifest(PROJECT_SCOPE)
    this.caseRefresh$.next()
    this.namespaceRefresh$.next()
    this.projectRefresh$.next()
  }

  /** Refresh only the case manifest — used when the agent mutates the case scope. */
  refreshCase(): void {
    this.invalidateManifest(ExchangeFileEntryScopeEnum.CASE)
    this.caseRefresh$.next()
  }

  /** Refresh only the namespace manifest — used when the agent mutates the namespace scope. */
  refreshNamespace(): void {
    this.invalidateManifest(ExchangeFileEntryScopeEnum.NAMESPACE)
    this.namespaceRefresh$.next()
  }

  /** Refresh only the project manifest — used when the agent mutates the project scope. */
  refreshProject(): void {
    this.invalidateManifest(PROJECT_SCOPE)
    this.projectRefresh$.next()
  }

  private browseUnavailable(scope: ExchangeScope) {
    if (scope === ExchangeFileEntryScopeEnum.CASE) return this.caseBrowseUnavailable
    if (scope === PROJECT_SCOPE) return this.projectBrowseUnavailable
    return this.namespaceBrowseUnavailable
  }

  private resetBrowseAccess(scope: ExchangeScope): void {
    this.browseAccessGeneration.set(scope, (this.browseAccessGeneration.get(scope) ?? 0) + 1)
    this.browseUnavailable(scope).set(false)
  }

  /** Fail closed across every consumer until the current scope is revalidated. */
  denyManifestAccess(scope: ExchangeScope): void {
    this.browseAccessGeneration.set(scope, (this.browseAccessGeneration.get(scope) ?? 0) + 1)
    this.browseUnavailable(scope).set(true)
  }

  /** Do not restart a recovery scan already in progress for this scope. */
  revalidateBrowse(scope: ExchangeScope): void {
    if (this.browseRecoveryInFlight.has(scope)) return
    this.browseRecoveryInFlight.add(scope)
    this.forceBrowseReload.add(scope)
    this.refreshSubjectOf(scope).next()
  }

  /** Invalidate only the recursive search snapshot, without reloading the browse directory. */
  invalidateSearchManifest(scope: ExchangeScope): void {
    this.invalidateManifest(scope)
  }

  private invalidateManifest(scope: ExchangeScope): void {
    if (scope === ExchangeFileEntryScopeEnum.CASE) {
      this.caseManifestCache = null
      this.caseManifestVersion.update((version) => version + 1)
    } else if (scope === PROJECT_SCOPE) {
      this.projectManifestCache = null
      this.projectManifestVersion.update((version) => version + 1)
    } else {
      this.namespaceManifestCache = null
      this.namespaceManifestVersion.update((version) => version + 1)
    }
  }

  private manifestCacheOf(scope: ExchangeScope) {
    if (scope === ExchangeFileEntryScopeEnum.CASE) return this.caseManifestCache
    if (scope === PROJECT_SCOPE) return this.projectManifestCache
    return this.namespaceManifestCache
  }

  private setManifestCache(
    scope: ExchangeScope,
    cache: { id: string; files$: Observable<ExchangeFileEntry[]> } | null
  ): void {
    if (scope === ExchangeFileEntryScopeEnum.CASE) this.caseManifestCache = cache
    else if (scope === PROJECT_SCOPE) this.projectManifestCache = cache
    else this.namespaceManifestCache = cache
  }

  /** Lazily share the recursive manifest independently for each scope. */
  fileManifest(scope: ExchangeScope): Observable<ExchangeFileEntry[]> {
    const id = this.idOf(scope)
    if (!id) return throwError(() => new Error('No active scope for manifest request'))
    const cache = this.manifestCacheOf(scope)
    if (cache?.id === id) return cache.files$
    const active = this.manifestInFlight.get(scope)
    const delay = Math.max(0, (this.manifestRetryAfter.get(scope) ?? 0) - Date.now())
    let files$: Observable<ExchangeFileEntry[]>
    if (active || delay > 0) {
      // Coalesce invalidations behind the outstanding scan instead of relying on HTTP cancellation
      // to stop server work. Dropped UI subscribers do not start their queued replacement.
      const wait$: Observable<unknown> = active
        ? active.pipe(
            ignoreElements(),
            catchError(() => EMPTY),
            endWith(null)
          )
        : timer(delay)
      files$ = wait$.pipe(
        concatMap(() =>
          defer(() => {
            const current = this.manifestCacheOf(scope)
            if (current?.files$ === files$) this.setManifestCache(scope, null)
            if (id !== this.idOf(scope)) return throwError(() => new Error('Scope changed'))
            return this.fileManifest(scope)
          })
        ),
        shareReplay({ bufferSize: 1, refCount: true })
      )
    } else {
      files$ = defer(() => {
        this.manifestInFlight.set(scope, files$)
        return this.apiOf(scope).manifest(id)
      }).pipe(
        timeout({ first: MANIFEST_TIMEOUT_MS, each: MANIFEST_TIMEOUT_MS }),
        map((manifest) => (manifest.capability === ExchangeManifestCapabilityEnum.NONE ? [] : (manifest.files ?? []))),
        tap({
          complete: () => {
            if (this.manifestInFlight.get(scope) === files$) this.manifestInFlight.delete(scope)
          },
          error: (error: unknown) => {
            const delay = error instanceof TimeoutError ? MANIFEST_TIMEOUT_COOLDOWN_MS : MANIFEST_ERROR_COOLDOWN_MS
            this.manifestRetryAfter.set(scope, Date.now() + delay)
            if (this.manifestInFlight.get(scope) === files$) this.manifestInFlight.delete(scope)
          },
        }),
        shareReplay({ bufferSize: 1, refCount: false })
      )
    }
    this.setManifestCache(scope, { id, files$ })
    return files$
  }

  loadMore(scope: ExchangeScope): void {
    const view = this.safeViewOf(scope)()
    const loading = this.loadingMoreOf(scope)
    if (view.status !== 'ready' || !view.hasMore || loading()) return
    loading.set(true)
    this.setPage(scope, this.pageOf(scope) + 1)
    this.refreshSubjectOf(scope).next()
  }

  // ── Reads ───────────────────────────────────────────────────────────────────
  /**
   * Every file of the namespace, at any depth (the recursive manifest, not the directory being browsed).
   *
   * Shared and replayed per namespace until the namespace scope changes, so repeated filtering costs one
   * request. A failure is not cached: shareReplay resets on error, so the next subscription asks again.
   */
  namespaceManifest(): Observable<ExchangeFileEntry[]> {
    return this.fileManifest(ExchangeFileEntryScopeEnum.NAMESPACE)
  }

  getContent(scope: ExchangeScope, path: string, archive?: string): Observable<ExchangeFileContent> {
    const id = this.idOf(scope)
    if (!id) return throwError(() => new Error('No active scope for content request'))
    if (archive) return defer(() => this.archiveApi.content(this.archiveScope(scope), id, archive, path))
    return this.apiOf(scope).content(id, path)
  }

  /**
   * Binary content of a file, for previews the text endpoint cannot serve (images).
   *
   * Goes through the download endpoints, which stream the raw bytes. With [archive], [path] is an entry of that zip.
   */
  getBlob(scope: ExchangeScope, path: string, archive?: string): Observable<Blob> {
    const id = this.idOf(scope)
    if (!id) return throwError(() => new Error('No active scope for blob request'))
    return this.downloadStream(scope, id, path, archive)
  }

  /**
   * Binary content of a file of the case or namespace [id], whatever scope the state is on at that moment.
   *
   * For what the chat shows next to a message (a thumbnail): it must keep working while the drawer is closed or on
   * another panel, when the state may not point at this case.
   */
  getBlobIn(scope: ExchangeScope, id: string, path: string): Observable<Blob> {
    return this.downloadStream(scope, id, path)
  }

  /** Download endpoint of a scope. Typed Observable<string> but requests responseType:'blob', so it yields a Blob. */
  private downloadStream(scope: ExchangeScope, id: string, path: string, archive?: string): Observable<Blob> {
    if (archive) return defer(() => this.archiveApi.download(this.archiveScope(scope), id, archive, path))
    return this.apiOf(scope).download(id, path)
  }

  // ── Writes (case, namespace and project, gated per scope by the server-computed capability) ──
  /**
   * Folder being browsed in a scope, where an upload or a new folder goes. Inside a zip archive, which is read-only,
   * it is the folder that holds the archive.
   */
  currentDirectory(scope: ExchangeScope): string {
    const archive = this.archiveOf(scope)
    if (archive) return parentEntryPath(archive)
    return this.pathOf(scope)
  }

  /**
   * Upload [file] into [directory], by default the folder being browsed at the time of the call. A batch passes the
   * folder it captured at its start, so every file goes where the user was when choosing them. On success the
   * result carries the stored entry: the server cleans the name, so `entry.filename` may differ from `file.name`.
   */
  async uploadFile(
    scope: ExchangeScope,
    file: File,
    directory: string = this.currentDirectory(scope)
  ): Promise<{ success: boolean; error?: string; entry?: ExchangeFileEntry }> {
    const id = this.idOf(scope)
    if (!id) return { success: false, error: 'No active scope' }
    const uploading = this.uploadingOf(scope)
    uploading.set(true)
    const path = directory || undefined
    const upload$ = this.apiOf(scope).upload(id, file, path)
    return new Promise((resolve) => {
      upload$.subscribe({
        next: (entry) => {
          uploading.set(false)
          if (id === this.idOf(scope)) this.refreshScope(scope)
          resolve({ success: true, entry })
        },
        error: (err: { status?: number; message?: string; error?: { message?: string } }) => {
          uploading.set(false)
          resolve({ success: false, error: this.uploadErrorMessage(err) })
        },
      })
    })
  }

  /**
   * Create the folder [name] in the folder being browsed. The listing of that scope is reloaded on success, so the
   * folder shows at once.
   */
  createFolder(scope: ExchangeScope, name: string): Promise<ExchangeMutationResult> {
    const path = joinEntryPath(this.currentDirectory(scope), name.trim())
    return this.mutate(scope, (id) => this.apiOf(scope).createFolder(id, path))
  }

  /**
   * Rename the file or folder at [path] to [newName], in the same folder. The server never overwrites: an existing
   * name is reported as a conflict.
   */
  rename(scope: ExchangeScope, path: string, newName: string): Promise<ExchangeMutationResult> {
    const to = joinEntryPath(parentEntryPath(path), newName.trim())
    return this.mutate(scope, (id) => this.apiOf(scope).move(id, path, to))
  }

  /**
   * Move the file or folder at [path] into the folder [toDirectory] ('' = the scope root), keeping its name. Like
   * a rename, the server never overwrites: an existing name is reported as a conflict and nothing moves.
   */
  move(scope: ExchangeScope, path: string, toDirectory: string): Promise<ExchangeMutationResult> {
    const name = path.split('/').pop() ?? path
    const to = joinEntryPath(toDirectory, name)
    return this.mutate(scope, (id) => this.apiOf(scope).move(id, path, to))
  }

  /** What the folder at [path] holds, for the confirmation shown before it is deleted. Changes nothing. */
  folderSummary(
    scope: ExchangeScope,
    path: string
  ): Promise<{ success: boolean; files?: number; directories?: number; error?: string }> {
    const id = this.idOf(scope)
    if (!id) return Promise.resolve({ success: false, error: 'No active scope' })
    const summary$ = this.apiOf(scope).folderSummary(id, path)
    return new Promise((resolve) => {
      summary$.subscribe({
        next: (summary) => resolve({ success: true, files: summary.files, directories: summary.directories }),
        error: (err: MutationError) => resolve({ success: false, error: this.mutationErrorMessage(err) }),
      })
    })
  }

  /** Delete the folder at [path] and everything in it. The caller has confirmed it with the user. */
  deleteFolder(scope: ExchangeScope, path: string): Promise<ExchangeMutationResult> {
    return this.mutate(scope, (id) => this.apiOf(scope).deleteFolder(id, path))
  }

  /**
   * Extract the zip file at [path] into the folder next to it that bears its name. On success the listing leaves the
   * archive and shows the new folder. The server never overwrites: an existing folder is a conflict, and a refused or
   * failed extraction leaves nothing behind.
   */
  extract(scope: ExchangeScope, path: string): Promise<ExchangeMutationResult> {
    const id = this.idOf(scope)
    if (!id) return Promise.resolve({ success: false, error: 'No active scope' })
    const name = extractFolderName(path)
    return new Promise((resolve) => {
      defer(() => this.archiveApi.extract(this.archiveScope(scope), id, path)).subscribe({
        next: (entry) => {
          // A slow answer must not move another case.
          if (id === this.idOf(scope)) {
            this.invalidateManifest(scope)
            if (scope === ExchangeFileEntryScopeEnum.CASE) this.browseCase(entry.path)
            else this.browseNamespace(entry.path)
          }
          resolve({ success: true })
        },
        error: (err: MutationError) => resolve({ success: false, error: this.extractErrorMessage(err, name) }),
      })
    })
  }

  /** Maps the error of an extraction to a user-facing message. Never shows a server path. */
  private extractErrorMessage(err: MutationError, name: string): string {
    const serverMessage = err?.error?.message
    switch (err?.status) {
      case 400:
        return serverMessage ?? 'This archive cannot be extracted.'
      case 403:
        return 'You do not have permission to change these files.'
      case 404:
        return 'This item no longer exists.'
      case 409:
        // A Git workspace that is not usable yet shares this status: only then show the server's reason.
        return serverMessage && /workspace/i.test(serverMessage)
          ? serverMessage
          : `A folder named "${name}" already exists.`
      case 422:
        return serverMessage ?? 'This archive exceeds the extraction limits.'
      default:
        return err?.message ?? 'The archive could not be extracted.'
    }
  }

  /**
   * Run a write on the active scope, then reload that scope only, and only if the user is still in it: a slow answer
   * must not refresh another case.
   */
  private mutate(scope: ExchangeScope, call: (id: string) => Observable<unknown>): Promise<ExchangeMutationResult> {
    const id = this.idOf(scope)
    if (!id) return Promise.resolve({ success: false, error: 'No active scope' })
    return new Promise((resolve) => {
      call(id).subscribe({
        next: () => {
          if (id === this.idOf(scope)) this.refreshScope(scope)
          resolve({ success: true })
        },
        error: (err: MutationError) => resolve({ success: false, error: this.mutationErrorMessage(err) }),
      })
    })
  }

  /** Maps the error of a file-manager write to a user-facing message. Never shows a server path. */
  private mutationErrorMessage(err: MutationError): string {
    const serverMessage = err?.error?.message
    switch (err?.status) {
      case 400:
        return serverMessage ?? 'This name is not valid.'
      case 403:
        return 'You do not have permission to change these files.'
      case 404:
        return 'This item no longer exists.'
      case 409:
        // A Git workspace that is not usable yet shares this status: only then show the server's reason.
        return serverMessage && /workspace/i.test(serverMessage)
          ? serverMessage
          : 'An item with this name already exists.'
      default:
        return err?.message ?? 'The change could not be made.'
    }
  }

  /** Maps an upload error response to a user-facing message (disallowed type, conflict, too large). */
  private uploadErrorMessage(err: { status?: number; message?: string; error?: { message?: string } }): string {
    // A 409 is also a Git workspace that is not usable yet: only then show the server's reason.
    const serverMessage = err?.error?.message
    const byStatus: Record<number, string | undefined> = {
      400: err?.error?.message ?? 'This file type is not allowed.',
      409: serverMessage && /workspace/i.test(serverMessage) ? serverMessage : 'A file with this name already exists.',
      413: 'This file is too large.',
    }
    return (err?.status != null && byStatus[err.status]) || err?.message || 'Upload failed'
  }

  async deleteFile(scope: ExchangeScope, path: string): Promise<{ success: boolean; error?: string }> {
    const id = this.idOf(scope)
    if (!id) return { success: false, error: 'No active scope' }
    const delete$ = this.apiOf(scope).deleteFile(id, path)
    return new Promise((resolve) => {
      delete$.subscribe({
        next: () => {
          if (id === this.idOf(scope)) this.refreshScope(scope)
          resolve({ success: true })
        },
        error: (err: { message?: string }) => resolve({ success: false, error: err?.message ?? 'Delete failed' }),
      })
    })
  }

  /**
   * Replace the text of an existing file (the viewer's editor save).
   *
   * [etag] is the one of the content being edited: the server refuses the write with a 409 when the
   * file changed since (an agent may be editing it too), reported as `conflict` so the caller can
   * offer to reload instead of overwriting. Only the mutated scope is refreshed.
   */
  async saveContent(
    scope: ExchangeScope,
    path: string,
    content: string,
    etag?: string
  ): Promise<{ success: boolean; etag?: string; conflict?: boolean; error?: string }> {
    const id = this.idOf(scope)
    if (!id) return { success: false, error: 'No active scope' }
    const body = { path, content, ...(etag ? { etag } : {}) }
    const update$ = this.apiOf(scope).updateContent(id, body)
    return new Promise((resolve) => {
      update$.subscribe({
        next: (saved) => {
          // Do not refresh another scope instance if the user navigated away meanwhile.
          if (id === this.idOf(scope)) this.refreshScope(scope)
          resolve({ success: true, etag: saved.etag })
        },
        error: (err: { status?: number; message?: string; error?: { message?: string } }) =>
          resolve({ success: false, conflict: err?.status === 409, error: this.saveErrorMessage(err) }),
      })
    })
  }

  /** Maps a save error response to a user-facing message (conflict, permission, missing, too large). */
  private saveErrorMessage(err: { status?: number; message?: string; error?: { message?: string } }): string {
    const byStatus: Record<number, string | undefined> = {
      400: err?.error?.message ?? 'This file cannot be edited.',
      403: 'You do not have permission to edit this file.',
      404: 'This file no longer exists.',
      409: 'The file was modified since it was opened.',
      422: err?.error?.message ?? 'The content is too large to save.',
    }
    return (err?.status != null && byStatus[err.status]) || err?.message || 'Save failed'
  }

  // ── Download ──────────────────────────────────────────────────────────────────
  downloadFile(scope: ExchangeScope, path: string, archive?: string): Promise<{ success: boolean; error?: string }> {
    const id = this.idOf(scope)
    if (!id) return Promise.resolve({ success: false, error: 'No active scope' })
    return this.downloadFrom(scope, id, path, archive)
  }

  private downloadFrom(
    scope: ExchangeScope,
    id: string,
    path: string,
    archive?: string
  ): Promise<{ success: boolean; error?: string }> {
    const filename = path.split('/').pop() ?? path
    const downloadBlob$ = this.downloadStream(scope, id, path, archive)
    return new Promise((resolve) => {
      downloadBlob$.subscribe({
        next: (body) => {
          this.saveBlob(body, filename)
          resolve({ success: true })
        },
        error: (err: { message?: string }) => {
          console.error('[exchange] download failed', err)
          resolve({ success: false, error: err?.message ?? 'Download failed' })
        },
      })
    })
  }

  /**
   * Download every file of a scope, staggered ~300 ms apart (ported from legacy).
   * Returns the count of files that failed so the caller can surface a single summary error.
   */
  async downloadAll(scope: ExchangeScope): Promise<{ success: boolean; failedCount: number; error?: string }> {
    const id = this.idOf(scope)
    if (!id) return { success: false, failedCount: 1, error: 'No active scope' }
    // Download-all retains the recursive manifest contract; browsing is only one directory.
    // Capture the scope id for the entire operation, even if the user navigates meanwhile.
    let manifest
    try {
      manifest = await firstValueFrom(this.apiOf(scope).manifest(id))
    } catch {
      return { success: false, failedCount: 1, error: 'Could not list all files. No complete download was performed.' }
    }
    let failedCount = 0
    let index = 0
    for (const file of manifest.files) {
      if (index++ > 0) await new Promise((resolve) => setTimeout(resolve, 300))
      const result = await this.downloadFrom(scope, id, file.path)
      if (!result.success) failedCount++
    }
    return { success: failedCount === 0, failedCount }
  }

  private saveBlob(body: Blob | string, filename: string): void {
    const blob = body instanceof Blob ? body : new Blob([body])
    const url = window.URL.createObjectURL(blob)
    const anchor = document.createElement('a')
    anchor.href = url
    anchor.download = filename
    anchor.style.display = 'none'
    document.body.appendChild(anchor)
    anchor.click()
    document.body.removeChild(anchor)
    window.URL.revokeObjectURL(url)
  }
}
