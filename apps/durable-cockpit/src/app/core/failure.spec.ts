import { failureAnalysisProblem } from './failure'
import { itemAttributeRows, itemDiagnosis } from './items'
import {
  ACTION_LABELS,
  DIAGNOSIS_CLASS_LABELS,
  DIAGNOSIS_PHASE_LABELS,
  FAILURE_RESPONSE_LABELS,
  TICKET_PHASE_LABELS,
} from './labels'
import { Incident } from './models'

function item(attributes: Record<string, unknown>): Incident {
  return {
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
    firstSeen: '2026-01-01T10:00:00Z',
    lastSeen: '2026-01-01T10:00:00Z',
    verdicts: [],
    history: [],
    reopenCount: 0,
    attributes,
    createdAt: '2026-01-01T10:00:00Z',
    updatedAt: '2026-01-01T10:00:00Z',
  }
}

describe('failure analysis of a watch', () => {
  it('has nothing to check for ALERT_ONLY, whatever the other fields hold', () => {
    expect(failureAnalysisProblem({ response: 'ALERT_ONLY' })).toBeNull()
    expect(
      failureAnalysisProblem({ response: 'ALERT_ONLY', architectAgent: 'my.agent', jiraProjectKey: 'x' })
    ).toBeNull()
  })

  it('accepts a blank agent for DIAGNOSE (the service may have a default) and refuses a name AgentOS would read as another one', () => {
    expect(failureAnalysisProblem({ response: 'DIAGNOSE' })).toBeNull()
    expect(failureAnalysisProblem({ response: 'DIAGNOSE', architectAgent: 'Architect' })).toBeNull()
    expect(failureAnalysisProblem({ response: 'DIAGNOSE', architectAgent: 'architect-ro_2' })).toBeNull()
    for (const bad of ['my.agent', 'two words', '@Arch', 'a/b', 'x'.repeat(65)]) {
      expect(failureAnalysisProblem({ response: 'DIAGNOSE', architectAgent: bad })).not.toBeNull()
    }
  })

  it('needs a well-formed Jira project for DIAGNOSE_AND_TICKET and never guesses one', () => {
    expect(failureAnalysisProblem({ response: 'DIAGNOSE_AND_TICKET', architectAgent: 'Architect' })).toContain(
      'never guessed'
    )
    expect(
      failureAnalysisProblem({ response: 'DIAGNOSE_AND_TICKET', architectAgent: 'Architect', jiraProjectKey: 'ops' })
    ).not.toBeNull()
    expect(
      failureAnalysisProblem({ response: 'DIAGNOSE_AND_TICKET', architectAgent: 'Architect', jiraProjectKey: 'OPS' })
    ).toBeNull()
    // DIAGNOSE does not need a project, even if a stale one is left in the form.
    expect(
      failureAnalysisProblem({ response: 'DIAGNOSE', architectAgent: 'Architect', jiraProjectKey: 'ops' })
    ).toBeNull()
  })
})

describe('labels of the failure analysis', () => {
  it('names the action, the three responses, the phases, the classes and the ticket outcomes, including the unconfirmed one', () => {
    expect(ACTION_LABELS['DIAGNOSE_FAILURE']).toBe('Failure analysis')
    expect(Object.keys(FAILURE_RESPONSE_LABELS)).toEqual(['ALERT_ONLY', 'DIAGNOSE', 'DIAGNOSE_AND_TICKET'])
    expect(Object.keys(DIAGNOSIS_PHASE_LABELS)).toEqual(['QUEUED', 'STARTING', 'ANALYSING', 'DIAGNOSED', 'UNAVAILABLE'])
    expect(DIAGNOSIS_CLASS_LABELS.UNCERTAIN).toBe('Undetermined')
    expect(TICKET_PHASE_LABELS.UNCERTAIN).toBe('Ticket unconfirmed')
  })
})

describe('the analysis stored on an item', () => {
  it('is absent for an item the analysis never touched, and for an unknown phase (nothing is guessed)', () => {
    expect(itemDiagnosis(item({}))).toBeUndefined()
    expect(itemDiagnosis(item({ failureDiagnosis: 'x' }))).toBeUndefined()
    expect(itemDiagnosis(item({ failureDiagnosis: { phase: 'SOMETHING_NEW' } }))).toBeUndefined()
  })

  it('reads a diagnosis defensively, and a cause is a hypothesis unless the service said it is established', () => {
    const d = itemDiagnosis(
      item({
        failureDiagnosis: {
          phase: 'DIAGNOSED',
          agent: 'Architect',
          classification: 'TECHNICAL',
          summary: 'The build fails.',
          cause: 'BUILD_FAILED',
          remediation: 'fix it',
          evidenceRefs: ['E1', 3, null],
          evidenceComplete: false,
          evidenceNotes: ['a read failed'],
          ticket: 'UNCERTAIN',
          ticketMayExist: true,
          label: 'durable-diag-1',
          summarySent: false,
        },
      })
    )
    expect(d).toMatchObject({
      phase: 'DIAGNOSED',
      classification: 'TECHNICAL',
      causeEstablished: false,
      evidenceRefs: ['E1'],
      evidenceComplete: false,
      ticket: 'UNCERTAIN',
      ticketMayExist: true,
      summarySent: false,
    })
  })

  it('reads an unavailable analysis with its reason, and an unknown ticket phase as none', () => {
    const d = itemDiagnosis(
      item({ failureDiagnosis: { phase: 'UNAVAILABLE', unavailableReason: 'no answer', ticket: 'WHATEVER' } })
    )
    expect(d?.phase).toBe('UNAVAILABLE')
    expect(d?.unavailableReason).toBe('no answer')
    expect(d?.ticket).toBe('NONE')
    expect(d?.classification).toBeUndefined()
  })

  it('keeps the bookkeeping of the analysis out of the attribute rows', () => {
    expect(itemAttributeRows(item({ status: 'failed', failureDiagnosis: { phase: 'DIAGNOSED' } }))).toEqual([
      { label: 'Status', value: 'failed' },
    ])
  })
})
