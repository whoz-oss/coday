import { factoryScopeInput, factoryScopeText, isLegacyFactoryActions } from './factory-scope'
import { itemAttributeRows } from './items'
import { Incident, WatchActions } from './models'

const actions = (extra: Partial<WatchActions> = {}): WatchActions => ({
  mode: 'ALERT',
  workflowType: 'bug-fix',
  maxWorkflowsPerSweep: 2,
  maxWorkflowsPerDay: 5,
  stormThreshold: 10,
  ...extra,
})

describe('scope of a Factory executions watch', () => {
  it('a watch stored before scopes existed is legacy and keeps its namespace, no scope is sent (an edit never broadens it)', () => {
    expect(isLegacyFactoryActions(actions())).toBe(true)
    expect(isLegacyFactoryActions(actions({ factoryScope: 'NAMESPACE' }))).toBe(true)
    const sent = factoryScopeInput({ legacy: true, workstream: 'ignored', legacyNamespaceId: ' 0f8fad5b ' })
    expect(sent).toEqual({ factoryNamespaceId: '0f8fad5b' })
    expect(factoryScopeInput({ legacy: true, workstream: '', legacyNamespaceId: '' })).toEqual({})
  })

  it('a new watch without a filter reads every workstream the owner may read, with no namespace and no URL', () => {
    expect(factoryScopeInput({ legacy: false, workstream: '', legacyNamespaceId: 'left over' })).toEqual({
      factoryScope: 'ALL',
    })
    expect(factoryScopeInput({ legacy: false, workstream: '   ', legacyNamespaceId: '' })).toEqual({
      factoryScope: 'ALL',
    })
  })

  it('the optional filter restricts the watch to one workstream, trimmed', () => {
    expect(factoryScopeInput({ legacy: false, workstream: ' payments ', legacyNamespaceId: 'left over' })).toEqual({
      factoryScope: 'WORKSTREAM',
      factoryWorkstream: 'payments',
    })
  })

  it('says in words what each scope reads, and the namespace that hosts the watch is not what is read', () => {
    expect(factoryScopeText(actions(), 'host-ns')).toContain('Only the Factory namespace host-ns')
    expect(factoryScopeText(actions({ factoryNamespaceId: 'dest' }), 'host-ns')).toContain('namespace dest')
    expect(factoryScopeText(actions({ factoryScope: 'ALL' }), 'host-ns')).not.toContain('host-ns')
    expect(factoryScopeText(actions({ factoryScope: 'ALL' }), 'host-ns')).toContain('Every Factory workstream')
    expect(
      factoryScopeText(actions({ factoryScope: 'WORKSTREAM', factoryWorkstream: 'payments' }), 'host-ns')
    ).toContain('"payments"')
  })
})

describe('namespace of an execution', () => {
  it('shows, per item, the namespace and workstream it was read in', () => {
    const item = {
      id: 'i1',
      watchId: 'w1',
      fingerprint: 'fp',
      sourceKind: 'FACTORY_RUNS',
      category: 'UNKNOWN',
      critical: false,
      impact: 0,
      status: 'FAILED',
      occurrences: 1,
      lastWindowOccurrences: 1,
      firstSeen: 't',
      lastSeen: 't',
      verdicts: [],
      history: [],
      reopenCount: 0,
      attributes: { namespace: '0f8fad5b', workstream: 'Payments' },
      createdAt: 't',
      updatedAt: 't',
    } as Incident
    const rows = itemAttributeRows(item)
    expect(rows).toContainEqual({ label: 'Namespace', value: '0f8fad5b' })
    expect(rows).toContainEqual({ label: 'Workstream', value: 'Payments' })
  })
})
