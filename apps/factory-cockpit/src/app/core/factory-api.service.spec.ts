import { provideHttpClient } from '@angular/common/http'
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing'
import { TestBed } from '@angular/core/testing'
import {
  FullWorkflowDefinition,
  FactoryApiError,
  FactoryApiService,
  extractWorkflowDefinitionDiagnostics,
} from './factory-api.service'

describe('FactoryApiService', () => {
  let service: FactoryApiService
  let http: HttpTestingController

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [provideHttpClient(), provideHttpClientTesting()],
    })
    service = TestBed.inject(FactoryApiService)
    http = TestBed.inject(HttpTestingController)
  })

  afterEach(() => http.verify())

  it('loads the namespace usage summary from Factory', () => {
    const result = jest.fn()
    service.getUsageSummary('ns-1').subscribe(result)
    const request = http.expectOne((r) => r.url === '/api/factory/usage/summary')
    expect(request.request.params.get('namespaceId')).toBe('ns-1')
    const payload = {
      namespaceId: 'ns-1',
      byWorkflow: {},
      workflowStates: {},
      unavailableWorkflowIds: [],
      total: {},
      observedAt: '',
    }
    request.flush({ data: payload })
    expect(result).toHaveBeenCalledWith(payload)
  })

  it('unwraps the { data } envelope for the workflow list', () => {
    let result: unknown[] | undefined
    service.getWorkflows('active', 'ns-1').subscribe((items) => (result = items))

    const request = http.expectOne((r) => r.url === '/api/factory/workflows')
    expect(request.request.method).toBe('GET')
    expect(request.request.params.get('state')).toBe('active')
    expect(request.request.params.get('namespaceId')).toBe('ns-1')
    request.flush({ data: { namespaceId: '', state: 'active', items: [{ workflowId: 'wf-1' }] } })

    expect(result).toEqual([{ workflowId: 'wf-1' }])
  })

  it('returns raw arrays that are not wrapped in an envelope', () => {
    let result: unknown[] | undefined
    service.getWorkflows('removed', 'ns-1').subscribe((items) => (result = items))

    http.expectOne((r) => r.url === '/api/factory/workflows').flush([{ workflowId: 'wf-removed' }])

    expect(result).toEqual([{ workflowId: 'wf-removed' }])
  })

  it('reads human waits in the workflow namespace and timestamps the successful response', () => {
    const result = jest.fn()
    service.getHumanWaits('wf/1', 'ns-1').subscribe(result)
    const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf%2F1/human-waits')
    expect(request.request.params.get('namespaceId')).toBe('ns-1')
    request.flush({ data: { waits: [], unreadableCaseIds: ['case-2'] } })
    expect(result).toHaveBeenCalledWith({ waits: [], unreadableCaseIds: ['case-2'], fetchedAt: expect.any(String) })
  })

  it('always scopes workflow detail reads by namespace', () => {
    service.getWorkflow('wf-1', '  ns-1  ').subscribe()

    const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf-1')
    expect(request.request.headers.get('X-Correlation-Id')).toBeTruthy()
    expect(request.request.headers.get('X-Namespace-Id')).toBe('ns-1')
    expect(request.request.params.get('namespaceId')).toBe('ns-1')
    request.flush({ data: { workflowId: 'wf-1' } })
  })

  it('adds the namespace query param and header only when non-blank', () => {
    service.getTiming('wf-1', '  ns-42  ').subscribe()

    const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf-1/timing')
    expect(request.request.params.get('namespaceId')).toBe('ns-42')
    expect(request.request.headers.get('X-Namespace-Id')).toBe('ns-42')
    request.flush({ data: { workflowId: 'wf-1' } })
  })

  it('omits the namespace param and header for a blank namespace', () => {
    service.getEvidence('wf-1', '   ').subscribe()

    const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf-1/evidence')
    expect(request.request.params.has('namespaceId')).toBe(false)
    expect(request.request.headers.has('X-Namespace-Id')).toBe(false)
    request.flush({ data: { items: [] } })
  })

  it('only opts into case costs when requested', () => {
    service.getMetrics('wf-1', 'ns-1').subscribe()
    const overview = http.expectOne((r) => r.url.endsWith('/wf-1/metrics'))
    expect(overview.request.params.has('includeCaseCosts')).toBe(false)
    overview.flush({ data: {} })
    service.getMetrics('wf-1', 'ns-1', { includeCaseCosts: true }).subscribe()
    const detail = http.expectOne((r) => r.url.endsWith('/wf-1/metrics'))
    expect(detail.request.params.get('includeCaseCosts')).toBe('true')
    expect(detail.request.params.get('namespaceId')).toBe('ns-1')
    detail.flush({ data: { caseCosts: {} } })
  })

  it('normalizes HTTP failures into a structured error', () => {
    let error: FactoryApiError | undefined
    service.getMetrics('missing').subscribe({ error: (e: FactoryApiError) => (error = e) })

    http
      .expectOne((r) => r.url === '/api/factory/workflows/missing/metrics')
      .flush(
        { error: { code: 'WORKFLOW_NOT_FOUND', message: 'Unknown workflow' } },
        { status: 404, statusText: 'Not Found' }
      )

    expect(error).toEqual(
      expect.objectContaining({ code: 'WORKFLOW_NOT_FOUND', message: 'Unknown workflow', status: 404 })
    )
  })

  it('returns an empty list when the payload carries no items', () => {
    let result: unknown[] | undefined
    service.getWorkflows('active', 'ns-1').subscribe((items) => (result = items))

    http.expectOne((r) => r.url === '/api/factory/workflows').flush({ data: { state: 'active' } })

    expect(result).toEqual([])
  })

  describe('getInteractions', () => {
    it('unwraps the { data } envelope and sends state=all by default', () => {
      let result: unknown[] | undefined
      service.getInteractions('wf-1').subscribe((items) => (result = items))

      const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf-1/interactions')
      expect(request.request.method).toBe('GET')
      expect(request.request.params.get('state')).toBe('all')
      expect(request.request.headers.get('X-Correlation-Id')).toBeTruthy()
      request.flush({ data: [{ interactionId: 'i-1' }] })

      expect(result).toEqual([{ interactionId: 'i-1' }])
    })

    it('unwraps a nested { data: { items: [...] } } payload and forwards namespace/state', () => {
      let result: unknown[] | undefined
      service.getInteractions('wf-1', '  ns-42  ', 'open').subscribe((items) => (result = items))

      const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf-1/interactions')
      expect(request.request.params.get('state')).toBe('open')
      expect(request.request.params.get('namespaceId')).toBe('ns-42')
      expect(request.request.headers.get('X-Namespace-Id')).toBe('ns-42')
      request.flush({ data: { items: [{ interactionId: 'i-2' }] } })

      expect(result).toEqual([{ interactionId: 'i-2' }])
    })

    it('returns raw arrays and empty arrays for malformed payloads', () => {
      let raw: unknown[] | undefined
      service.getInteractions('wf-1').subscribe((items) => (raw = items))
      http.expectOne((r) => r.url === '/api/factory/workflows/wf-1/interactions').flush([{ interactionId: 'i-3' }])
      expect(raw).toEqual([{ interactionId: 'i-3' }])

      let empty: unknown[] | undefined
      service.getInteractions('wf-1').subscribe((items) => (empty = items))
      http.expectOne((r) => r.url === '/api/factory/workflows/wf-1/interactions').flush({ data: { foo: 'bar' } })
      expect(empty).toEqual([])
    })

    it('encodes the workflow id in the path', () => {
      service.getInteractions('wf/1 2').subscribe()

      const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf%2F1%202/interactions')
      request.flush({ data: [] })
    })
  })

  describe('getAttempts', () => {
    it('unwraps the { data: [...] } envelope', () => {
      let result: unknown[] | undefined
      service.getAttempts('wf-1').subscribe((items) => (result = items))

      const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf-1/attempts')
      expect(request.request.method).toBe('GET')
      expect(request.request.headers.get('X-Correlation-Id')).toBeTruthy()
      expect(request.request.params.has('namespaceId')).toBe(false)
      request.flush({ data: [{ attemptId: 'a-1', stepId: 'build', attemptNumber: 1 }] })

      expect(result).toEqual([{ attemptId: 'a-1', stepId: 'build', attemptNumber: 1 }])
    })

    it('unwraps a nested { data: { items: [...] } } payload and forwards the namespace', () => {
      let result: unknown[] | undefined
      service.getAttempts('wf-1', '  ns-42  ').subscribe((items) => (result = items))

      const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf-1/attempts')
      expect(request.request.params.get('namespaceId')).toBe('ns-42')
      expect(request.request.headers.get('X-Namespace-Id')).toBe('ns-42')
      request.flush({ data: { items: [{ attemptId: 'a-2' }] } })

      expect(result).toEqual([{ attemptId: 'a-2' }])
    })

    it('returns raw arrays and empty arrays for malformed payloads', () => {
      let raw: unknown[] | undefined
      service.getAttempts('wf-1').subscribe((items) => (raw = items))
      http.expectOne((r) => r.url === '/api/factory/workflows/wf-1/attempts').flush([{ attemptId: 'a-3' }])
      expect(raw).toEqual([{ attemptId: 'a-3' }])

      let empty: unknown[] | undefined
      service.getAttempts('wf-1').subscribe((items) => (empty = items))
      http.expectOne((r) => r.url === '/api/factory/workflows/wf-1/attempts').flush({ data: { foo: 'bar' } })
      expect(empty).toEqual([])
    })

    it('encodes the workflow id in the path', () => {
      service.getAttempts('wf/1 2').subscribe()

      const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf%2F1%202/attempts')
      request.flush({ data: [] })
    })

    it('normalizes HTTP failures into a structured error', () => {
      let error: FactoryApiError | undefined
      service.getAttempts('missing').subscribe({ error: (e: FactoryApiError) => (error = e) })

      http
        .expectOne((r) => r.url === '/api/factory/workflows/missing/attempts')
        .flush({ error: { code: 'WORKFLOW_NOT_FOUND' } }, { status: 404, statusText: 'Not Found' })

      expect(error).toEqual(expect.objectContaining({ code: 'WORKFLOW_NOT_FOUND', status: 404 }))
    })
  })

  describe('getActions', () => {
    it('unwraps { data: { allowedActions, blockers } } and forwards the namespace', () => {
      let result: { allowedActions: unknown[]; blockers: unknown[] } | undefined
      service.getActions('wf-1', '  ns-42  ').subscribe((r) => (result = r))

      const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf-1/actions')
      expect(request.request.method).toBe('GET')
      expect(request.request.params.get('namespaceId')).toBe('ns-42')
      expect(request.request.headers.get('X-Namespace-Id')).toBe('ns-42')
      expect(request.request.headers.get('X-Correlation-Id')).toBeTruthy()
      request.flush({
        data: {
          allowedActions: [{ type: 'retry', stepId: 'build', expectedRevision: 7 }],
          blockers: [{ code: 'STEP_BLOCKED', stepId: 'build', message: 'Step build blocked' }],
        },
      })

      expect(result).toEqual({
        allowedActions: [{ type: 'retry', stepId: 'build', expectedRevision: 7 }],
        blockers: [{ code: 'STEP_BLOCKED', stepId: 'build', message: 'Step build blocked' }],
      })
    })

    it('normalizes malformed payloads to empty arrays', () => {
      let result: { allowedActions: unknown[]; blockers: unknown[] } | undefined
      service.getActions('wf-1').subscribe((r) => (result = r))

      const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf-1/actions')
      expect(request.request.params.has('namespaceId')).toBe(false)
      expect(request.request.headers.has('X-Namespace-Id')).toBe(false)
      request.flush({ data: { foo: 'bar' } })

      expect(result).toEqual({ allowedActions: [], blockers: [] })
    })

    it('encodes the workflow id and normalizes failures', () => {
      let error: FactoryApiError | undefined
      service.getActions('wf/1 2').subscribe({ error: (e: FactoryApiError) => (error = e) })

      http
        .expectOne((r) => r.url === '/api/factory/workflows/wf%2F1%202/actions')
        .flush({ error: { code: 'WORKFLOW_NOT_FOUND' } }, { status: 404, statusText: 'Not Found' })

      expect(error).toEqual(expect.objectContaining({ code: 'WORKFLOW_NOT_FOUND', status: 404 }))
    })
  })

  describe('workflow lifecycle endpoints (remove, restore, purge)', () => {
    it('removeWorkflow sends a DELETE to the encoded route with namespace and correlation id', () => {
      let result: unknown
      service.removeWorkflow('wf/1 2', 'ns/1').subscribe((r) => (result = r))

      const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf%2F1%202')
      expect(request.request.method).toBe('DELETE')
      expect(request.request.params.get('namespaceId')).toBe('ns/1')
      expect(request.request.headers.get('X-Namespace-Id')).toBe('ns/1')
      expect(request.request.headers.get('X-Correlation-Id')).toBeTruthy()
      request.flush({ data: { status: 'removed', workflowId: 'wf/1 2' } })

      expect(result).toEqual({ status: 'removed', workflowId: 'wf/1 2' })
    })

    it('removeWorkflow omits the namespace when none is given', () => {
      service.removeWorkflow('wf-1').subscribe()

      const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf-1')
      expect(request.request.method).toBe('DELETE')
      expect(request.request.params.has('namespaceId')).toBe(false)
      expect(request.request.headers.has('X-Namespace-Id')).toBe(false)
      request.flush({ data: { status: 'removed' } })
    })

    it('removeWorkflow normalizes HTTP failures into a structured error', () => {
      let error: FactoryApiError | undefined
      service.removeWorkflow('missing').subscribe({ error: (e: FactoryApiError) => (error = e) })

      http
        .expectOne((r) => r.url === '/api/factory/workflows/missing')
        .flush({ error: { code: 'WORKFLOW_NOT_FOUND' } }, { status: 404, statusText: 'Not Found' })

      expect(error).toEqual(expect.objectContaining({ code: 'WORKFLOW_NOT_FOUND', status: 404 }))
    })

    it('restoreWorkflow posts an empty body to the encoded /restore route', () => {
      let result: unknown
      service.restoreWorkflow('wf/1 2', 'ns/1').subscribe((r) => (result = r))

      const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf%2F1%202/restore')
      expect(request.request.method).toBe('POST')
      expect(request.request.body).toEqual({})
      expect(request.request.params.get('namespaceId')).toBe('ns/1')
      expect(request.request.headers.get('X-Namespace-Id')).toBe('ns/1')
      expect(request.request.headers.get('X-Correlation-Id')).toBeTruthy()
      request.flush({ data: { status: 'active' } })

      expect(result).toEqual({ status: 'active' })
    })

    it('restoreWorkflow omits the namespace and normalizes failures', () => {
      let error: FactoryApiError | undefined
      service.restoreWorkflow('wf-1').subscribe({ error: (e: FactoryApiError) => (error = e) })

      const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf-1/restore')
      expect(request.request.method).toBe('POST')
      expect(request.request.params.has('namespaceId')).toBe(false)
      request.flush({ error: { code: 'WORKFLOW_NOT_REMOVED' } }, { status: 409, statusText: 'Conflict' })

      expect(error).toEqual(expect.objectContaining({ code: 'WORKFLOW_NOT_REMOVED', status: 409 }))
    })

    it('purgeWorkflow posts an empty body to the encoded /purge route', () => {
      let result: unknown
      service.purgeWorkflow('wf/1 2', 'ns/1').subscribe((r) => (result = r))

      const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf%2F1%202/purge')
      expect(request.request.method).toBe('POST')
      expect(request.request.body).toEqual({})
      expect(request.request.params.get('namespaceId')).toBe('ns/1')
      expect(request.request.headers.get('X-Namespace-Id')).toBe('ns/1')
      expect(request.request.headers.get('X-Correlation-Id')).toBeTruthy()
      request.flush({ data: { status: 'purged' } })

      expect(result).toEqual({ status: 'purged' })
    })

    it('purgeWorkflow omits the namespace and normalizes failures', () => {
      let error: FactoryApiError | undefined
      service.purgeWorkflow('wf-1').subscribe({ error: (e: FactoryApiError) => (error = e) })

      const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf-1/purge')
      expect(request.request.params.has('namespaceId')).toBe(false)
      request.flush({ error: { code: 'FORBIDDEN_ADMIN_REQUIRED' } }, { status: 403, statusText: 'Forbidden' })

      expect(error).toEqual(expect.objectContaining({ code: 'FORBIDDEN_ADMIN_REQUIRED', status: 403 }))
    })
  })

  it('preserves structured backend error details for safe fallback links', () => {
    let error: FactoryApiError | undefined
    service.getAgentQuestions('wf-1', 'ns-1').subscribe({ error: (value: FactoryApiError) => (error = value) })

    http
      .expectOne((r) => r.url.endsWith('/wf-1/agent-questions'))
      .flush(
        {
          error: {
            code: 'AGENT_QUESTIONS_UNAVAILABLE',
            message: 'AgentOS unavailable',
            details: { caseId: 'case-1', namespaceId: 'ns-1', workflowId: 'wf-1', stepId: 'design' },
          },
        },
        { status: 503, statusText: 'Unavailable' }
      )

    expect(error).toEqual(
      expect.objectContaining({
        code: 'AGENT_QUESTIONS_UNAVAILABLE',
        details: { caseId: 'case-1', namespaceId: 'ns-1', workflowId: 'wf-1', stepId: 'design' },
      })
    )
  })

  describe('governed action POSTs', () => {
    it('posts correction decisions with scoped identity and omits absent guidance', () => {
      service
        .decideCorrection(
          'wf/1',
          {
            namespaceId: 'ns-1',
            interactionId: 'i',
            expectedRevision: 4,
            decision: 'stop_correction',
          },
          'key-1'
        )
        .subscribe()
      const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf%2F1/correction-decisions')
      expect(request.request.body).toEqual({
        namespaceId: 'ns-1',
        interactionId: 'i',
        expectedRevision: 4,
        decision: 'stop_correction',
      })
      expect(request.request.headers.get('Idempotency-Key')).toBe('key-1')
      expect(request.request.headers.get('X-Namespace-Id')).toBe('ns-1')
      expect(request.request.params.get('namespaceId')).toBe('ns-1')
      request.flush({ data: {} })
    })
    it('posts a continuation with the exact body, encoded ids, namespace and idempotency key', () => {
      let result: unknown
      service
        .continueAgent(
          'wf/1',
          'step/1',
          { namespaceId: 'ns-1', pauseEventId: 'pause-1', expectedRevision: 4, message: 'Keep going' },
          'continue-key-1'
        )
        .subscribe((value) => (result = value))

      const request = http.expectOne(
        (r) => r.url === '/api/factory/workflows/wf%2F1/steps/step%2F1/agent-continuations'
      )
      expect(request.request.method).toBe('POST')
      expect(request.request.body).toEqual({
        namespaceId: 'ns-1',
        pauseEventId: 'pause-1',
        expectedRevision: 4,
        message: 'Keep going',
      })
      expect(request.request.headers.get('Idempotency-Key')).toBe('continue-key-1')
      expect(request.request.headers.get('X-Namespace-Id')).toBe('ns-1')
      expect(request.request.params.get('namespaceId')).toBe('ns-1')
      request.flush({
        data: {
          workflowId: 'wf/1',
          stepId: 'step/1',
          attemptId: 'attempt-1',
          pauseEventId: 'pause-1',
          status: 'accepted',
          idempotent: false,
        },
      })

      expect(result).toEqual(expect.objectContaining({ status: 'accepted', idempotent: false }))
    })

    it('sends a continuation without message when none is provided', () => {
      service
        .continueAgent('wf-1', 'build', { namespaceId: 'ns-1', pauseEventId: 'pause-1', expectedRevision: 4 }, 'key-2')
        .subscribe()

      const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf-1/steps/build/agent-continuations')
      expect(request.request.body).toEqual({ namespaceId: 'ns-1', pauseEventId: 'pause-1', expectedRevision: 4 })
      request.flush({ data: {} })
    })

    it('rejects a continuation without a namespace before any request is made', () => {
      expect(() =>
        service.continueAgent('wf-1', 'build', { namespaceId: '  ', pauseEventId: 'p', expectedRevision: 1 }, 'key-3')
      ).toThrow('requires namespaceId')
      http.expectNone(() => true)
    })

    it('answers an AgentOS queryUser question through the standard answer projection', () => {
      service.answerAgentQuestion('wf/1', 'q/1', { stepId: 'build', answer: 'Option A' }, 'ns-1').subscribe()

      const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf%2F1/agent-questions/q%2F1/answer')
      expect(request.request.method).toBe('POST')
      expect(request.request.body).toEqual({ stepId: 'build', answer: 'Option A', namespaceId: 'ns-1' })
      expect(request.request.params.get('namespaceId')).toBe('ns-1')
      expect(request.request.headers.get('X-Namespace-Id')).toBe('ns-1')
      expect(request.request.body.attemptId).toBeUndefined()
      expect(request.request.body.caseId).toBeUndefined()
      expect(request.request.body.actorId).toBeUndefined()
      request.flush({ data: { status: 'accepted' } })
    })

    it('replyInteraction posts to the reply route with the payload, namespace and correlation id', () => {
      let result: unknown
      service
        .replyInteraction('wf-1', 'i/1', { actionId: 'approve', text: 'ok', expectedRevision: 3 }, 'ns-1')
        .subscribe((r) => (result = r))

      const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf-1/interactions/i%2F1/reply')
      expect(request.request.method).toBe('POST')
      expect(request.request.body).toEqual({
        actionId: 'approve',
        text: 'ok',
        expectedRevision: 3,
        namespaceId: 'ns-1',
      })
      expect(request.request.params.get('namespaceId')).toBe('ns-1')
      expect(request.request.headers.get('X-Namespace-Id')).toBe('ns-1')
      expect(request.request.headers.get('X-Correlation-Id')).toBeTruthy()
      request.flush({ data: { interactionId: 'i/1' } })

      expect(result).toEqual({ interactionId: 'i/1' })
    })

    it('posts a research resumption with the exact body, namespace and idempotency key', () => {
      let result: unknown
      service
        .resumeResearch(
          'wf/1',
          'research/step',
          { namespaceId: 'ns-1', expectedRevision: 8, additionalContext: 'VPN access granted' },
          'research-key-1'
        )
        .subscribe((value) => (result = value))

      const request = http.expectOne(
        (r) => r.url === '/api/factory/workflows/wf%2F1/steps/research%2Fstep/research-resumptions'
      )
      expect(request.request.method).toBe('POST')
      expect(request.request.body).toEqual({
        namespaceId: 'ns-1',
        expectedRevision: 8,
        additionalContext: 'VPN access granted',
      })
      expect(request.request.headers.get('Idempotency-Key')).toBe('research-key-1')
      expect(request.request.headers.get('X-Namespace-Id')).toBe('ns-1')
      expect(request.request.params.get('namespaceId')).toBe('ns-1')
      request.flush({
        data: {
          workflowId: 'wf/1',
          stepId: 'research/step',
          attemptId: 'attempt-2',
          revision: 9,
          idempotent: false,
          submissionId: 'submission-1',
          queued: true,
        },
      })

      expect(result).toEqual(expect.objectContaining({ attemptId: 'attempt-2', queued: true, idempotent: false }))
    })

    it('posts a failed-step retry with the exact body, namespace and idempotency key', () => {
      let result: unknown
      service
        .retryFailedStep(
          'wf/1',
          'build/step',
          { namespaceId: 'ns-1', expectedRevision: 8, additionalContext: 'Use staging' },
          'retry-key-1'
        )
        .subscribe((value) => (result = value))

      const request = http.expectOne(
        (r) => r.url === '/api/factory/workflows/wf%2F1/steps/build%2Fstep/failed-step-retries'
      )
      expect(request.request.method).toBe('POST')
      expect(request.request.body).toEqual({
        namespaceId: 'ns-1',
        expectedRevision: 8,
        additionalContext: 'Use staging',
      })
      expect(request.request.headers.get('Idempotency-Key')).toBe('retry-key-1')
      expect(request.request.headers.get('X-Namespace-Id')).toBe('ns-1')
      expect(request.request.params.get('namespaceId')).toBe('ns-1')
      request.flush({
        data: {
          workflowId: 'wf/1',
          stepId: 'build/step',
          attemptId: 'attempt-2',
          previousAttemptId: 'attempt-1',
          attemptNumber: 2,
          revision: 9,
          idempotent: false,
          submissionId: 'submission-1',
          queued: true,
        },
      })

      expect(result).toEqual(expect.objectContaining({ attemptId: 'attempt-2', attemptNumber: 2, queued: true }))
    })

    it('sends a failed-step retry without additionalContext when none is provided', () => {
      service.retryFailedStep('wf-1', 'build', { namespaceId: 'ns-1', expectedRevision: 8 }, 'retry-key-2').subscribe()

      const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf-1/steps/build/failed-step-retries')
      expect(request.request.body).toEqual({ namespaceId: 'ns-1', expectedRevision: 8 })
      request.flush({ data: {} })
    })

    it('rejects a failed-step retry without a namespace before any request is made', () => {
      expect(() =>
        service.retryFailedStep('wf-1', 'build', { namespaceId: '  ', expectedRevision: 8 }, 'retry-key-3')
      ).toThrow('requires namespaceId')
      http.expectNone(() => true)
    })

    it('posts sub-case retry with the namespace and caller idempotency key', () => {
      const payload = { namespaceId: 'ns-1', expectedRevision: 8 }
      service.retryFailedStepInSubCase('wf/1', 'build/step', payload, 'sub-case-retry-key').subscribe((result) => {
        expect(result.caseId).toBe('child-case')
        expect(result.executionId).toBe('execution-2')
      })
      const request = http.expectOne((r) => r.url.endsWith('/wf%2F1/steps/build%2Fstep/sub-case-retries'))
      expect(request.request.method).toBe('POST')
      expect(request.request.body).toEqual(payload)
      expect(request.request.params.get('namespaceId')).toBe('ns-1')
      expect(request.request.headers.get('X-Namespace-Id')).toBe('ns-1')
      expect(request.request.headers.get('Idempotency-Key')).toBe('sub-case-retry-key')
      request.flush({ data: { caseId: 'child-case', executionId: 'execution-2' } })
    })

    it('cancelAttempt posts to /attempts/:id/cancel and encodes ids', () => {
      service.cancelAttempt('wf/1', 'a/2', { expectedRevision: 4, reason: 'operator' }, 'ns-1').subscribe()

      const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf%2F1/attempts/a%2F2/cancel')
      expect(request.request.method).toBe('POST')
      expect(request.request.body).toEqual({ expectedRevision: 4, reason: 'operator', namespaceId: 'ns-1' })
      expect(request.request.params.get('namespaceId')).toBe('ns-1')
      request.flush({ data: { status: 'interrupted' } })
    })

    it('continueCost posts an optional threshold to /cost/continue', () => {
      service.continueCost('wf-1', { expectedThreshold: 12 }, 'ns-1').subscribe()

      const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf-1/cost/continue')
      expect(request.request.method).toBe('POST')
      expect(request.request.body).toEqual({ expectedThreshold: 12 })
      expect(request.request.params.get('namespaceId')).toBe('ns-1')
      request.flush({ data: { ok: true } })
    })

    it('continueCost omits the body when no payload is given', () => {
      service.continueCost('wf-1').subscribe()

      const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf-1/cost/continue')
      expect(request.request.body).toEqual({})
      request.flush({ data: { ok: true } })
    })

    it('stopCost posts an empty body to /cost/stop', () => {
      service.stopCost('wf-1', 'ns-1').subscribe()

      const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf-1/cost/stop')
      expect(request.request.method).toBe('POST')
      expect(request.request.body).toEqual({})
      expect(request.request.params.get('namespaceId')).toBe('ns-1')
      expect(request.request.headers.get('X-Namespace-Id')).toBe('ns-1')
      request.flush({ data: { ok: true } })
    })

    it('normalizes HTTP failures for a POST', () => {
      let error: FactoryApiError | undefined
      service.stopCost('missing').subscribe({ error: (e: FactoryApiError) => (error = e) })

      http
        .expectOne((r) => r.url === '/api/factory/workflows/missing/cost/stop')
        .flush({ error: { code: 'SERVICE_UNAVAILABLE' } }, { status: 503, statusText: 'Service Unavailable' })

      expect(error).toEqual(expect.objectContaining({ code: 'SERVICE_UNAVAILABLE', status: 503 }))
    })
  })

  describe('run concurrency admin setting', () => {
    const settings = {
      maxParallelRuns: 5,
      defaultMaxParallelRuns: 5,
      min: 1,
      max: 20,
      updatedAt: null,
      updatedBy: null,
    }

    it('getRunConcurrency issues a GET and unwraps the { data } envelope', () => {
      let result: unknown
      service.getRunConcurrency().subscribe((value) => (result = value))

      const request = http.expectOne('/api/factory/admin/settings/run-concurrency')
      expect(request.request.method).toBe('GET')
      expect(request.request.headers.get('X-Correlation-Id')).toBeTruthy()
      request.flush({ data: settings })

      expect(result).toEqual(settings)
    })

    it('updateRunConcurrency issues a PUT with the JSON body and unwraps the envelope', () => {
      let result: unknown
      service.updateRunConcurrency(7).subscribe((value) => (result = value))

      const request = http.expectOne('/api/factory/admin/settings/run-concurrency')
      expect(request.request.method).toBe('PUT')
      expect(request.request.body).toEqual({ maxParallelRuns: 7 })
      expect(request.request.headers.get('Content-Type')).toBe('application/json')
      expect(request.request.headers.get('X-Correlation-Id')).toBeTruthy()
      expect(request.request.params.has('namespaceId')).toBe(false)
      request.flush({ data: { ...settings, maxParallelRuns: 7, updatedBy: 'alice' } })

      expect(result).toEqual({ ...settings, maxParallelRuns: 7, updatedBy: 'alice' })
    })

    it('updateRunConcurrency normalizes a 400 INVALID_MAX_PARALLEL_RUNS failure', () => {
      let error: FactoryApiError | undefined
      service.updateRunConcurrency(0).subscribe({ error: (e: FactoryApiError) => (error = e) })

      http.expectOne('/api/factory/admin/settings/run-concurrency').flush(
        {
          error: {
            code: 'INVALID_MAX_PARALLEL_RUNS',
            message: 'maxParallelRuns must be an integer between 1 and 20',
            details: { min: 1, max: 20 },
          },
        },
        { status: 400, statusText: 'Bad Request' }
      )

      expect(error).toEqual(
        expect.objectContaining({
          code: 'INVALID_MAX_PARALLEL_RUNS',
          status: 400,
          details: { min: 1, max: 20 },
        })
      )
    })
  })

  describe('GitHub keys admin', () => {
    const url = '/api/factory/admin/github-keys'
    const key = {
      keyId: 'k/1',
      name: 'Team A',
      configured: true,
      maskedToken: 'ghp_…6789',
      status: 'connected',
      login: 'octocat',
      workstreamIds: ['ws-1'],
      createdAt: '2026-01-01T00:00:00Z',
      updatedAt: '2026-01-01T00:00:00Z',
    }

    it('getGitHubKeys issues a GET and unwraps the { data } envelope', () => {
      let result: unknown
      service.getGitHubKeys().subscribe((value) => (result = value))

      const request = http.expectOne(url)
      expect(request.request.method).toBe('GET')
      expect(request.request.headers.get('X-Correlation-Id')).toBeTruthy()
      expect(request.request.params.has('namespaceId')).toBe(false)
      request.flush({ data: { keys: [key], workstreams: [] } })

      expect(result).toEqual({ keys: [key], workstreams: [] })
    })

    it('createGitHubKey issues a POST with the name and the token in the JSON body', () => {
      let result: unknown
      service.createGitHubKey('Team A', 'ghp_secret').subscribe((value) => (result = value))

      const request = http.expectOne(url)
      expect(request.request.method).toBe('POST')
      expect(request.request.body).toEqual({ name: 'Team A', token: 'ghp_secret' })
      expect(request.request.headers.get('Content-Type')).toBe('application/json')
      request.flush({ data: key }, { status: 201, statusText: 'Created' })

      expect(result).toEqual(key)
    })

    it('createGitHubKey normalizes a 422 GITHUB_TOKEN_REJECTED failure', () => {
      let error: FactoryApiError | undefined
      service.createGitHubKey('Team A', 'bad').subscribe({ error: (e: FactoryApiError) => (error = e) })

      http
        .expectOne(url)
        .flush(
          { error: { code: 'GITHUB_TOKEN_REJECTED', message: 'GitHub rejected this token' } },
          { status: 422, statusText: 'Unprocessable Entity' }
        )

      expect(error).toEqual(expect.objectContaining({ code: 'GITHUB_TOKEN_REJECTED', status: 422 }))
    })

    it('updateGitHubKey issues a PUT on the encoded key id with only the given changes', () => {
      let result: unknown
      service.updateGitHubKey('k/1', { token: 'ghp_new' }).subscribe((value) => (result = value))

      const request = http.expectOne(`${url}/k%2F1`)
      expect(request.request.method).toBe('PUT')
      expect(request.request.body).toEqual({ token: 'ghp_new' })
      request.flush({ data: key })

      expect(result).toEqual(key)
    })

    it('updateGitHubKey normalizes a 409 GITHUB_KEY_NAME_CONFLICT failure', () => {
      let error: FactoryApiError | undefined
      service.updateGitHubKey('k1', { name: 'Taken' }).subscribe({ error: (e: FactoryApiError) => (error = e) })

      http
        .expectOne(`${url}/k1`)
        .flush(
          { error: { code: 'GITHUB_KEY_NAME_CONFLICT', message: 'name taken' } },
          { status: 409, statusText: 'Conflict' }
        )

      expect(error).toEqual(expect.objectContaining({ code: 'GITHUB_KEY_NAME_CONFLICT', status: 409 }))
    })

    it('assignGitHubKeyWorkstreams issues a PUT on /workstreams with the ids and the transfer flag', () => {
      let result: unknown
      service.assignGitHubKeyWorkstreams('k/1', ['ws-1', 'ws-2'], true).subscribe((value) => (result = value))

      const request = http.expectOne(`${url}/k%2F1/workstreams`)
      expect(request.request.method).toBe('PUT')
      expect(request.request.body).toEqual({ workstreamIds: ['ws-1', 'ws-2'], transfer: true })
      const payload = { key, workstreams: [], unassignedWorkstreamIds: [], transferredWorkstreamIds: ['ws-2'] }
      request.flush({ data: payload })

      expect(result).toEqual(payload)
    })

    it('assignGitHubKeyWorkstreams sends namespaceIds only when some are given', () => {
      service.assignGitHubKeyWorkstreams('k1', ['ws-1'], false, []).subscribe()
      const without = http.expectOne(`${url}/k1/workstreams`)
      expect(without.request.body).toEqual({ workstreamIds: ['ws-1'], transfer: false })
      expect('namespaceIds' in (without.request.body as object)).toBe(false)
      without.flush({ data: {} })

      service.assignGitHubKeyWorkstreams('k1', ['ws-1'], true, ['ns-9']).subscribe()
      const withNamespaces = http.expectOne(`${url}/k1/workstreams`)
      expect(withNamespaces.request.method).toBe('PUT')
      expect(withNamespaces.request.body).toEqual({ workstreamIds: ['ws-1'], namespaceIds: ['ns-9'], transfer: true })
      withNamespaces.flush({ data: {} })
    })

    it('assignGitHubKeyWorkstreams keeps the 404 NAMESPACE_NOT_FOUND refusal and its namespace ids', () => {
      let error: FactoryApiError | undefined
      service
        .assignGitHubKeyWorkstreams('k1', [], false, ['ns-9'])
        .subscribe({ error: (e: FactoryApiError) => (error = e) })

      http
        .expectOne(`${url}/k1/workstreams`)
        .flush(
          {
            error: {
              code: 'NAMESPACE_NOT_FOUND',
              message: 'Unknown or inaccessible',
              details: { namespaceIds: ['ns-9'] },
            },
          },
          { status: 404, statusText: 'Not Found' }
        )

      expect(error).toEqual(
        expect.objectContaining({ code: 'NAMESPACE_NOT_FOUND', status: 404, details: { namespaceIds: ['ns-9'] } })
      )
    })

    it('assignGitHubKeyWorkstreams keeps the 409 GITHUB_KEY_TRANSFER_REQUIRED conflicts in the details', () => {
      let error: FactoryApiError | undefined
      service
        .assignGitHubKeyWorkstreams('k1', ['ws-2'], false)
        .subscribe({ error: (e: FactoryApiError) => (error = e) })
      const conflicts = [{ workstreamId: 'ws-2', workstreamName: 'Two', currentKeyId: 'k2', currentKeyName: 'Other' }]

      http
        .expectOne(`${url}/k1/workstreams`)
        .flush(
          { error: { code: 'GITHUB_KEY_TRANSFER_REQUIRED', message: 'transfer required', details: { conflicts } } },
          { status: 409, statusText: 'Conflict' }
        )

      expect(error).toEqual(
        expect.objectContaining({ code: 'GITHUB_KEY_TRANSFER_REQUIRED', status: 409, details: { conflicts } })
      )
    })

    it('deleteGitHubKey issues a DELETE on the encoded key id and unwraps the envelope', () => {
      let result: unknown
      service.deleteGitHubKey('k/1').subscribe((value) => (result = value))

      const request = http.expectOne(`${url}/k%2F1`)
      expect(request.request.method).toBe('DELETE')
      request.flush({ data: { deletedKeyId: 'k/1', unassignedWorkstreamIds: ['ws-1'] } })

      expect(result).toEqual({ deletedKeyId: 'k/1', unassignedWorkstreamIds: ['ws-1'] })
    })

    it('deleteGitHubKey normalizes a 404 GITHUB_KEY_NOT_FOUND failure', () => {
      let error: FactoryApiError | undefined
      service.deleteGitHubKey('nope').subscribe({ error: (e: FactoryApiError) => (error = e) })

      http
        .expectOne(`${url}/nope`)
        .flush(
          { error: { code: 'GITHUB_KEY_NOT_FOUND', message: 'unknown key' } },
          { status: 404, statusText: 'Not Found' }
        )

      expect(error).toEqual(expect.objectContaining({ code: 'GITHUB_KEY_NOT_FOUND', status: 404 }))
    })

    it('testGitHubKey posts an empty body to the /test route of the encoded key id', () => {
      let result: unknown
      service.testGitHubKey('k/1').subscribe((value) => (result = value))

      const request = http.expectOne(`${url}/k%2F1/test`)
      expect(request.request.method).toBe('POST')
      expect(request.request.body).toEqual({})
      request.flush({ data: key })

      expect(result).toEqual(key)
    })
  })

  describe('admin artifact operations', () => {
    it('runGarbageCollection posts to /admin/artifacts/gc with the dryRun body and a correlation id', () => {
      let result: unknown
      service.runGarbageCollection({ dryRun: true }).subscribe((r) => (result = r))

      const request = http.expectOne((r) => r.url === '/api/factory/admin/artifacts/gc')
      expect(request.request.method).toBe('POST')
      expect(request.request.body).toEqual({ dryRun: true })
      expect(request.request.headers.get('X-Correlation-Id')).toBeTruthy()
      expect(request.request.params.has('namespaceId')).toBe(false)
      request.flush({ data: { scannedMetadataRows: 3, reclaimedStagingKeys: ['a'] } })

      expect(result).toEqual({ scannedMetadataRows: 3, reclaimedStagingKeys: ['a'] })
    })

    it('runGarbageCollection posts an empty body by default and forwards the namespace', () => {
      service.runGarbageCollection(undefined, '  ns-42  ').subscribe()

      const request = http.expectOne((r) => r.url === '/api/factory/admin/artifacts/gc')
      expect(request.request.body).toEqual({})
      expect(request.request.params.get('namespaceId')).toBe('ns-42')
      expect(request.request.headers.get('X-Namespace-Id')).toBe('ns-42')
      request.flush({ data: {} })
    })

    it('purgeArtifact posts to the encoded purge route with the reason body and namespace', () => {
      let result: unknown
      service.purgeArtifact('art/1 2', { reason: 'expired' }, 'ns-1').subscribe((r) => (result = r))

      const request = http.expectOne((r) => r.url === '/api/factory/admin/artifacts/art%2F1%202/purge')
      expect(request.request.method).toBe('POST')
      expect(request.request.body).toEqual({ reason: 'expired' })
      expect(request.request.params.get('namespaceId')).toBe('ns-1')
      expect(request.request.headers.get('X-Namespace-Id')).toBe('ns-1')
      expect(request.request.headers.get('X-Correlation-Id')).toBeTruthy()
      request.flush({ data: { status: 'purged', artifactId: 'art/1 2' } })

      expect(result).toEqual({ status: 'purged', artifactId: 'art/1 2' })
    })

    it('purgeArtifact omits the reason when none is provided', () => {
      service.purgeArtifact('art-1').subscribe()

      const request = http.expectOne((r) => r.url === '/api/factory/admin/artifacts/art-1/purge')
      expect(request.request.body).toEqual({})
      request.flush({ data: { status: 'purged' } })
    })

    it('setLegalHold posts the legal-hold body to the encoded route', () => {
      service.setLegalHold('art-1', { legalHold: false, reason: 'audit' }).subscribe()

      const request = http.expectOne((r) => r.url === '/api/factory/admin/artifacts/art-1/legal-hold')
      expect(request.request.method).toBe('POST')
      expect(request.request.body).toEqual({ legalHold: false, reason: 'audit' })
      expect(request.request.headers.get('X-Correlation-Id')).toBeTruthy()
      request.flush({ data: { legalHold: false, id: 'art-1' } })
    })

    it('normalizes a 403 FORBIDDEN_ADMIN_REQUIRED failure', () => {
      let error: FactoryApiError | undefined
      service.runGarbageCollection().subscribe({ error: (e: FactoryApiError) => (error = e) })

      http
        .expectOne((r) => r.url === '/api/factory/admin/artifacts/gc')
        .flush(
          { error: { code: 'FORBIDDEN_ADMIN_REQUIRED', message: 'droits requis' } },
          { status: 403, statusText: 'Forbidden' }
        )

      expect(error).toEqual(
        expect.objectContaining({ code: 'FORBIDDEN_ADMIN_REQUIRED', message: 'droits requis', status: 403 })
      )
    })
  })

  it('exposes no diagnostics when the backend sends none (older backend)', () => {
    expect(extractWorkflowDefinitionDiagnostics(undefined)).toEqual([])
    expect(extractWorkflowDefinitionDiagnostics(null)).toEqual([])
    expect(extractWorkflowDefinitionDiagnostics([{ workflowType: 't' }])).toEqual([])
    expect(extractWorkflowDefinitionDiagnostics({ items: [] })).toEqual([])
    expect(extractWorkflowDefinitionDiagnostics({ items: [], diagnostics: 'broken' })).toEqual([])
  })

  it('extracts repository diagnostics, also from a data envelope, and drops malformed entries', () => {
    const valid = {
      namespaceId: 'ns-1',
      path: 'factory/workflows/broken/1.0.0.json',
      code: 'WORKFLOW_FILE_INVALID_JSON',
      message: 'Unexpected token',
    }
    const payload = {
      items: [],
      diagnostics: [valid, { path: 'x' }, null, { code: 'WORKFLOW_REPOSITORY_UNAVAILABLE' }],
    }
    const expected = [valid, { namespaceId: null, path: null, code: 'WORKFLOW_REPOSITORY_UNAVAILABLE', message: '' }]
    expect(extractWorkflowDefinitionDiagnostics(payload)).toEqual(expected)
    expect(extractWorkflowDefinitionDiagnostics({ data: payload })).toEqual(expected)
  })

  it('discovers real enabled namespace agents through the reachable AgentOS gateway', () => {
    let agents: unknown
    service.getAgents(' ns/team ').subscribe((items) => (agents = items))
    const request = http.expectOne('/api/agentos/api/agent-configs/by-parentId/ns%2Fteam')
    expect(request.request.method).toBe('GET')
    request.flush([{ name: 'Dev', enabled: true }, { name: 'Disabled', enabled: false }, { name: '' }, null])
    expect(agents).toEqual([{ name: 'Dev', enabled: true }])
  })

  describe('workflow definitions', () => {
    it('requests archived definitions only when explicitly enabled', () => {
      service.getWorkflowDefinitions().subscribe()
      const defaultRequest = http.expectOne('/api/factory/workflow-definitions')
      expect(defaultRequest.request.params.has('includeDeprecated')).toBe(false)
      defaultRequest.flush({ data: { items: [] } })

      service.getWorkflowDefinitions(undefined, true).subscribe()
      const archivedRequest = http.expectOne('/api/factory/workflow-definitions?includeDeprecated=true')
      expect(archivedRequest.request.params.get('includeDeprecated')).toBe('true')
      archivedRequest.flush({ data: { items: [] } })
    })

    it('exposes registry status only when returned by the registry', () => {
      const definition = { workflowType: 't', version: '1.0.0', steps: [] }
      let archived: FullWorkflowDefinition | undefined
      service.getWorkflowDefinition('t', '1.0.0').subscribe((value) => (archived = value))
      http.expectOne('/api/factory/workflow-definitions/t/1.0.0').flush({
        data: { definition, status: 'DEPRECATED' },
      })
      expect(archived?.registryStatus).toBe('DEPRECATED')

      let legacy: FullWorkflowDefinition | undefined
      service.getWorkflowDefinition('t', '1.0.0').subscribe((value) => (legacy = value))
      http.expectOne('/api/factory/workflow-definitions/t/1.0.0').flush({ data: { definition } })
      expect(legacy?.registryStatus).toBeUndefined()
    })

    it('attaches backend legacy metadata without changing the canonical definition', () => {
      const definition = { workflowType: 'legacy', version: '1.0.0', steps: [{ id: 'plan', name: 'Plan' }] }
      const contract = {
        adoptable: true,
        summary: 'Server instructions',
        entry: ['Read'],
        mission: 'Plan',
        exit: ['Report'],
      }
      let result: FullWorkflowDefinition | undefined
      service.getWorkflowDefinition('legacy', '1.0.0').subscribe((value) => (result = value))
      http.expectOne('/api/factory/workflow-definitions/legacy/1.0.0').flush({
        data: {
          definition,
          definitionHash: 'hash',
          legacyContracts: { plan: contract },
        },
      })
      expect(result?.steps?.[0].legacyContract).toEqual(contract)
      expect(definition.steps[0]).toEqual({ id: 'plan', name: 'Plan' })
    })
    it('carries the provenance of a repository definition without touching the canonical definition', () => {
      const definition = { workflowType: 't', version: '1.0.0', steps: [] }
      let result: FullWorkflowDefinition | undefined
      service.getWorkflowDefinition('t', '1.0.0', 'ns-1').subscribe((value) => (result = value))
      const request = http.expectOne((r) => r.url === '/api/factory/workflow-definitions/t/1.0.0')
      expect(request.request.params.get('namespaceId')).toBe('ns-1')
      request.flush({
        data: { definition, status: 'ACTIVE', sources: ['REPO'], repoPath: 'factory/workflows/t/1.0.0.json' },
      })
      expect(result?.registrySources).toEqual(['REPO'])
      expect(result?.registryStatus).toBe('ACTIVE')
    })

    it('leaves the provenance undefined when the backend sends none or only unknown sources', () => {
      const definition = { workflowType: 't', version: '1.0.0', steps: [] }
      let result: FullWorkflowDefinition | undefined
      service.getWorkflowDefinition('t', '1.0.0').subscribe((value) => (result = value))
      http.expectOne('/api/factory/workflow-definitions/t/1.0.0').flush({ data: { definition } })
      expect(result?.registrySources).toBeUndefined()

      service.getWorkflowDefinition('t', '1.0.0').subscribe((value) => (result = value))
      http
        .expectOne('/api/factory/workflow-definitions/t/1.0.0')
        .flush({ data: { definition, sources: ['ELSEWHERE'] } })
      expect(result?.registrySources).toBeUndefined()
    })

    it('saves a new definition through the JSON API with an atomic no-overwrite precondition', () => {
      const definition = { schemaVersion: '1', workflowType: 'delivery', version: '2.0.0', steps: [] }
      let result: unknown
      service.createWorkflowDefinition(definition).subscribe((value) => (result = value))
      const request = http.expectOne('/api/factory/workflow-definitions')
      expect(request.request.method).toBe('POST')
      expect(request.request.body).toEqual(definition)
      expect(request.request.headers.get('If-None-Match')).toBe('*')
      expect(request.request.headers.get('X-Correlation-Id')).toBeTruthy()
      request.flush({ data: { workflowType: 'delivery', version: '2.0.0', definitionHash: 'server-hash' } })
      expect(result).toEqual({ workflowType: 'delivery', version: '2.0.0', definitionHash: 'server-hash' })
    })

    it('getWorkflowDefinitions issues a GET and forwards the namespace', () => {
      let result: unknown
      service.getWorkflowDefinitions('ns-1').subscribe((r) => (result = r))

      const request = http.expectOne((r) => r.url === '/api/factory/workflow-definitions')
      expect(request.request.method).toBe('GET')
      expect(request.request.params.get('namespaceId')).toBe('ns-1')
      expect(request.request.headers.get('X-Namespace-Id')).toBe('ns-1')
      expect(request.request.headers.get('X-Correlation-Id')).toBeTruthy()
      request.flush({ data: { items: [{ workflowType: 't', version: 'v1' }] } })

      expect(result).toEqual({ items: [{ workflowType: 't', version: 'v1' }] })
    })

    it('uploadWorkflowDefinition posts multipart FormData without an explicit Content-Type', () => {
      const file = new File(['{}'], 'definition.json', { type: 'application/json' })
      service.uploadWorkflowDefinition(file, 'ns-1').subscribe()

      const request = http.expectOne((r) => r.url === '/api/factory/workflow-definitions/upload')
      expect(request.request.method).toBe('POST')
      expect(request.request.body).toBeInstanceOf(FormData)
      const data = request.request.body as FormData
      expect(data.get('file')).toBeInstanceOf(File)
      expect((data.get('file') as File).name).toBe('definition.json')
      expect(request.request.headers.has('Content-Type')).toBe(false)
      expect(request.request.headers.get('X-Correlation-Id')).toBeTruthy()
      expect(request.request.params.get('namespaceId')).toBe('ns-1')
      expect(request.request.headers.get('X-Namespace-Id')).toBe('ns-1')
      request.flush({ data: { workflowType: 't', version: 'v1' } })
    })

    it('deleteWorkflowDefinition issues a DELETE on the encoded type/version route', () => {
      let result: unknown
      service.deleteWorkflowDefinition('my/type', 'v 1', 'ns-1').subscribe((r) => (result = r))

      const request = http.expectOne((r) => r.url === '/api/factory/workflow-definitions/my%2Ftype/v%201')
      expect(request.request.method).toBe('DELETE')
      expect(request.request.headers.get('X-Correlation-Id')).toBeTruthy()
      expect(request.request.params.get('namespaceId')).toBe('ns-1')
      expect(request.request.headers.get('X-Namespace-Id')).toBe('ns-1')
      request.flush({ data: { status: 'deleted' } })

      expect(result).toEqual({ status: 'deleted' })
    })

    it('normalizes a 403 FORBIDDEN_ADMIN_REQUIRED failure for definitions', () => {
      let error: FactoryApiError | undefined
      service.deleteWorkflowDefinition('t', 'v1').subscribe({ error: (e: FactoryApiError) => (error = e) })

      http
        .expectOne((r) => r.url === '/api/factory/workflow-definitions/t/v1')
        .flush(
          { error: { code: 'FORBIDDEN_ADMIN_REQUIRED', message: 'admin only' } },
          { status: 403, statusText: 'Forbidden' }
        )

      expect(error).toEqual(
        expect.objectContaining({ code: 'FORBIDDEN_ADMIN_REQUIRED', message: 'admin only', status: 403 })
      )
    })

    it('getWorkflowDefinition issues a GET on the encoded type/version route and sends a correlation id', () => {
      let result: unknown
      service.getWorkflowDefinition('my/wf', 'v 1').subscribe((r) => (result = r))

      const request = http.expectOne((r) => r.url === '/api/factory/workflow-definitions/my%2Fwf/v%201')
      expect(request.request.method).toBe('GET')
      expect(request.request.headers.get('X-Correlation-Id')).toBeTruthy()
      expect(request.request.params.has('namespaceId')).toBe(false)
      expect(request.request.headers.has('X-Namespace-Id')).toBe(false)
      request.flush({
        data: {
          schemaVersion: '1',
          workflowType: 'my/wf',
          version: 'v 1',
          title: 'My Workflow',
          steps: [{ id: 'build', name: 'Build', responsibility: { kind: 'agent', name: 'builder' } }],
        },
      })

      expect(result).toEqual(
        expect.objectContaining({
          workflowType: 'my/wf',
          version: 'v 1',
          title: 'My Workflow',
          steps: [{ id: 'build', name: 'Build', responsibility: { kind: 'agent', name: 'builder' } }],
        })
      )
    })

    it('getWorkflowDefinition forwards the namespace and unwraps a direct (non-enveloped) object', () => {
      let result: unknown
      service.getWorkflowDefinition('t', 'v1', '  ns-42  ').subscribe((r) => (result = r))

      const request = http.expectOne((r) => r.url === '/api/factory/workflow-definitions/t/v1')
      expect(request.request.params.get('namespaceId')).toBe('ns-42')
      expect(request.request.headers.get('X-Namespace-Id')).toBe('ns-42')
      request.flush({ workflowType: 't', version: 'v1', steps: [] })

      expect(result).toEqual({ workflowType: 't', version: 'v1', steps: [] })
    })

    it('getWorkflowDefinition defensively unwraps a double-wrapped envelope', () => {
      let result: unknown
      service.getWorkflowDefinition('t', 'v1').subscribe((r) => (result = r))

      http
        .expectOne((r) => r.url === '/api/factory/workflow-definitions/t/v1')
        .flush({ data: { data: { workflowType: 't', version: 'v1', steps: [] } } })

      expect(result).toEqual({ workflowType: 't', version: 'v1', steps: [] })
    })

    it('unwraps the real registry definition wrapper without dropping explicit contracts', () => {
      const definition = {
        workflowType: 't',
        version: '1.0.0',
        steps: [{ id: 'implement', name: 'Implement', entry: ['Sync'], mission: 'Implement', exit: ['Push'] }],
      }
      let result: unknown
      service.getWorkflowDefinition('t', '1.0.0').subscribe((value) => (result = value))
      http
        .expectOne((request) => request.url === '/api/factory/workflow-definitions/t/1.0.0')
        .flush({ data: { workflowType: 't', version: '1.0.0', definitionHash: 'hash', definition } })
      expect(result).toEqual(definition)
    })

    it('getWorkflowDefinition rejects a malformed registry definition wrapper safely', () => {
      let result: unknown
      service.getWorkflowDefinition('t', 'v1').subscribe((value) => (result = value))
      http.expectOne('/api/factory/workflow-definitions/t/v1').flush({ data: { definition: null } })
      expect(result).toEqual({})
    })

    it('getWorkflowDefinition degrades to an empty object for a malformed payload', () => {
      let result: unknown
      service.getWorkflowDefinition('t', 'v1').subscribe((r) => (result = r))

      http.expectOne((r) => r.url === '/api/factory/workflow-definitions/t/v1').flush(null)

      expect(result).toEqual({})
    })

    it('getWorkflowDefinition normalizes HTTP failures into a structured error', () => {
      let error: FactoryApiError | undefined
      service.getWorkflowDefinition('missing', 'v1').subscribe({ error: (e: FactoryApiError) => (error = e) })

      http
        .expectOne((r) => r.url === '/api/factory/workflow-definitions/missing/v1')
        .flush({ error: { code: 'WORKFLOW_DEFINITION_NOT_FOUND' } }, { status: 404, statusText: 'Not Found' })

      expect(error).toEqual(expect.objectContaining({ code: 'WORKFLOW_DEFINITION_NOT_FOUND', status: 404 }))
    })
  })

  it('posts an encoded relaunch with namespace and idempotency key', () => {
    service.relaunchWorkflowRun('wf/1', { namespaceId: 'ns-1', title: 'New' }, 'key-1').subscribe()
    const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf%2F1/relaunch')
    expect(request.request.body).toEqual({ namespaceId: 'ns-1', title: 'New' })
    expect(request.request.headers.get('Idempotency-Key')).toBe('key-1')
    expect(request.request.headers.get('X-Namespace-Id')).toBe('ns-1')
    request.flush({ data: { workflowId: 'new', namespaceId: 'ns-1', sourceWorkflowId: 'wf/1' } })
  })

  describe('workflow launch', () => {
    it('creates and durably submits through the canonical collection endpoint', () => {
      service
        .createWorkflowRun(
          {
            namespaceId: '0d4bd471-df37-43d8-a8f7-c989f95e71d7',
            workflowType: 'delivery',
            title: 'Readable',
            parameters: { ticket: 'ABC-1' },
          },
          'request-1'
        )
        .subscribe()
      const request = http.expectOne((r) => r.url === '/api/factory/workflows' && r.method === 'POST')
      expect(request.request.body).toEqual({
        namespaceId: '0d4bd471-df37-43d8-a8f7-c989f95e71d7',
        workflowType: 'delivery',
        title: 'Readable',
        parameters: { ticket: 'ABC-1' },
      })
      expect(request.request.headers.get('Idempotency-Key')).toBe('request-1')
      expect(request.request.params.get('namespaceId')).toBe('0d4bd471-df37-43d8-a8f7-c989f95e71d7')
      expect(request.request.headers.get('X-Namespace-Id')).toBe('0d4bd471-df37-43d8-a8f7-c989f95e71d7')
      expect(request.request.body.workflowId).toBeUndefined()
      expect(request.request.body.namespaceId).toBe('0d4bd471-df37-43d8-a8f7-c989f95e71d7')
      expect(Object.keys(request.request.body).sort()).toEqual(['namespaceId', 'parameters', 'title', 'workflowType'])
      request.flush({
        data: {
          workflowId: 'generated',
          title: 'Readable',
          created: true,
          queued: true,
          idempotent: false,
          submissionId: 'sub',
          submissionStatus: 'pending',
          status: 'pending',
          revision: 1,
        },
      })
    })

    it('sends a numeric launch parameter and no title when the definition declares an integer input', () => {
      service
        .createWorkflowRun(
          {
            namespaceId: '0d4bd471-df37-43d8-a8f7-c989f95e71d7',
            workflowType: 'delivery',
            definitionVersion: '1.4.0',
            definitionHash: 'a'.repeat(64),
            parameters: { ticket: 1912 },
          },
          'request-2'
        )
        .subscribe()
      const request = http.expectOne((r) => r.url === '/api/factory/workflows' && r.method === 'POST')
      expect(request.request.body.parameters).toEqual({ ticket: 1912 })
      expect(request.request.body.title).toBeUndefined()
      request.flush({ data: { workflowId: 'generated' } })
    })

    it('renames a run through PUT /title with the namespace, encoding the id and unwrapping the envelope', () => {
      let result: unknown
      service.renameWorkflow('wf/1 2', 'Fix the login redirect', '  ns-1  ').subscribe((value) => (result = value))

      const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf%2F1%202/title')
      expect(request.request.method).toBe('PUT')
      expect(request.request.body).toEqual({ namespaceId: 'ns-1', title: 'Fix the login redirect' })
      expect(request.request.params.get('namespaceId')).toBe('ns-1')
      expect(request.request.headers.get('X-Namespace-Id')).toBe('ns-1')
      expect(request.request.headers.get('X-Correlation-Id')).toBeTruthy()
      request.flush({ data: { workflowId: 'wf/1 2', namespaceId: 'ns-1', title: 'Fix the login redirect' } })

      expect(result).toEqual({ workflowId: 'wf/1 2', namespaceId: 'ns-1', title: 'Fix the login redirect' })
    })

    it('refuses to rename without a namespace and normalizes a rename failure', () => {
      expect(() => service.renameWorkflow('wf-1', 'Name', '  ')).toThrow('requires namespaceId')

      let error: FactoryApiError | undefined
      service.renameWorkflow('wf-1', 'Name', 'ns-1').subscribe({ error: (value: FactoryApiError) => (error = value) })
      http
        .expectOne((r) => r.url === '/api/factory/workflows/wf-1/title')
        .flush(
          { error: { code: 'INVALID_LIFECYCLE_TRANSITION', message: 'removed' } },
          { status: 400, statusText: 'Bad Request' }
        )
      expect(error).toEqual(expect.objectContaining({ code: 'INVALID_LIFECYCLE_TRANSITION', status: 400 }))
    })

    const startPayload = {
      workflow: { workflowId: 'wf-1', workflowType: 'adw_simple_sdlc', title: 'Run adw_simple_sdlc', ticket: 'ABC-1' },
      execution: { namespaceId: 'ns-1', runtimeId: 'factory-dashboard', kind: 'agentos', agentId: 'factory-agent' },
      controllerRequest: 'Please build the feature',
    }

    it('startWorkflow posts the payload to the encoded /start route with namespace and correlation id', () => {
      let result: unknown
      service.startWorkflow('wf/1 2', startPayload, 'ns-1').subscribe((r) => (result = r))

      const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf%2F1%202/start')
      expect(request.request.method).toBe('POST')
      expect(request.request.body).toEqual(startPayload)
      expect(request.request.params.get('namespaceId')).toBe('ns-1')
      expect(request.request.headers.get('X-Namespace-Id')).toBe('ns-1')
      expect(request.request.headers.get('X-Correlation-Id')).toBeTruthy()
      request.flush({ data: { workflowId: 'wf/1 2', status: 'materialized' } })

      expect(result).toEqual({ workflowId: 'wf/1 2', status: 'materialized' })
    })

    it('startWorkflow normalizes an identity conflict into a structured error', () => {
      let error: FactoryApiError | undefined
      service.startWorkflow('wf-1', startPayload).subscribe({ error: (e: FactoryApiError) => (error = e) })

      http
        .expectOne((r) => r.url === '/api/factory/workflows/wf-1/start')
        .flush(
          { error: { code: 'WORKFLOW_IDENTITY_CONFLICT', message: 'already exists' } },
          { status: 409, statusText: 'Conflict' }
        )

      expect(error).toEqual(expect.objectContaining({ code: 'WORKFLOW_IDENTITY_CONFLICT', status: 409 }))
    })

    it('runWorkflow posts the run payload and unwraps the 202 accepted envelope', () => {
      let result: { status?: string; submissionId?: string } | undefined
      service
        .runWorkflow('wf-1', { namespaceId: 'ns-1', ticket: 'ABC-1', repoRoot: '/repo' }, 'ns-1')
        .subscribe((r) => {
          result = r
        })

      const request = http.expectOne((r) => r.url === '/api/factory/workflows/wf-1/run')
      expect(request.request.method).toBe('POST')
      expect(request.request.body).toEqual({ namespaceId: 'ns-1', ticket: 'ABC-1', repoRoot: '/repo' })
      expect(request.request.params.get('namespaceId')).toBe('ns-1')
      expect(request.request.headers.get('X-Namespace-Id')).toBe('ns-1')
      expect(request.request.headers.get('X-Correlation-Id')).toBeTruthy()
      request.flush(
        { data: { status: 'accepted', submissionId: 'sub-1', workflowId: 'wf-1' } },
        { status: 202, statusText: 'Accepted' }
      )

      expect(result).toEqual({ status: 'accepted', submissionId: 'sub-1', workflowId: 'wf-1' })
    })

    it('getNamespaces unwraps a raw array and a { items } payload', () => {
      let raw: unknown[] | undefined
      service.getNamespaces().subscribe((items) => (raw = items))
      http.expectOne((r) => r.url === '/api/agentos/api/namespaces').flush([{ namespaceId: 'ns-1' }])
      expect(raw).toEqual([{ namespaceId: 'ns-1' }])

      let wrapped: unknown[] | undefined
      service.getNamespaces().subscribe((items) => (wrapped = items))
      http.expectOne((r) => r.url === '/api/agentos/api/namespaces').flush({ data: { items: [{ id: 'ns-2' }] } })
      expect(wrapped).toEqual([{ id: 'ns-2' }])
    })

    it('getNamespaces exposes a normalized loading error', () => {
      let error: FactoryApiError | undefined
      service.getNamespaces().subscribe({ error: (value: FactoryApiError) => (error = value) })

      http
        .expectOne((r) => r.url === '/api/agentos/api/namespaces')
        .flush(
          { error: { code: 'NOT_FOUND', message: 'Namespaces unavailable' } },
          { status: 404, statusText: 'Not Found' }
        )

      expect(error).toEqual(
        expect.objectContaining({ code: 'NOT_FOUND', message: 'Namespaces unavailable', status: 404 })
      )
    })
  })

  describe('parent Runs API (Lot 5)', () => {
    it('getParentRuns unwraps { data: { items: [...] } } and forwards namespaceId', () => {
      let result: unknown[] | undefined
      service.getParentRuns('ns-1').subscribe((items) => (result = items))

      const request = http.expectOne((r) => r.url === '/api/factory/runs')
      expect(request.request.method).toBe('GET')
      expect(request.request.params.get('namespaceId')).toBe('ns-1')
      request.flush({
        data: {
          namespaceId: 'ns-1',
          items: [{ runId: 'run-1', runType: 'forge-controller-v1', status: 'running', fragments: [] }],
        },
      })

      expect(result).toEqual([{ runId: 'run-1', runType: 'forge-controller-v1', status: 'running', fragments: [] }])
    })

    it('getParentRun reads /api/factory/runs/:runId and replyParentRunEscalation posts to /escalations/:id/reply', () => {
      let detail: unknown
      service.getParentRun('run-1', 'ns-1').subscribe((d) => (detail = d))
      const getReq = http.expectOne((r) => r.url === '/api/factory/runs/run-1')
      expect(getReq.request.method).toBe('GET')
      getReq.flush({ data: { runId: 'run-1', status: 'waiting_human_escalation' } })
      expect(detail).toEqual({ runId: 'run-1', status: 'waiting_human_escalation' })

      let replied: unknown
      service
        .replyParentRunEscalation('run-1', 'esc-1', { selectedOption: 'retry', text: 'go' }, 'ns-1')
        .subscribe((r) => (replied = r))
      const postReq = http.expectOne((r) => r.url === '/api/factory/runs/run-1/escalations/esc-1/reply')
      expect(postReq.request.method).toBe('POST')
      expect(postReq.request.body).toEqual({ selectedOption: 'retry', text: 'go', namespaceId: 'ns-1' })
      postReq.flush({ data: { runId: 'run-1', status: 'running' } })
      expect(replied).toEqual({ runId: 'run-1', status: 'running' })
    })
  })
})
