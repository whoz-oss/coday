import { TestBed } from '@angular/core/testing'
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing'
import { provideHttpClient } from '@angular/common/http'
import { AgentAttempt, CaseCost } from './models'
import { CaseMetricsStateService, computeAttemptDuration, mapToAttemptMetrics } from './case-metrics-state.service'

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

const runCostDto = (overrides: Partial<CaseCost> = {}): CaseCost => ({
  cost: 0.042,
  unknownCostCount: 0,
  totalTokens: 10,
  ...overrides,
})

const attempt = (overrides: Partial<AgentAttempt> = {}): AgentAttempt => ({
  attemptId: 'att-1',
  stepId: 'plan',
  attemptNumber: 1,
  agentName: 'planner',
  status: 'completed',
  caseId: 'case-1',
  startedAt: '2024-01-01T10:00:00Z',
  completedAt: '2024-01-01T10:01:30Z', // 90 s
  ...overrides,
})

// ---------------------------------------------------------------------------
// computeAttemptDuration — pure function
// ---------------------------------------------------------------------------

describe('computeAttemptDuration', () => {
  it('returns duration in seconds when both timestamps are present', () => {
    const a = attempt({ startedAt: '2024-01-01T10:00:00Z', completedAt: '2024-01-01T10:01:30Z' })
    expect(computeAttemptDuration(a)).toBe(90)
  })

  it('returns null when startedAt is absent', () => {
    const a = attempt({ startedAt: undefined })
    expect(computeAttemptDuration(a)).toBeNull()
  })

  it('returns null when completedAt is absent (attempt still running)', () => {
    const a = attempt({ completedAt: undefined })
    expect(computeAttemptDuration(a)).toBeNull()
  })

  it('returns null for invalid startedAt', () => {
    const a = attempt({ startedAt: 'not-a-date' })
    expect(computeAttemptDuration(a)).toBeNull()
  })

  it('returns null for invalid completedAt', () => {
    const a = attempt({ completedAt: 'not-a-date' })
    expect(computeAttemptDuration(a)).toBeNull()
  })

  it('returns null when completedAt < startedAt (clock skew)', () => {
    const a = attempt({
      startedAt: '2024-01-01T10:01:30Z',
      completedAt: '2024-01-01T10:00:00Z',
    })
    expect(computeAttemptDuration(a)).toBeNull()
  })

  it('rounds to nearest second', () => {
    const a = attempt({
      startedAt: '2024-01-01T10:00:00.000Z',
      completedAt: '2024-01-01T10:00:00.600Z', // 0.6 s → rounds to 1
    })
    expect(computeAttemptDuration(a)).toBe(1)
  })

  it('returns 0 for zero-length attempt (same timestamps)', () => {
    const a = attempt({
      startedAt: '2024-01-01T10:00:00Z',
      completedAt: '2024-01-01T10:00:00Z',
    })
    expect(computeAttemptDuration(a)).toBe(0)
  })
})

// ---------------------------------------------------------------------------
// mapToAttemptMetrics — pure function
// ---------------------------------------------------------------------------

