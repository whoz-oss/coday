import { TestBed } from '@angular/core/testing'
import {
  CaseWorkspaceViewStatusEnum,
  ExchangeControllerService,
  ExchangeDirectoryEntry,
  ExchangeDirectoryListing,
  ExchangeDirectoryListingCapabilityEnum,
  ExchangeFileEntryScopeEnum,
  PROJECT_SCOPE,
  ProjectExchangeApiService,
} from '@whoz-oss/agentos-api-client'
import { firstValueFrom, of, Subject, throwError } from 'rxjs'
import {
  ExchangeStateService,
  extractFolderName,
  isZipPath,
  joinEntryPath,
  parentEntryPath,
  toBreadcrumb,
  validateEntryName,
} from './exchange-state.service'
import { CaseWorkspaceService } from './case-workspace.service'
import { ExchangeArchiveApiService } from './exchange-archive-api.service'

describe('ExchangeStateService', () => {
  let controller: {
    browseCaseFilesExchange: jest.Mock
    browseNamespaceFilesExchange: jest.Mock
    uploadCaseFileExchange: jest.Mock
    deleteCaseFileExchange: jest.Mock
    uploadNamespaceFileExchange: jest.Mock
    deleteNamespaceFileExchange: jest.Mock
    updateCaseFileContentExchange: jest.Mock
    updateNamespaceFileContentExchange: jest.Mock
    downloadCaseFileExchange: jest.Mock
    downloadNamespaceFileExchange: jest.Mock
    getCaseFilesManifestExchange: jest.Mock
    getNamespaceFilesManifestExchange: jest.Mock
    createCaseFolderExchange: jest.Mock
    createNamespaceFolderExchange: jest.Mock
    moveCaseFileExchange: jest.Mock
    moveNamespaceFileExchange: jest.Mock
    getCaseFolderSummaryExchange: jest.Mock
    getNamespaceFolderSummaryExchange: jest.Mock
    deleteCaseFolderExchange: jest.Mock
    deleteNamespaceFolderExchange: jest.Mock
  }
  let service: ExchangeStateService
  let workspaces: { watch: jest.Mock }
  let archiveApi: { browse: jest.Mock; content: jest.Mock; download: jest.Mock; extract: jest.Mock }

  const caseFile: ExchangeDirectoryEntry = {
    path: 'a.txt',
    name: 'a.txt',
    size: 10,
    lastModified: '2026-01-01T00:00:00Z',
    directory: false,
  }
  const nsFile: ExchangeDirectoryEntry = {
    path: 'shared.md',
    name: 'shared.md',
    size: 20,
    lastModified: '2026-01-02T00:00:00Z',
    directory: false,
  }

  /**
   * One directory level, as the browse endpoints return it. `totalEntries` counts this level
   * only: the counts the service exposes describe what is being browsed, not the whole tree.
   */
  function listing(
    capability: ExchangeDirectoryListingCapabilityEnum,
    entries: ExchangeDirectoryEntry[] = []
  ): ExchangeDirectoryListing {
    return { path: '', entries, totalEntries: entries.length, page: 0, pageSize: 100, hasMore: false, capability }
  }

  function init(): void {
    service.initializeForCase('ns-1', 'c-1')
  }

  beforeEach(() => {
    localStorage.clear()
    controller = {
      browseCaseFilesExchange: jest.fn().mockReturnValue(of(listing(ExchangeDirectoryListingCapabilityEnum.NONE))),
      browseNamespaceFilesExchange: jest.fn().mockReturnValue(of(listing(ExchangeDirectoryListingCapabilityEnum.NONE))),
      uploadCaseFileExchange: jest.fn(),
      deleteCaseFileExchange: jest.fn(),
      uploadNamespaceFileExchange: jest.fn(),
      deleteNamespaceFileExchange: jest.fn(),
      updateCaseFileContentExchange: jest.fn(),
      updateNamespaceFileContentExchange: jest.fn(),
      downloadCaseFileExchange: jest.fn(),
      downloadNamespaceFileExchange: jest.fn(),
      getCaseFilesManifestExchange: jest.fn(),
      getNamespaceFilesManifestExchange: jest.fn(),
      createCaseFolderExchange: jest.fn(),
      createNamespaceFolderExchange: jest.fn(),
      moveCaseFileExchange: jest.fn(),
      moveNamespaceFileExchange: jest.fn(),
      getCaseFolderSummaryExchange: jest.fn(),
      getNamespaceFolderSummaryExchange: jest.fn(),
      deleteCaseFolderExchange: jest.fn(),
      deleteNamespaceFolderExchange: jest.fn(),
    }
    workspaces = { watch: jest.fn().mockReturnValue(of({ view: { equipped: false } })) }
    archiveApi = {
      browse: jest.fn().mockReturnValue(of(listing(ExchangeDirectoryListingCapabilityEnum.READ_WRITE))),
      content: jest.fn(),
      download: jest.fn(),
      extract: jest.fn(),
    }
    TestBed.configureTestingModule({
      providers: [
        ExchangeStateService,
        { provide: ExchangeControllerService, useValue: controller },
        { provide: ExchangeArchiveApiService, useValue: archiveApi },
        { provide: CaseWorkspaceService, useValue: workspaces },
      ],
    })
    service = TestBed.inject(ExchangeStateService)
  })

  describe('recursive filter manifests', () => {
    it('loads lazily, caches independently, and invalidates only the refreshed scope', async () => {
      init()
      controller.getCaseFilesManifestExchange.mockReturnValue(of({ files: [{ path: 'deep/a.txt' }] }))
      controller.getNamespaceFilesManifestExchange.mockReturnValue(of({ files: [{ path: 'deep/b.txt' }] }))
      expect(controller.getCaseFilesManifestExchange).not.toHaveBeenCalled()
      await firstValueFrom(service.fileManifest(ExchangeFileEntryScopeEnum.CASE))
      await firstValueFrom(service.fileManifest(ExchangeFileEntryScopeEnum.NAMESPACE))
      service.refreshCase()
      await firstValueFrom(service.fileManifest(ExchangeFileEntryScopeEnum.CASE))
      await firstValueFrom(service.fileManifest(ExchangeFileEntryScopeEnum.NAMESPACE))
      expect(controller.getCaseFilesManifestExchange).toHaveBeenCalledTimes(2)
      expect(controller.getNamespaceFilesManifestExchange).toHaveBeenCalledTimes(1)
      service.initializeForCase('ns-1', 'c-2')
      await firstValueFrom(service.fileManifest(ExchangeFileEntryScopeEnum.CASE))
      await firstValueFrom(service.fileManifest(ExchangeFileEntryScopeEnum.NAMESPACE))
      expect(controller.getCaseFilesManifestExchange).toHaveBeenLastCalledWith('c-2')
      expect(controller.getNamespaceFilesManifestExchange).toHaveBeenCalledTimes(1)
    })

    it.each([ExchangeFileEntryScopeEnum.CASE, ExchangeFileEntryScopeEnum.NAMESPACE])(
      'shares a pending %s manifest and never replaces the refreshed cache with the old response',
      async (scope) => {
        init()
        const old = new Subject<{ capability: string; files: { path: string }[] }>()
        const fresh = new Subject<{ capability: string; files: { path: string }[] }>()
        const get =
          scope === ExchangeFileEntryScopeEnum.CASE
            ? controller.getCaseFilesManifestExchange
            : controller.getNamespaceFilesManifestExchange
        get.mockReturnValueOnce(old).mockReturnValueOnce(fresh)
        const first = firstValueFrom(service.fileManifest(scope))
        const second = firstValueFrom(service.fileManifest(scope))
        expect(get).toHaveBeenCalledTimes(1)
        if (scope === ExchangeFileEntryScopeEnum.CASE) service.refreshCase()
        else service.refreshNamespace()
        const afterRefresh = firstValueFrom(service.fileManifest(scope))
        expect(get).toHaveBeenCalledTimes(1)
        old.next({ capability: 'READ', files: [{ path: 'old.txt' }] })
        old.complete()
        expect((await first).map((item) => item.path)).toEqual(['old.txt'])
        expect((await second).map((item) => item.path)).toEqual(['old.txt'])
        expect(get).toHaveBeenCalledTimes(2)
        fresh.next({ capability: 'READ', files: [{ path: 'new.txt' }] })
        fresh.complete()
        expect((await afterRefresh).map((item) => item.path)).toEqual(['new.txt'])
        expect((await firstValueFrom(service.fileManifest(scope))).map((item) => item.path)).toEqual(['new.txt'])
        expect(get).toHaveBeenCalledTimes(2)
      }
    )

    it('invalidates only the scope changed by upload or delete', async () => {
      init()
      controller.getCaseFilesManifestExchange.mockReturnValue(of({ files: [] }))
      controller.getNamespaceFilesManifestExchange.mockReturnValue(of({ files: [] }))
      controller.uploadCaseFileExchange.mockReturnValue(of(caseFile))
      controller.deleteNamespaceFileExchange.mockReturnValue(of({ success: true }))
      await firstValueFrom(service.fileManifest(ExchangeFileEntryScopeEnum.CASE))
      await firstValueFrom(service.fileManifest(ExchangeFileEntryScopeEnum.NAMESPACE))
      await service.uploadFile(ExchangeFileEntryScopeEnum.CASE, new File(['x'], 'a.txt'))
      await firstValueFrom(service.fileManifest(ExchangeFileEntryScopeEnum.CASE))
      await firstValueFrom(service.fileManifest(ExchangeFileEntryScopeEnum.NAMESPACE))
      expect(controller.getCaseFilesManifestExchange).toHaveBeenCalledTimes(2)
      expect(controller.getNamespaceFilesManifestExchange).toHaveBeenCalledTimes(1)
      await service.deleteFile(ExchangeFileEntryScopeEnum.NAMESPACE, 'shared.md')
      await firstValueFrom(service.fileManifest(ExchangeFileEntryScopeEnum.CASE))
      await firstValueFrom(service.fileManifest(ExchangeFileEntryScopeEnum.NAMESPACE))
      expect(controller.getCaseFilesManifestExchange).toHaveBeenCalledTimes(2)
      expect(controller.getNamespaceFilesManifestExchange).toHaveBeenCalledTimes(2)
    })

    it('does not invalidate the new case when an old case mutation completes', async () => {
      init()
      const pending = new Subject<ExchangeDirectoryEntry>()
      controller.uploadCaseFileExchange.mockReturnValue(pending)
      const upload = service.uploadFile(ExchangeFileEntryScopeEnum.CASE, new File(['x'], 'a.txt'))
      service.initializeForCase('ns-1', 'c-2')
      const generation = service.caseManifestVersion()
      pending.next(caseFile)
      await upload
      expect(service.caseManifestVersion()).toBe(generation)
    })

    it('fails closed when the recursive manifest has no capability', async () => {
      init()
      controller.getCaseFilesManifestExchange.mockReturnValue(
        of({ capability: 'NONE', files: [{ path: 'private.txt' }] })
      )
      expect(await firstValueFrom(service.fileManifest(ExchangeFileEntryScopeEnum.CASE))).toEqual([])
    })

    it('retries a failed manifest', async () => {
      init()
      controller.getCaseFilesManifestExchange
        .mockReturnValueOnce(throwError(() => new Error('failure')))
        .mockReturnValueOnce(of({ files: [] }))
      await expect(firstValueFrom(service.fileManifest(ExchangeFileEntryScopeEnum.CASE))).rejects.toThrow('failure')
      expect(await firstValueFrom(service.fileManifest(ExchangeFileEntryScopeEnum.CASE))).toEqual([])
    })
  })

  describe('download', () => {
    it('resolves { success: false } with the error when the request fails (no silent swallow)', async () => {
      controller.downloadCaseFileExchange.mockReturnValue(throwError(() => ({ message: 'network down' })))
      init()

      const result = await service.downloadFile(ExchangeFileEntryScopeEnum.CASE, 'a.txt')

      expect(result.success).toBe(false)
      expect(result.error).toBe('network down')
    })
  })

  describe('namespaceManifest (file filter)', () => {
    const entry = (path: string) => ({
      path,
      filename: path.split('/').pop() as string,
      size: 1,
      lastModified: '2026-01-01T00:00:00Z',
      scope: ExchangeFileEntryScopeEnum.NAMESPACE,
    })
    const manifest = (...paths: string[]) => ({ capability: 'READ', files: paths.map(entry) })

    it('is lazy: nothing is fetched until it is asked for', () => {
      init()
      expect(controller.getNamespaceFilesManifestExchange).not.toHaveBeenCalled()
    })

    it('fetches the recursive manifest once and replays it to later callers', async () => {
      init()
      controller.getNamespaceFilesManifestExchange.mockReturnValue(of(manifest('a/b.md', 'c.md')))
      const first = await firstValueFrom(service.namespaceManifest())
      const second = await firstValueFrom(service.namespaceManifest())
      expect(first.map((f) => f.path)).toEqual(['a/b.md', 'c.md'])
      expect(second).toBe(first)
      expect(controller.getNamespaceFilesManifestExchange).toHaveBeenCalledTimes(1)
      expect(controller.getNamespaceFilesManifestExchange).toHaveBeenCalledWith('ns-1')
    })

    it.each([
      ['refreshManifest', () => service.refreshManifest()],
      ['refreshNamespace', () => service.refreshNamespace()],
      ['initializeForNamespace', () => service.initializeForNamespace('ns-1')],
      ['initializeForCase (new namespace)', () => service.initializeForCase('ns-2', 'c-2')],
      ['clear', () => service.clear()],
    ])('drops the cache on %s and bumps the version', async (_name, act) => {
      init()
      controller.getNamespaceFilesManifestExchange.mockReturnValue(of(manifest('a.md')))
      await firstValueFrom(service.namespaceManifest())
      const version = service.namespaceManifestVersion()
      act()
      expect(service.namespaceManifestVersion()).toBeGreaterThan(version)
      if (_name === 'clear') {
        await expect(firstValueFrom(service.namespaceManifest())).rejects.toThrow()
        return
      }
      controller.getNamespaceFilesManifestExchange.mockReturnValue(of(manifest('a.md', 'new.md')))
      expect((await firstValueFrom(service.namespaceManifest())).map((f) => f.path)).toEqual(['a.md', 'new.md'])
    })

    it('preserves the namespace manifest when only the case changes', async () => {
      init()
      controller.getNamespaceFilesManifestExchange.mockReturnValue(of(manifest('a.md')))
      await firstValueFrom(service.namespaceManifest())
      const version = service.namespaceManifestVersion()
      service.initializeForCase('ns-1', 'c-2')
      expect(service.namespaceManifestVersion()).toBe(version)
      expect((await firstValueFrom(service.namespaceManifest())).map((item) => item.path)).toEqual(['a.md'])
      expect(controller.getNamespaceFilesManifestExchange).toHaveBeenCalledTimes(1)
    })

    it('is not dropped by a case-only refresh or by browsing', async () => {
      init()
      controller.getNamespaceFilesManifestExchange.mockReturnValue(of(manifest('a.md')))
      await firstValueFrom(service.namespaceManifest())
      service.refreshCase()
      service.browseNamespace('docs')
      await firstValueFrom(service.namespaceManifest())
      expect(controller.getNamespaceFilesManifestExchange).toHaveBeenCalledTimes(1)
    })

    it('does not cache a failure: the next call asks again', async () => {
      init()
      controller.getNamespaceFilesManifestExchange.mockReturnValueOnce(throwError(() => ({ status: 500 })))
      await expect(firstValueFrom(service.namespaceManifest())).rejects.toEqual({ status: 500 })
      service.refreshNamespace()
      controller.getNamespaceFilesManifestExchange.mockReturnValue(of(manifest('a.md')))
      expect(await firstValueFrom(service.namespaceManifest())).toHaveLength(1)
    })

    it('fails without an active namespace', async () => {
      await expect(firstValueFrom(service.namespaceManifest())).rejects.toThrow()
    })
  })

  describe('getBlob (image preview)', () => {
    it.each([
      [ExchangeFileEntryScopeEnum.CASE, 'c-1'],
      [ExchangeFileEntryScopeEnum.NAMESPACE, 'ns-1'],
    ])('reads the bytes of a %s file through the download endpoint', async (scope, id) => {
      init()
      const blob = new Blob(['x'], { type: 'image/png' })
      controller.downloadCaseFileExchange.mockReturnValue(of(blob))
      controller.downloadNamespaceFileExchange.mockReturnValue(of(blob))
      const result = await firstValueFrom(service.getBlob(scope, 'img/a.png'))
      expect(result).toBe(blob)
      const download =
        scope === ExchangeFileEntryScopeEnum.CASE
          ? controller.downloadCaseFileExchange
          : controller.downloadNamespaceFileExchange
      expect(download).toHaveBeenCalledWith(id, 'img/a.png')
    })

    it('fails without an active scope', async () => {
      await expect(firstValueFrom(service.getBlob(ExchangeFileEntryScopeEnum.CASE, 'a.png'))).rejects.toThrow()
    })
  })

  describe('case scope capability mapping', () => {
    it('READ_WRITE → ready, files listed, write allowed, section visible', () => {
      controller.browseCaseFilesExchange.mockReturnValue(
        of(listing(ExchangeDirectoryListingCapabilityEnum.READ_WRITE, [caseFile]))
      )
      init()
      expect(service.caseStatus()).toBe('ready')
      expect(service.caseFiles()).toEqual([caseFile])
      expect(service.canWriteCase()).toBe(true)
      expect(service.caseSectionVisible()).toBe(true)
      expect(workspaces.watch).not.toHaveBeenCalled()
    })

    it('READ → read-only (no write), section visible', () => {
      controller.browseCaseFilesExchange.mockReturnValue(
        of(listing(ExchangeDirectoryListingCapabilityEnum.READ, [caseFile]))
      )
      init()
      expect(service.caseStatus()).toBe('ready')
      expect(service.canWriteCase()).toBe(false)
      expect(service.caseSectionVisible()).toBe(true)
    })
  })

  describe('fail-closed', () => {
    it('403 → forbidden: section hidden, NONE capability, empty list', () => {
      controller.browseCaseFilesExchange.mockReturnValue(throwError(() => ({ status: 403 })))
      init()
      expect(service.caseStatus()).toBe('forbidden')
      expect(service.caseSectionVisible()).toBe(false)
      expect(service.canWriteCase()).toBe(false)
      expect(service.caseFiles()).toEqual([])
    })

    it('404 → forbidden (zero disclosure)', () => {
      controller.browseNamespaceFilesExchange.mockReturnValue(throwError(() => ({ status: 404 })))
      init()
      expect(service.namespaceStatus()).toBe('forbidden')
      expect(service.namespaceSectionVisible()).toBe(false)
    })

    it('500 → error: section still visible, but no write affordance', () => {
      controller.browseCaseFilesExchange.mockReturnValue(throwError(() => ({ status: 500 })))
      init()
      expect(service.caseStatus()).toBe('error')
      expect(service.caseSectionVisible()).toBe(true)
      expect(service.canWriteCase()).toBe(false)
    })
  })

  describe('worktree preparation', () => {
    it('uses the shared workspace stream until ready, then loads files and releases its subscription', () => {
      const states = new Subject<{ view: { equipped: boolean; status: string } }>()
      workspaces.watch.mockReturnValue(states)
      controller.browseCaseFilesExchange
        .mockReturnValueOnce(throwError(() => ({ status: 409 })))
        .mockReturnValue(of(listing(ExchangeDirectoryListingCapabilityEnum.READ_WRITE, [caseFile])))
      init()
      states.next({ view: { equipped: true, status: CaseWorkspaceViewStatusEnum.REQUESTED } })
      expect(service.caseStatus()).toBe('preparing')
      expect(service.canWriteCase()).toBe(false)
      expect(service.caseFiles()).toEqual([])
      states.next({ view: { equipped: true, status: CaseWorkspaceViewStatusEnum.PREPARING } })
      expect(controller.browseCaseFilesExchange).toHaveBeenCalledTimes(1)
      states.next({ view: { equipped: true, status: CaseWorkspaceViewStatusEnum.READY } })
      expect(service.caseStatus()).toBe('ready')
      expect(service.caseFiles()).toEqual([caseFile])
      expect(service.canWriteCase()).toBe(true)
      expect(workspaces.watch).toHaveBeenCalledTimes(1)
      expect(states.observed).toBe(false)
      expect(controller.browseCaseFilesExchange).toHaveBeenCalledTimes(2)
    })

    it('stops waiting and shows an error if preparation fails', () => {
      const states = new Subject<{ view: { equipped: boolean; status: string } }>()
      workspaces.watch.mockReturnValue(states)
      controller.browseCaseFilesExchange.mockReturnValue(throwError(() => ({ status: 409 })))
      init()
      states.next({ view: { equipped: true, status: CaseWorkspaceViewStatusEnum.PREPARING } })
      states.next({ view: { equipped: true, status: CaseWorkspaceViewStatusEnum.FAILED } })
      expect(service.caseStatus()).toBe('error')
      expect(service.canWriteCase()).toBe(false)
      expect(states.observed).toBe(false)
    })

    it.each(['FAILED', 'DELETING', 'UNKNOWN'])('does not mistake %s for preparation', (status) => {
      controller.browseCaseFilesExchange.mockReturnValue(throwError(() => ({ status: 409 })))
      workspaces.watch.mockReturnValue(of({ view: { equipped: true, status } }))
      init()
      expect(service.caseStatus()).toBe('error')
      expect(service.canWriteCase()).toBe(false)
      expect(workspaces.watch).toHaveBeenCalledTimes(1)
    })

    it('retries once if readiness wins the race, without looping on another conflict', () => {
      controller.browseCaseFilesExchange.mockReturnValue(throwError(() => ({ status: 409 })))
      workspaces.watch.mockReturnValue(of({ view: { equipped: true, status: CaseWorkspaceViewStatusEnum.READY } }))
      init()
      expect(service.caseStatus()).toBe('error')
      expect(controller.browseCaseFilesExchange).toHaveBeenCalledTimes(2)
      expect(workspaces.watch).toHaveBeenCalledTimes(1)
    })

    it('hides the scope when the shared state reports revoked workspace access', () => {
      const states = new Subject<import('./case-workspace.service').WorkspaceState>()
      workspaces.watch.mockReturnValue(states)
      controller.browseCaseFilesExchange.mockReturnValue(throwError(() => ({ status: 409 })))
      init()
      states.next({ view: { equipped: true, status: CaseWorkspaceViewStatusEnum.PREPARING } })
      states.next({ view: null, errorStatus: 403 })
      expect(service.caseStatus()).toBe('forbidden')
      expect(service.caseSectionVisible()).toBe(false)
      expect(service.canWriteCase()).toBe(false)
      expect(states.observed).toBe(false)
    })

    it.each(['case', 'home', 'clear'])('releases preparation state when navigating to %s', (destination) => {
      const states = new Subject<{ view: { equipped: boolean; status: string } }>()
      workspaces.watch.mockReturnValue(states)
      controller.browseCaseFilesExchange.mockReturnValue(throwError(() => ({ status: 409 })))
      init()
      states.next({ view: { equipped: true, status: CaseWorkspaceViewStatusEnum.PREPARING } })
      expect(states.observed).toBe(true)
      controller.browseCaseFilesExchange.mockReturnValue(
        of(listing(ExchangeDirectoryListingCapabilityEnum.READ_WRITE, [caseFile]))
      )
      if (destination === 'case') service.initializeForCase('ns-1', 'c-2')
      else if (destination === 'home') service.initializeForNamespace('ns-1')
      else service.clear()
      expect(states.observed).toBe(false)
      expect(workspaces.watch).toHaveBeenCalledTimes(1)
      if (destination === 'case') {
        expect(service.caseStatus()).toBe('ready')
        expect(controller.browseCaseFilesExchange).toHaveBeenLastCalledWith('c-2', '', 0, undefined, 'NAME')
      } else {
        expect(service.caseStatus()).toBe('loading')
        expect(service.caseFiles()).toEqual([])
      }
    })
  })

  describe('namespace scope capability', () => {
    it('READ (simple member) → visible, not writable', () => {
      controller.browseNamespaceFilesExchange.mockReturnValue(
        of(listing(ExchangeDirectoryListingCapabilityEnum.READ, [nsFile]))
      )
      init()
      expect(service.namespaceStatus()).toBe('ready')
      expect(service.namespaceFiles()).toEqual([nsFile])
      expect(service.canWriteNamespace()).toBe(false)
    })

    it('READ_WRITE (namespace admin or maintainer) → writable, section visible', () => {
      controller.browseNamespaceFilesExchange.mockReturnValue(
        of(listing(ExchangeDirectoryListingCapabilityEnum.READ_WRITE, [nsFile]))
      )
      init()
      expect(service.namespaceStatus()).toBe('ready')
      expect(service.canWriteNamespace()).toBe(true)
      expect(service.namespaceSectionVisible()).toBe(true)
    })
  })

  describe('counts', () => {
    it('fileCount is the sum of both scopes', () => {
      controller.browseCaseFilesExchange.mockReturnValue(
        of(listing(ExchangeDirectoryListingCapabilityEnum.READ_WRITE, [caseFile]))
      )
      controller.browseNamespaceFilesExchange.mockReturnValue(
        of(listing(ExchangeDirectoryListingCapabilityEnum.READ, [nsFile]))
      )
      init()
      expect(service.caseFileCount()).toBe(1)
      expect(service.namespaceFileCount()).toBe(1)
      expect(service.fileCount()).toBe(2)
    })
  })

  describe('writes refresh the case manifest', () => {
    it('upload success → reloads manifest and clears caseUploading', async () => {
      init()
      controller.uploadCaseFileExchange.mockReturnValue(of(caseFile))
      controller.browseCaseFilesExchange.mockClear()
      const result = await service.uploadFile(ExchangeFileEntryScopeEnum.CASE, new File(['x'], 'a.txt'))
      expect(result.success).toBe(true)
      // the stored entry is returned: the server may have cleaned the name
      expect(result.entry).toEqual(caseFile)
      expect(controller.uploadCaseFileExchange).toHaveBeenCalledWith('c-1', expect.any(File), undefined)
      expect(controller.browseCaseFilesExchange).toHaveBeenCalledWith('c-1', '', 0, undefined, 'NAME')
      expect(service.caseUploading()).toBe(false)
      // a case upload must not have flipped the namespace flag (per-scope isolation)
      expect(service.namespaceUploading()).toBe(false)
    })

    it('upload 409 → returns a friendly conflict error', async () => {
      init()
      controller.uploadCaseFileExchange.mockReturnValue(throwError(() => ({ status: 409 })))
      const result = await service.uploadFile(ExchangeFileEntryScopeEnum.CASE, new File(['x'], 'a.txt'))
      expect(result.success).toBe(false)
      expect(result.error).toBe('A file with this name already exists.')
    })

    it('upload 409 → prefers the server reason, because a preparing workspace shares that status', async () => {
      // Announcing a duplicate that does not exist sends people looking for a file they never
      // uploaded. The Git workspace answers 409 while it is still being prepared.
      init()
      controller.uploadCaseFileExchange.mockReturnValue(
        throwError(() => ({
          status: 409,
          error: { message: 'The workspace for this case is still being prepared. It will be ready in a moment.' },
        }))
      )
      const result = await service.uploadFile(ExchangeFileEntryScopeEnum.CASE, new File(['x'], 'a.txt'))
      expect(result.success).toBe(false)
      expect(result.error).toBe('The workspace for this case is still being prepared. It will be ready in a moment.')
    })

    it('upload 400 → surfaces the disallowed file type error from the backend', async () => {
      init()
      controller.uploadCaseFileExchange.mockReturnValue(
        throwError(() => ({ status: 400, error: { message: "File type not allowed for upload: 'x.exe'" } }))
      )
      const result = await service.uploadFile(ExchangeFileEntryScopeEnum.CASE, new File(['x'], 'x.exe'))
      expect(result.success).toBe(false)
      expect(result.error).toBe("File type not allowed for upload: 'x.exe'")
    })

    it('upload 400 without a body message falls back to a generic disallowed-type message', async () => {
      init()
      controller.uploadCaseFileExchange.mockReturnValue(throwError(() => ({ status: 400 })))
      const result = await service.uploadFile(ExchangeFileEntryScopeEnum.CASE, new File(['x'], 'x.exe'))
      expect(result.error).toBe('This file type is not allowed.')
    })

    it('delete success → reloads manifest', async () => {
      init()
      controller.deleteCaseFileExchange.mockReturnValue(of({ success: true, message: 'ok' }))
      controller.browseCaseFilesExchange.mockClear()
      const result = await service.deleteFile(ExchangeFileEntryScopeEnum.CASE, 'a.txt')
      expect(result.success).toBe(true)
      expect(controller.deleteCaseFileExchange).toHaveBeenCalledWith('c-1', 'a.txt')
      expect(controller.browseCaseFilesExchange).toHaveBeenCalledWith('c-1', '', 0, undefined, 'NAME')
    })
  })

  describe('saveContent (editing a text file)', () => {
    it('case success: sends path, content and etag, returns the new etag and refreshes only the case scope', async () => {
      init()
      controller.updateCaseFileContentExchange.mockReturnValue(of({ content: 'new', etag: 'e2', size: 3 }))
      controller.browseCaseFilesExchange.mockClear()
      controller.browseNamespaceFilesExchange.mockClear()

      const result = await service.saveContent(ExchangeFileEntryScopeEnum.CASE, 'a.txt', 'new', 'e1')

      expect(result).toEqual({ success: true, etag: 'e2' })
      expect(controller.updateCaseFileContentExchange).toHaveBeenCalledWith('c-1', {
        path: 'a.txt',
        content: 'new',
        etag: 'e1',
      })
      expect(controller.browseCaseFilesExchange).toHaveBeenCalledWith('c-1', '', 0, undefined, 'NAME')
      expect(controller.browseNamespaceFilesExchange).not.toHaveBeenCalled()
    })

    it('namespace success: calls the namespace endpoint, without an etag when none is known', async () => {
      init()
      controller.updateNamespaceFileContentExchange.mockReturnValue(of({ content: 'new', etag: 'e2', size: 3 }))
      controller.browseCaseFilesExchange.mockClear()
      controller.browseNamespaceFilesExchange.mockClear()

      const result = await service.saveContent(ExchangeFileEntryScopeEnum.NAMESPACE, 'shared.md', 'new')

      expect(result.success).toBe(true)
      expect(controller.updateNamespaceFileContentExchange).toHaveBeenCalledWith('ns-1', {
        path: 'shared.md',
        content: 'new',
      })
      expect(controller.browseNamespaceFilesExchange).toHaveBeenCalledWith('ns-1', '', 0, undefined, 'NAME')
      expect(controller.browseCaseFilesExchange).not.toHaveBeenCalled()
    })

    it('409 is a conflict, with no refresh', async () => {
      init()
      controller.updateCaseFileContentExchange.mockReturnValue(throwError(() => ({ status: 409 })))
      controller.browseCaseFilesExchange.mockClear()

      const result = await service.saveContent(ExchangeFileEntryScopeEnum.CASE, 'a.txt', 'new', 'stale')

      expect(result).toEqual({
        success: false,
        conflict: true,
        error: 'The file was modified since it was opened.',
      })
      expect(controller.browseCaseFilesExchange).not.toHaveBeenCalled()
    })

    it.each([
      [403, 'You do not have permission to edit this file.'],
      [404, 'This file no longer exists.'],
    ])('%s gives a clear message, not a conflict', async (status, message) => {
      init()
      controller.updateCaseFileContentExchange.mockReturnValue(throwError(() => ({ status })))

      const result = await service.saveContent(ExchangeFileEntryScopeEnum.CASE, 'a.txt', 'new')

      expect(result).toEqual({ success: false, conflict: false, error: message })
    })

    it('does not refresh a scope the user left while the save was in flight', async () => {
      init()
      const pending = new Subject<{ content: string; etag: string; size: number }>()
      controller.updateCaseFileContentExchange.mockReturnValue(pending)
      const result = service.saveContent(ExchangeFileEntryScopeEnum.CASE, 'a.txt', 'new')
      service.initializeForCase('ns-1', 'c-2')
      controller.browseCaseFilesExchange.mockClear()

      pending.next({ content: 'new', etag: 'e2', size: 3 })
      pending.complete()

      expect((await result).success).toBe(true)
      expect(controller.browseCaseFilesExchange).not.toHaveBeenCalled()
    })

    it('fails without a request when no scope is active', async () => {
      const result = await service.saveContent(ExchangeFileEntryScopeEnum.CASE, 'a.txt', 'new')
      expect(result).toEqual({ success: false, error: 'No active scope' })
      expect(controller.updateCaseFileContentExchange).not.toHaveBeenCalled()
    })
  })

  describe('namespace writes (admin)', () => {
    it('upload success → calls the namespace endpoint and reloads', async () => {
      init()
      controller.uploadNamespaceFileExchange.mockReturnValue(of(nsFile))
      controller.browseNamespaceFilesExchange.mockClear()
      const result = await service.uploadFile(ExchangeFileEntryScopeEnum.NAMESPACE, new File(['x'], 'shared.md'))
      expect(result.success).toBe(true)
      expect(controller.uploadNamespaceFileExchange).toHaveBeenCalledWith('ns-1', expect.any(File), undefined)
      expect(controller.browseNamespaceFilesExchange).toHaveBeenCalledWith('ns-1', '', 0, undefined, 'NAME')
    })

    it('delete success → calls the namespace endpoint and reloads', async () => {
      init()
      controller.deleteNamespaceFileExchange.mockReturnValue(of({ success: true, message: 'ok' }))
      controller.browseNamespaceFilesExchange.mockClear()
      const result = await service.deleteFile(ExchangeFileEntryScopeEnum.NAMESPACE, 'shared.md')
      expect(result.success).toBe(true)
      expect(controller.deleteNamespaceFileExchange).toHaveBeenCalledWith('ns-1', 'shared.md')
      expect(controller.browseNamespaceFilesExchange).toHaveBeenCalledWith('ns-1', '', 0, undefined, 'NAME')
    })
  })

  describe('initializeForNamespace (composer outside any case)', () => {
    it('fetches only the namespace manifest and enables canWriteNamespace on READ_WRITE', () => {
      controller.browseCaseFilesExchange.mockClear()
      controller.browseNamespaceFilesExchange.mockReturnValue(
        of(listing(ExchangeDirectoryListingCapabilityEnum.READ_WRITE, [nsFile]))
      )

      service.initializeForNamespace('ns-1')

      expect(controller.browseNamespaceFilesExchange).toHaveBeenCalledWith('ns-1', '', 0, undefined, 'NAME')
      expect(controller.browseCaseFilesExchange).not.toHaveBeenCalled()
      expect(service.canWriteNamespace()).toBe(true)
    })

    it('uploads to the namespace without any case initialised', async () => {
      controller.uploadNamespaceFileExchange.mockReturnValue(of(nsFile))

      service.initializeForNamespace('ns-1')
      const result = await service.uploadFile(ExchangeFileEntryScopeEnum.NAMESPACE, new File(['x'], 'shared.md'))

      expect(result.success).toBe(true)
      expect(controller.uploadNamespaceFileExchange).toHaveBeenCalledWith('ns-1', expect.any(File), undefined)
    })

    it('clear() then initializeForNamespace re-inits cleanly (chat to home transition)', () => {
      init()
      service.clear()
      controller.browseNamespaceFilesExchange.mockReturnValue(
        of(listing(ExchangeDirectoryListingCapabilityEnum.READ_WRITE, [nsFile]))
      )

      service.initializeForNamespace('ns-1')

      expect(service.namespaceStatus()).toBe('ready')
      expect(service.canWriteNamespace()).toBe(true)
    })
  })

  describe('refreshCase (agent file activity)', () => {
    it('keeps the current folder and entries visible while a background refresh is pending', () => {
      const initial = { ...listing(ExchangeDirectoryListingCapabilityEnum.READ_WRITE, [caseFile]), path: 'repo' }
      controller.browseCaseFilesExchange.mockReturnValue(of(initial))
      init()
      service.browseCase('repo')
      const pending = new Subject<ExchangeDirectoryListing>()
      controller.browseCaseFilesExchange.mockReturnValue(pending)

      service.refreshCase()

      expect(service.caseStatus()).toBe('ready')
      expect(service.caseBrowsePath()).toBe('repo')
      expect(service.caseFiles()).toEqual([caseFile])
      pending.next({ ...initial, entries: [caseFile, nsFile], totalEntries: 2 })
      expect(service.caseFiles()).toEqual([caseFile, nsFile])
    })

    it.each(['case', 'namespace'])('clears the previous listing when navigating to another %s folder', (scope) => {
      controller.browseCaseFilesExchange.mockReturnValue(
        of(listing(ExchangeDirectoryListingCapabilityEnum.READ_WRITE, [caseFile]))
      )
      controller.browseNamespaceFilesExchange.mockReturnValue(
        of(listing(ExchangeDirectoryListingCapabilityEnum.READ, [nsFile]))
      )
      init()
      const pending = new Subject<ExchangeDirectoryListing>()
      if (scope === 'case') {
        controller.browseCaseFilesExchange.mockReturnValue(pending)
        service.browseCase('repo/src')
        expect(service.caseStatus()).toBe('loading')
        expect(service.caseFiles()).toEqual([])
      } else {
        controller.browseNamespaceFilesExchange.mockReturnValue(pending)
        service.browseNamespace('repo/src')
        expect(service.namespaceStatus()).toBe('loading')
        expect(service.namespaceFiles()).toEqual([])
      }
    })

    it('clears a cached listing immediately when a refresh reveals revoked access', () => {
      controller.browseCaseFilesExchange.mockReturnValue(
        of(listing(ExchangeDirectoryListingCapabilityEnum.READ_WRITE, [caseFile]))
      )
      init()
      const pending = new Subject<ExchangeDirectoryListing>()
      controller.browseCaseFilesExchange.mockReturnValue(pending)
      service.refreshCase()
      pending.error({ status: 403 })
      expect(service.caseSectionVisible()).toBe(false)
      expect(service.caseFiles()).toEqual([])
      expect(service.canWriteCase()).toBe(false)
    })

    it('does not retain the previous case while loading a different case', () => {
      controller.browseCaseFilesExchange.mockReturnValue(
        of(listing(ExchangeDirectoryListingCapabilityEnum.READ_WRITE, [caseFile]))
      )
      init()
      controller.browseCaseFilesExchange.mockReturnValue(new Subject<ExchangeDirectoryListing>())
      service.initializeForCase('ns-1', 'c-2')
      expect(service.caseStatus()).toBe('loading')
      expect(service.caseFiles()).toEqual([])
    })

    it('refetches only the case manifest, leaving the read-only namespace scope untouched', () => {
      init()
      controller.browseCaseFilesExchange.mockClear()
      controller.browseNamespaceFilesExchange.mockClear()

      service.refreshCase()

      expect(controller.browseCaseFilesExchange).toHaveBeenCalledWith('c-1', '', 0, undefined, 'NAME')
      expect(controller.browseNamespaceFilesExchange).not.toHaveBeenCalled()
    })

    it('refreshNamespace refetches only the namespace manifest (agent namespace mutation)', () => {
      init()
      controller.browseCaseFilesExchange.mockClear()
      controller.browseNamespaceFilesExchange.mockClear()

      service.refreshNamespace()

      expect(controller.browseNamespaceFilesExchange).toHaveBeenCalledWith('ns-1', '', 0, undefined, 'NAME')
      expect(controller.browseCaseFilesExchange).not.toHaveBeenCalled()
    })

    it('refreshManifest still refetches both scopes', () => {
      init()
      controller.browseCaseFilesExchange.mockClear()
      controller.browseNamespaceFilesExchange.mockClear()

      service.refreshManifest()

      expect(controller.browseCaseFilesExchange).toHaveBeenCalledWith('c-1', '', 0, undefined, 'NAME')
      expect(controller.browseNamespaceFilesExchange).toHaveBeenCalledWith('ns-1', '', 0, undefined, 'NAME')
    })
  })
  describe('directory navigation', () => {
    it.each([ExchangeFileEntryScopeEnum.CASE, ExchangeFileEntryScopeEnum.NAMESPACE])(
      'loads later pages and preserves them on a background refresh for %s',
      (scope) => {
        const browse =
          scope === ExchangeFileEntryScopeEnum.CASE
            ? controller.browseCaseFilesExchange
            : controller.browseNamespaceFilesExchange
        browse.mockImplementation((_id: string, path: string, page: number) =>
          of({
            ...listing(ExchangeDirectoryListingCapabilityEnum.READ, [{ ...caseFile, path: `file-${page}.txt` }]),
            path,
            page,
            totalEntries: 2,
            hasMore: page === 0,
          })
        )
        init()
        service.loadMore(scope)
        const files = scope === ExchangeFileEntryScopeEnum.CASE ? service.caseFiles : service.namespaceFiles
        const more = scope === ExchangeFileEntryScopeEnum.CASE ? service.caseHasMore : service.namespaceHasMore
        expect(files().map((file) => file.path)).toEqual(['file-0.txt', 'file-1.txt'])
        expect(more()).toBe(false)
        if (scope === ExchangeFileEntryScopeEnum.CASE) service.refreshCase()
        else service.refreshNamespace()
        expect(files()).toHaveLength(2)
        if (scope === ExchangeFileEntryScopeEnum.CASE) service.browseCase('new-folder')
        else service.browseNamespace('new-folder')
        expect(browse).toHaveBeenLastCalledWith(
          scope === ExchangeFileEntryScopeEnum.CASE ? 'c-1' : 'ns-1',
          'new-folder',
          0,
          undefined,
          'NAME'
        )
      }
    )

    it.each([ExchangeFileEntryScopeEnum.CASE, ExchangeFileEntryScopeEnum.NAMESPACE])(
      'returns to an authorized root when the current folder disappears in %s',
      (scope) => {
        const browse =
          scope === ExchangeFileEntryScopeEnum.CASE
            ? controller.browseCaseFilesExchange
            : controller.browseNamespaceFilesExchange
        browse.mockImplementation((_id: string, path: string) =>
          path
            ? throwError(() => ({ status: 404 }))
            : of(listing(ExchangeDirectoryListingCapabilityEnum.READ, [caseFile]))
        )
        init()
        if (scope === ExchangeFileEntryScopeEnum.CASE) service.browseCase('gone')
        else service.browseNamespace('gone')
        const status = scope === ExchangeFileEntryScopeEnum.CASE ? service.caseStatus : service.namespaceStatus
        const path = scope === ExchangeFileEntryScopeEnum.CASE ? service.caseBrowsePath : service.namespaceBrowsePath
        expect(status()).toBe('ready')
        expect(path()).toBe('')
        service.refreshManifest()
        expect(browse).toHaveBeenLastCalledWith(
          scope === ExchangeFileEntryScopeEnum.CASE ? 'c-1' : 'ns-1',
          '',
          0,
          undefined,
          'NAME'
        )
      }
    )

    it.each([403, 404])('still hides a scope when the root also refuses access with %s', (status) => {
      init()
      controller.browseCaseFilesExchange.mockImplementation((_id: string, path: string) =>
        throwError(() => ({ status: path ? 404 : status }))
      )
      service.browseCase('private')
      expect(service.caseSectionVisible()).toBe(false)
      expect(service.caseFiles()).toEqual([])
      expect(service.canWriteCase()).toBe(false)
    })

    it('cancels a pending next page on case navigation', () => {
      const pending = new Subject<ExchangeDirectoryListing>()
      controller.browseCaseFilesExchange.mockImplementation((id: string, _path: string, page: number) => {
        if (id === 'c-1' && page === 1) return pending
        return of({ ...listing(ExchangeDirectoryListingCapabilityEnum.READ, [caseFile]), hasMore: id === 'c-1' })
      })
      init()
      service.loadMore(ExchangeFileEntryScopeEnum.CASE)
      expect(service.caseLoadingMore()).toBe(true)
      service.initializeForCase('ns-1', 'c-2')
      pending.next({ ...listing(ExchangeDirectoryListingCapabilityEnum.READ, [nsFile]), page: 1 })
      expect(service.caseFiles()).toEqual([caseFile])
      expect(service.caseLoadingMore()).toBe(false)
    })
  })

  describe('sort order of the listings', () => {
    const CASE = ExchangeFileEntryScopeEnum.CASE
    const NAMESPACE = ExchangeFileEntryScopeEnum.NAMESPACE

    /** A service created after the storage was prepared, as on a page load. */
    function freshService(): ExchangeStateService {
      TestBed.resetTestingModule()
      TestBed.configureTestingModule({
        providers: [
          ExchangeStateService,
          { provide: ExchangeControllerService, useValue: controller },
          { provide: CaseWorkspaceService, useValue: workspaces },
        ],
      })
      return TestBed.inject(ExchangeStateService)
    }

    it('is by name by default, and the first load asks for it', () => {
      init()
      expect(service.caseSort()).toBe('NAME')
      expect(service.namespaceSort()).toBe('NAME')
      expect(controller.browseCaseFilesExchange).toHaveBeenLastCalledWith('c-1', '', 0, undefined, 'NAME')
    })

    it('setSort reloads page 0 of the current folder in the new order', () => {
      controller.browseCaseFilesExchange.mockImplementation((_id: string, path: string) =>
        of({ ...listing(ExchangeDirectoryListingCapabilityEnum.READ, [caseFile]), path })
      )
      init()
      service.browseCase('docs')

      service.setSort(CASE, 'MODIFIED')

      expect(service.caseSort()).toBe('MODIFIED')
      expect(controller.browseCaseFilesExchange).toHaveBeenLastCalledWith('c-1', 'docs', 0, undefined, 'MODIFIED')
      expect(service.caseBrowsePath()).toBe('docs')
    })

    it('setSort restarts from the first page, then loadMore keeps the order on every page', () => {
      controller.browseCaseFilesExchange.mockImplementation((_id: string, path: string, page: number) =>
        of({
          ...listing(ExchangeDirectoryListingCapabilityEnum.READ, [{ ...caseFile, path: `file-${page}.txt` }]),
          path,
          page,
          totalEntries: 3,
          hasMore: page < 2,
        })
      )
      init()
      service.loadMore(CASE)
      expect(service.caseFiles()).toHaveLength(2)

      service.setSort(CASE, 'MODIFIED')
      expect(controller.browseCaseFilesExchange).toHaveBeenLastCalledWith('c-1', '', 0, undefined, 'MODIFIED')
      expect(service.caseFiles().map((file) => file.path)).toEqual(['file-0.txt'])

      controller.browseCaseFilesExchange.mockClear()
      service.loadMore(CASE)
      service.loadMore(CASE)
      const calls = controller.browseCaseFilesExchange.mock.calls
      expect(calls.length).toBeGreaterThan(0)
      expect(calls.every((call) => call[4] === 'MODIFIED')).toBe(true)
      expect(service.caseFiles().map((file) => file.path)).toEqual(['file-0.txt', 'file-1.txt', 'file-2.txt'])
    })

    it('does nothing when the order does not change', () => {
      init()
      controller.browseCaseFilesExchange.mockClear()

      service.setSort(CASE, 'NAME')

      expect(controller.browseCaseFilesExchange).not.toHaveBeenCalled()
    })

    it('a case order change does not reload the namespace scope, and the orders are independent', () => {
      init()
      controller.browseCaseFilesExchange.mockClear()
      controller.browseNamespaceFilesExchange.mockClear()

      service.setSort(CASE, 'MODIFIED')

      expect(controller.browseNamespaceFilesExchange).not.toHaveBeenCalled()
      expect(service.namespaceSort()).toBe('NAME')
      service.setSort(NAMESPACE, 'MODIFIED')
      expect(controller.browseNamespaceFilesExchange).toHaveBeenLastCalledWith('ns-1', '', 0, undefined, 'MODIFIED')
      expect(controller.browseCaseFilesExchange).toHaveBeenCalledTimes(1)
    })

    it('keeps the recursive manifest, which does not depend on the order', async () => {
      init()
      controller.getCaseFilesManifestExchange.mockReturnValue(of({ files: [{ path: 'deep/a.txt' }] }))
      await firstValueFrom(service.fileManifest(CASE))
      const version = service.caseManifestVersion()

      service.setSort(CASE, 'MODIFIED')
      await firstValueFrom(service.fileManifest(CASE))

      expect(service.caseManifestVersion()).toBe(version)
      expect(controller.getCaseFilesManifestExchange).toHaveBeenCalledTimes(1)
    })

    it('is kept per scope in the local storage', () => {
      service.setSort(NAMESPACE, 'MODIFIED')

      expect(JSON.parse(localStorage.getItem('agentos.exchange.sort') as string)).toEqual({ NAMESPACE: 'MODIFIED' })
      service.setSort(CASE, 'MODIFIED')
      expect(JSON.parse(localStorage.getItem('agentos.exchange.sort') as string)).toEqual({
        NAMESPACE: 'MODIFIED',
        CASE: 'MODIFIED',
      })
    })

    it('is read from the local storage at start, and used by the first load', () => {
      localStorage.setItem('agentos.exchange.sort', JSON.stringify({ CASE: 'MODIFIED' }))
      const restored = freshService()

      expect(restored.caseSort()).toBe('MODIFIED')
      expect(restored.namespaceSort()).toBe('NAME')
      restored.initializeForCase('ns-1', 'c-1')
      expect(controller.browseCaseFilesExchange).toHaveBeenLastCalledWith('c-1', '', 0, undefined, 'MODIFIED')
      expect(controller.browseNamespaceFilesExchange).toHaveBeenLastCalledWith('ns-1', '', 0, undefined, 'NAME')
    })

    it.each([
      ['an unknown value', JSON.stringify({ CASE: 'CREATED', NAMESPACE: 42 })],
      ['a value that is not JSON', 'not json'],
      ['a stored null', 'null'],
    ])('falls back to NAME for %s', (_label, stored) => {
      localStorage.setItem('agentos.exchange.sort', stored)
      const restored = freshService()

      expect(restored.caseSort()).toBe('NAME')
      expect(restored.namespaceSort()).toBe('NAME')
    })
  })

  describe('file manager', () => {
    const CASE = ExchangeFileEntryScopeEnum.CASE
    const NAMESPACE = ExchangeFileEntryScopeEnum.NAMESPACE
    const entry = (path: string): ExchangeDirectoryEntry => ({
      path,
      name: path.split('/').pop() ?? path,
      directory: true,
    })

    describe('name helpers', () => {
      it.each([
        ['', 'Enter a name.'],
        ['   ', 'Enter a name.'],
        ['.', 'This name is not valid.'],
        ['..', 'This name is not valid.'],
        ['a/b', 'A name cannot contain / or \\.'],
        ['a\\b', 'A name cannot contain / or \\.'],
      ])('refuses %j', (name, message) => {
        expect(validateEntryName(name)).toBe(message)
      })

      it('refuses a name longer than 255 characters, accepts one of 255', () => {
        expect(validateEntryName('x'.repeat(256))).toBe('A name is limited to 255 characters.')
        expect(validateEntryName('x'.repeat(255))).toBeNull()
      })

      it.each(['docs', ' docs ', 'report v2.md', '.gitignore', 'café'])('accepts %j', (name) => {
        expect(validateEntryName(name)).toBeNull()
      })

      it('joins and splits paths without doubled or leading separators', () => {
        expect(joinEntryPath('', 'a')).toBe('a')
        expect(joinEntryPath('docs', 'a')).toBe('docs/a')
        expect(joinEntryPath('/docs/sub/', 'a')).toBe('docs/sub/a')
        expect(parentEntryPath('a')).toBe('')
        expect(parentEntryPath('docs/a.md')).toBe('docs')
        expect(parentEntryPath('docs/sub/a.md')).toBe('docs/sub')
      })
    })

    describe('upload into the folder being browsed', () => {
      it.each([
        [CASE, 'c-1', () => controller.uploadCaseFileExchange, () => service.browseCase('docs/sub')],
        [NAMESPACE, 'ns-1', () => controller.uploadNamespaceFileExchange, () => service.browseNamespace('docs/sub')],
      ])('passes the %s folder as path', async (scope, id, upload, browse) => {
        init()
        browse()
        upload().mockReturnValue(of(caseFile))

        await service.uploadFile(scope, new File(['x'], 'a.txt'))

        expect(upload()).toHaveBeenCalledWith(id, expect.any(File), 'docs/sub')
      })

      it('uses the folder it was given, whatever the folder browsed since', async () => {
        init()
        service.browseCase('other')
        controller.uploadCaseFileExchange.mockReturnValue(of(caseFile))

        await service.uploadFile(CASE, new File(['x'], 'a.txt'), 'where-the-batch-started')

        expect(controller.uploadCaseFileExchange).toHaveBeenCalledWith(
          'c-1',
          expect.any(File),
          'where-the-batch-started'
        )
      })

      it('sends no path at the root', async () => {
        init()
        controller.uploadCaseFileExchange.mockReturnValue(of(caseFile))

        await service.uploadFile(CASE, new File(['x'], 'a.txt'))

        expect(controller.uploadCaseFileExchange).toHaveBeenCalledWith('c-1', expect.any(File), undefined)
      })
    })

    describe('createFolder', () => {
      it('creates the folder inside the folder being browsed, then reloads that scope only', async () => {
        init()
        service.browseCase('docs')
        controller.createCaseFolderExchange.mockReturnValue(of(entry('docs/new')))
        controller.browseCaseFilesExchange.mockClear()
        controller.browseNamespaceFilesExchange.mockClear()

        const result = await service.createFolder(CASE, '  new  ')

        expect(result).toEqual({ success: true })
        expect(controller.createCaseFolderExchange).toHaveBeenCalledWith('c-1', { path: 'docs/new' })
        expect(controller.browseCaseFilesExchange).toHaveBeenCalledWith('c-1', 'docs', 0, undefined, 'NAME')
        expect(controller.browseNamespaceFilesExchange).not.toHaveBeenCalled()
      })

      it('creates at the root of the namespace', async () => {
        init()
        controller.createNamespaceFolderExchange.mockReturnValue(of(entry('new')))

        await service.createFolder(NAMESPACE, 'new')

        expect(controller.createNamespaceFolderExchange).toHaveBeenCalledWith('ns-1', { path: 'new' })
      })

      it('fails without a request when no scope is active', async () => {
        const result = await service.createFolder(CASE, 'x')
        expect(result).toEqual({ success: false, error: 'No active scope' })
        expect(controller.createCaseFolderExchange).not.toHaveBeenCalled()
      })
    })

    describe('rename', () => {
      it('keeps the parent folder of a file, in the case scope', async () => {
        init()
        controller.moveCaseFileExchange.mockReturnValue(of(entry('docs/b.md')))

        const result = await service.rename(CASE, 'docs/a.md', ' b.md ')

        expect(result).toEqual({ success: true })
        expect(controller.moveCaseFileExchange).toHaveBeenCalledWith('c-1', { from: 'docs/a.md', to: 'docs/b.md' })
      })

      it('renames a root item of the namespace', async () => {
        init()
        controller.moveNamespaceFileExchange.mockReturnValue(of(entry('b')))

        await service.rename(NAMESPACE, 'a', 'b')

        expect(controller.moveNamespaceFileExchange).toHaveBeenCalledWith('ns-1', { from: 'a', to: 'b' })
      })

      it('reloads only the renamed scope', async () => {
        init()
        controller.moveNamespaceFileExchange.mockReturnValue(of(entry('b')))
        controller.browseCaseFilesExchange.mockClear()
        controller.browseNamespaceFilesExchange.mockClear()

        await service.rename(NAMESPACE, 'a', 'b')

        expect(controller.browseNamespaceFilesExchange).toHaveBeenCalledTimes(1)
        expect(controller.browseCaseFilesExchange).not.toHaveBeenCalled()
      })

      it('does not reload another case when the answer comes after the user left', async () => {
        init()
        const pending = new Subject<ExchangeDirectoryEntry>()
        controller.moveCaseFileExchange.mockReturnValue(pending)
        const result = service.rename(CASE, 'a', 'b')
        service.initializeForCase('ns-1', 'c-2')
        controller.browseCaseFilesExchange.mockClear()

        pending.next(entry('b'))
        pending.complete()

        expect((await result).success).toBe(true)
        expect(controller.browseCaseFilesExchange).not.toHaveBeenCalled()
      })
    })

    describe('move', () => {
      it('moves a case item into a folder, keeping its name', async () => {
        init()
        controller.moveCaseFileExchange.mockReturnValue(of(entry('archive/a.md')))

        const result = await service.move(CASE, 'docs/a.md', 'archive')

        expect(result).toEqual({ success: true })
        expect(controller.moveCaseFileExchange).toHaveBeenCalledWith('c-1', { from: 'docs/a.md', to: 'archive/a.md' })
      })

      it('moves an item to the root of the scope', async () => {
        init()
        controller.moveCaseFileExchange.mockReturnValue(of(entry('a.md')))

        await service.move(CASE, 'docs/a.md', '')

        expect(controller.moveCaseFileExchange).toHaveBeenCalledWith('c-1', { from: 'docs/a.md', to: 'a.md' })
      })

      it('moves a namespace folder', async () => {
        init()
        controller.moveNamespaceFileExchange.mockReturnValue(of(entry('x/docs')))

        await service.move(NAMESPACE, 'docs', 'x')

        expect(controller.moveNamespaceFileExchange).toHaveBeenCalledWith('ns-1', { from: 'docs', to: 'x/docs' })
      })

      it('reloads only the scope of the move', async () => {
        init()
        controller.moveNamespaceFileExchange.mockReturnValue(of(entry('x/a')))
        controller.browseCaseFilesExchange.mockClear()
        controller.browseNamespaceFilesExchange.mockClear()

        await service.move(NAMESPACE, 'a', 'x')

        expect(controller.browseNamespaceFilesExchange).toHaveBeenCalledTimes(1)
        expect(controller.browseCaseFilesExchange).not.toHaveBeenCalled()
      })

      it('reports a name collision at the destination and does not reload', async () => {
        init()
        controller.moveCaseFileExchange.mockReturnValue(throwError(() => ({ status: 409 })))
        controller.browseCaseFilesExchange.mockClear()

        const result = await service.move(CASE, 'a.md', 'docs')

        expect(result).toEqual({ success: false, error: 'An item with this name already exists.' })
        expect(controller.browseCaseFilesExchange).not.toHaveBeenCalled()
      })

      it('shows the server reason of a folder moved into itself', async () => {
        init()
        controller.moveCaseFileExchange.mockReturnValue(
          throwError(() => ({ status: 400, error: { message: 'Invalid path: Cannot move a folder inside itself' } }))
        )

        const result = await service.move(CASE, 'docs', 'docs/sub')

        expect(result).toEqual({ success: false, error: 'Invalid path: Cannot move a folder inside itself' })
      })
    })

    describe('error messages', () => {
      it.each([
        [
          400,
          { error: { message: 'Invalid name: it must be a single, non-reserved name' } },
          'Invalid name: it must be a single, non-reserved name',
        ],
        [400, {}, 'This name is not valid.'],
        [403, {}, 'You do not have permission to change these files.'],
        [404, {}, 'This item no longer exists.'],
        [409, {}, 'An item with this name already exists.'],
        [
          409,
          { error: { message: 'An item with this name already exists: /srv/x' } },
          'An item with this name already exists.',
        ],
        [
          409,
          { error: { message: 'The workspace for this case is still being prepared.' } },
          'The workspace for this case is still being prepared.',
        ],
      ])('%s is shown as a clear message and not refreshed', async (status, extra, message) => {
        init()
        controller.moveCaseFileExchange.mockReturnValue(throwError(() => ({ status, ...extra })))
        controller.browseCaseFilesExchange.mockClear()

        const result = await service.rename(CASE, 'a', 'b')

        expect(result).toEqual({ success: false, error: message })
        expect(controller.browseCaseFilesExchange).not.toHaveBeenCalled()
      })
    })

    describe('folderSummary', () => {
      it.each([
        [CASE, 'c-1', () => controller.getCaseFolderSummaryExchange],
        [NAMESPACE, 'ns-1', () => controller.getNamespaceFolderSummaryExchange],
      ])('reads the counts of a %s folder without reloading anything', async (scope, id, summary) => {
        init()
        summary().mockReturnValue(of({ path: 'docs', files: 3, directories: 2 }))
        controller.browseCaseFilesExchange.mockClear()
        controller.browseNamespaceFilesExchange.mockClear()

        const result = await service.folderSummary(scope, 'docs')

        expect(result).toEqual({ success: true, files: 3, directories: 2 })
        expect(summary()).toHaveBeenCalledWith(id, 'docs')
        expect(controller.browseCaseFilesExchange).not.toHaveBeenCalled()
        expect(controller.browseNamespaceFilesExchange).not.toHaveBeenCalled()
      })

      it('reports why a folder cannot be inspected', async () => {
        init()
        controller.getCaseFolderSummaryExchange.mockReturnValue(
          throwError(() => ({
            status: 400,
            error: { message: 'Folder contains protected entries and cannot be deleted' },
          }))
        )

        const result = await service.folderSummary(CASE, 'repo')

        expect(result).toEqual({ success: false, error: 'Folder contains protected entries and cannot be deleted' })
      })
    })

    describe('deleteFolder', () => {
      it.each([
        [CASE, 'c-1', () => controller.deleteCaseFolderExchange],
        [NAMESPACE, 'ns-1', () => controller.deleteNamespaceFolderExchange],
      ])('deletes a %s folder then reloads that scope', async (scope, id, remove) => {
        init()
        remove().mockReturnValue(of({ success: true, message: 'Deleted 4 items' }))
        controller.browseCaseFilesExchange.mockClear()
        controller.browseNamespaceFilesExchange.mockClear()

        const result = await service.deleteFolder(scope, 'docs')

        expect(result).toEqual({ success: true })
        expect(remove()).toHaveBeenCalledWith(id, 'docs')
        const reloaded = scope === CASE ? controller.browseCaseFilesExchange : controller.browseNamespaceFilesExchange
        const untouched = scope === CASE ? controller.browseNamespaceFilesExchange : controller.browseCaseFilesExchange
        expect(reloaded).toHaveBeenCalledTimes(1)
        expect(untouched).not.toHaveBeenCalled()
      })

      it('reports a refusal and does not reload', async () => {
        init()
        controller.deleteCaseFolderExchange.mockReturnValue(throwError(() => ({ status: 403 })))
        controller.browseCaseFilesExchange.mockClear()

        const result = await service.deleteFolder(CASE, 'docs')

        expect(result).toEqual({ success: false, error: 'You do not have permission to change these files.' })
        expect(controller.browseCaseFilesExchange).not.toHaveBeenCalled()
      })
    })
  })

  describe('complete download', () => {
    it.each([ExchangeFileEntryScopeEnum.CASE, ExchangeFileEntryScopeEnum.NAMESPACE])(
      'uses the recursive manifest rather than the displayed directory for %s',
      async (scope) => {
        init()
        const manifest =
          scope === ExchangeFileEntryScopeEnum.CASE
            ? controller.getCaseFilesManifestExchange
            : controller.getNamespaceFilesManifestExchange
        const download =
          scope === ExchangeFileEntryScopeEnum.CASE
            ? controller.downloadCaseFileExchange
            : controller.downloadNamespaceFileExchange
        manifest.mockReturnValue(of({ files: [{ path: 'not-on-this-page/deep.txt' }] }))
        download.mockReturnValue(of(new Blob(['content'])))
        jest
          .spyOn(service as unknown as { saveBlob: (body: Blob | string, filename: string) => void }, 'saveBlob')
          .mockImplementation(() => undefined)
        expect(await service.downloadAll(scope)).toEqual({ success: true, failedCount: 0 })
        expect(download).toHaveBeenCalledWith(
          scope === ExchangeFileEntryScopeEnum.CASE ? 'c-1' : 'ns-1',
          'not-on-this-page/deep.txt'
        )
      }
    )

    it('keeps the original case id if navigation changes before the manifest response', async () => {
      init()
      const manifest = new Subject<{ files: { path: string }[] }>()
      controller.getCaseFilesManifestExchange.mockReturnValue(manifest)
      controller.downloadCaseFileExchange.mockReturnValue(of(new Blob(['content'])))
      jest
        .spyOn(service as unknown as { saveBlob: (body: Blob | string, filename: string) => void }, 'saveBlob')
        .mockImplementation(() => undefined)
      const result = service.downloadAll(ExchangeFileEntryScopeEnum.CASE)
      service.initializeForCase('ns-2', 'c-2')
      manifest.next({ files: [{ path: 'deep/file.txt' }] })
      manifest.complete()
      await result
      expect(controller.downloadCaseFileExchange).toHaveBeenCalledWith('c-1', 'deep/file.txt')
    })

    it('reports an incomplete download if listing the full scope fails', async () => {
      init()
      controller.getCaseFilesManifestExchange.mockReturnValue(throwError(() => ({ status: 403 })))
      expect((await service.downloadAll(ExchangeFileEntryScopeEnum.CASE)).success).toBe(false)
      expect(controller.downloadCaseFileExchange).not.toHaveBeenCalled()
    })
  })

  describe('zip archives', () => {
    const CASE = ExchangeFileEntryScopeEnum.CASE
    const NAMESPACE = ExchangeFileEntryScopeEnum.NAMESPACE

    // The listings echo the requested folder, as the server does: the browsed path comes from the answer.
    beforeEach(() => {
      archiveApi.browse.mockImplementation((_scope: string, _id: string, _archive: string, path: string) =>
        of({ ...listing(ExchangeDirectoryListingCapabilityEnum.READ_WRITE), path })
      )
      controller.browseCaseFilesExchange.mockImplementation((_id: string, path: string) =>
        of({ ...listing(ExchangeDirectoryListingCapabilityEnum.NONE), path })
      )
      controller.browseNamespaceFilesExchange.mockImplementation((_id: string, path: string) =>
        of({ ...listing(ExchangeDirectoryListingCapabilityEnum.NONE), path })
      )
    })

    describe('helpers', () => {
      it('tells a zip by its extension, whatever the case', () => {
        expect(isZipPath('docs/report.zip')).toBe(true)
        expect(isZipPath('REPORT.ZIP')).toBe(true)
        expect(isZipPath('report.zip.txt')).toBe(false)
        expect(isZipPath('zip')).toBe(false)
      })

      it('names the extraction folder after the zip', () => {
        expect(extractFolderName('docs/report.zip')).toBe('report')
        expect(extractFolderName('Bundle.ZIP')).toBe('Bundle')
      })

      it('builds the breadcrumb of an archive from the folder holding it', () => {
        expect(toBreadcrumb('sub', 'docs/report.zip')).toEqual([
          { label: 'docs', path: 'docs' },
          { label: 'report.zip', path: '', archive: 'docs/report.zip' },
          { label: 'sub', path: 'sub', archive: 'docs/report.zip' },
        ])
        expect(toBreadcrumb('', 'a.zip')).toEqual([{ label: 'a.zip', path: '', archive: 'a.zip' }])
        expect(toBreadcrumb('docs/sub', null)).toEqual([
          { label: 'docs', path: 'docs' },
          { label: 'sub', path: 'docs/sub' },
        ])
      })
    })

    describe('browsing', () => {
      it.each([
        [CASE, 'cases', 'c-1'],
        [NAMESPACE, 'namespaces', 'ns-1'],
      ] as const)('lists the archive of %s through the archive service only', (scope, segment, id) => {
        init()
        controller.browseCaseFilesExchange.mockClear()
        controller.browseNamespaceFilesExchange.mockClear()
        archiveApi.browse.mockClear()

        if (scope === CASE) service.browseCase('sub', 'docs/a.zip')
        else service.browseNamespace('sub', 'docs/a.zip')

        expect(archiveApi.browse).toHaveBeenCalledWith(segment, id, 'docs/a.zip', 'sub', 0, 'NAME')
        expect(controller.browseCaseFilesExchange).not.toHaveBeenCalled()
        expect(controller.browseNamespaceFilesExchange).not.toHaveBeenCalled()
        const archive = scope === CASE ? service.caseBrowseArchive : service.namespaceBrowseArchive
        expect(archive()).toBe('docs/a.zip')
      })

      it('keeps using the generated client without an archive', () => {
        init()
        archiveApi.browse.mockClear()
        service.browseCase('docs')
        expect(archiveApi.browse).not.toHaveBeenCalled()
        expect(controller.browseCaseFilesExchange).toHaveBeenLastCalledWith('c-1', 'docs', 0, undefined, 'NAME')
        expect(service.caseBrowseArchive()).toBeNull()
      })

      it('leaves the archive when browsing a plain folder', () => {
        init()
        service.browseCase('', 'docs/a.zip')
        service.browseCase('docs')

        expect(service.caseBrowseArchive()).toBeNull()
        expect(controller.browseCaseFilesExchange).toHaveBeenLastCalledWith('c-1', 'docs', 0, undefined, 'NAME')
      })

      it('exposes the breadcrumb of the archive', () => {
        init()
        service.browseCase('sub', 'docs/a.zip')

        expect(service.caseBreadcrumb().map((segment) => segment.label)).toEqual(['docs', 'a.zip', 'sub'])
        expect(service.caseBreadcrumb()[1].archive).toBe('docs/a.zip')
      })

      it('treats the same folder of two archives as two listings', () => {
        init()
        service.browseCase('sub', 'one.zip')
        archiveApi.browse.mockClear()
        service.browseCase('sub', 'two.zip')
        expect(archiveApi.browse).toHaveBeenCalledWith('cases', 'c-1', 'two.zip', 'sub', 0, 'NAME')
      })

      it.each([404, 400])('returns to the scope root with a message when the archive answers %s', (status) => {
        archiveApi.browse.mockReturnValue(throwError(() => ({ status })))
        controller.browseCaseFilesExchange.mockReturnValue(
          of(listing(ExchangeDirectoryListingCapabilityEnum.READ_WRITE, [caseFile]))
        )
        init()

        service.browseCase('sub', 'gone.zip')

        expect(service.caseStatus()).toBe('ready')
        expect(service.caseBrowseArchive()).toBeNull()
        expect(service.caseBrowsePath()).toBe('')
        expect(service.caseFiles()).toEqual([caseFile])
        expect(service.caseArchiveError()).toBe('This archive could not be opened.')

        service.browseCase('')
        expect(service.caseArchiveError()).toBeNull()
      })

      it('does not hide an archive failure that is not a missing or invalid archive', () => {
        archiveApi.browse.mockReturnValue(throwError(() => ({ status: 500 })))
        init()

        service.browseCase('', 'a.zip')

        expect(service.caseStatus()).toBe('error')
        expect(service.caseArchiveError()).toBeNull()
      })

      it('forgets the archive when the case changes', () => {
        init()
        service.browseCase('sub', 'a.zip')
        service.initializeForCase('ns-1', 'c-2')

        expect(service.caseBrowseArchive()).toBeNull()
        expect(service.currentDirectory(CASE)).toBe('')
      })
    })

    describe('writes', () => {
      it('uploads next to the archive, never into it', async () => {
        init()
        service.browseCase('sub', 'docs/a.zip')
        controller.uploadCaseFileExchange.mockReturnValue(of(caseFile))

        expect(service.currentDirectory(CASE)).toBe('docs')
        await service.uploadFile(CASE, new File(['x'], 'a.txt'))

        expect(controller.uploadCaseFileExchange).toHaveBeenCalledWith('c-1', expect.any(File), 'docs')
      })

      it('uploads at the root when the archive is at the root', () => {
        init()
        service.browseCase('', 'a.zip')
        expect(service.currentDirectory(CASE)).toBe('')
      })
    })

    describe('reads', () => {
      it.each([
        [CASE, 'cases', 'c-1'],
        [NAMESPACE, 'namespaces', 'ns-1'],
      ] as const)('reads an entry of an archive of %s through the archive service', (scope, segment, id) => {
        init()
        archiveApi.content.mockReturnValue(of({ content: 'hi', size: 2 }))
        archiveApi.download.mockReturnValue(of(new Blob(['png'])))

        service.getContent(scope, 'sub/n.md', 'a.zip').subscribe()
        service.getBlob(scope, 'p.png', 'a.zip').subscribe()

        expect(archiveApi.content).toHaveBeenCalledWith(segment, id, 'a.zip', 'sub/n.md')
        expect(archiveApi.download).toHaveBeenCalledWith(segment, id, 'a.zip', 'p.png')
        expect(controller.downloadCaseFileExchange).not.toHaveBeenCalled()
        expect(controller.downloadNamespaceFileExchange).not.toHaveBeenCalled()
      })

      it('reads a real file through the generated client', () => {
        init()
        const generated = { getCaseFileContentExchange: jest.fn().mockReturnValue(of({ content: 'x', size: 1 })) }
        Object.assign(controller, generated)

        service.getContent(CASE, 'a.txt').subscribe()

        expect(generated.getCaseFileContentExchange).toHaveBeenCalledWith('c-1', 'a.txt')
        expect(archiveApi.content).not.toHaveBeenCalled()
      })

      it('downloads an entry of an archive through the archive service', async () => {
        init()
        archiveApi.download.mockReturnValue(of(new Blob(['png'])))
        const save = jest
          .spyOn(service as unknown as { saveBlob: (body: Blob | string, filename: string) => void }, 'saveBlob')
          .mockImplementation(() => undefined)

        const result = await service.downloadFile(CASE, 'img/p.png', 'a.zip')

        expect(result).toEqual({ success: true })
        expect(archiveApi.download).toHaveBeenCalledWith('cases', 'c-1', 'a.zip', 'img/p.png')
        expect(save).toHaveBeenCalledWith(expect.any(Blob), 'p.png')
        expect(controller.downloadCaseFileExchange).not.toHaveBeenCalled()
      })
    })

    describe('extract', () => {
      it.each([
        [CASE, 'cases', 'c-1'],
        [NAMESPACE, 'namespaces', 'ns-1'],
      ] as const)('extracts in %s, opens the new folder and reloads', async (scope, segment, id) => {
        init()
        archiveApi.extract.mockReturnValue(of({ path: 'docs/report', name: 'report', directory: true }))
        if (scope === CASE) service.browseCase('', 'docs/report.zip')
        else service.browseNamespace('', 'docs/report.zip')
        archiveApi.browse.mockClear()
        controller.browseCaseFilesExchange.mockClear()
        controller.browseNamespaceFilesExchange.mockClear()

        const result = await service.extract(scope, 'docs/report.zip')

        expect(result).toEqual({ success: true })
        expect(archiveApi.extract).toHaveBeenCalledWith(segment, id, 'docs/report.zip')
        const archive = scope === CASE ? service.caseBrowseArchive : service.namespaceBrowseArchive
        const path = scope === CASE ? service.caseBrowsePath : service.namespaceBrowsePath
        expect(archive()).toBeNull()
        expect(path()).toBe('docs/report')
        const reloaded = scope === CASE ? controller.browseCaseFilesExchange : controller.browseNamespaceFilesExchange
        expect(reloaded).toHaveBeenCalledWith(id, 'docs/report', 0, undefined, 'NAME')
        expect(archiveApi.browse).not.toHaveBeenCalled()
      })

      it('invalidates the recursive manifest of the scope', async () => {
        init()
        archiveApi.extract.mockReturnValue(of({ path: 'report', name: 'report', directory: true }))
        const before = service.caseManifestVersion()

        await service.extract(CASE, 'report.zip')

        expect(service.caseManifestVersion()).toBeGreaterThan(before)
      })

      it.each([
        [409, undefined, 'A folder named "report" already exists.'],
        [409, 'Workspace is being prepared', 'Workspace is being prepared'],
        [
          422,
          'Archive exceeds the extraction limit of 10000 entries',
          'Archive exceeds the extraction limit of 10000 entries',
        ],
        [422, undefined, 'This archive exceeds the extraction limits.'],
        [400, 'Archive contains an unsafe entry name', 'Archive contains an unsafe entry name'],
        [400, undefined, 'This archive cannot be extracted.'],
        [403, undefined, 'You do not have permission to change these files.'],
        [404, undefined, 'This item no longer exists.'],
      ])('reports the %s answer (%s) as a message', async (status, serverMessage, expected) => {
        init()
        archiveApi.extract.mockReturnValue(
          throwError(() => ({ status, error: serverMessage ? { message: serverMessage } : undefined }))
        )
        controller.browseCaseFilesExchange.mockClear()

        const result = await service.extract(CASE, 'docs/report.zip')

        expect(result).toEqual({ success: false, error: expected })
        expect(controller.browseCaseFilesExchange).not.toHaveBeenCalled()
      })

      it('does not navigate when the user left the case before the answer', async () => {
        init()
        const answer = new Subject<ExchangeDirectoryEntry>()
        archiveApi.extract.mockReturnValue(answer)
        const pending = service.extract(CASE, 'docs/report.zip')
        service.initializeForCase('ns-1', 'c-2')
        controller.browseCaseFilesExchange.mockClear()

        answer.next({ path: 'docs/report', name: 'report', directory: true })
        answer.complete()

        expect(await pending).toEqual({ success: true })
        expect(controller.browseCaseFilesExchange).not.toHaveBeenCalled()
        expect(service.caseBrowsePath()).toBe('')
      })

      it('fails without a request when no scope is active', async () => {
        expect(await service.extract(CASE, 'a.zip')).toEqual({ success: false, error: 'No active scope' })
        expect(archiveApi.extract).not.toHaveBeenCalled()
      })
    })
  })

  describe('project files, the third scope (#2121)', () => {
    let projectApi: Record<
      | 'browse'
      | 'manifest'
      | 'content'
      | 'download'
      | 'upload'
      | 'createFolder'
      | 'move'
      | 'folderSummary'
      | 'deleteFolder'
      | 'deleteFile'
      | 'updateContent',
      jest.Mock
    >
    const projectFile: ExchangeDirectoryEntry = {
      path: 'MEMORY.md',
      name: 'MEMORY.md',
      size: 5,
      lastModified: '2026-01-03T00:00:00Z',
      directory: false,
    }

    beforeEach(() => {
      projectApi = {
        browse: jest
          .fn()
          .mockReturnValue(of(listing(ExchangeDirectoryListingCapabilityEnum.READ_WRITE, [projectFile]))),
        manifest: jest.fn(),
        content: jest.fn(),
        download: jest.fn(),
        upload: jest.fn(),
        createFolder: jest.fn(),
        move: jest.fn(),
        folderSummary: jest.fn(),
        deleteFolder: jest.fn(),
        deleteFile: jest.fn(),
        updateContent: jest.fn(),
      }
      TestBed.resetTestingModule()
      TestBed.configureTestingModule({
        providers: [
          ExchangeStateService,
          { provide: ExchangeControllerService, useValue: controller },
          { provide: CaseWorkspaceService, useValue: workspaces },
          { provide: ProjectExchangeApiService, useValue: projectApi },
        ],
      })
      service = TestBed.inject(ExchangeStateService)
    })

    it('has no project section until a project is selected', () => {
      init()

      expect(service.projectSectionVisible()).toBe(false)
      expect(projectApi.browse).not.toHaveBeenCalled()
    })

    it('lists the files of the project, with the capability the server computed', () => {
      init()
      service.selectProject('p-1')

      expect(projectApi.browse).toHaveBeenCalledWith('p-1', '', 0, undefined, 'NAME')
      expect(service.projectSectionVisible()).toBe(true)
      expect(service.projectFiles().map((file) => file.path)).toEqual(['MEMORY.md'])
      expect(service.canWriteProject()).toBe(true)
      expect(service.projectFileCount()).toBe(1)
    })

    it('does not touch the case and namespace calls', () => {
      init()
      controller.browseCaseFilesExchange.mockClear()
      controller.browseNamespaceFilesExchange.mockClear()

      service.selectProject('p-1')

      expect(controller.browseCaseFilesExchange).not.toHaveBeenCalled()
      expect(controller.browseNamespaceFilesExchange).not.toHaveBeenCalled()
    })

    it('hides the section when the server refuses the project (403/404)', () => {
      projectApi.browse.mockReturnValue(throwError(() => ({ status: 404 })))
      init()
      service.selectProject('p-1')

      expect(service.projectStatus()).toBe('forbidden')
      expect(service.projectSectionVisible()).toBe(false)
      expect(service.canWriteProject()).toBe(false)
    })

    it('is read-only for a member who cannot contribute: capability READ', () => {
      projectApi.browse.mockReturnValue(of(listing(ExchangeDirectoryListingCapabilityEnum.READ, [projectFile])))
      init()
      service.selectProject('p-1')

      expect(service.canWriteProject()).toBe(false)
      expect(service.projectSectionVisible()).toBe(true)
    })

    it('forgets the project and its files when none is selected any more', () => {
      init()
      service.selectProject('p-1')
      service.selectProject(null)

      expect(service.projectSectionVisible()).toBe(false)
      expect(service.projectId()).toBeNull()
    })

    it('starts at the root of another project, never showing the previous one', () => {
      init()
      service.selectProject('p-1')
      service.browseProject('docs')
      projectApi.browse.mockClear()

      service.selectProject('p-2')

      expect(projectApi.browse).toHaveBeenCalledWith('p-2', '', 0, undefined, 'NAME')
      expect(service.projectBrowsePath()).toBe('')
    })

    it('selecting the project already in view reloads nothing', () => {
      init()
      service.selectProject('p-1')
      projectApi.browse.mockClear()

      service.selectProject('p-1')

      expect(projectApi.browse).not.toHaveBeenCalled()
    })

    it('browses a folder of the project', () => {
      init()
      service.selectProject('p-1')
      service.browseProject('/docs/')

      expect(projectApi.browse).toHaveBeenLastCalledWith('p-1', 'docs', 0, undefined, 'NAME')
      expect(service.currentDirectory(PROJECT_SCOPE)).toBe('docs')
    })

    it('uploads into the folder being browsed, then reloads the project only', async () => {
      init()
      service.selectProject('p-1')
      service.browseProject('docs')
      projectApi.upload.mockReturnValue(of({}))
      projectApi.browse.mockClear()
      controller.browseCaseFilesExchange.mockClear()

      const result = await service.uploadFile(PROJECT_SCOPE, new File(['x'], 'a.md'))

      expect(result.success).toBe(true)
      expect(projectApi.upload).toHaveBeenCalledWith('p-1', expect.any(File), 'docs')
      expect(projectApi.browse).toHaveBeenCalled()
      expect(controller.browseCaseFilesExchange).not.toHaveBeenCalled()
      expect(service.projectUploading()).toBe(false)
    })

    it('refuses a write while no project is in view', async () => {
      init()

      const result = await service.uploadFile(PROJECT_SCOPE, new File(['x'], 'a.md'))

      expect(result).toEqual({ success: false, error: 'No active scope' })
      expect(projectApi.upload).not.toHaveBeenCalled()
    })

    it('creates, renames, moves and deletes through the project calls', async () => {
      init()
      service.selectProject('p-1')
      for (const call of ['createFolder', 'move', 'deleteFolder', 'deleteFile'] as const) {
        projectApi[call].mockReturnValue(of({}))
      }

      expect((await service.createFolder(PROJECT_SCOPE, 'notes')).success).toBe(true)
      expect(projectApi.createFolder).toHaveBeenCalledWith('p-1', { path: 'notes' })

      expect((await service.rename(PROJECT_SCOPE, 'docs/a.md', 'b.md')).success).toBe(true)
      expect(projectApi.move).toHaveBeenLastCalledWith('p-1', { from: 'docs/a.md', to: 'docs/b.md' })

      expect((await service.move(PROJECT_SCOPE, 'docs/a.md', 'archive')).success).toBe(true)
      expect(projectApi.move).toHaveBeenLastCalledWith('p-1', { from: 'docs/a.md', to: 'archive/a.md' })

      expect((await service.deleteFolder(PROJECT_SCOPE, 'old')).success).toBe(true)
      expect(projectApi.deleteFolder).toHaveBeenCalledWith('p-1', 'old')

      expect((await service.deleteFile(PROJECT_SCOPE, 'a.md')).success).toBe(true)
      expect(projectApi.deleteFile).toHaveBeenCalledWith('p-1', 'a.md')
    })

    it('reports a conflict on a rename like the other scopes', async () => {
      init()
      service.selectProject('p-1')
      projectApi.move.mockReturnValue(throwError(() => ({ status: 409 })))

      const result = await service.rename(PROJECT_SCOPE, 'a.md', 'b.md')

      expect(result).toEqual({ success: false, error: 'An item with this name already exists.' })
    })

    it('reads and saves the content of a project file, with its etag', async () => {
      init()
      service.selectProject('p-1')
      projectApi.content.mockReturnValue(of({ path: 'MEMORY.md', content: 'x' }))
      projectApi.updateContent.mockReturnValue(of({ etag: 'e2' }))

      expect((await firstValueFrom(service.getContent(PROJECT_SCOPE, 'MEMORY.md'))).content).toBe('x')
      const saved = await service.saveContent(PROJECT_SCOPE, 'MEMORY.md', 'y', 'e1')

      expect(saved).toEqual({ success: true, etag: 'e2' })
      expect(projectApi.updateContent).toHaveBeenCalledWith('p-1', { path: 'MEMORY.md', content: 'y', etag: 'e1' })
    })

    it('downloads a project file as a blob, wherever the state points at that moment', async () => {
      projectApi.download.mockReturnValue(of(new Blob(['x'])))

      const blob = await firstValueFrom(service.getBlobIn(PROJECT_SCOPE, 'p-9', 'img.png'))

      expect(blob).toBeInstanceOf(Blob)
      expect(projectApi.download).toHaveBeenCalledWith('p-9', 'img.png')
    })

    it('caches the recursive manifest of the project apart from the other scopes', async () => {
      init()
      service.selectProject('p-1')
      projectApi.manifest.mockReturnValue(of({ capability: 'READ_WRITE', files: [{ path: 'deep/a.md' }] }))

      const first = await firstValueFrom(service.fileManifest(PROJECT_SCOPE))
      await firstValueFrom(service.fileManifest(PROJECT_SCOPE))

      expect(first.map((f) => f.path)).toEqual(['deep/a.md'])
      expect(projectApi.manifest).toHaveBeenCalledTimes(1)
      expect(controller.getCaseFilesManifestExchange).not.toHaveBeenCalled()
    })

    it('keeps its own order, stored apart from the other scopes', () => {
      init()
      service.selectProject('p-1')

      service.setSort(PROJECT_SCOPE, 'MODIFIED')

      expect(service.projectSort()).toBe('MODIFIED')
      expect(service.caseSort()).toBe('NAME')
      expect(projectApi.browse).toHaveBeenLastCalledWith('p-1', '', 0, undefined, 'MODIFIED')
      expect(JSON.parse(localStorage.getItem('agentos.exchange.sort') ?? '{}')).toEqual({ PROJECT: 'MODIFIED' })
    })

    it('answers per scope what a file of that scope needs, never mixing the namespace in', () => {
      controller.browseNamespaceFilesExchange.mockReturnValue(
        of(listing(ExchangeDirectoryListingCapabilityEnum.READ, [nsFile]))
      )
      init()
      service.selectProject('p-1')

      expect(service.statusOf(PROJECT_SCOPE)).toBe('ready')
      expect(service.canWriteIn(PROJECT_SCOPE)).toBe(true)
      expect(service.canWriteIn(ExchangeFileEntryScopeEnum.NAMESPACE)).toBe(false)
      expect(service.filesOf(PROJECT_SCOPE).map((f) => f.path)).toEqual(['MEMORY.md'])
      expect(service.filesOf(ExchangeFileEntryScopeEnum.NAMESPACE).map((f) => f.path)).toEqual(['shared.md'])
      expect(service.browseUnavailableOf(PROJECT_SCOPE)).toBe(false)
    })

    it('masks the project once its access is denied, until it is revalidated', () => {
      init()
      service.selectProject('p-1')

      service.denyManifestAccess(PROJECT_SCOPE)

      expect(service.browseUnavailableOf(PROJECT_SCOPE)).toBe(true)
      expect(service.statusOf(PROJECT_SCOPE)).toBe('error')
      expect(service.canWriteIn(PROJECT_SCOPE)).toBe(false)
    })

    it('clear() leaves the project alone: it follows the URL, not the case', () => {
      init()
      service.selectProject('p-1')

      service.clear()

      expect(service.projectId()).toBe('p-1')
      expect(service.projectSectionVisible()).toBe(true)
    })
  })
})
