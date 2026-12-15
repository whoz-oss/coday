import { provideHttpClient } from '@angular/common/http'
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing'
import { TestBed } from '@angular/core/testing'
import { FactoryStore, SHOW_DESTROYED_STORAGE_KEY } from './factory.store'
import { UsageSummary, WorkflowUsage } from './models'
import { EVENT_SOURCE_FACTORY } from './sse.service'

type Listener = (event: MessageEvent) => void

/** Minimal in-memory `EventSource` double (jsdom has no implementation). */
class FakeEventSource {
  static instances: FakeEventSource[] = []

  onopen: ((event: Event) => void) | null = null
  onerror: ((event: Event) => void) | null = null
  closed = false
  private readonly listeners = new Map<string, Listener[]>()

  constructor(readonly url: string) {
    FakeEventSource.instances.push(this)
  }

  addEventListener(type: string, listener: Listener): void {
    const bucket = this.listeners.get(type) ?? []
    bucket.push(listener)
    this.listeners.set(type, bucket)
  }

  close(): void {
    this.closed = true
  }

  emit(type: string, data: string): void {
    for (const listener of this.listeners.get(type) ?? []) listener({ data } as MessageEvent)
  }
}

const startedAt = '2026-09-30T16:00:00.000Z'

const snapshot = {
  workflowId: 'wf-1',
  namespaceId: 'ns-1',
  revision: 2,
  relations: { rootWorkflowId: 'wf-1', ticket: 'ABC-1' },
  projection: {
    schemaVersion: '2',
    title: 'Real workflow',
    status: 'running',
    steps: [
      {
        id: 'plan',
        name: 'plan',
        status: 'completed',
        responsibility: { kind: 'agent', name: 'planner' },
        startedAt,
        durationMs: 30_000,
      },
      {
        id: 'build',
        name: 'build',
        status: 'running',
        responsibility: { kind: 'code' },
        startedAt,
        durationMs: 60_000,
      },
    ],
  },
}

/** Build a minimal workflow snapshot with a distinct identity. */
function snapshotFor(workflowId: string, namespaceId: string, title: string, status = 'running'): unknown {
  return {
    workflowId,
    namespaceId,
    relations: { rootWorkflowId: workflowId, ticket: `T-${workflowId}` },
    projection: { schemaVersion: '2', title, status, steps: [] },
  }
}

const USAGE_SUMMARY_URL = '/api/factory/usage/summary'

/** One workflow of a usage summary: figures plus the status/lifecycle the freeze rule reads. */
interface UsageEntry {
  id: string
  cost?: number
  unknownCostCount?: number
  totalTokens?: number
  status?: string
  lifecycle?: 'active' | 'removed'
  /** Listed in the states and in `unavailableWorkflowIds` but absent from `byWorkflow`. */
  unavailable?: boolean
}