describe('mapToAttemptMetrics', () => {
  describe('cost mapping', () => {
    it('maps runCost from CaseCost.cost', () => {
      const m = mapToAttemptMetrics('case-1', runCostDto({ cost: 0.05 }), null)
      expect(m.runCost).toBe(0.05)
    })

    it('distinguishes loading from an unavailable case cost', () => {
      expect(mapToAttemptMetrics('case-1', undefined, null).costState).toBe('loading')
      expect(mapToAttemptMetrics('case-1', null, null).costState).toBe('unavailable')
      expect(mapToAttemptMetrics('case-1', runCostDto({ cost: null }), null).costState).toBe('unavailable')
      expect(mapToAttemptMetrics('case-1', runCostDto({ cost: 0 }), null).costState).toBe('ready')
    })

    it('returns null runCost when run is null (API unavailable)', () => {
      const m = mapToAttemptMetrics('case-1', null, null)
      expect(m.runCost).toBeNull()
    })

    it('sets runCostPartial=true when unknownCostCount > 0', () => {
      const m = mapToAttemptMetrics('case-1', runCostDto({ unknownCostCount: 1 }), null)
      expect(m.runCostPartial).toBe(true)
    })

    it('sets runCostPartial=false when unknownCostCount === 0', () => {
      const m = mapToAttemptMetrics('case-1', runCostDto({ unknownCostCount: 0 }), null)
      expect(m.runCostPartial).toBe(false)
    })

    it('keeps completeness unknown when unknownCostCount is unavailable', () => {
      const m = mapToAttemptMetrics('case-1', runCostDto({ unknownCostCount: null }), null)
      expect(m.runCostPartial).toBeNull()
    })
  })

  describe('duration mapping', () => {
    it('computes attemptDurationSec from startedAt / completedAt', () => {
      const a = attempt({ startedAt: '2024-01-01T10:00:00Z', completedAt: '2024-01-01T10:01:30Z' })
      const m = mapToAttemptMetrics('case-1', null, a)
      expect(m.attemptDurationSec).toBe(90)
    })

    it('returns null attemptDurationSec when attempt is null', () => {
      const m = mapToAttemptMetrics('case-1', null, null)
      expect(m.attemptDurationSec).toBeNull()
    })

    it('returns null attemptDurationSec when completedAt absent (still running)', () => {
      const a = attempt({ completedAt: undefined })
      const m = mapToAttemptMetrics('case-1', null, a)
      // Attempt still running: no fabricated elapsed duration
      expect(m.attemptDurationSec).toBeNull()
    })

    it('carries attemptStartedAt and attemptCompletedAt from attempt', () => {
      const a = attempt()
      const m = mapToAttemptMetrics('case-1', null, a)
      expect(m.attemptStartedAt).toBe('2024-01-01T10:00:00Z')
      expect(m.attemptCompletedAt).toBe('2024-01-01T10:01:30Z')
    })

    it('carries null timestamps when attempt is null', () => {
      const m = mapToAttemptMetrics('case-1', null, null)
      expect(m.attemptStartedAt).toBeNull()
      expect(m.attemptCompletedAt).toBeNull()
    })
  })

  describe('scope labels (verified via field presence)', () => {
    it('carries the caseId', () => {
      const m = mapToAttemptMetrics('case-xyz', runCostDto(), attempt())
      expect(m.caseId).toBe('case-xyz')
    })

    it('carries the attemptNumber', () => {
      const a = attempt({ attemptNumber: 3 })
      const m = mapToAttemptMetrics('case-1', null, a)
      expect(m.attemptNumber).toBe(3)
    })

    it('all-null when both run and attempt are null', () => {
      const m = mapToAttemptMetrics('case-1', null, null)
      expect(m.runCost).toBeNull()
      expect(m.runCostPartial).toBeNull()
      expect(m.attemptDurationSec).toBeNull()
      expect(m.attemptStartedAt).toBeNull()
      expect(m.attemptCompletedAt).toBeNull()
      expect(m.attemptNumber).toBe(0)
    })
  })
})

// ---------------------------------------------------------------------------
// CaseMetricsStateService — integration
// ---------------------------------------------------------------------------

describe('CaseMetricsStateService', () => {
  let service: CaseMetricsStateService
  let httpMock: HttpTestingController

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [CaseMetricsStateService, provideHttpClient(), provideHttpClientTesting()],
    })
    service = TestBed.inject(CaseMetricsStateService)
    httpMock = TestBed.inject(HttpTestingController)
  })

  afterEach(() => {
    httpMock.expectNone(() => true)
    httpMock.verify()
  })

  it('starts idle and maps the selected attempt synchronously without HTTP', () => {
    expect(service.state()).toBe('idle')
    expect(service.hasMetrics()).toBe(false)
    expect(service.metrics()).toBeNull()
    service.activate('case-1', attempt(), undefined)
    expect(service.state()).toBe('ready')
    expect(service.hasMetrics()).toBe(true)
    expect(service.metrics()).toMatchObject({ costState: 'loading', attemptDurationSec: 90 })
    service.activate('case-1', attempt(), null)
    expect(service.metrics()).toMatchObject({ costState: 'unavailable', runCost: null, attemptDurationSec: 90 })
    service.activate('case/2', attempt({ completedAt: undefined }), runCostDto({ cost: 0.99, unknownCostCount: 2 }))
    expect(service.metrics()).toMatchObject({
      caseId: 'case/2',
      costState: 'ready',
      runCost: 0.99,
      runCostPartial: true,
      attemptDurationSec: null,
      attemptCompletedAt: null,
    })
    service.clear()
    expect(service.state()).toBe('idle')
    expect(service.hasMetrics()).toBe(false)
    expect(service.metrics()).toBeNull()
  })
})