describe('FactoryStore', () => {
  let store: FactoryStore
  let http: HttpTestingController

  function setupStore(): void {
    FakeEventSource.instances = []
    localStorage.clear()
    TestBed.configureTestingModule({
      providers: [
        provideHttpClient(),
        provideHttpClientTesting(),
        {
          provide: EVENT_SOURCE_FACTORY,
          useValue: (url: string) => new FakeEventSource(url) as unknown as EventSource,
        },
      ],
    })
    store = TestBed.inject(FactoryStore)
    http = TestBed.inject(HttpTestingController)
  }

  beforeEach(setupStore)

  afterEach(() => http.verify({ ignoreCancelled: true }))

  function flushEmptyHumanWaits(id: string): void {
    http.expectOne((r) => r.url.endsWith(`/${id}/human-waits`)).flush({ data: { waits: [], unreadableCaseIds: [] } })
  }

  function flushNamespaces(items: unknown = []): void {
    http.expectOne((r) => r.url === '/api/agentos/api/namespaces').flush({ data: items })
  }

  /** Answers the one open usage-summary request of `namespaceId` with the given per-workflow entries. */
  function flushUsageSummary(namespaceId: string, entries: UsageEntry[] = []): void {
    const byWorkflow: Record<string, WorkflowUsage> = {}
    const workflowStates: UsageSummary['workflowStates'] = {}
    const unavailableWorkflowIds: string[] = []
    const total = { cost: 0, unknownCostCount: 0, totalTokens: 0, inputTokens: 0, outputTokens: 0 }
    for (const entry of entries) {
      const status = entry.status ?? 'running'
      const lifecycle = entry.lifecycle ?? 'active'
      workflowStates[entry.id] = { status, lifecycle }
      if (entry.unavailable) {
        unavailableWorkflowIds.push(entry.id)
        continue
      }
      const usage: WorkflowUsage = {
        cost: entry.cost ?? 0,
        unknownCostCount: entry.unknownCostCount ?? 0,
        totalTokens: entry.totalTokens ?? 0,
        inputTokens: 0,
        outputTokens: 0,
        removed: lifecycle === 'removed',
        status,
      }
      byWorkflow[entry.id] = usage
      total.cost += usage.cost
      total.unknownCostCount += usage.unknownCostCount
      total.totalTokens += usage.totalTokens
    }
    const summary: UsageSummary = {
      namespaceId,
      observedAt: '2026-09-30T16:02:00.000Z',
      total,
      byWorkflow,
      unavailableWorkflowIds,
      workflowStates,
    }
    http
      .expectOne((r) => r.url === USAGE_SUMMARY_URL && r.params.get('namespaceId') === namespaceId)
      .flush({ data: summary })
  }

  describe('remembered Destroyed toggle', () => {
    function freshStore(): { store: FactoryStore; http: HttpTestingController } {
      http.match(() => true)
      TestBed.resetTestingModule()
      TestBed.configureTestingModule({
        providers: [
          provideHttpClient(),
          provideHttpClientTesting(),
          {
            provide: EVENT_SOURCE_FACTORY,
            useValue: (url: string) => new FakeEventSource(url) as unknown as EventSource,
          },
        ],
      })
      return { store: TestBed.inject(FactoryStore), http: TestBed.inject(HttpTestingController) }
    }

    it('defaults to false and restores only true', () => {
      expect(store.showDestroyed()).toBe(false)
      localStorage.setItem(SHOW_DESTROYED_STORAGE_KEY, 'true')
      const enabled = freshStore()
      expect(enabled.store.showDestroyed()).toBe(true)
      enabled.http.match(() => true)
      localStorage.setItem(SHOW_DESTROYED_STORAGE_KEY, 'false')
      const disabled = freshStore()
      expect(disabled.store.showDestroyed()).toBe(false)
      disabled.http.match(() => true)
    })

    it('remembers and forgets changes', () => {
      store.setShowDestroyed(true)
      expect(store.showDestroyed()).toBe(true)
      expect(localStorage.getItem(SHOW_DESTROYED_STORAGE_KEY)).toBe('true')
      store.setShowDestroyed(false)
      expect(store.showDestroyed()).toBe(false)
      expect(localStorage.getItem(SHOW_DESTROYED_STORAGE_KEY)).toBeNull()
      http.match(() => true)
    })

    it('keeps working when storage throws', () => {
      const get = jest.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
        throw new Error('denied')
      })
      const set = jest.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
        throw new Error('denied')
      })
      try {
        const fresh = freshStore()
        expect(fresh.store.showDestroyed()).toBe(false)
        expect(() => fresh.store.setShowDestroyed(true)).not.toThrow()
        expect(fresh.store.showDestroyed()).toBe(true)
        fresh.http.match(() => true)
      } finally {
        get.mockRestore()
        set.mockRestore()
      }
    })
  })

  describe('remembered workstream', () => {
    const STORAGE_KEY = 'factory-cockpit.selected-namespace'

    /** A store created after the storage was prepared, as on a fresh visit. */
    function freshStore(): { store: FactoryStore; http: HttpTestingController } {
      http.match(() => true)
      TestBed.resetTestingModule()
      TestBed.configureTestingModule({
        providers: [
          provideHttpClient(),
          provideHttpClientTesting(),
          {
            provide: EVENT_SOURCE_FACTORY,
            useValue: (url: string) => new FakeEventSource(url) as unknown as EventSource,
          },
        ],
      })
      return { store: TestBed.inject(FactoryStore), http: TestBed.inject(HttpTestingController) }
    }

    function answerNamespaces(target: HttpTestingController): void {
      target
        .expectOne((r) => r.url === '/api/agentos/api/namespaces')
        .flush({
          data: [
            { namespaceId: 'ns-a', name: 'Alpha' },
            { namespaceId: 'ns-b', name: 'Beta' },
          ],
        })
    }

    it('remembers a selection made in the Workstreams selector and forgets it for All workstreams', () => {
      store.selectNamespace('ns-a', { remember: true })
      expect(localStorage.getItem(STORAGE_KEY)).toBe('ns-a')
      store.selectNamespace(null, { remember: true })
      expect(localStorage.getItem(STORAGE_KEY)).toBeNull()
      http.match(() => true)
    })

    it('does not remember a programmatic selection', () => {
      store.selectNamespace('ns-a')
      expect(localStorage.getItem(STORAGE_KEY)).toBeNull()
      http.match(() => true)
    })

    it('restores the remembered workstream on a fresh visit', () => {
      localStorage.setItem(STORAGE_KEY, 'ns-b')
      const fresh = freshStore()
      answerNamespaces(fresh.http)

      expect(fresh.store.selectedNamespaceId()).toBe('ns-b')
      const requests = fresh.http.match((r) => r.url === '/api/factory/workflows')
      expect(requests).toHaveLength(2)
      expect(requests.every((request) => request.request.params.get('namespaceId') === 'ns-b')).toBe(true)
    })

    it('ignores and clears a remembered workstream that is no longer accessible', () => {
      localStorage.setItem(STORAGE_KEY, 'ns-gone')
      const fresh = freshStore()
      answerNamespaces(fresh.http)

      expect(fresh.store.selectedNamespaceId()).toBeNull()
      expect(localStorage.getItem(STORAGE_KEY)).toBeNull()
      fresh.http.match(() => true)
    })

    it('lets a deep link win: a remembered workstream never cancels or clears the run it opened', () => {
      localStorage.setItem(STORAGE_KEY, 'ns-a')
      const fresh = freshStore()
      // Cold load of /sessions/wf-deep?namespaceId=ns-b: the run is selected before the namespaces answer.
      fresh.store.selectSession('wf-deep', 'ns-b')
      const detail = fresh.http.expectOne((r) => r.url === '/api/factory/workflows/wf-deep')
      expect(detail.request.params.get('namespaceId')).toBe('ns-b')

      answerNamespaces(fresh.http)

      // The restore is skipped: the detail request survives, nothing is selected, the stored value is kept.
      expect(detail.cancelled).toBe(false)
      expect(fresh.store.selectedNamespaceId()).toBeNull()
      expect(fresh.store.costScopeNamespaceId()).toBe('ns-b')
      expect(fresh.store.costScopeLabel()).toBe('Beta')
      expect(localStorage.getItem(STORAGE_KEY)).toBe('ns-a')
      expect(FakeEventSource.instances).toHaveLength(0)

      detail.flush({ data: snapshotFor('wf-deep', 'ns-b', 'Deep link') })
      expect(fresh.store.session('wf-deep')?.id).toBe('wf-deep')
      fresh.http.match(() => true)
    })

    it('switches an explicit selection to the deep-linked namespace without remembering it', () => {
      const fresh = freshStore()
      fresh.store.selectNamespace('ns-a', { remember: true })
      answerNamespaces(fresh.http)
      fresh.store.selectSession('wf-deep', 'ns-b')
      expect(fresh.store.selectedNamespaceId()).toBe('ns-b')
      expect(fresh.store.costScopeNamespaceId()).toBe('ns-b')
      expect(fresh.store.costScopeLabel()).toBe('Beta')
      expect(localStorage.getItem(STORAGE_KEY)).toBe('ns-a')
      fresh.http.match(() => true)
    })

    it('still restores the remembered workstream when no run is selected', () => {
      localStorage.setItem(STORAGE_KEY, 'ns-a')
      const fresh = freshStore()
      answerNamespaces(fresh.http)
      expect(fresh.store.selectedNamespaceId()).toBe('ns-a')
      expect(localStorage.getItem(STORAGE_KEY)).toBe('ns-a')
      fresh.http.match(() => true)
    })

    it('stays on All workstreams when nothing is remembered', () => {
      const fresh = freshStore()
      answerNamespaces(fresh.http)
      expect(fresh.store.selectedNamespaceId()).toBeNull()
      fresh.http.match(() => true)
    })

    it('tolerates an unavailable storage', () => {
      const get = jest.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
        throw new Error('denied')
      })
      const set = jest.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
        throw new Error('denied')
      })
      try {
        const fresh = freshStore()
        answerNamespaces(fresh.http)
        expect(fresh.store.selectedNamespaceId()).toBeNull()
        expect(() => fresh.store.selectNamespace('ns-a', { remember: true })).not.toThrow()
        expect(fresh.store.selectedNamespaceId()).toBe('ns-a')
        fresh.http.match(() => true)
      } finally {
        get.mockRestore()
        set.mockRestore()
      }
    })
  })

  describe('run relaunch', () => {
    it('loads relaunch context from the scoped detail', () => {
      flushNamespaces()
      let context: unknown
      store.loadRelaunchContext('wf-1', 'ns-1').subscribe((value) => (context = value))
      const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf-1')
      expect(request.request.params.get('namespaceId')).toBe('ns-1')
      request.flush({ data: { ...snapshot, state: 'existing' } })
      expect(context).toEqual(expect.objectContaining({ workflowId: 'wf-1', title: 'Real workflow', ticket: 'ABC-1' }))
    })

    it('reports a removed source instead of loading an empty context', () => {
      flushNamespaces()
      let error: unknown
      store.loadRelaunchContext('wf-1', 'ns-1').subscribe({ error: (value) => (error = value) })
      http.expectOne((r) => r.url === '/api/factory/workflows/wf-1').flush({ data: { state: 'removed' } })
      expect(error).toEqual(expect.objectContaining({ code: 'WORKFLOW_REMOVED' }))
    })

    it('propagates the result and refreshes on success', () => {
      flushInitialWorkflows([snapshot])
      flushEnrichment()
      let result: unknown
      store.relaunchRun('wf-1', {}, 'key').subscribe((value) => (result = value))
      const request = http.expectOne((r) => r.url.endsWith('/wf-1/relaunch'))
      request.flush({ data: { workflowId: 'new', namespaceId: 'ns-1', sourceWorkflowId: 'wf-1' } })
      expect(result).toEqual(expect.objectContaining({ workflowId: 'new' }))
      flushRunEnrichment('wf-1', false)
      flushInitialWorkflows([])
    })

    it('propagates a backend error and rejects a missing namespace', () => {
      flushNamespaces()
      let missing: unknown
      store.relaunchRun('missing', {}, 'key').subscribe({ error: (error) => (missing = error) })
      expect(missing).toEqual(expect.objectContaining({ code: 'NAMESPACE_UNAVAILABLE' }))
      let failure: unknown
      store.relaunchRun('wf-1', {}, 'key', 'ns-1').subscribe({ error: (error) => (failure = error) })
      http
        .expectOne((r) => r.url.endsWith('/wf-1/relaunch'))
        .flush({ error: { code: 'WORKFLOW_REMOVED', message: 'Removed' } }, { status: 409, statusText: 'Conflict' })
      expect(failure).toEqual(expect.objectContaining({ code: 'WORKFLOW_REMOVED' }))
    })
  })

  describe('run rename', () => {
    it('puts the new name through PUT /title and refreshes the authoritative state', () => {
      flushInitialWorkflows([snapshot])
      flushEnrichment()

      store.renameRun('wf-1', '  Fix the login redirect  ')
      expect(store.renamingRunId()).toBe('wf-1')

      const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf-1/title')
      expect(request.request.method).toBe('PUT')
      expect(request.request.body).toEqual({ namespaceId: 'ns-1', title: 'Fix the login redirect' })
      request.flush({ data: { workflowId: 'wf-1', namespaceId: 'ns-1', title: 'Fix the login redirect' } })
      expect(store.renamingRunId()).toBeNull()
      expect(store.renameFeedback()).toBeNull()

      flushRunEnrichment('wf-1', false)
      flushInitialWorkflows([])
    })

    it('keeps the failure message for the run it targets and does not refresh', () => {
      flushInitialWorkflows([snapshot])
      flushEnrichment()

      store.renameRun('wf-1', 'New name')
      http
        .expectOne((r) => r.url === '/api/factory/workflows/wf-1/title')
        .flush(
          { error: { code: 'INVALID_LIFECYCLE_TRANSITION', message: 'The run was removed.' } },
          { status: 400, statusText: 'Bad Request' }
        )

      expect(store.renamingRunId()).toBeNull()
      expect(store.renameFeedback()).toEqual({ workflowId: 'wf-1', message: 'The run was removed.' })
      http.expectNone((r) => r.url === '/api/factory/workflows')
    })

    it('sends nothing for a blank name or while another rename is in flight', () => {
      flushInitialWorkflows([snapshot])
      flushEnrichment()

      store.renameRun('wf-1', '   ')
      http.expectNone((r) => r.url.endsWith('/title'))

      store.renameRun('wf-1', 'One')
      store.renameRun('wf-1', 'Two')
      const requests = http.match((r) => r.url.endsWith('/wf-1/title'))
      expect(requests).toHaveLength(1)
      requests[0]!.flush({ data: {} })
      flushRunEnrichment('wf-1', false)
      flushInitialWorkflows([])
    })
  })

  it('loads all accessible namespaces by default over one shared SSE connection and one summary each', () => {
    flushNamespaces([
      { namespaceId: 'ns-a', name: 'Alpha' },
      { namespaceId: 'ns-b', name: 'Beta' },
    ])
    const requests = http.match((r) => r.url === '/api/factory/workflows')
    expect(requests).toHaveLength(4)
    expect(new Set(requests.map((r) => r.request.params.get('namespaceId')))).toEqual(new Set(['ns-a', 'ns-b']))
    requests.forEach((r) => r.flush({ data: { items: [] } }))
    expect(store.selectedNamespaceId()).toBeNull()
    // All mode opens ONE stream carrying every mapped namespace, not one per namespace.
    expect(FakeEventSource.instances).toHaveLength(1)
    expect(FakeEventSource.instances[0]?.url).toBe('/api/factory/workflows/stream?namespaceId=ns-a&namespaceId=ns-b')
    flushUsageSummary('ns-a')
    flushUsageSummary('ns-b')
  })

  it('cancels the previous namespace requests and ignores late responses', () => {
    flushNamespaces([
      { namespaceId: 'ns-a', name: 'Alpha' },
      { namespaceId: 'ns-b', name: 'Beta' },
    ])
    http.match((r) => r.url === '/api/factory/workflows').forEach((r) => r.flush({ data: { items: [] } }))
    flushUsageSummary('ns-a')
    flushUsageSummary('ns-b')
    store.selectNamespace('ns-a')
    const stale = http.match((r) => r.url === '/api/factory/workflows' && r.params.get('namespaceId') === 'ns-a')
    expect(stale).toHaveLength(2)
    const alphaSource = FakeEventSource.instances.at(-1)
    expect(alphaSource?.url).toBe('/api/factory/workflows/stream?namespaceId=ns-a')
    expect(alphaSource?.closed).toBe(false)

    store.selectNamespace('ns-b')
    expect(stale.every((request) => request.cancelled)).toBe(true)
    // The previous concrete source is closed and the live one is the ns-b stream (no fixed indexes: the All-mode
    // stream and the ns-a stream came before it).
    expect(alphaSource?.closed).toBe(true)
    const betaSource = FakeEventSource.instances.at(-1)
    expect(betaSource).not.toBe(alphaSource)
    expect(betaSource?.url).toBe('/api/factory/workflows/stream?namespaceId=ns-b')
    expect(betaSource?.closed).toBe(false)
    expect(FakeEventSource.instances.filter((source) => !source.closed)).toEqual([betaSource])

    const current = http.match((r) => r.url === '/api/factory/workflows' && r.params.get('namespaceId') === 'ns-b')
    current.find((r) => r.request.params.get('state') === 'active')?.flush({ data: { items: [] } })
    current.find((r) => r.request.params.get('state') === 'removed')?.flush({ data: { items: [] } })
    flushUsageSummary('ns-b')
    expect(store.selectedNamespaceId()).toBe('ns-b')
    expect(store.runs()).toEqual([])
  })

  it('distinguishes an empty mapped workstream from the documented missing-mapping error', () => {
    store.selectNamespace('ns-a')
    flushNamespaces([{ namespaceId: 'ns-a', name: 'Alpha' }])
    const requests = http.match((r) => r.url === '/api/factory/workflows' && !r.params.has('unused'))
    requests.find((r) => r.request.params.get('state') === 'active')?.flush({ data: { items: [] } })
    requests.find((r) => r.request.params.get('state') === 'removed')?.flush({ data: { items: [] } })
    flushUsageSummary('ns-a')
    expect(store.workstreamMappingMissing()).toBe(false)

    store.selectNamespace(null)
    store.selectNamespace('ns-a')
    const missing = http.match((r) => r.url === '/api/factory/workflows').filter((r) => !r.cancelled)
    missing[0]?.flush(
      { error: { code: 'WORKFLOW_NOT_FOUND', message: 'No workstream is mapped to the requested namespace.' } },
      { status: 404, statusText: 'Not Found' }
    )
    expect(store.workstreamMappingMissing()).toBe(true)
    expect(FakeEventSource.instances.at(-1)?.closed).toBe(true)
    for (const request of missing.slice(1)) if (!request.cancelled) request.flush({ data: { items: [] } })
  })

  /**
   * Selects a namespace when none is, answers the namespaces, the active/removed lists and, for the namespace this
   * call selected, its usage summary (`usage` entries, none by default: every run is then unavailable). Pass
   * `'manual'` when the test answers the summary itself. A later call on an already selected namespace issues no
   * summary request, so none is answered.
   */
  function flushInitialWorkflows(
    items: unknown[] = [],
    removed: unknown[] = [],
    namespaces: unknown = [],
    usage: UsageEntry[] | 'manual' = []
  ): void {
    const pendingNamespaces = http.match((r) => r.url === '/api/agentos/api/namespaces')
    const firstNamespace = items
      .map((item) => (item as { namespaceId?: string } | null)?.namespaceId)
      .find((value): value is string => typeof value === 'string' && value.length > 0)
    const selectsNamespace = !store.selectedNamespaceId()
    if (selectsNamespace) store.selectNamespace(firstNamespace ?? 'ns-1')
    for (const request of pendingNamespaces) request.flush({ data: namespaces })
    const activeRequest = http.expectOne(
      (r) => r.url === '/api/factory/workflows' && r.params.get('state') === 'active'
    )
    const removedRequest = http.expectOne(
      (r) => r.url === '/api/factory/workflows' && r.params.get('state') === 'removed'
    )
    activeRequest.flush({ data: { namespaceId: store.selectedNamespaceId(), state: 'active', items } })
    removedRequest.flush({ data: { namespaceId: store.selectedNamespaceId(), state: 'removed', items: removed } })
    const namespaceId = store.selectedNamespaceId()
    if (selectsNamespace && namespaceId && usage !== 'manual') flushUsageSummary(namespaceId, usage)
  }

  function ensureNamespaceSelected(namespaceId = 'ns-1'): void {
    const pendingNamespaces = http.match((r) => r.url === '/api/agentos/api/namespaces')
    const selectsNamespace = !store.selectedNamespaceId()
    if (selectsNamespace) store.selectNamespace(namespaceId)
    for (const request of pendingNamespaces) request.flush({ data: [{ namespaceId, name: namespaceId }] })
    if (selectsNamespace) flushUsageSummary(namespaceId)
  }

  function flushEnrichment(
    metrics: unknown = { workflowId: 'wf-1' },
    interactions: unknown = { workflowId: 'wf-1', items: [] },
    attempts: unknown = { workflowId: 'wf-1', data: [] },
    actions: unknown = { allowedActions: [], blockers: [] }
  ): void {
    store.selectSession('wf-1')
    const flushBatch = (): boolean => {
      http.expectOne((r) => r.url.endsWith('/wf-1/timing')).flush({ data: { workflowId: 'wf-1', startedAt } })
      http.expectOne((r) => r.url.endsWith('/wf-1/evidence')).flush({ data: { workflowId: 'wf-1', items: [] } })
      const metricsRequest = http.expectOne((r) => r.url.endsWith('/wf-1/metrics'))
      metricsRequest.flush({ data: metrics })
      http.expectOne((r) => r.url.endsWith('/wf-1/interactions')).flush({ data: interactions })
      http.expectOne((r) => r.url.endsWith('/wf-1/attempts')).flush(attempts as unknown as any)
      http.expectOne((r) => r.url.endsWith('/wf-1/actions')).flush({ data: actions })
      http.expectOne((r) => r.url.endsWith('/wf-1/agent-questions')).flush({ data: [] })
      const detail = metricsRequest.request.params.has('includeCaseCosts')
      if (detail) flushEmptyHumanWaits('wf-1')
      return detail
    }
    if (!flushBatch()) expect(flushBatch()).toBe(true)
  }

  /** Flush the 7 enrichment requests issued for an arbitrary active run. */
  function flushRunEnrichment(wfId: string, select = true): void {
    ensureNamespaceSelected()
    if (select) store.selectSession(wfId)
    const flushBatch = (): boolean => {
      http.expectOne((r) => r.url.endsWith(`/${wfId}/timing`)).flush({ data: { workflowId: wfId, startedAt } })
      http.expectOne((r) => r.url.endsWith(`/${wfId}/evidence`)).flush({ data: { workflowId: wfId, items: [] } })
      const metrics = http.expectOne((r) => r.url.endsWith(`/${wfId}/metrics`))
      metrics.flush({ data: { workflowId: wfId } })
      http.expectOne((r) => r.url.endsWith(`/${wfId}/interactions`)).flush({ data: { workflowId: wfId, items: [] } })
      http.expectOne((r) => r.url.endsWith(`/${wfId}/attempts`)).flush({ data: [] })
      http.expectOne((r) => r.url.endsWith(`/${wfId}/actions`)).flush({ data: { allowedActions: [], blockers: [] } })
      http.expectOne((r) => r.url.endsWith(`/${wfId}/agent-questions`)).flush({ data: [] })
      const detail = metrics.request.params.has('includeCaseCosts')
      if (detail) flushEmptyHumanWaits(wfId)
      return detail
    }
    const detail = flushBatch()
    if (select && !detail) expect(flushBatch()).toBe(true)
  }

  describe('stable dashboard refresh (#1705)', () => {
    const metrics = { realCost: { cost: 2.5, unknownCostCount: 2, liveTokens: 321 } }

    beforeEach(() => {
      // Running durations are legitimate card changes; hold time fixed when
      // asserting that otherwise identical responses preserve references.
      jest.spyOn(Date, 'now').mockReturnValue(Date.parse('2026-09-30T16:02:00.000Z'))
    })

    afterEach(() => jest.restoreAllMocks())

    function overview(items: unknown[], removed: unknown[] = [], reverse = false): void {
      const requests = http.match((r) => r.url === '/api/factory/workflows')
      expect(requests.length).toBeGreaterThan(0)
      for (const request of reverse ? requests.reverse() : requests) {
        const source = request.request.params.get('state') === 'active' ? items : removed
        const ns = request.request.params.get('namespaceId')
        request.flush({
          data: { items: source.filter((item) => (item as { namespaceId: string }).namespaceId === ns) },
        })
      }
    }

    function enrich(id: string, cost: unknown = metrics): void {
      http.expectOne((r) => r.url.endsWith(`/${id}/timing`)).flush({ data: { startedAt } })
      http.expectOne((r) => r.url.endsWith(`/${id}/evidence`)).flush({ data: { items: [] } })
      http.expectOne((r) => r.url.endsWith(`/${id}/metrics`)).flush({ data: cost })
      http.expectOne((r) => r.url.endsWith(`/${id}/interactions`)).flush({ data: { items: [] } })
      http.expectOne((r) => r.url.endsWith(`/${id}/attempts`)).flush({ data: [] })
      http.expectOne((r) => r.url.endsWith(`/${id}/actions`)).flush({ data: { allowedActions: [], blockers: [] } })
      http.expectOne((r) => r.url.endsWith(`/${id}/agent-questions`)).flush({ data: [] })
    }

    function start(items: unknown[] = [snapshot]): void {
      flushNamespaces([
        { namespaceId: 'ns-1', name: 'Alpha' },
        { namespaceId: 'ns-2', name: 'Beta' },
      ])
      overview(items)
      for (const item of items) enrich((item as { workflowId: string }).workflowId)
      // The summary is the only cost source: every run starts with the known figures 2.5 / 2 unknown / 321 tokens,
      // and no later metrics or list refresh can move them (only a summary reload can).
      for (const namespaceId of ['ns-1', 'ns-2']) {
        flushUsageSummary(
          namespaceId,
          items
            .filter((item) => (item as { namespaceId: string }).namespaceId === namespaceId)
            .map((item) => knownUsage(item))
        )
      }
    }

    function knownUsage(item: unknown): UsageEntry {
      const { workflowId, projection } = item as { workflowId: string; projection: { status: string } }
      return { id: workflowId, cost: 2.5, unknownCostCount: 2, totalTokens: 321, status: projection.status }
    }

    it.each(['overview-first', 'enrichment-first'])(
      'keeps positive costs and all references for identical %s responses',
      (order) => {
        start()
        const runs = store.runs()
        const groups = store.workstreams()
        const costs = store.costs()
        expect(costs.costUsd).toBe(2.5)
        expect(costs.unknownCostCount).toBe(2)

        store.refresh()
        const list = (): void => overview([JSON.parse(JSON.stringify(snapshot))])
        const details = (): void => enrich('wf-1', JSON.parse(JSON.stringify(metrics)))
        for (const respond of order === 'overview-first' ? [list, details] : [details, list]) {
          respond()
          expect(store.runs()).toBe(runs)
          expect(store.runs()[0]).toBe(runs[0])
          expect(store.workstreams()).toBe(groups)
          expect(store.workstreams()[0]?.runs).toBe(groups[0]?.runs)
          expect(store.costs()).toBe(costs)
        }
      }
    )

    it.each(['overview-first', 'enrichment-first'])(
      'merges a changed projection but keeps the frozen cost against independent metrics in %s order',
      (order) => {
        start()
        const costs = store.costs()
        const changed = { ...snapshot, revision: 3, projection: { ...snapshot.projection, title: 'Fresh title' } }
        store.refresh()
        const list = (): void => overview([changed])
        const details = (): void => enrich('wf-1', { realCost: { cost: 4, unknownCostCount: 0, totalTokens: 400 } })
        for (const respond of order === 'overview-first' ? [list, details] : [details, list]) {
          respond()
          expect(store.costs().costUsd).toBeGreaterThan(0)
        }
        expect(store.runs()[0]?.title).toBe('Fresh title')
        expect(store.runs()[0]?.run?.workflow).toBe('Fresh title')
        // Metrics-only changes cannot move the aggregate: cost, unknown count and tokens stay the summary's.
        expect(store.costs()).toBe(costs)
        expect(store.costs().costUsd).toBe(2.5)
        expect(store.costs().unknownCostCount).toBe(2)
        expect(store.runs()[0]?.costUsd).toBe(2.5)
        expect(store.runs()[0]?.tokens).toBe(321)
      }
    )

    it('changes the aggregate only through a summary reload after a run finished', () => {
      jest.useFakeTimers({ now: Date.parse('2026-09-30T16:02:00.000Z') })
      try {
        start()
        const runs = store.runs()
        expect(store.costs().costUsd).toBe(2.5)

        FakeEventSource.instances
          .at(-1)!
          .emit(
            'workflow-run-finished',
            JSON.stringify({ workflowId: 'wf-1', namespaceId: 'ns-1', status: 'completed' })
          )
        // Nothing moves before the debounce elapses, and no request is issued meanwhile.
        jest.advanceTimersByTime(1999)
        http.expectNone((r) => r.url === USAGE_SUMMARY_URL)
        expect(store.costs().costUsd).toBe(2.5)

        jest.advanceTimersByTime(1)
        flushUsageSummary('ns-1', [{ id: 'wf-1', cost: 4, totalTokens: 400, status: 'completed' }])
        expect(store.costs().costUsd).toBe(4)
        expect(store.costs().unknownCostCount).toBe(0)
        expect(store.runs()[0]).not.toBe(runs[0])
        expect(store.runs()[0]?.tokens).toBe(400)
      } finally {
        jest.useRealTimers()
      }
    })

    it('changes only the affected card and group for overview and enrichment updates', () => {
      const second = snapshotFor('wf-2', 'ns-1', 'Second')
      const third = snapshotFor('wf-3', 'ns-2', 'Third')
      start([snapshot, second, third])
      const runs = store.runs()
      const groups = store.workstreams()
      const costs = store.costs()
      const changed = { ...snapshot, projection: { ...snapshot.projection, title: 'Changed' } }

      store.refresh()
      overview([changed, second, third])
      expect(store.costs()).toBe(costs)
      expect(store.runs()[0]).not.toBe(runs[0])
      expect(store.runs()[1]).toBe(runs[1])
      expect(store.runs()[2]).toBe(runs[2])
      expect(store.workstreams()[0]).not.toBe(groups[0])
      expect(store.workstreams()[1]).toBe(groups[1])
      expect(store.workstreams()[1]?.runs).toBe(groups[1]?.runs)
      const afterOverview = store.runs()
      enrich('wf-1', { realCost: { cost: 0, unknownCostCount: 0, totalTokens: 0 } })
      expect(store.runs()[0]).not.toBe(afterOverview[0])
      // Metrics never move the displayed figures: the summary's frozen values stay on the card.
      expect(store.runs()[0]?.costUsd).toBe(2.5)
      expect(store.runs()[0]?.tokens).toBe(321)
      expect(store.runs()[0]?.run?.unknownCostCount).toBe(2)
      enrich('wf-2')
      enrich('wf-3')
      expect(store.runs()[1]).toBe(runs[1])
      expect(store.runs()[2]).toBe(runs[2])
      expect(store.workstreams()[1]).toBe(groups[1])
      expect(store.costs()).toBe(costs)
      expect(store.costs().costUsd).toBe(7.5)
    })

    it('accepts status, order, additions, removals and destroyed transitions without resetting costs', () => {
      const second = snapshotFor('wf-2', 'ns-1', 'Second')
      start([snapshot, second])
      const original = store.runs()[0]
      const failed = {
        ...snapshot,
        projection: {
          ...snapshot.projection,
          status: 'failed',
          steps: snapshot.projection.steps.map((step) => ({ ...step, status: 'failed' })),
        },
      }
      store.refresh()
      overview([second, failed])
      expect(store.runs().map((run) => run.id)).toEqual(['wf-2', 'wf-1'])
      expect(store.runs()[1]).not.toBe(original)
      expect(store.runs()[1]?.status).toBe('failed')
      // The fresh failure projection must not clear costs while metrics are pending.
      expect(store.runs()[1]?.costUsd).toBe(2.5)
      expect(store.runs()[1]?.run?.unknownCostCount).toBe(2)
      expect(store.costs().costUsd).toBe(5)
      expect(store.costs().unknownCostCount).toBe(4)
      enrich('wf-1')
      enrich('wf-2')

      store.refresh()
      overview([second], [failed])
      enrich('wf-1') // in flight before the removed list arrived
      enrich('wf-2')
      expect(store.destroyedRuns()[0]?.status).toBe('destroyed')
      expect(store.destroyedRuns()[0]?.costUsd).toBe(2.5)
      // Removed runs stay counted in the aggregate (wf-2 + removed wf-1).
      expect(store.costs().costUsd).toBe(5)
      store.showDestroyed.set(true)
      expect(store.visibleRuns()).toHaveLength(2)

      const added = snapshotFor('wf-3', 'ns-2', 'Added')
      store.refresh()
      overview([second, added])
      enrich('wf-2')
      enrich('wf-3')
      expect(store.runs().map((run) => run.id)).toEqual(['wf-2', 'wf-3'])
      expect(store.session('wf-1')).toBeUndefined()
      expect(store.workstreams().map((group) => group.namespaceId)).toEqual(['ns-1', 'ns-2'])
    })

    it('preserves source namespace order and references when responses finish in reverse order', () => {
      const second = snapshotFor('wf-2', 'ns-2', 'Second')
      start([snapshot, second])
      const runs = store.runs()
      const groups = store.workstreams()
      const costs = store.costs()
      expect(runs.map((run) => run.id)).toEqual(['wf-1', 'wf-2'])

      store.refresh()
      overview([snapshot, second], [], true)
      expect(store.runs()).toBe(runs)
      expect(store.workstreams()).toBe(groups)
      expect(store.costs()).toBe(costs)
      enrich('wf-2')
      enrich('wf-1')
      expect(store.runs()).toBe(runs)
      expect(store.workstreams()).toBe(groups)
      expect(store.costs()).toBe(costs)
    })

    it('updates only the active card as time advances, retaining completed cards and cost totals', () => {
      const completed = {
        ...snapshot,
        workflowId: 'wf-done',
        namespaceId: 'ns-2',
        projection: {
          ...snapshot.projection,
          status: 'completed',
          steps: snapshot.projection.steps.map((step) => ({ ...step, status: 'completed' })),
        },
      }
      start([snapshot, completed])
      const runs = store.runs()
      const groups = store.workstreams()
      const costs = store.costs()
      expect(runs[0]?.status).toBe('working')
      expect(runs[1]?.run?.status).toBe('succeeded')

      // A changed displayed duration is legitimate, not a refresh artefact.
      jest.spyOn(Date, 'now').mockReturnValue(Date.parse('2026-09-30T16:02:15.000Z'))
      store.refresh()
      overview([snapshot, completed])
      const active = store.runs()[0]
      expect(active).not.toBe(runs[0])
      expect(active?.durationSec).toBe((runs[0]?.durationSec ?? 0) + 15)
      expect(store.runs()[1]).toBe(runs[1])
      expect(store.workstreams()[0]).not.toBe(groups[0])
      expect(store.workstreams()[1]).toBe(groups[1])
      expect(store.costs()).toBe(costs)

      enrich('wf-1')
      enrich('wf-done')
      expect(store.runs()[0]).toBe(active)
      expect(store.runs()[1]).toBe(runs[1])
      expect(store.workstreams()[1]).toBe(groups[1])
      expect(store.costs()).toBe(costs)
    })

    it('retains group run arrays on catalogue-only changes and ignores revision-only changes', () => {
      start()
      const runs = store.runs()
      const groups = store.workstreams()
      store.refresh()
      overview([{ ...snapshot, revision: 99 }])
      enrich('wf-1')
      expect(store.runs()).toBe(runs)
      expect(store.workstreams()).toBe(groups)

      store.namespaces.set(new Map([['ns-1', 'Renamed']]))
      const renamed = store.workstreams()
      expect(renamed).not.toBe(groups)
      expect(renamed[0]?.title).toBe('Renamed')
      expect(renamed[0]?.runs).toBe(groups[0]?.runs)
      store.namespaces.set(new Map([['ns-1', 'Renamed']]))
      expect(store.workstreams()).toBe(renamed)
    })

    it('does not reuse cached costs or cards across namespace switches', () => {
      start()
      const old = store.runs()[0]
      store.selectNamespace('ns-2')
      const other = { ...snapshot, namespaceId: 'ns-2' }
      overview([other])
      expect(store.runs()[0]).not.toBe(old)
      expect(store.runs()[0]?.namespaceId).toBe('ns-2')
      // Not enriched yet: analytics are unavailable, never a false zero.
      expect(store.costs().costUsd).toBeNull()
      enrich('wf-1', { realCost: { cost: 0, unknownCostCount: 0, totalTokens: 0 } })
      expect(store.costs().costUsd).toBeNull()
      flushUsageSummary('ns-2', [{ id: 'wf-1', cost: 0, unknownCostCount: 0, totalTokens: 0 }])
      expect(store.costs().costUsd).toBe(0)
    })
  })

  // ---------------------------------------------------------------------------
  // Derivation from the real active workflows
  // ---------------------------------------------------------------------------

  it('starts with no runs before any real workflow is loaded', () => {
    flushInitialWorkflows()

    expect(store.runs()).toEqual([])
    expect(store.activeRuns()).toEqual([])
    expect(store.workstreams()).toEqual([])
    expect(store.costs()).toEqual({
      inProgress: 0,
      costUsd: 0,
      unknownCostCount: 0,
      totalTokens: 0,
      unknownTokenCount: 0,
    })
  })

  it('loads bounded enrichment for every visible run so cards and detail share truth', () => {
    flushInitialWorkflows([snapshot, snapshotFor('wf-2', 'ns-1', 'Second')])

    expect(store.runs()).toHaveLength(2)
    flushRunEnrichment('wf-1', false)
    flushRunEnrichment('wf-2', false)
  })

  it('reconstructs the same enriched card state after a fresh store reload', () => {
    flushInitialWorkflows([snapshot])
    flushRunEnrichment('wf-1', false)
    const first = store.runs()[0]?.run

    // Simulate authoritative reload through the public refresh path.
    store.refresh()
    flushInitialWorkflows([snapshot])
    flushRunEnrichment('wf-1', false)
    const reloaded = store.runs()[0]?.run

    expect(reloaded?.status).toBe(first?.status)
    expect(reloaded?.phases.map((phase) => phase.status)).toEqual(first?.phases.map((phase) => phase.status))
    expect(reloaded?.costUsd).toBe(first?.costUsd)
  })

  it('does not duplicate fetches when selecting a run; other runs only get their bounded overview enrichment', () => {
    flushInitialWorkflows([snapshot, snapshotFor('wf-2', 'ns-1', 'Second')])

    // Only a single overview batch is in flight; the detail read follows it once.
    store.selectSession('wf-1')
    const overview = http.match((r) => r.url.includes('/wf-1/'))
    expect(overview.filter((req) => req.request.url.endsWith('/metrics'))).toHaveLength(1)
    expect(overview.every((req) => !req.request.params.has('includeCaseCosts'))).toBe(true)
    expect(overview.some((req) => req.request.url.endsWith('/human-waits'))).toBe(false)
    overview.forEach((req) => req.flush({ data: [] }))
    const detail = http.match((r) => r.url.includes('/wf-1/'))
    expect(detail.filter((req) => req.request.params.get('includeCaseCosts') === 'true')).toHaveLength(1)
    expect(detail.filter((req) => req.request.url.endsWith('/human-waits'))).toHaveLength(1)
    detail.forEach((req) => req.flush({ data: [] }))
    http.expectNone((request) => request.url.includes('/wf-1/'))

    // wf-2 only owns its single overview enrichment; selecting wf-1 added nothing.
    flushRunEnrichment('wf-2', false)
    http.expectNone((request) => request.url.includes('/wf-2/'))

    expect(store.session('wf-1')?.id).toBe('wf-1')
  })

  it.each([true, false])('bounds retries for a terminal run with cached open waits (recovers: %s)', (recovers) => {
    http.match(() => true)
    TestBed.resetTestingModule()
    jest.useFakeTimers()
    try {
      setupStore()
      const terminal = {
        ...snapshot,
        createdAt: startedAt,
        projection: { ...snapshot.projection, status: 'completed', steps: [] },
      }
      flushInitialWorkflows([terminal])
      const isWaits = (r: import('@angular/common/http').HttpRequest<unknown>) => r.url.endsWith('/wf-1/human-waits')
      const wait = {
        questionEventId: 'q',
        caseId: 'case',
        attemptId: 'a',
        attemptNumber: 1,
        stepId: 'plan',
        agentName: 'Architect',
        questionType: 'FREE_TEXT',
        question: 'Choose',
        startedAt,
        state: 'waiting',
      }
      const flushOtherReads = () =>
        http.match((r) => r.url.includes('/wf-1/') && !isWaits(r)).forEach((req) => req.flush({ data: [] }))
      const respond = (waits: (typeof wait)[]) =>
        http.expectOne(isWaits).flush({ data: { waits, unreadableCaseIds: [] } })
      flushOtherReads()
      store.selectSession('wf-1')
      respond([wait])
      flushOtherReads()
      expect(store.session('wf-1')?.status).toBe('succeeded')
      FakeEventSource.instances
        .at(-1)
        ?.emit('workflow-projection-updated', JSON.stringify({ workflowId: 'wf-1', namespaceId: 'ns-1' }))
      http.expectOne(isWaits).flush({}, { status: 503, statusText: 'Unavailable' })
      flushOtherReads()
      http.match((r) => r.url === '/api/factory/workflows').forEach((req) => req.flush({ data: { items: [terminal] } }))
      for (let i = 1; i < (recovers ? 2 : 15); i += 1) {
        jest.advanceTimersByTime(Math.min(2000 * 2 ** (i - 1), 60_000))
        http.expectOne(isWaits).flush({}, { status: 503, statusText: 'Unavailable' })
        flushOtherReads()
        expect(store.session('wf-1')?.humanWaits).toEqual([wait])
      }
      if (recovers) {
        jest.advanceTimersByTime(4000)
        respond([{ ...wait, state: 'interrupted' }])
        flushOtherReads()
        expect(store.session('wf-1')?.humanWaits?.[0]?.state).toBe('interrupted')
      }
      jest.advanceTimersByTime(60_000)
      http.expectNone(isWaits)
    } finally {
      store.ngOnDestroy()
      jest.useRealTimers()
    }
  })

  it('keeps and freezes the last known open wait when detail history fails', () => {
    flushInitialWorkflows([snapshot])
    flushRunEnrichment('wf-1', false)
    const wait = {
      questionEventId: 'q',
      caseId: 'case',
      attemptId: 'a',
      attemptNumber: 1,
      stepId: 'plan',
      agentName: 'Architect',
      questionType: 'FREE_TEXT',
      question: 'Choose',
      startedAt,
      state: 'waiting',
    }
    const read = (failed: boolean): void => {
      store.selectSession('wf-1')
      const request = http.expectOne((r) => r.url.endsWith('/wf-1/human-waits'))
      if (failed) request.flush({}, { status: 503, statusText: 'Unavailable' })
      else request.flush({ data: { waits: [wait], unreadableCaseIds: [] } })
      http.match((r) => r.url.includes('/wf-1/')).forEach((req) => req.flush({ data: [] }))
    }
    const block = () =>
      store
        .session('wf-1')
        ?.lanes.flatMap((lane) => lane.blocks)
        .find((b) => b.waitId === 'q')
    read(false)
    expect(block()?.waitUnconfirmed).toBeUndefined()
    read(true)
    expect(store.session('wf-1')?.humanWaits).toEqual([wait])
    expect(block()?.waitUnconfirmed).toBe(true)
    read(false)
    expect(block()?.waitUnconfirmed).toBeUndefined()
  })

  it('retains detail case costs across unflagged metrics and failed detail reads', () => {
    flushInitialWorkflows([snapshot])
    flushRunEnrichment('wf-1', false)
    const caseCosts = { 'case-1': { cost: 1.5, unknownCostCount: 1, totalTokens: 10 } }
    function detailRead(payload: object | null, fail = false): void {
      store.selectSession('wf-1')
      const metrics = http.expectOne((r) => r.url.endsWith('/wf-1/metrics'))
      expect(metrics.request.params.get('includeCaseCosts')).toBe('true')
      if (fail) metrics.flush({}, { status: 503, statusText: 'Unavailable' })
      else metrics.flush({ data: { caseCosts: payload } })
      http.match((r) => r.url.includes('/wf-1/')).forEach((req) => req.flush({ data: [] }))
    }
    detailRead(null, true)
    expect(store.session('wf-1')?.caseCostsByCaseId).toBeNull()
    detailRead(caseCosts)
    expect(store.session('wf-1')?.caseCostsByCaseId).toEqual(caseCosts)
    detailRead(null, true)
    expect(store.session('wf-1')?.caseCostsByCaseId).toEqual(caseCosts)
    store.clearSessionSelection('wf-1')
    store.refresh()
    flushInitialWorkflows([snapshot])
    flushRunEnrichment('wf-1', false)
    expect(store.session('wf-1')?.caseCostsByCaseId).toEqual(caseCosts)
    detailRead(null, true)
    expect(store.session('wf-1')?.caseCostsByCaseId).toEqual(caseCosts)
    detailRead(null)
    expect(store.session('wf-1')?.caseCostsByCaseId).toBeNull()
  })

  it('coalesces overview enrichment bursts per workflow with one trailing refresh', () => {
    flushInitialWorkflows([snapshot])
    const first = http.match((request) => request.url.includes('/wf-1/'))
    const source = FakeEventSource.instances[0]
    source?.emit('workflow-projection-updated', JSON.stringify({ workflowId: 'wf-1', revision: 3 }))
    source?.emit('workflow-projection-updated', JSON.stringify({ workflowId: 'wf-1', revision: 4 }))
    // While the first enrichment is in flight the burst must NOT start a duplicate.
    expect(http.match((request) => request.url.endsWith('/wf-1/evidence'))).toHaveLength(0)
    first.forEach((request) => request.flush({ data: [] }))
    // Once it completes, the whole burst collapses into exactly ONE trailing refresh.
    const trailing = http.match((request) => request.url.includes('/wf-1/'))
    expect(trailing.filter((request) => request.request.url.endsWith('/evidence'))).toHaveLength(1)
    trailing.forEach((request) => request.flush({ data: [] }))

    // Drain the overview reloads the burst triggered (one in flight + one trailing).
    flushInitialWorkflows([snapshot])
    flushInitialWorkflows([snapshot])
    expect(http.match((request) => request.url.endsWith('/wf-1/evidence'))).toHaveLength(0)
  })

  it('coalesces same-run SSE bursts without cancelling the active detail and runs one trailing refresh', () => {
    flushInitialWorkflows([snapshot])
    store.selectSession('wf-1')
    const firstRequests = http.match((request) => request.url.includes('/wf-1/'))
    const firstEvidence = firstRequests.find((request) => request.request.url.endsWith('/evidence'))
    const source = FakeEventSource.instances[0]

    source?.emit('workflow-projection-updated', JSON.stringify({ workflowId: 'wf-1', revision: 3 }))
    source?.emit('workflow-projection-updated', JSON.stringify({ workflowId: 'wf-1', revision: 4 }))
    source?.emit('workflow-projection-updated', JSON.stringify({ workflowId: 'wf-1', revision: 5 }))

    // The burst must neither cancel the active detail nor start a duplicate while it is in flight.
    expect(firstEvidence?.cancelled).toBe(false)
    expect(http.match((request) => request.url.endsWith('/wf-1/evidence'))).toHaveLength(0)
    firstRequests.forEach((request) => request.flush({ data: [] }))

    const trailingRequests = http.match((request) => request.url.includes('/wf-1/'))
    expect(trailingRequests.filter((request) => request.request.url.endsWith('/evidence'))).toHaveLength(1)
    trailingRequests.forEach((request) => request.flush({ data: [] }))

    flushInitialWorkflows([snapshot])
    flushInitialWorkflows([snapshot])
    expect(http.match((request) => request.url.endsWith('/wf-1/evidence'))).toHaveLength(0)
  })

  it('cancels A detail when switching to B and prevents late A overwrite', () => {
    flushInitialWorkflows([snapshot, snapshotFor('wf-2', 'ns-1', 'Second')])

    store.selectSession('wf-1')
    const oldEvidence = http.expectOne((request) => request.url.endsWith('/wf-1/evidence'))
    store.selectSession('wf-2')

    expect(oldEvidence.cancelled).toBe(true)
    // Every other wf-1 request is cancelled too (drained: verify() counts cancelled-but-unflushed ones).
    const oldRequests = http.match((request) => request.url.includes('/wf-1/'))
    expect(oldRequests.length).toBeGreaterThan(0)
    expect(oldRequests.every((request) => request.cancelled)).toBe(true)
    http.expectOne((r) => r.url.endsWith('/wf-2/timing')).flush({ data: { workflowId: 'wf-2', startedAt } })
    http.expectOne((r) => r.url.endsWith('/wf-2/evidence')).flush({ data: { workflowId: 'wf-2', items: [] } })
    http.expectOne((r) => r.url.endsWith('/wf-2/metrics')).flush({ data: { workflowId: 'wf-2' } })
    http.expectOne((r) => r.url.endsWith('/wf-2/interactions')).flush({ data: { items: [] } })
    http.expectOne((r) => r.url.endsWith('/wf-2/attempts')).flush({ data: [] })
    http.expectOne((r) => r.url.endsWith('/wf-2/actions')).flush({ data: { allowedActions: [], blockers: [] } })
    http.expectOne((r) => r.url.endsWith('/wf-2/agent-questions')).flush({ data: [] })
    flushRunEnrichment('wf-2', false)
    expect(store.session('wf-2')?.id).toBe('wf-2')
  })

  it('cancels selected detail requests when leaving the session', () => {
    flushInitialWorkflows([snapshot])
    store.selectSession('wf-1')
    const requests = http.match((request) => request.url.includes('/wf-1/'))
    const evidence = requests.find((request) => request.request.url.endsWith('/evidence'))

    store.clearSessionSelection('wf-1')

    expect(evidence?.cancelled).toBe(true)
    expect(requests.every((request) => request.cancelled)).toBe(true)
  })

  it('updates the affected card from enriched SSE state without corrupting another run', () => {
    const second = snapshotFor('wf-2', 'ns-1', 'Second')
    flushInitialWorkflows([snapshot, second])
    flushRunEnrichment('wf-1', false)
    flushRunEnrichment('wf-2', false)

    FakeEventSource.instances[0]?.emit(
      'workflow-projection-updated',
      JSON.stringify({ workflowId: 'wf-1', namespaceId: 'ns-1' })
    )
    const failed = {
      ...snapshot,
      projection: {
        ...snapshot.projection,
        status: 'failed',
        steps: [
          { ...snapshot.projection.steps[0], status: 'completed' },
          { ...snapshot.projection.steps[1], status: 'failed' },
          { id: 'deploy', status: 'pending', responsibility: { kind: 'code' } },
        ],
      },
    }
    flushInitialWorkflows([failed, second])
    flushRunEnrichment('wf-1', false)

    expect(store.runs().find((run) => run.id === 'wf-1')?.run?.cardState).toBe('failed')
    expect(
      store
        .runs()
        .find((run) => run.id === 'wf-1')
        ?.run?.phases.map((phase) => phase.status)
    ).toEqual(['done', 'failed', 'pending'])
    expect(store.runs().find((run) => run.id === 'wf-2')?.title).toBe('Second')
  })

  it('does not refresh selected detail for an unrelated targeted SSE event', () => {
    flushInitialWorkflows([snapshot, snapshotFor('wf-2', 'ns-2', 'Second')])
    flushEnrichment()

    FakeEventSource.instances[0]?.emit(
      'workflow-projection-updated',
      JSON.stringify({ workflowId: 'wf-2', namespaceId: 'other-ns' })
    )

    http.expectNone((request) => request.url === '/api/factory/workflows')
    http.expectNone((request) => request.url.includes('/wf-1/'))
  })

  it('derives one FactoryRun per active workflow, from the real snapshot fields', () => {
    flushInitialWorkflows([snapshot])
    flushEnrichment()

    expect(store.runs()).toHaveLength(1)
    const [run] = store.runs()
    if (!run) throw new Error('expected one derived run')

    expect(run.id).toBe('wf-1')
    expect(run.title).toBe('Real workflow')
    expect(run.project).toBe('ns-1')
    expect(run.namespaceId).toBe('ns-1')
    expect(run.ticket).toBe('ABC-1')
    expect(run.branch).toBe('ABC-1')
    expect(run.status).toBe('working')
    expect(run.run?.id).toBe('wf-1')
    expect(run.run?.workflow).toBe('Real workflow')
    expect(run.run?.status).toBe('running')
  })

  it('maps the top-level createdAt from the snapshot to run.createdAt', () => {
    const withCreatedAt = { ...snapshot, createdAt: '2026-09-30T16:00:00.000Z' }
    flushInitialWorkflows([withCreatedAt])
    flushEnrichment()

    expect(store.runs()[0]?.createdAt).toBe('2026-09-30T16:00:00.000Z')
  })

  it('leaves run.createdAt absent when the snapshot has no createdAt field', () => {
    flushInitialWorkflows([snapshot])
    flushEnrichment()

    expect(store.runs()[0]?.createdAt).toBeUndefined()
  })

  it('drops an unparseable createdAt value silently', () => {
    const withBadDate = { ...snapshot, createdAt: 'not-a-date' }
    flushInitialWorkflows([withBadDate])
    flushEnrichment()

    expect(store.runs()[0]?.createdAt).toBeUndefined()
  })

  it('sorts visibleRuns by createdAt descending, unknowns last', () => {
    const older = {
      ...snapshot,
      workflowId: 'wf-older',
      createdAt: '2026-09-01T10:00:00.000Z',
      projection: { ...snapshot.projection, title: 'Older workflow', workflowId: 'wf-older' },
    }
    const newer = {
      ...snapshot,
      workflowId: 'wf-newer',
      createdAt: '2026-09-30T16:00:00.000Z',
      projection: { ...snapshot.projection, title: 'Newer workflow', workflowId: 'wf-newer' },
    }
    const noDate = {
      ...snapshot,
      workflowId: 'wf-nodate',
      projection: { ...snapshot.projection, title: 'No date workflow', workflowId: 'wf-nodate' },
    }
    flushInitialWorkflows([older, newer, noDate])

    const titles = store.visibleRuns().map((run) => run.title)
    expect(titles).toEqual(['Newer workflow', 'Older workflow', 'No date workflow'])

    // Drain the bounded overview enrichment started for each visible run.
    for (const id of ['wf-older', 'wf-newer', 'wf-nodate']) flushRunEnrichment(id, false)
  })

  it('maps an idle/pending workflow state onto an idle run', () => {
    // A genuinely pending workflow: no step has started. A running step would, rightly,
    // make the enriched card 'working' (cards share the detail's derived truth).
    const idle = {
      ...snapshot,
      projection: {
        ...snapshot.projection,
        status: 'pending',
        steps: snapshot.projection.steps.map((step) => ({
          id: step.id,
          name: step.name,
          status: 'pending',
          responsibility: step.responsibility,
        })),
      },
    }
    flushInitialWorkflows([idle])
    flushEnrichment()

    expect(store.runs()[0]?.status).toBe('idle')
  })

  it('keeps the active and visible lists consistent and toggles with showDestroyed', () => {
    flushInitialWorkflows([snapshot])
    flushEnrichment()

    expect(store.visibleRuns()).toHaveLength(store.activeRuns().length)
    expect(store.visibleRuns()[0]?.title).toBe(store.activeRuns()[0]?.title)
    expect(store.destroyedRuns()).toEqual([])

    store.showDestroyed.set(true)
    expect(store.visibleRuns()).toHaveLength(store.runs().length)
  })

  // ---------------------------------------------------------------------------
  // Workstreams grouping (namespaceId)
  // ---------------------------------------------------------------------------

  it('groups runs into workstreams strictly by namespaceId', () => {
    flushInitialWorkflows(
      [snapshotFor('wf-a', 'ns-a', 'Run A'), snapshotFor('wf-b', 'ns-a', 'Run B')],
      [],
      [
        { namespaceId: 'ns-a', name: 'Alpha' },
        { namespaceId: 'ns-b', name: 'Beta' },
      ]
    )
    flushRunEnrichment('wf-a')
    flushRunEnrichment('wf-b')

    const workstreams = store.workstreams()
    expect(workstreams.map((ws) => ws.namespaceId)).toEqual(['ns-a'])
    expect(workstreams[0]?.title).toBe('Alpha')
    expect(workstreams[0]?.runs.map((r) => r.id)).toEqual(['wf-a', 'wf-b'])
  })

  it('keeps homonym namespace titles in distinct workstreams (never grouped by title)', () => {
    flushInitialWorkflows(
      [snapshotFor('wf-a', 'ns-a', 'Run A'), snapshotFor('wf-b', 'ns-a', 'Run B')],
      [],
      [
        { namespaceId: 'ns-a', name: 'Same name' },
        { namespaceId: 'ns-b', name: 'Same name' },
      ]
    )
    flushRunEnrichment('wf-a')
    flushRunEnrichment('wf-b')

    const workstreams = store.workstreams()
    expect(workstreams).toHaveLength(1)
    expect(workstreams[0]?.title).toBe('Same name')
    expect(workstreams[0]?.namespaceId).toBe('ns-a')
  })

  it('does not enrich a malformed run without a namespaceId', () => {
    const orphan = {
      workflowId: 'wf-orphan',
      relations: { rootWorkflowId: 'wf-orphan', ticket: 'T-orphan' },
      projection: { schemaVersion: '2', title: 'Orphan run', status: 'running', steps: [] },
    }
    flushInitialWorkflows([orphan])
    http.expectNone((request) => request.url.includes('/wf-orphan/'))

    const [workstream] = store.workstreams()
    expect(workstream?.namespaceId).toBe('unassigned')
    expect(workstream?.title).toBe('No namespace')
    expect(workstream?.runs.map((run) => run.id)).toEqual(['wf-orphan'])
    expect(workstream?.runs[0]?.namespaceId).toBeUndefined()
    expect(workstream?.runs[0]?.status).toBe('working')
    const runs = store.runs()

    store.refresh()
    flushInitialWorkflows([orphan])
    http.expectNone((request) => request.url.includes('/wf-orphan/'))
    expect(store.runs()[0]?.status).toBe('working')
    expect(store.runs()).toBe(runs)
    expect(store.workstreams()[0]).toBe(workstream)
  })

  it('falls back to the namespace id as title when the catalogue is empty', () => {
    flushInitialWorkflows([snapshotFor('wf-a', 'ns-unknown', 'Run A')])
    flushRunEnrichment('wf-a')

    expect(store.workstreams()[0]?.title).toBe('ns-unknown')
  })

  it('scopes a deep-linked workflow detail GET with the route namespace', () => {
    store.selectNamespace('ns-deep')
    store.selectSession('wf-deep', 'ns-deep')

    const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf-deep')
    expect(request.request.params.get('namespaceId')).toBe('ns-deep')
    expect(request.request.headers.get('X-Namespace-Id')).toBe('ns-deep')
    request.flush({ data: snapshotFor('wf-deep', 'ns-deep', 'Deep link') })
    flushUsageSummary('ns-deep')
    flushRunEnrichment('wf-deep', false)
    flushInitialWorkflows([])
  })

  it('never issues an unscoped workflow detail GET for a legacy session URL', () => {
    store.selectSession('wf-legacy')
    http.expectNone((r) => r.url === '/api/factory/workflows/wf-legacy')
    flushInitialWorkflows([])
    http.expectNone((r) => r.url === '/api/factory/workflows/wf-legacy')
  })

  it('does not issue workflow requests when namespace discovery fails', () => {
    http
      .expectOne((r) => r.url === '/api/agentos/api/namespaces')
      .flush({ error: { code: 'BOOM' } }, { status: 500, statusText: 'Server Error' })
    http.expectNone((r) => r.url === '/api/factory/workflows')
    expect(store.runs()).toEqual([])
    expect(store.namespaceOptionsError()?.code).toBe('BOOM')
  })

  // ---------------------------------------------------------------------------
  // Real cost aggregation
  // ---------------------------------------------------------------------------

  it('maps blockers and the summary figures into the same card summary as detail', () => {
    flushInitialWorkflows([snapshot], [], [], [{ id: 'wf-1', cost: 2.5, unknownCostCount: 0, totalTokens: 400 }])
    flushEnrichment(
      { realCost: { cost: 9, unknownCostCount: 0, liveTokens: 321 } },
      { items: [] },
      { data: [] },
      { allowedActions: [], blockers: [{ code: 'STEP_BLOCKED', stepId: 'build', message: 'blocked' }] }
    )
    const summary = store.runs()[0]?.run
    expect(summary?.cardState).toBe('blocked')
    expect(summary?.costUsd).toBe(2.5)
    // The tokens are the summary's total; the live tokens of the metrics (321) never stand in for it.
    expect(summary?.tokens).toBe(400)
  })

  it('keeps a prior valid analytics result when the metrics read fails, but replaces it when analytics explicitly reports null', () => {
    flushInitialWorkflows([snapshot])
    flushEnrichment({ workflowId: 'wf-1', realCost: { cost: 1.5, unknownCostCount: 0 } })
    expect(store.session('wf-1')?.costUsd).toBe(1.5)

    store.refresh()
    flushInitialWorkflows([snapshot])
    http.expectOne((r) => r.url.endsWith('/wf-1/timing')).flush({ data: { workflowId: 'wf-1', startedAt } })
    http.expectOne((r) => r.url.endsWith('/wf-1/evidence')).flush({ data: { workflowId: 'wf-1', items: [] } })
    http
      .expectOne((r) => r.url.endsWith('/wf-1/metrics'))
      .flush('unavailable', { status: 503, statusText: 'Unavailable' })
    http.expectOne((r) => r.url.endsWith('/wf-1/interactions')).flush({ data: [] })
    http.expectOne((r) => r.url.endsWith('/wf-1/attempts')).flush({ data: [] })
    http.expectOne((r) => r.url.endsWith('/wf-1/actions')).flush({ data: { allowedActions: [], blockers: [] } })
    http.expectOne((r) => r.url.endsWith('/wf-1/agent-questions')).flush({ data: [] })
    flushEmptyHumanWaits('wf-1')
    expect(store.session('wf-1')?.costUsd).toBe(1.5)

    store.refresh()
    flushInitialWorkflows([snapshot])
    // The detail refresh is already in flight (store.refresh): flush it directly, a second
    // selectSession would only queue a trailing refresh.
    http.expectOne((r) => r.url.endsWith('/wf-1/timing')).flush({ data: { workflowId: 'wf-1', startedAt } })
    http.expectOne((r) => r.url.endsWith('/wf-1/evidence')).flush({ data: { workflowId: 'wf-1', items: [] } })
    http
      .expectOne((r) => r.url.endsWith('/wf-1/metrics'))
      .flush({ data: { workflowId: 'wf-1', realCost: { cost: null, unknownCostCount: null } } })
    http.expectOne((r) => r.url.endsWith('/wf-1/interactions')).flush({ data: [] })
    http.expectOne((r) => r.url.endsWith('/wf-1/attempts')).flush({ data: [] })
    http.expectOne((r) => r.url.endsWith('/wf-1/actions')).flush({ data: { allowedActions: [], blockers: [] } })
    http.expectOne((r) => r.url.endsWith('/wf-1/agent-questions')).flush({ data: [] })
    flushEmptyHumanWaits('wf-1')
    expect(store.session('wf-1')?.costUsd).toBeNull()
    expect(store.costs().costUsd).toBeNull()
  })

  it('keeps a lower-bound dashboard total when a run is absent from the summary', () => {
    flushInitialWorkflows(
      [snapshot, snapshotFor('wf-2', 'ns-1', 'Second')],
      [],
      [],
      [
        { id: 'wf-1', cost: 2.5, totalTokens: 400 },
        { id: 'wf-2', unavailable: true },
      ]
    )
    flushRunEnrichment('wf-1', false)
    flushRunEnrichment('wf-2', false)
    expect(store.costs()).toMatchObject({ costUsd: 2.5, unknownCostCount: 1, totalTokens: 400, unknownTokenCount: 1 })
  })

  it('treats a zero-case run (cost 0, tokens 0) as a known zero, not an unavailable one', () => {
    flushInitialWorkflows([snapshot], [], [], [{ id: 'wf-1', cost: 0, unknownCostCount: 0, totalTokens: 0 }])
    flushEnrichment({
      workflowId: 'wf-1',
      realCost: { cost: 0, unknownCostCount: 0, totalTokens: 0, inputTokens: 0, outputTokens: 0 },
    })

    expect(store.costs()).toMatchObject({
      costUsd: 0,
      unknownCostCount: 0,
      totalTokens: 0,
      unknownTokenCount: 0,
    })
  })

  it('keeps analytics unavailable through session, card, and dashboard totals', () => {
    flushInitialWorkflows([snapshot])
    flushEnrichment({
      workflowId: 'wf-1',
      realCost: {
        cost: null,
        unknownCostCount: null,
        totalTokens: null,
        inputTokens: null,
        outputTokens: null,
        cacheReadTokens: null,
        cacheWriteTokens: null,
        liveTokens: null,
      },
    })

    expect(store.session('wf-1')?.costUsd).toBeNull()
    expect(store.activeRuns()[0]?.run?.costUsd).toBeNull()
    expect(store.costs()).toMatchObject({ costUsd: null, unknownCostCount: null })
  })

  it('keeps the enriched card usage across an overview reload until fresh enrichment lands', () => {
    flushInitialWorkflows([snapshot], [], [], [{ id: 'wf-1', cost: 1.5, unknownCostCount: 0, totalTokens: 300 }])
    flushEnrichment({
      workflowId: 'wf-1',
      realCost: { cost: 1.5, unknownCostCount: 0, totalTokens: 300, inputTokens: 200, outputTokens: 100 },
    })
    expect(store.runs()[0]?.run?.tokens).toBe(300)

    store.refresh()
    flushInitialWorkflows([snapshot])

    // The rebuilt card must not flash back to an unavailable cost/usage.
    expect(store.runs()[0]?.run?.costUsd).toBe(1.5)
    expect(store.runs()[0]?.run?.tokens).toBe(300)
    http.match((r) => r.url.includes('/wf-1/')).forEach((r) => r.flush({ data: {} }))
  })

  it('does not periodically refresh metrics when the selected run has no running attempt', () => {
    jest.useFakeTimers()
    try {
      flushInitialWorkflows([snapshot])
      flushRunEnrichment('wf-1', false)
      jest.advanceTimersByTime(300_000)
      http.expectNone((r) => r.url.startsWith('/api/factory/'))
    } finally {
      jest.useRealTimers()
    }
  })

  it('aggregates the summary costs and uncertainty into CostSummary', () => {
    flushInitialWorkflows([snapshot], [], [], [{ id: 'wf-1', cost: 1.5, unknownCostCount: 2 }])
    flushEnrichment({
      workflowId: 'wf-1',
      realCost: {
        cost: 1.5,
        unknownCostCount: 2,
        liveTokens: 150,
        paused: false,
        active: true,
        runCostThreshold: null,
      },
    })

    const costs = store.costs()
    expect(costs.inProgress).toBe(1)
    expect(costs.costUsd).toBeCloseTo(1.5, 6)
    expect(costs.unknownCostCount).toBe(2)
    expect(costs).not.toHaveProperty('archayUsd')
    expect(costs).not.toHaveProperty('destroyedUsd')
  })

  // ---------------------------------------------------------------------------
  // Session detail + governed actions (preserved surface)
  // ---------------------------------------------------------------------------

  it('exposes a real session detail for a loaded workflow', () => {
    flushInitialWorkflows([snapshot])
    flushEnrichment()

    const session = store.session('wf-1')
    expect(session?.id).toBe('wf-1')
    expect(session?.workflow).toBe('Real workflow')
    expect(session?.status).toBe('running')
  })

  it('enriches the session and its run cost with the real cost from metrics', () => {
    flushInitialWorkflows([snapshot], [], [], [{ id: 'wf-1', cost: 1.0723, unknownCostCount: 0, totalTokens: 150 }])
    flushEnrichment({
      workflowId: 'wf-1',
      realCost: {
        cost: 1.0723,
        unknownCostCount: 0,
        liveTokens: 150,
        paused: false,
        active: true,
        runCostThreshold: null,
      },
    })

    expect(store.session('wf-1')?.costUsd).toBe(1.0723)
    expect(store.activeRuns()[0]?.costUsd).toBe(1.0723)
    expect(store.activeRuns()[0]?.run?.costUsd).toBe(1.0723)
    expect(store.activeRuns()[0]?.run?.unknownCostCount).toBe(0)
    expect(store.costs().costUsd).toBeCloseTo(1.0723, 6)
  })

  it('propagates a partially unknown workflow cost into the summary', () => {
    flushInitialWorkflows([snapshot], [], [], [{ id: 'wf-1', cost: 0.5, unknownCostCount: 3 }])
    flushEnrichment({
      workflowId: 'wf-1',
      realCost: { cost: 0.5, unknownCostCount: 3, liveTokens: 0, paused: false, active: true, runCostThreshold: null },
    })

    expect(store.session('wf-1')?.unknownCostCount).toBe(3)
    expect(store.activeRuns()[0]?.run?.unknownCostCount).toBe(3)
    expect(store.costs().unknownCostCount).toBe(3)
    expect(store.costs().costUsd).toBeCloseTo(0.5, 6)
  })

  it('enriches the session with read-only human interactions', () => {
    flushInitialWorkflows([snapshot])
    flushEnrichment(
      { workflowId: 'wf-1' },
      {
        workflowId: 'wf-1',
        items: [
          {
            interactionId: 'i-1',
            stepId: 'build',
            interactionType: 'approval',
            status: 'waiting',
            payload: { prompt: 'Approve the deploy?' },
          },
        ],
      }
    )

    const session = store.session('wf-1')
    expect(session?.interactions).toHaveLength(1)
    expect(session?.phase.sections.find((section) => section.label === 'Validations')?.count).toBe(1)
    expect(session?.events.some((event) => event.text.includes('Approve the deploy?'))).toBe(true)
  })

  it('degrades gracefully when the interactions fetch fails', () => {
    flushInitialWorkflows([snapshot])
    flushRunEnrichment('wf-1', false)
    store.selectSession('wf-1')
    http.expectOne((r) => r.url.endsWith('/wf-1/timing')).flush({ data: { workflowId: 'wf-1', startedAt } })
    http.expectOne((r) => r.url.endsWith('/wf-1/evidence')).flush({ data: { workflowId: 'wf-1', items: [] } })
    http.expectOne((r) => r.url.endsWith('/wf-1/metrics')).flush({ data: { workflowId: 'wf-1' } })
    http
      .expectOne((r) => r.url.endsWith('/wf-1/interactions'))
      .flush({ error: { code: 'BOOM' } }, { status: 500, statusText: 'Server Error' })
    http.expectOne((r) => r.url.endsWith('/wf-1/attempts')).flush({ data: [] })
    http.expectOne((r) => r.url.endsWith('/wf-1/actions')).flush({ data: { allowedActions: [], blockers: [] } })
    http.expectOne((r) => r.url.endsWith('/wf-1/agent-questions')).flush({ data: [] })

    flushEmptyHumanWaits('wf-1')
    const session = store.session('wf-1')
    expect(session?.id).toBe('wf-1')
    expect(session?.interactions).toEqual([])
    expect(session?.workflow).toBe('Real workflow')
  })

  it('enriches the session with real agent attempts and the dynamic attempt string', () => {
    flushInitialWorkflows([snapshot])
    flushEnrichment(
      { workflowId: 'wf-1' },
      { workflowId: 'wf-1', items: [] },
      {
        workflowId: 'wf-1',
        data: [
          {
            attemptId: 'a-1',
            stepId: 'build',
            attemptNumber: 1,
            agentName: 'builder',
            status: 'failed',
            caseId: 'case-1',
            failureCode: 'TEST_FAILED',
          },
          {
            attemptId: 'a-2',
            stepId: 'build',
            attemptNumber: 2,
            agentName: 'builder',
            status: 'running',
            caseId: 'case-2',
          },
        ],
      }
    )

    const session = store.session('wf-1')
    expect(session?.attempts).toHaveLength(2)
    expect(session?.phase.attempt).toBe('2/2')
    expect(session?.phase.currentAttemptNumber).toBe(2)
    expect(session?.phase.totalAttempts).toBe(2)
    expect(session?.phase.attemptStatus).toBe('running')
  })

  it('gives the card the run root case from the entry agent attempt when the snapshot has no controller case', () => {
    flushInitialWorkflows([snapshot])
    expect(store.runs()[0]?.mainCaseId).toBeUndefined()
    expect(store.runs()[0]?.controllerCaseId).toBeUndefined()

    flushEnrichment(
      { workflowId: 'wf-1' },
      { workflowId: 'wf-1', items: [] },
      {
        workflowId: 'wf-1',
        data: [
          {
            attemptId: 'a-1',
            stepId: 'plan',
            attemptNumber: 1,
            agentName: 'planner',
            status: 'completed',
            caseId: 'case-root',
          },
        ],
      }
    )

    expect(store.runs()[0]?.controllerCaseId).toBeUndefined()
    expect(store.runs()[0]?.mainCaseId).toBe('case-root')
    expect(store.runs()[0]?.run?.mainCaseId).toBe('case-root')
    expect(store.session('wf-1')?.mainCaseId).toBe('case-root')
  })

  it('degrades gracefully when the attempts fetch fails', () => {
    flushInitialWorkflows([snapshot])
    flushRunEnrichment('wf-1', false)
    store.selectSession('wf-1')
    http.expectOne((r) => r.url.endsWith('/wf-1/timing')).flush({ data: { workflowId: 'wf-1', startedAt } })
    http.expectOne((r) => r.url.endsWith('/wf-1/evidence')).flush({ data: { workflowId: 'wf-1', items: [] } })
    http.expectOne((r) => r.url.endsWith('/wf-1/metrics')).flush({ data: { workflowId: 'wf-1' } })
    http.expectOne((r) => r.url.endsWith('/wf-1/interactions')).flush({ data: { workflowId: 'wf-1', items: [] } })
    http
      .expectOne((r) => r.url.endsWith('/wf-1/attempts'))
      .flush({ error: { code: 'BOOM' } }, { status: 500, statusText: 'Server Error' })
    http.expectOne((r) => r.url.endsWith('/wf-1/actions')).flush({ data: { allowedActions: [], blockers: [] } })
    http.expectOne((r) => r.url.endsWith('/wf-1/agent-questions')).flush({ data: [] })

    flushEmptyHumanWaits('wf-1')
    const session = store.session('wf-1')
    expect(session?.id).toBe('wf-1')
    expect(session?.attempts).toEqual([])
    expect(session?.phase.attempt).toBe('Attempts unavailable')
    expect(session?.attemptsLoadError).toBe(
      'Http failure response for /api/factory/workflows/wf-1/attempts?namespaceId=ns-1: 500 Server Error'
    )
    expect(session?.workflow).toBe('Real workflow')
  })

  // ---------------------------------------------------------------------------
  // SSE invalidation + graceful degradation
  // ---------------------------------------------------------------------------

  it('refetches the real active workflows on an SSE invalidation', () => {
    flushInitialWorkflows([])
    expect(store.runs()).toEqual([])

    const source = FakeEventSource.instances[0]
    source?.emit('workflow-projection-updated', JSON.stringify({ workflowId: 'wf-1' }))

    flushInitialWorkflows([snapshot])
    flushEnrichment()

    expect(store.runs()).toHaveLength(1)
    expect(store.runs()[0]?.id).toBe('wf-1')
  })

  it('preserves enrichment for surviving workflows across SSE refreshes (stable selection)', () => {
    // First load: wf-1 gets enriched with attempts
    flushInitialWorkflows([snapshot])
    flushEnrichment(
      { workflowId: 'wf-1' },
      { workflowId: 'wf-1', items: [] },
      {
        workflowId: 'wf-1',
        data: [
          {
            attemptId: 'a-1',
            stepId: 'build',
            attemptNumber: 1,
            agentName: 'builder',
            status: 'running',
            caseId: 'case-1',
          },
        ],
      }
    )
    expect(store.session('wf-1')?.phase.caseId).toBe('case-1')

    // SSE invalidation triggers a reload
    const source = FakeEventSource.instances[0]
    source?.emit('workflow-projection-updated', JSON.stringify({ workflowId: 'wf-1' }))

    // The reload returns the same workflow (wf-1 survived)
    // Enrichment requests are fired again, but BEFORE they complete the session
    // must still carry the previously enriched data (not wiped to projection-only).
    const activeReq = http.expectOne((r) => r.url === '/api/factory/workflows' && r.params.get('state') === 'active')
    const removedReq = http.expectOne((r) => r.url === '/api/factory/workflows' && r.params.get('state') === 'removed')
    activeReq.flush({ data: { namespaceId: 'ns-1', state: 'active', items: [snapshot] } })
    removedReq.flush({ data: { namespaceId: 'ns-1', state: 'removed', items: [] } })

    // Immediately after the reload (before new enrichment arrives), the session
    // must still reflect the previous enrichment (caseId from attempt preserved).
    expect(store.session('wf-1')?.phase.caseId).toBe('case-1')

    // Complete the new enrichment requests without starting another cycle.
    http.expectOne((r) => r.url.endsWith('/wf-1/timing')).flush({ data: { workflowId: 'wf-1', startedAt } })
    http.expectOne((r) => r.url.endsWith('/wf-1/evidence')).flush({ data: { workflowId: 'wf-1', items: [] } })
    http.expectOne((r) => r.url.endsWith('/wf-1/metrics')).flush({ data: { workflowId: 'wf-1' } })
    http.expectOne((r) => r.url.endsWith('/wf-1/interactions')).flush({ data: { items: [] } })
    http.expectOne((r) => r.url.endsWith('/wf-1/attempts')).flush({ data: [] })
    http.expectOne((r) => r.url.endsWith('/wf-1/actions')).flush({ data: { allowedActions: [], blockers: [] } })
    http.expectOne((r) => r.url.endsWith('/wf-1/agent-questions')).flush({ data: [] })
    flushEmptyHumanWaits('wf-1')
  })

  it('purges enrichment for workflows that disappear from the snapshot set', () => {
    // Load two workflows
    const snap2 = snapshotFor('wf-2', 'ns-1', 'Second workflow')
    flushInitialWorkflows([snapshot, snap2])
    flushEnrichment()
    store.clearSessionSelection('wf-1')

    expect(store.runs()).toHaveLength(2)

    // SSE reload: wf-2 has been removed (disappears from active AND removed)
    const source = FakeEventSource.instances[0]
    source?.emit('workflow-projection-updated', JSON.stringify({ workflowId: 'wf-1' }))

    flushInitialWorkflows([snapshot]) // only wf-1 survives

    expect(store.runs()).toHaveLength(1)
    expect(store.runs()[0]?.id).toBe('wf-1')
    expect(store.session('wf-2')).toBeUndefined()

    // The vanished run's in-flight enrichment (from the initial load) is aborted,
    // so a late response can never resurrect it.
    const abandoned = http.match((request) => request.url.includes('/wf-2/'))
    expect(abandoned).toHaveLength(7)
    expect(abandoned.every((request) => request.cancelled)).toBe(true)

    // The survivor owns exactly one trailing refresh, queued by the SSE event.
    flushRunEnrichment('wf-1', false)
  })

  it('degrades to an empty list (never the mock fleet) when the REST backend fails', () => {
    flushNamespaces([{ namespaceId: 'ns-1', name: 'Namespace' }])
    store.selectNamespace('ns-1')
    const pending = http.match((r) => r.url === '/api/factory/workflows').filter((r) => !r.cancelled)
    const active = pending.find((r) => r.request.params.get('state') === 'active')!
    const removed = pending.find((r) => r.request.params.get('state') === 'removed')!
    active.flush({ error: { code: 'UNAVAILABLE' } }, { status: 503, statusText: 'Service Unavailable' })
    expect(removed.cancelled).toBe(true)

    expect(store.runs()).toEqual([])
    expect(store.activeRuns()).toEqual([])
    expect(store.workstreams()).toEqual([])
    expect(store.costs()).toEqual({
      inProgress: 0,
      costUsd: 0,
      unknownCostCount: 0,
      totalTokens: 0,
      unknownTokenCount: 0,
    })
    expect(store.session('872641a8')?.id).toBe('872641a8')
    flushUsageSummary('ns-1')
  })

  it('does not fabricate a demo session for an unknown real run id', () => {
    flushInitialWorkflows()
    expect(store.session('unknown-run')).toBeUndefined()
  })

  // ---------------------------------------------------------------------------
  // Governed actions & blockers
  // ---------------------------------------------------------------------------

  it('preserves agent questions when later enrichment responses merge', () => {
    flushInitialWorkflows([snapshot])
    flushRunEnrichment('wf-1', false)
    store.selectSession('wf-1')
    flushEmptyHumanWaits('wf-1')

    http
      .expectOne((r) => r.url.endsWith('/wf-1/agent-questions'))
      .flush({
        data: [
          {
            questionEventId: 'q-1',
            caseId: 'case-1',
            attemptId: 'a-1',
            stepId: 'build',
            question: 'Choose',
            questionType: 'SINGLE_CHOICE',
            options: ['A', 'B'],
            answered: false,
          },
        ],
      })
    http.expectOne((r) => r.url.endsWith('/wf-1/timing')).flush({ data: { workflowId: 'wf-1', startedAt } })
    http.expectOne((r) => r.url.endsWith('/wf-1/evidence')).flush({ data: { workflowId: 'wf-1', items: [] } })
    http.expectOne((r) => r.url.endsWith('/wf-1/metrics')).flush({ data: { workflowId: 'wf-1' } })
    http.expectOne((r) => r.url.endsWith('/wf-1/interactions')).flush({ data: { items: [] } })
    http.expectOne((r) => r.url.endsWith('/wf-1/attempts')).flush({ data: [] })
    http.expectOne((r) => r.url.endsWith('/wf-1/actions')).flush({ data: { allowedActions: [], blockers: [] } })

    expect(store.session('wf-1')?.agentQuestions?.map((question) => question.questionEventId)).toEqual(['q-1'])
  })

  it('keeps Case metadata when question projection is unavailable', () => {
    flushInitialWorkflows([snapshot])
    flushRunEnrichment('wf-1', false)
    store.selectSession('wf-1')
    http.expectOne((r) => r.url.endsWith('/wf-1/timing')).flush({ data: { workflowId: 'wf-1', startedAt } })
    http.expectOne((r) => r.url.endsWith('/wf-1/evidence')).flush({ data: { items: [] } })
    http.expectOne((r) => r.url.endsWith('/wf-1/metrics')).flush({ data: {} })
    http.expectOne((r) => r.url.endsWith('/wf-1/interactions')).flush({ data: [] })
    http.expectOne((r) => r.url.endsWith('/wf-1/attempts')).flush({ data: [] })
    http.expectOne((r) => r.url.endsWith('/wf-1/actions')).flush({ data: { allowedActions: [], blockers: [] } })
    http
      .expectOne((r) => r.url.endsWith('/wf-1/agent-questions'))
      .flush(
        {
          error: {
            code: 'AGENT_QUESTIONS_UNAVAILABLE',
            message: 'AgentOS unavailable',
            details: { caseId: 'case-9', namespaceId: 'ns-1', workflowId: 'wf-1', stepId: 'build' },
          },
        },
        { status: 503, statusText: 'Unavailable' }
      )

    flushEmptyHumanWaits('wf-1')
    expect(store.session('wf-1')?.agentQuestionsError).toEqual(
      expect.objectContaining({ code: 'AGENT_QUESTIONS_UNAVAILABLE', caseId: 'case-9', namespaceId: 'ns-1' })
    )
  })

  it('enriches the session with backend allowedActions and blockers', () => {
    flushInitialWorkflows([snapshot])
    flushEnrichment(
      { workflowId: 'wf-1' },
      { workflowId: 'wf-1', items: [] },
      { workflowId: 'wf-1', data: [] },
      {
        allowedActions: [
          { type: 'retry', stepId: 'build', expectedRevision: 7, label: 'Relaunch' },
          { type: 'stop_cost', expectedRevision: 7 },
        ],
        blockers: [{ code: 'STEP_BLOCKED', stepId: 'build', message: 'Step build blocked' }],
      }
    )

    const session = store.session('wf-1')
    expect(session?.allowedActions).toEqual([
      { type: 'retry', stepId: 'build', expectedRevision: 7, label: 'Relaunch' },
      { type: 'stop_cost', expectedRevision: 7 },
    ])
    expect(session?.blockers).toEqual([
      { code: 'STEP_BLOCKED', stepId: 'build', label: 'Step build blocked', message: 'Step build blocked' },
    ])
  })

  it('degrades gracefully when the actions fetch fails', () => {
    flushInitialWorkflows([snapshot])
    flushRunEnrichment('wf-1', false)
    store.selectSession('wf-1')
    http.expectOne((r) => r.url.endsWith('/wf-1/timing')).flush({ data: { workflowId: 'wf-1', startedAt } })
    http.expectOne((r) => r.url.endsWith('/wf-1/evidence')).flush({ data: { workflowId: 'wf-1', items: [] } })
    http.expectOne((r) => r.url.endsWith('/wf-1/metrics')).flush({ data: { workflowId: 'wf-1' } })
    http.expectOne((r) => r.url.endsWith('/wf-1/interactions')).flush({ data: { workflowId: 'wf-1', items: [] } })
    http.expectOne((r) => r.url.endsWith('/wf-1/attempts')).flush({ data: [] })
    http
      .expectOne((r) => r.url.endsWith('/wf-1/actions'))
      .flush({ error: { code: 'BOOM' } }, { status: 500, statusText: 'Server Error' })
    http.expectOne((r) => r.url.endsWith('/wf-1/agent-questions')).flush({ data: [] })

    flushEmptyHumanWaits('wf-1')
    const session = store.session('wf-1')
    expect(session?.id).toBe('wf-1')
    expect(session?.allowedActions).toEqual([])
    expect(session?.blockers).toEqual([])
    expect(session?.workflow).toBe('Real workflow')
  })

  it('replyInteraction posts the reply, then refetches the authoritative state', () => {
    flushInitialWorkflows([snapshot])
    flushEnrichment()

    store.replyInteraction('wf-1', 'i-1', { actionId: 'approve', text: 'ok', expectedRevision: 3 })

    const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf-1/interactions/i-1/reply')
    expect(request.request.method).toBe('POST')
    expect(request.request.body).toEqual({ actionId: 'approve', text: 'ok', expectedRevision: 3, namespaceId: 'ns-1' })
    expect(request.request.params.get('namespaceId')).toBe('ns-1')
    request.flush({ data: { ok: true } })

    flushRunEnrichment('wf-1', false)
    flushInitialWorkflows([])
  })

  describe('replyInteraction feedback (#2116)', () => {
    const replyUrl = '/api/factory/workflows/wf-1/interactions/i-1/reply'
    const payload = { actionId: 'reject', text: 'redo it', expectedRevision: 3 }

    beforeEach(() => {
      flushInitialWorkflows([snapshot])
      flushEnrichment()
    })

    it('locks the gate while sending and ignores a second click', () => {
      store.replyInteraction('wf-1', 'i-1', payload)
      expect(store.replyingInteractionId()).toEqual({ interactionId: 'i-1', actionId: 'reject' })

      store.replyInteraction('wf-1', 'i-1', { ...payload, actionId: 'approve' })
      expect(http.match((r) => r.url === replyUrl)).toHaveLength(1)
    })

    it('unlocks once the reply is accepted and refetches the state', () => {
      store.replyInteraction('wf-1', 'i-1', payload)
      http.expectOne((r) => r.url === replyUrl).flush({ data: { ok: true } })

      expect(store.replyingInteractionId()).toBeNull()
      expect(store.replyFeedback()).toBeNull()
      flushRunEnrichment('wf-1', false)
      flushInitialWorkflows([])
    })

    it('shows a 409 as already recorded and refreshes the authoritative state', () => {
      store.replyInteraction('wf-1', 'i-1', payload)
      http
        .expectOne((r) => r.url === replyUrl)
        .flush({ error: { code: 'INTERACTION_STALE', message: 'stale' } }, { status: 409, statusText: 'Conflict' })

      expect(store.replyingInteractionId()).toBeNull()
      expect(store.replyFeedback()).toEqual({
        interactionId: 'i-1',
        kind: 'conflict',
        message: 'This decision was already recorded. Refreshing...',
      })
      flushRunEnrichment('wf-1', false)
      flushInitialWorkflows([])
    })

    it('shows the server message of a 400 and does not refresh', () => {
      store.replyInteraction('wf-1', 'i-1', { actionId: 'reject', expectedRevision: 3 })
      http
        .expectOne((r) => r.url === replyUrl)
        .flush(
          { error: { code: 'COMMENT_REQUIRED', message: 'This decision requires a comment.' } },
          { status: 400, statusText: 'Bad Request' }
        )

      expect(store.replyingInteractionId()).toBeNull()
      expect(store.replyFeedback()).toEqual({
        interactionId: 'i-1',
        kind: 'error',
        message: 'This decision requires a comment.',
      })
    })

    it('clears the previous feedback when the next reply starts', () => {
      store.replyInteraction('wf-1', 'i-1', payload)
      http
        .expectOne((r) => r.url === replyUrl)
        .flush({ error: { code: 'X', message: 'boom' } }, { status: 500, statusText: 'Error' })
      expect(store.replyFeedback()?.kind).toBe('error')

      store.replyInteraction('wf-1', 'i-1', payload)

      expect(store.replyFeedback()).toBeNull()
      http.expectOne((r) => r.url === replyUrl)
    })
  })

  describe('correction decision', () => {
    const intent = {
      interactionId: 'i',
      stepId: 'build',
      expectedRevision: 7,
      decision: 'continue_correction' as const,
      guidance: ' focus ',
    }

    it('guards concurrent requests and reuses the key after transport failure', () => {
      flushInitialWorkflows([snapshot])
      flushEnrichment()
      store.decideCorrection('wf-1', intent)
      store.decideCorrection('wf-1', intent)
      const requests = http.match((r) => r.url.endsWith('/wf-1/correction-decisions'))
      expect(requests).toHaveLength(1)
      const key = requests[0]!.request.headers.get('Idempotency-Key')
      expect(requests[0]!.request.body.guidance).toBe('focus')
      requests[0]!.error(new ProgressEvent('error'))
      store.decideCorrection('wf-1', intent)
      const replay = http.expectOne((r) => r.url.endsWith('/wf-1/correction-decisions'))
      expect(replay.request.headers.get('Idempotency-Key')).toBe(key)
      replay.flush({ data: {} })
      flushRunEnrichment('wf-1', false)
      flushInitialWorkflows([])
    })

    it('refuses oversized guidance locally and tells the operator', () => {
      flushInitialWorkflows([snapshot])
      flushEnrichment()
      store.decideCorrection('wf-1', { ...intent, guidance: 'x'.repeat(4001) })
      http.expectNone((r) => r.url.endsWith('/correction-decisions'))
      expect(store.decidingCorrectionInteractionId()).toBeNull()
      expect(store.correctionDecisionFeedback()).toEqual({
        stepId: 'build',
        kind: 'error',
        message: 'Guidance must not exceed 4000 characters.',
      })
    })

    it('tells the operator when the run namespace is unknown instead of failing silently', () => {
      store.decideCorrection('unknown-run', intent)
      http.expectNone((r) => r.url.endsWith('/correction-decisions'))
      expect(store.decidingCorrectionInteractionId()).toBeNull()
      expect(store.correctionDecisionFeedback()).toEqual({
        stepId: 'build',
        kind: 'error',
        message: 'The run namespace is unknown; refresh the page.',
      })
      http.match((r) => r.url === '/api/agentos/api/namespaces')
    })

    it('sends the guidance only with continue_correction', () => {
      flushInitialWorkflows([snapshot])
      flushEnrichment()
      store.decideCorrection('wf-1', { ...intent, decision: 'stop_correction' })
      const request = http.expectOne((r) => r.url.endsWith('/wf-1/correction-decisions'))
      expect(request.request.body).toEqual({
        namespaceId: 'ns-1',
        interactionId: 'i',
        expectedRevision: 7,
        decision: 'stop_correction',
      })
      request.flush({ data: {} })
      flushRunEnrichment('wf-1', false)
      flushInitialWorkflows([])
    })

    it('clears a previous feedback, then shows the conflict and refreshes on a 409', () => {
      flushInitialWorkflows([snapshot])
      flushEnrichment()
      store.correctionDecisionFeedback.set({ stepId: 'build', kind: 'error', message: 'old' })
      store.decideCorrection('wf-1', intent)
      expect(store.correctionDecisionFeedback()).toBeNull()
      http
        .expectOne((r) => r.url.endsWith('/correction-decisions'))
        .flush({ error: { code: 'REVISION_CONFLICT' } }, { status: 409, statusText: 'Conflict' })
      expect(store.correctionDecisionFeedback()?.kind).toBe('conflict')
      expect(store.decidingCorrectionInteractionId()).toBeNull()
      flushRunEnrichment('wf-1', false)
      flushInitialWorkflows([])
    })
  })

  describe('continueAgent', () => {
    const continuation = { stepId: 'build', pauseEventId: 'pause-1', expectedRevision: 7 }
    const continuationUrl = (stepId: string) => (r: { url: string }) =>
      r.url.endsWith(`/wf-1/steps/${stepId}/agent-continuations`)

    function startRun(): void {
      flushInitialWorkflows([snapshot])
      flushEnrichment()
    }

    /** Fails the pending continuation with an HTTP answer (a definite outcome, not a transport error). */
    function rejectWith(request: ReturnType<typeof http.expectOne>, status: number, code: string): void {
      request.flush({ error: { code, message: `${code} message` } }, { status, statusText: 'Rejected' })
    }

    it('posts the continuation, refreshes the authoritative state and clears the cached key', () => {
      startRun()

      store.continueAgent('wf-1', continuation)

      const first = http.expectOne(continuationUrl('build'))
      expect(first.request.method).toBe('POST')
      expect(first.request.body).toEqual({ namespaceId: 'ns-1', pauseEventId: 'pause-1', expectedRevision: 7 })
      const firstKey = first.request.headers.get('Idempotency-Key')
      expect(firstKey).toBeTruthy()
      expect(store.continuingAgentStepIds().has('build')).toBe(true)
      first.flush({ data: { status: 'accepted', idempotent: false } })

      expect(store.continuingAgentStepIds().size).toBe(0)
      expect(store.continueAgentFeedback()).toBeNull()
      // refreshAfterAction: the overview and the selected run are re-fetched.
      flushRunEnrichment('wf-1', false)
      flushInitialWorkflows([])

      // The key was dropped on success: the same fingerprint now gets a fresh key.
      store.continueAgent('wf-1', continuation)
      const second = http.expectOne(continuationUrl('build'))
      expect(second.request.headers.get('Idempotency-Key')).not.toBe(firstKey)
      second.error(new ProgressEvent('error'))
    })

    it('reuses the idempotency key after a transport error and renews it when the fingerprint changes', () => {
      startRun()

      store.continueAgent('wf-1', continuation)
      const first = http.expectOne(continuationUrl('build'))
      const key = first.request.headers.get('Idempotency-Key')
      first.error(new ProgressEvent('error'))
      expect(store.continuingAgentStepIds().size).toBe(0)
      expect(store.continueAgentFeedback()).toEqual(expect.objectContaining({ stepId: 'build', kind: 'error' }))

      store.continueAgent('wf-1', continuation)
      const replay = http.expectOne(continuationUrl('build'))
      expect(replay.request.headers.get('Idempotency-Key')).toBe(key)
      replay.error(new ProgressEvent('error'))

      store.continueAgent('wf-1', { ...continuation, pauseEventId: 'pause-2' })
      const otherPause = http.expectOne(continuationUrl('build'))
      expect(otherPause.request.headers.get('Idempotency-Key')).not.toBe(key)
      otherPause.error(new ProgressEvent('error'))

      store.continueAgent('wf-1', { ...continuation, expectedRevision: 8 })
      const otherRevision = http.expectOne(continuationUrl('build'))
      expect(otherRevision.request.headers.get('Idempotency-Key')).not.toBe(key)
      otherRevision.error(new ProgressEvent('error'))
    })

    it('shows conflict feedback on a 409, refreshes, and deletes the key so the next click is fresh', () => {
      startRun()

      store.continueAgent('wf-1', continuation)
      const first = http.expectOne(continuationUrl('build'))
      const key = first.request.headers.get('Idempotency-Key')
      rejectWith(first, 409, 'AGENT_CONTINUATION_STALE')

      expect(store.continueAgentFeedback()).toEqual(expect.objectContaining({ stepId: 'build', kind: 'conflict' }))
      expect(store.continueAgentFeedback()?.message).toBe(
        'The continuation was refused: AGENT_CONTINUATION_STALE message Allowed actions have been refreshed; review the new state.'
      )
      expect(store.continuingAgentStepIds().size).toBe(0)
      flushRunEnrichment('wf-1', false)
      flushInitialWorkflows([])

      store.continueAgent('wf-1', continuation)
      const next = http.expectOne(continuationUrl('build'))
      expect(next.request.headers.get('Idempotency-Key')).not.toBe(key)
      // A new attempt clears the previous feedback of that step.
      expect(store.continueAgentFeedback()).toBeNull()
      next.error(new ProgressEvent('error'))
    })

    it('keeps the generic wording and refreshes on a real revision conflict', () => {
      startRun()

      store.continueAgent('wf-1', continuation)
      rejectWith(http.expectOne(continuationUrl('build')), 409, 'REVISION_CONFLICT')

      expect(store.continueAgentFeedback()).toEqual(
        expect.objectContaining({
          stepId: 'build',
          kind: 'conflict',
          message: 'The workflow has changed. Allowed actions have been refreshed; review the new state.',
        })
      )
      expect(store.continuingAgentStepIds().size).toBe(0)
      flushRunEnrichment('wf-1', false)
      flushInitialWorkflows([])
    })

    it.each([
      [400, 'INVALID_AGENT_CONTINUATION'],
      [503, 'AGENT_CONTINUATION_UNAVAILABLE'],
    ])('deletes the key on an HTTP %i answer, without refreshing', (status, code) => {
      startRun()

      store.continueAgent('wf-1', continuation)
      const first = http.expectOne(continuationUrl('build'))
      const key = first.request.headers.get('Idempotency-Key')
      rejectWith(first, status, code)

      expect(store.continueAgentFeedback()).toEqual(
        expect.objectContaining({ stepId: 'build', kind: 'error', message: `${code} message` })
      )
      http.expectNone((r) => r.url === '/api/factory/workflows')

      store.continueAgent('wf-1', continuation)
      const next = http.expectOne(continuationUrl('build'))
      expect(next.request.headers.get('Idempotency-Key')).not.toBe(key)
      next.error(new ProgressEvent('error'))
    })

    it('reports an idempotency-key collision as its own feedback kind', () => {
      startRun()

      store.continueAgent('wf-1', continuation)
      rejectWith(http.expectOne(continuationUrl('build')), 409, 'IDEMPOTENCY_KEY_COLLISION')

      expect(store.continueAgentFeedback()).toEqual(expect.objectContaining({ stepId: 'build', kind: 'collision' }))
      expect(store.continueAgentFeedback()?.message).toBe(
        'The submission key already exists with different content. The continuation was not resent.'
      )
      flushRunEnrichment('wf-1', false)
      flushInitialWorkflows([])
    })

    it('guards per step: a duplicate click is ignored while another step stays allowed', () => {
      startRun()

      store.continueAgent('wf-1', continuation)
      store.continueAgent('wf-1', continuation)
      // The duplicate click sent nothing: only one request is open for `build`.
      const buildRequests = http.match(continuationUrl('build'))
      expect(buildRequests).toHaveLength(1)
      const build = buildRequests[0]!
      expect(store.continuingAgentStepIds()).toEqual(new Set(['build']))

      // Another step is not blocked by the continuation in flight on `build`.
      store.continueAgent('wf-1', { stepId: 'deploy', pauseEventId: 'pause-d', expectedRevision: 3 })
      const deployRequests = http.match(continuationUrl('deploy'))
      expect(deployRequests).toHaveLength(1)
      const deploy = deployRequests[0]!
      expect(deploy.request.body).toEqual({ namespaceId: 'ns-1', pauseEventId: 'pause-d', expectedRevision: 3 })
      expect(store.continuingAgentStepIds()).toEqual(new Set(['build', 'deploy']))

      // ...and a duplicate click on `deploy` is ignored as well.
      store.continueAgent('wf-1', { stepId: 'deploy', pauseEventId: 'pause-d', expectedRevision: 3 })
      expect(http.match(continuationUrl('deploy'))).toHaveLength(0)

      // Settling one step releases only that step: `build` stays guarded until its own request settles.
      rejectWith(deploy, 500, 'BOOM')
      expect(store.continuingAgentStepIds()).toEqual(new Set(['build']))
      store.continueAgent('wf-1', continuation)
      expect(http.match(continuationUrl('build'))).toHaveLength(0)

      build.error(new ProgressEvent('error'))
      expect(store.continuingAgentStepIds().size).toBe(0)
    })

    it('sends nothing when the namespace of the run is unknown', () => {
      store.continueAgent('unknown-run', continuation)
      http.expectNone((r) => r.url.endsWith('/agent-continuations'))
      expect(store.continuingAgentStepIds().size).toBe(0)
      http.match((r) => r.url === '/api/agentos/api/namespaces')
    })
  })

  it('retryFailedStep posts the new command with a key and refetches the authoritative state', () => {
    flushInitialWorkflows([snapshot])
    flushEnrichment()

    store.retryFailedStep('wf-1', { stepId: 'build', expectedRevision: 7, additionalContext: '  Use staging  ' })

    const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf-1/steps/build/failed-step-retries')
    expect(request.request.method).toBe('POST')
    expect(request.request.body).toEqual({ namespaceId: 'ns-1', expectedRevision: 7, additionalContext: 'Use staging' })
    expect(request.request.headers.get('Idempotency-Key')).toBeTruthy()
    expect(request.request.params.get('namespaceId')).toBe('ns-1')
    expect(store.retryingStepId()).toBe('build')
    request.flush({ data: { attemptId: 'a-2', previousAttemptId: 'a-1', attemptNumber: 2, queued: true } })
    expect(store.retryingStepId()).toBeNull()

    flushRunEnrichment('wf-1', false)
    flushInitialWorkflows([])
  })

  it('replays a sub-case retry after a network failure and refreshes after success', () => {
    flushInitialWorkflows([snapshot])
    flushEnrichment()
    const intent = { stepId: 'build', expectedRevision: 7, additionalContext: '  Use staging  ' }
    const path = '/wf-1/steps/build/sub-case-retries'
    store.retryFailedStepInSubCase('wf-1', intent)
    const first = http.expectOne((r) => r.url.endsWith(path))
    const key = first.request.headers.get('Idempotency-Key')
    expect(key).toMatch(/^sub-case-retry-/)
    expect(first.request.body).toEqual({ namespaceId: 'ns-1', expectedRevision: 7, additionalContext: 'Use staging' })
    expect(store.retryingStepId()).toBe('build')
    store.retryFailedStep('wf-1', intent)
    http.expectNone((r) => r.url.endsWith('/failed-step-retries'))
    first.error(new ProgressEvent('error'))

    store.retryFailedStepInSubCase('wf-1', intent)
    const replay = http.expectOne((r) => r.url.endsWith(path))
    expect(replay.request.headers.get('Idempotency-Key')).toBe(key)
    replay.flush({ data: { caseId: 'child-case' } })
    expect(store.retryingStepId()).toBeNull()
    flushRunEnrichment('wf-1', false)
    flushInitialWorkflows([])
  })

  it('shows the reason when sub-case retry is refused and refreshes allowed actions', () => {
    flushInitialWorkflows([snapshot])
    flushEnrichment()
    store.retryFailedStepInSubCase('wf-1', { stepId: 'build', expectedRevision: 7 })
    http
      .expectOne((r) => r.url.endsWith('/wf-1/steps/build/sub-case-retries'))
      .flush(
        { error: { code: 'SUB_CASE_RECOVERY_REFUSED', message: 'Refused', details: { reason: 'ROOT_NOT_IDLE' } } },
        { status: 409, statusText: 'Conflict' }
      )
    expect(store.retryFeedback()).toEqual({
      stepId: 'build',
      kind: 'conflict',
      message: 'Sub-case recovery refused (ROOT_NOT_IDLE). Manual intervention is required.',
    })
    flushRunEnrichment('wf-1', false)
    flushInitialWorkflows([])
  })

  it('retryFailedStep never calls the legacy /retries route', () => {
    flushInitialWorkflows([snapshot])
    flushEnrichment()

    store.retryFailedStep('wf-1', { stepId: 'build', expectedRevision: 7 })

    http.expectNone((r) => r.url === '/api/factory/workflows/wf-1/retries')
    const request = http.expectOne((r) => r.url.endsWith('/wf-1/steps/build/failed-step-retries'))
    // The text is optional: absent means an empty context.
    expect(request.request.body).toEqual({ namespaceId: 'ns-1', expectedRevision: 7, additionalContext: '' })
    request.flush({ data: {} })
    flushRunEnrichment('wf-1', false)
    flushInitialWorkflows([])
  })

  it('retryFailedStep refuses over-long text locally and prevents a double submit', () => {
    flushInitialWorkflows([snapshot])
    flushEnrichment()

    store.retryFailedStep('wf-1', { stepId: 'build', expectedRevision: 7, additionalContext: 'x'.repeat(4001) })
    http.expectNone((r) => r.url.endsWith('/failed-step-retries'))

    store.retryFailedStep('wf-1', { stepId: 'build', expectedRevision: 7 })
    store.retryFailedStep('wf-1', { stepId: 'build', expectedRevision: 7 })
    const requests = http.match((r) => r.url.endsWith('/wf-1/steps/build/failed-step-retries'))
    expect(requests).toHaveLength(1)
    requests[0]!.flush({ data: {} })
    flushRunEnrichment('wf-1', false)
    flushInitialWorkflows([])
  })

  it('retryFailedStep reuses the idempotency key after an ambiguous transport failure and renews it on a changed payload', () => {
    flushInitialWorkflows([snapshot])
    flushEnrichment()

    const payload = { stepId: 'build', expectedRevision: 7, additionalContext: 'Use staging' }
    store.retryFailedStep('wf-1', payload)
    const first = http.expectOne((r) => r.url.endsWith('/wf-1/steps/build/failed-step-retries'))
    const key = first.request.headers.get('Idempotency-Key')
    first.error(new ProgressEvent('error'))
    expect(store.retryFeedback()).toEqual(expect.objectContaining({ stepId: 'build', kind: 'error' }))

    store.retryFailedStep('wf-1', payload)
    const replay = http.expectOne((r) => r.url.endsWith('/wf-1/steps/build/failed-step-retries'))
    expect(replay.request.headers.get('Idempotency-Key')).toBe(key)
    replay.error(new ProgressEvent('error'))

    store.retryFailedStep('wf-1', { ...payload, additionalContext: 'Use production' })
    const changed = http.expectOne((r) => r.url.endsWith('/wf-1/steps/build/failed-step-retries'))
    expect(changed.request.headers.get('Idempotency-Key')).not.toBe(key)
    changed.error(new ProgressEvent('error'))
  })

  it('retryFailedStep reports a revision conflict and refetches the allowed actions', () => {
    flushInitialWorkflows([snapshot])
    flushEnrichment()

    store.retryFailedStep('wf-1', { stepId: 'build', expectedRevision: 7 })
    http
      .expectOne((r) => r.url.endsWith('/wf-1/steps/build/failed-step-retries'))
      .flush(
        { error: { code: 'REVISION_CONFLICT', message: 'The expected revision is stale.' } },
        { status: 409, statusText: 'Conflict' }
      )

    expect(store.retryFeedback()).toEqual(expect.objectContaining({ stepId: 'build', kind: 'conflict' }))
    expect(store.retryFeedback()?.message).toBe(
      'The workflow has changed. Allowed actions have been refreshed; review the new state.'
    )
    expect(store.retryingStepId()).toBeNull()
    flushRunEnrichment('wf-1', false)
    flushInitialWorkflows([])
  })

  it('retryFailedStep reports an idempotency-key collision without refetching as a plain conflict', () => {
    flushInitialWorkflows([snapshot])
    flushEnrichment()

    store.retryFailedStep('wf-1', { stepId: 'build', expectedRevision: 7 })
    http
      .expectOne((r) => r.url.endsWith('/wf-1/steps/build/failed-step-retries'))
      .flush(
        {
          error: {
            code: 'IDEMPOTENCY_KEY_COLLISION',
            message: 'The idempotency key was already used with a different request',
          },
        },
        { status: 409, statusText: 'Conflict' }
      )

    expect(store.retryFeedback()).toEqual(expect.objectContaining({ stepId: 'build', kind: 'collision' }))
    expect(store.retryFeedback()?.message).toBe(
      'The submission key already exists with different content. The retry was not resent.'
    )
    flushRunEnrichment('wf-1', false)
    flushInitialWorkflows([])
  })

  it('resumes research with a stable key after an ambiguous transport failure', () => {
    flushInitialWorkflows([snapshot])
    flushEnrichment()

    const payload = { stepId: 'build', expectedRevision: 7, additionalContext: 'VPN access granted' }
    store.resumeResearch('wf-1', payload)
    const first = http.expectOne((r) => r.url.endsWith('/wf-1/steps/build/research-resumptions'))
    const idempotencyKey = first.request.headers.get('Idempotency-Key')
    expect(idempotencyKey).toBeTruthy()
    expect(first.request.body).toEqual({
      namespaceId: 'ns-1',
      expectedRevision: 7,
      additionalContext: 'VPN access granted',
    })
    first.error(new ProgressEvent('error'))

    store.resumeResearch('wf-1', payload)
    const replay = http.expectOne((r) => r.url.endsWith('/wf-1/steps/build/research-resumptions'))
    expect(replay.request.headers.get('Idempotency-Key')).toBe(idempotencyKey)
    replay.flush({
      data: {
        workflowId: 'wf-1',
        stepId: 'build',
        attemptId: 'a-2',
        revision: 8,
        idempotent: true,
        submissionId: 'sub-1',
        queued: true,
      },
    })

    flushRunEnrichment('wf-1', false)
    flushInitialWorkflows([])
  })

  it('prevents double submit and refetches after a revision conflict', () => {
    flushInitialWorkflows([snapshot])
    flushEnrichment()

    const payload = { stepId: 'build', expectedRevision: 7, additionalContext: 'Credentials added' }
    store.resumeResearch('wf-1', payload)
    store.resumeResearch('wf-1', payload)
    const requests = http.match((r) => r.url.endsWith('/wf-1/steps/build/research-resumptions'))
    expect(requests).toHaveLength(1)
    requests[0]!.flush(
      { error: { code: 'WORKFLOW_REVISION_CONFLICT', message: 'Revision changed' } },
      { status: 409, statusText: 'Conflict' }
    )

    expect(store.researchResumptionFeedback()).toEqual(expect.objectContaining({ stepId: 'build', kind: 'conflict' }))
    expect(store.researchResumptionFeedback()?.message).toBe(
      'The workflow has changed. Allowed actions have been refreshed; review the new state.'
    )
    flushRunEnrichment('wf-1', false)
    flushInitialWorkflows([])
  })

  it('cancelAttempt cancels an attempt, then refetches the authoritative state', () => {
    flushInitialWorkflows([snapshot])
    flushEnrichment()

    store.cancelAttempt('wf-1', 'a-2', { expectedRevision: 4, reason: 'operator' })

    const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf-1/attempts/a-2/cancel')
    expect(request.request.method).toBe('POST')
    expect(request.request.body).toEqual({ expectedRevision: 4, reason: 'operator', namespaceId: 'ns-1' })
    request.flush({ data: { ok: true } })

    flushRunEnrichment('wf-1', false)
    flushInitialWorkflows([])
  })

  describe('Stop feedback', () => {
    function stopWith(respond: (request: ReturnType<typeof http.expectOne>) => void): void {
      flushInitialWorkflows([snapshot])
      flushEnrichment()
      store.cancelAttempt('wf-1', 'a-2', { expectedRevision: 4, reason: 'stop' })
      respond(http.expectOne((r) => r.url === '/api/factory/workflows/wf-1/attempts/a-2/cancel'))
    }

    it('reports a refused Stop (403 STOP_NOT_AUTHORIZED) and refreshes nothing', () => {
      stopWith((request) =>
        request.flush(
          { error: { code: 'STOP_NOT_AUTHORIZED', message: 'refused' } },
          { status: 403, statusText: 'Forbidden' }
        )
      )

      expect(store.stopFeedback()).toEqual({
        workflowId: 'wf-1',
        kind: 'not_authorized',
        message: 'You are not allowed to stop this run.',
      })
      http.expectNone((r) => r.url === '/api/factory/workflows')
    })

    it('reports an unreachable AgentOS (503 STOP_RUNTIME_UNAVAILABLE) as an error', () => {
      stopWith((request) =>
        request.flush(
          { error: { code: 'STOP_RUNTIME_UNAVAILABLE', message: 'down' } },
          { status: 503, statusText: 'Service Unavailable' }
        )
      )

      expect(store.stopFeedback()).toEqual({
        workflowId: 'wf-1',
        kind: 'error',
        message: 'AgentOS is unreachable; the run was not stopped.',
      })
    })

    it('reports a Stop whose kill is not proven as unconfirmed, then still refreshes the state', () => {
      stopWith((request) =>
        request.flush({ data: { status: 'interrupted', killResult: 'UNREACHABLE', killProven: false } })
      )

      expect(store.stopFeedback()).toEqual({
        workflowId: 'wf-1',
        kind: 'unconfirmed',
        message: 'Stop requested but the agents are not confirmed stopped. Retry stop.',
      })
      flushRunEnrichment('wf-1', false)
      flushInitialWorkflows([])
    })

    it('shows no feedback for a proven kill and clears the previous one on the next Stop', () => {
      store.stopFeedback.set({ workflowId: 'wf-1', kind: 'error', message: 'old' })
      stopWith((request) =>
        request.flush({ data: { status: 'interrupted', killResult: 'ACKNOWLEDGED', killProven: true } })
      )

      expect(store.stopFeedback()).toBeNull()
      flushRunEnrichment('wf-1', false)
      flushInitialWorkflows([])
    })
  })

  it('continueCost relays a threshold, then refetches the authoritative state', () => {
    flushInitialWorkflows([snapshot])
    flushEnrichment()

    store.continueCost('wf-1', { expectedThreshold: 12 })

    const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf-1/cost/continue')
    expect(request.request.method).toBe('POST')
    expect(request.request.body).toEqual({ expectedThreshold: 12 })
    expect(request.request.params.get('namespaceId')).toBe('ns-1')
    request.flush({ data: { ok: true } })

    flushRunEnrichment('wf-1', false)
    flushInitialWorkflows([])
  })

  it('stopCost relays a stop, then refetches the authoritative state', () => {
    flushInitialWorkflows([snapshot])
    flushEnrichment()

    store.stopCost('wf-1')

    const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf-1/cost/stop')
    expect(request.request.method).toBe('POST')
    expect(request.request.body).toEqual({})
    request.flush({ data: { ok: true } })

    flushRunEnrichment('wf-1', false)
    flushInitialWorkflows([])
  })

  // ---------------------------------------------------------------------------
  // Removed workflows → destroyed runs
  // ---------------------------------------------------------------------------

  it('merges active and removed workflows, mapping removed ones to destroyed runs', () => {
    const removed = {
      ...snapshot,
      workflowId: 'wf-removed',
      relations: { rootWorkflowId: 'wf-removed', ticket: 'ABC-9' },
      projection: { ...snapshot.projection, title: 'Removed workflow', status: 'removed' },
    }
    flushInitialWorkflows([snapshot], [removed])
    flushEnrichment()

    expect(store.runs()).toHaveLength(2)
    expect(store.activeRuns()).toHaveLength(1)
    expect(store.destroyedRuns()).toHaveLength(1)
    const [destroyed] = store.destroyedRuns()
    expect(destroyed?.title).toBe('Removed workflow')
    expect(destroyed?.status).toBe('destroyed')
    expect(store.visibleRuns()).toHaveLength(store.activeRuns().length)
    store.showDestroyed.set(true)
    expect(store.visibleRuns()).toHaveLength(2)
  })

  it('clears the scoped overview when one list fetch fails', () => {
    flushNamespaces([{ namespaceId: 'ns-1', name: 'Namespace' }])
    store.selectNamespace('ns-1')
    const current = http.match((r) => r.url === '/api/factory/workflows').filter((r) => !r.cancelled)
    current
      .find((r) => r.request.params.get('state') === 'active')!
      .flush({ data: { namespaceId: '', state: 'active', items: [snapshot] } })
    current
      .find((r) => r.request.params.get('state') === 'removed')!
      .flush({ error: { code: 'BOOM' } }, { status: 500, statusText: 'Server Error' })

    expect(store.activeRuns()).toEqual([])
    expect(store.overviewError()?.code).toBe('BOOM')
    flushUsageSummary('ns-1')
  })

  it('debounces finish events and freezes the other running workflow', () => {
    jest.useFakeTimers()
    try {
      flushInitialWorkflows(
        [snapshot, snapshotFor('wf-2', 'ns-1', 'Second')],
        [],
        [],
        [
          { id: 'wf-1', cost: 1, status: 'running' },
          { id: 'wf-2', cost: 2, status: 'running' },
        ]
      )
      flushRunEnrichment('wf-1', false)
      flushRunEnrichment('wf-2', false)
      const source = FakeEventSource.instances.at(-1)!
      for (let i = 0; i < 3; i++) {
        source.emit(
          'workflow-run-finished',
          JSON.stringify({ workflowId: 'wf-1', namespaceId: 'ns-1', status: 'completed' })
        )
      }
      jest.advanceTimersByTime(2000)
      // wf-1 finished (fresh 4); wf-2 is still running, so its fresh 8 is ignored and its shown 2 stays frozen.
      flushUsageSummary('ns-1', [
        { id: 'wf-1', cost: 4, status: 'completed' },
        { id: 'wf-2', cost: 8, status: 'running' },
      ])
      expect(store.costs().costUsd).toBe(6)
      expect(store.runs().find((run) => run.id === 'wf-2')?.costUsd).toBe(2)
      http.expectNone((r) => r.url === USAGE_SUMMARY_URL)
    } finally {
      jest.useRealTimers()
    }
  })

  it('overlays removed runs from the namespace summary even when hidden', () => {
    const removed = {
      ...snapshot,
      workflowId: 'wf-removed',
      projection: { ...snapshot.projection, status: 'completed' },
    }
    flushInitialWorkflows(
      [],
      [removed],
      [],
      [{ id: 'wf-removed', cost: 3.5, totalTokens: 90, status: 'completed', lifecycle: 'removed' }]
    )
    expect(store.destroyedRuns()[0]?.costUsd).toBe(3.5)
    expect(store.costs().costUsd).toBe(3.5)
    expect(store.visibleRuns()).toHaveLength(0)
  })

  // ---------------------------------------------------------------------------
  // stop / remove / restore governed actions
  // ---------------------------------------------------------------------------

  it('stop cancels the active attempt resolved from the cancel_attempt allowed action', () => {
    flushInitialWorkflows([snapshot])
    flushEnrichment(
      { workflowId: 'wf-1' },
      { workflowId: 'wf-1', items: [] },
      { workflowId: 'wf-1', data: [] },
      { allowedActions: [{ type: 'cancel_attempt', attemptId: 'a-1', expectedRevision: 5 }], blockers: [] }
    )

    store.stop('wf-1')

    const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf-1/attempts/a-1/cancel')
    expect(request.request.method).toBe('POST')
    expect(request.request.body).toEqual({ expectedRevision: 5, reason: 'stop', namespaceId: 'ns-1' })
    expect(request.request.params.get('namespaceId')).toBe('ns-1')
    request.flush({ data: { ok: true } })

    flushRunEnrichment('wf-1', false)
    flushInitialWorkflows([])
  })

  it('stop resolves the attempt and revision from a real running attempt', () => {
    flushInitialWorkflows([snapshot])
    flushEnrichment(
      { workflowId: 'wf-1' },
      { workflowId: 'wf-1', items: [] },
      {
        workflowId: 'wf-1',
        data: [
          {
            attemptId: 'a-9',
            stepId: 'build',
            attemptNumber: 1,
            agentName: 'builder',
            status: 'running',
            caseId: 'case-9',
            revision: 3,
          },
        ],
      },
      { allowedActions: [], blockers: [] }
    )

    store.stop('wf-1')

    const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf-1/attempts/a-9/cancel')
    expect(request.request.body).toEqual({ expectedRevision: 3, reason: 'stop', namespaceId: 'ns-1' })
    request.flush({ data: { ok: true } })

    flushRunEnrichment('wf-1', false)
    flushInitialWorkflows([])
  })

  it('stop does nothing (never fabricates) when no active attempt is resolvable', () => {
    flushInitialWorkflows([snapshot])
    flushEnrichment()

    store.stop('wf-1')

    http.expectNone((r) => r.url.includes('/cancel'))
    http.expectNone((r) => r.url === '/api/factory/workflows')
  })

  it('remove deletes the workflow, then refetches the authoritative state', () => {
    flushInitialWorkflows([snapshot])
    flushEnrichment()

    store.remove('wf-1')

    const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf-1')
    expect(request.request.method).toBe('DELETE')
    expect(request.request.params.get('namespaceId')).toBe('ns-1')
    request.flush({ data: { status: 'removed' } })

    flushRunEnrichment('wf-1', false)
    flushInitialWorkflows([])
  })

  it('remove degrades silently on failure', () => {
    flushInitialWorkflows([snapshot])
    flushEnrichment()

    store.remove('wf-1')

    http
      .expectOne((r) => r.url === '/api/factory/workflows/wf-1')
      .flush({ error: { code: 'BOOM' } }, { status: 500, statusText: 'Server Error' })

    http.expectNone((r) => r.url === '/api/factory/workflows')
  })

  it('restore posts to /restore, then refetches the authoritative state', () => {
    flushInitialWorkflows([snapshot])
    flushEnrichment()

    store.restore('wf-1')

    const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf-1/restore')
    expect(request.request.method).toBe('POST')
    expect(request.request.body).toEqual({})
    expect(request.request.params.get('namespaceId')).toBe('ns-1')
    request.flush({ data: { status: 'active' } })

    flushRunEnrichment('wf-1', false)
    flushInitialWorkflows([])
  })

  it('restore degrades silently on failure', () => {
    flushInitialWorkflows([snapshot])
    flushEnrichment()

    store.restore('wf-1')

    http
      .expectOne((r) => r.url === '/api/factory/workflows/wf-1/restore')
      .flush({ error: { code: 'BOOM' } }, { status: 500, statusText: 'Server Error' })

    http.expectNone((r) => r.url === '/api/factory/workflows')
  })

  // ---------------------------------------------------------------------------
  // WZ-36699: event-driven refresh. Nothing is polled; the only periodic read left is the 20 s actions fallback.
  // ---------------------------------------------------------------------------

  describe('event-driven refresh without polling (WZ-36699)', () => {
    interface Seen {
      url: string
      namespaceId: string | null
      state: string | null
      caseCosts: boolean
    }
    interface Answers {
      items?: unknown[]
      attempts?: unknown[]
    }

    const SUMMARY_URL = '/api/factory/usage/summary'
    const LIST_URL = '/api/factory/workflows'
    const NO_FIGURES = { cost: 0, unknownCostCount: 0, totalTokens: 0, inputTokens: 0, outputTokens: 0 }
    const RUN_READS: Array<[suffix: string, body: unknown]> = [
      ['/human-waits', { waits: [], unreadableCaseIds: [] }],
      ['/actions', { allowedActions: [], blockers: [] }],
      ['/timing', { startedAt }],
      ['/metrics', { workflowId: 'wf' }],
      ['/evidence', { items: [] }],
      ['/interactions', { items: [] }],
      ['/agent-questions', []],
    ]
    const runningAttempt = {
      attemptId: 'a-9',
      stepId: 'build',
      attemptNumber: 1,
      agentName: 'builder',
      status: 'running',
      caseId: 'case-9',
      revision: 3,
    }

    let visibility: { mockReturnValue(value: DocumentVisibilityState): unknown; mockRestore(): void }

    /**
     * Builds the store under fake timers: its timers are created in the constructor, so they must be created after
     * `useFakeTimers`. The tab is visible unless a test says otherwise.
     */
    function withFakeTimers(body: () => void): () => void {
      return () => {
        http.match(() => true)
        TestBed.resetTestingModule()
        jest.useFakeTimers()
        visibility = jest.spyOn(document, 'visibilityState', 'get').mockReturnValue('visible')
        try {
          setupStore()
          body()
        } finally {
          store.ngOnDestroy()
          visibility.mockRestore()
          jest.useRealTimers()
        }
      }
    }

    function bodyFor(seen: Seen, answers: Answers): unknown {
      if (seen.url === SUMMARY_URL) {
        return {
          namespaceId: seen.namespaceId,
          observedAt: '',
          total: NO_FIGURES,
          byWorkflow: {},
          unavailableWorkflowIds: [],
          workflowStates: {},
        }
      }
      if (seen.url === LIST_URL) {
        const items = (answers.items ?? [snapshot]).filter(
          (item) => (item as { namespaceId?: string }).namespaceId === seen.namespaceId
        )
        return { items: seen.state === 'active' ? items : [] }
      }
      if (seen.url.endsWith('/attempts')) return answers.attempts ?? []
      return RUN_READS.find(([suffix]) => seen.url.endsWith(suffix))?.[1] ?? {}
    }

    /** Answers every open request, round after round, until the store is idle, and returns what was requested. */
    function answerUntilIdle(answers: Answers = {}): Seen[] {
      const seen: Seen[] = []
      for (let round = 0; round < 8; round += 1) {
        const open = http.match(() => true)
        if (open.length === 0) break
        for (const request of open) {
          const { url, params } = request.request
          const entry: Seen = {
            url,
            namespaceId: params.get('namespaceId'),
            state: params.get('state'),
            caseCosts: params.has('includeCaseCosts'),
          }
          seen.push(entry)
          request.flush({ data: bodyFor(entry, answers) })
        }
      }
      return seen
    }

    /** Workstream mode on ns-1 with wf-1 loaded, enriched and its summary answered. */
    function startWorkstreamMode(): void {
      flushInitialWorkflows([snapshot])
      answerUntilIdle()
    }

    const allModeItems = [snapshotFor('wf-a', 'ns-a', 'Run A'), snapshotFor('wf-b', 'ns-b', 'Run B')]

    /** All workstreams mode on two mapped namespaces, each with one running run, everything answered. */
    function startAllMode(): void {
      http
        .expectOne((r) => r.url === '/api/agentos/api/namespaces')
        .flush({
          data: [
            { namespaceId: 'ns-a', name: 'Alpha' },
            { namespaceId: 'ns-b', name: 'Beta' },
          ],
        })
      answerUntilIdle({ items: allModeItems })
    }

    function lastSource(): FakeEventSource {
      return FakeEventSource.instances.at(-1)!
    }

    /** The stream drops after having been open, then comes back: SseService emits `reconnected$`. */
    function reconnectStream(): void {
      const dropped = lastSource()
      dropped.onopen?.(new Event('open'))
      dropped.onerror?.(new Event('error'))
      jest.advanceTimersByTime(2000)
      lastSource().onopen?.(new Event('open'))
    }

    const summaryNamespaces = (seen: Seen[]): Array<string | null> =>
      seen
        .filter((entry) => entry.url === SUMMARY_URL)
        .map((entry) => entry.namespaceId)
        .sort()
    const listStates = (seen: Seen[]): Array<string | null> =>
      seen
        .filter((entry) => entry.url === LIST_URL)
        .map((entry) => `${entry.namespaceId}:${entry.state}`)
        .sort()

    // -- AC1: no periodic HTTP --------------------------------------------------

    it(
      'issues no HTTP call for 5 minutes in All workstreams mode while the stream stays open',
      withFakeTimers(() => {
        startAllMode()
        expect(store.selectedNamespaceId()).toBeNull()
        expect(FakeEventSource.instances).toHaveLength(1)
        expect(lastSource().url).toBe('/api/factory/workflows/stream?namespaceId=ns-a&namespaceId=ns-b')

        jest.advanceTimersByTime(5 * 60_000)

        expect(answerUntilIdle({ items: allModeItems })).toEqual([])
        expect(FakeEventSource.instances).toHaveLength(1)
        expect(lastSource().closed).toBe(false)
      })
    )

    it(
      'issues no HTTP call for 5 minutes in workstream mode with a running run selected',
      withFakeTimers(() => {
        startWorkstreamMode()
        store.selectSession('wf-1')
        answerUntilIdle()
        expect(store.session('wf-1')?.status).toBe('running')

        jest.advanceTimersByTime(5 * 60_000)

        expect(answerUntilIdle()).toEqual([])
      })
    )

    // -- AC8: 20 s actions-only fallback ------------------------------------------

    it(
      're-reads only the allowed actions every 20 s while an agent attempt runs and the tab is visible',
      withFakeTimers(() => {
        startWorkstreamMode()
        store.selectSession('wf-1')
        answerUntilIdle({ attempts: [runningAttempt] })
        expect(store.session('wf-1')?.attempts?.some((attempt) => attempt.status === 'running')).toBe(true)

        jest.advanceTimersByTime(19_999)
        expect(answerUntilIdle()).toEqual([])
        jest.advanceTimersByTime(1)
        expect(answerUntilIdle()).toEqual([
          expect.objectContaining({ url: '/api/factory/workflows/wf-1/actions', namespaceId: 'ns-1' }),
        ])

        jest.advanceTimersByTime(20_000)
        const second = answerUntilIdle()
        expect(second.map((entry) => entry.url)).toEqual(['/api/factory/workflows/wf-1/actions'])
        expect(second.some((entry) => /\/(metrics|timing)$/.test(entry.url) || entry.url === SUMMARY_URL)).toBe(false)

        visibility.mockReturnValue('hidden')
        jest.advanceTimersByTime(60_000)
        expect(answerUntilIdle()).toEqual([])
      })
    )

    it(
      'does not read the actions when no agent attempt is running',
      withFakeTimers(() => {
        startWorkstreamMode()
        store.selectSession('wf-1')
        answerUntilIdle({ attempts: [{ ...runningAttempt, status: 'completed' }] })

        jest.advanceTimersByTime(60_000)

        expect(answerUntilIdle()).toEqual([])
      })
    )

    it(
      'stops the actions fallback once the run is no longer selected',
      withFakeTimers(() => {
        startWorkstreamMode()
        store.selectSession('wf-1')
        answerUntilIdle({ attempts: [runningAttempt] })
        store.clearSessionSelection('wf-1')

        jest.advanceTimersByTime(60_000)

        expect(answerUntilIdle()).toEqual([])
      })
    )

    // -- AC8: the detail follows invalidations, not a timer --------------------------

    it(
      'reloads the viewed run on its invalidation and never on a timer',
      withFakeTimers(() => {
        startWorkstreamMode()
        store.selectSession('wf-1')
        answerUntilIdle()

        jest.advanceTimersByTime(60_000)
        expect(answerUntilIdle()).toEqual([])

        lastSource().emit('workflow-projection-updated', JSON.stringify({ workflowId: 'wf-1', namespaceId: 'ns-1' }))
        const seen = answerUntilIdle()
        expect(seen.filter((entry) => entry.url.endsWith('/wf-1/metrics') && entry.caseCosts)).toHaveLength(1)
        expect(seen.filter((entry) => entry.url.endsWith('/wf-1/timing'))).toHaveLength(1)
        expect(listStates(seen)).toEqual(['ns-1:active', 'ns-1:removed'])
        expect(summaryNamespaces(seen)).toEqual([])

        jest.advanceTimersByTime(60_000)
        expect(answerUntilIdle()).toEqual([])
      })
    )

    // -- AC9: reconnect ------------------------------------------------------------

    it(
      'reloads the summary, the overview and the viewed run once when the stream reconnects (workstream mode)',
      withFakeTimers(() => {
        startWorkstreamMode()
        store.selectSession('wf-1')
        answerUntilIdle()

        reconnectStream()

        const seen = answerUntilIdle()
        expect(summaryNamespaces(seen)).toEqual(['ns-1'])
        expect(listStates(seen)).toEqual(['ns-1:active', 'ns-1:removed'])
        expect(seen.filter((entry) => entry.url.endsWith('/wf-1/metrics') && entry.caseCosts)).toHaveLength(1)
        expect(FakeEventSource.instances).toHaveLength(2)

        jest.advanceTimersByTime(60_000)
        expect(answerUntilIdle()).toEqual([])
      })
    )

    it(
      'reloads one summary per namespace, the overview and the viewed run once when the stream reconnects (All mode)',
      withFakeTimers(() => {
        startAllMode()
        store.selectSession('wf-a', 'ns-a')
        answerUntilIdle({ items: allModeItems })

        reconnectStream()

        const seen = answerUntilIdle({ items: allModeItems })
        expect(summaryNamespaces(seen)).toEqual(['ns-a', 'ns-b'])
        expect(listStates(seen)).toEqual(['ns-a:active', 'ns-a:removed', 'ns-b:active', 'ns-b:removed'])
        expect(seen.filter((entry) => entry.url.endsWith('/wf-a/metrics') && entry.caseCosts)).toHaveLength(1)
        expect(seen.filter((entry) => entry.url.endsWith('/wf-b/metrics'))).toHaveLength(1)
        // The unchanged namespace set neither reopens the stream nor loops back through reconnected$.
        expect(FakeEventSource.instances).toHaveLength(2)

        jest.advanceTimersByTime(60_000)
        expect(answerUntilIdle({ items: allModeItems })).toEqual([])
      })
    )

    // -- AC4: a finish event reloads only its namespace -------------------------------

    it(
      'reloads only the summary of the namespace whose run finished, once per burst',
      withFakeTimers(() => {
        startAllMode()
        const finished = (namespaceId: string): void =>
          lastSource().emit(
            'workflow-run-finished',
            JSON.stringify({ workflowId: 'wf-x', namespaceId, status: 'completed' })
          )

        finished('ns-a')
        finished('ns-a')
        finished('ns-a')
        finished('ns-elsewhere')
        jest.advanceTimersByTime(1999)
        expect(answerUntilIdle({ items: allModeItems })).toEqual([])
        jest.advanceTimersByTime(1)
        expect(summaryNamespaces(answerUntilIdle({ items: allModeItems }))).toEqual(['ns-a'])

        finished('ns-b')
        jest.advanceTimersByTime(2000)
        expect(summaryNamespaces(answerUntilIdle({ items: allModeItems }))).toEqual(['ns-b'])

        jest.advanceTimersByTime(60_000)
        expect(answerUntilIdle({ items: allModeItems })).toEqual([])
      })
    )

    it('flags the cost pill when the summary of a namespace cannot be loaded', () => {
      flushInitialWorkflows([snapshot], [], [], 'manual')
      expect(store.usageUnavailable()).toBe(false)

      http.expectOne((r) => r.url === SUMMARY_URL).flush({}, { status: 500, statusText: 'Server Error' })

      expect(store.usageUnavailable()).toBe(true)
      http.match(() => true)
    })
  })
})
