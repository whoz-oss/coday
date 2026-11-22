import { failureAnalysisProblem } from './failure'
import { countToTreat, itemAttributeRows, itemDiagnosis, itemProcessing, itemsInStage } from './items'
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

describe('the treatment stage of a Factory execution, a projection of what is stored', () => {
  const failed = (attributes: Record<string, unknown> = {}, status: Incident['status'] = 'FAILED') => ({
    ...item({ runEvent: 'failed', ...attributes }),
    status,
  })
  const diagnosis = (d: Record<string, unknown>) => ({ failureDiagnosis: { summarySent: false, ticket: 'NONE', ...d } })

  it('is READY for a failure nobody treated, whatever Factory says of the execution itself (FAILED)', () => {
    const p = itemProcessing(failed())
    expect(p).toMatchObject({ stage: 'READY', label: 'Ready' })
  })

  it('is ALERTED, not analysed, once the plain alert went (a watch that did not ask for the analysis)', () => {
    expect(itemProcessing(failed({ runNotified: 'failed' }))).toMatchObject({
      stage: 'ALERTED',
      label: 'Alerted (no analysis)',
    })
    // Another event than the one told: still to treat.
    expect(itemProcessing(failed({ runNotified: '1:failure' }))).toMatchObject({ stage: 'READY' })
  })

  it('is READY while the analysis is queued, ANALYSING while the architect works', () => {
    expect(itemProcessing(failed(diagnosis({ phase: 'QUEUED' })))).toMatchObject({
      stage: 'READY',
      notes: ['queued: waiting for analysis capacity'],
    })
    expect(itemProcessing(failed(diagnosis({ phase: 'STARTING' })))).toMatchObject({ stage: 'ANALYSING' })
    expect(itemProcessing(failed(diagnosis({ phase: 'ANALYSING' })))).toMatchObject({
      stage: 'ANALYSING',
      label: 'Analysing',
    })
  })

  it('is ANALYSED only once the diagnosis is in, and says apart that Slack has not got the summary yet', () => {
    const analysed = itemProcessing(
      failed(diagnosis({ phase: 'DIAGNOSED', classification: 'TECHNICAL', summarySent: false }))
    )
    expect(analysed).toMatchObject({ stage: 'ANALYSED', label: 'Analysed', tone: 'ok' })
    expect(analysed?.notes).toEqual(['Slack summary not sent yet'])
    expect(itemProcessing(failed(diagnosis({ phase: 'DIAGNOSED', summarySent: true })))?.notes).toEqual([])
  })

  it('is never ANALYSED when the analysis is unavailable, with its reason', () => {
    const p = itemProcessing(
      failed(diagnosis({ phase: 'UNAVAILABLE', unavailableReason: 'no answer from the architect', summarySent: true }))
    )
    expect(p).toMatchObject({ stage: 'UNAVAILABLE', label: 'Analysis unavailable', tone: 'warn' })
    expect(p?.notes).toEqual(['no answer from the architect'])
  })

  it('shows a step that failed without calling it a conclusion', () => {
    const p = itemProcessing(failed(diagnosis({ phase: 'ANALYSING', lastError: 'AgentOS answered 500' })))
    expect(p).toMatchObject({ stage: 'ANALYSING' })
    expect(p?.notes).toEqual(['last error: AgentOS answered 500'])
  })

  it('is TICKETED only when a ticket was CREATED, and a ticket that failed or may exist is never hidden by the diagnosis', () => {
    expect(
      itemProcessing(
        failed(diagnosis({ phase: 'DIAGNOSED', ticket: 'CREATED', ticketKey: 'OPS-1', summarySent: true }))
      )
    ).toMatchObject({
      stage: 'TICKETED',
      label: 'Ticketed',
    })
    const failedTicket = itemProcessing(
      failed(diagnosis({ phase: 'DIAGNOSED', ticket: 'FAILED', ticketNote: 'Jira said no', summarySent: true }))
    )
    expect(failedTicket).toMatchObject({ stage: 'ANALYSED', tone: 'warn' })
    expect(failedTicket?.notes).toEqual(['Jira ticket failed: Jira said no'])
    const uncertain = itemProcessing(
      failed(diagnosis({ phase: 'DIAGNOSED', ticket: 'UNCERTAIN', ticketMayExist: true, summarySent: true }))
    )
    expect(uncertain).toMatchObject({ stage: 'ANALYSED', tone: 'warn' })
    expect(uncertain?.notes[0]).toContain('unconfirmed')
    expect(
      itemProcessing(failed(diagnosis({ phase: 'DIAGNOSED', ticket: 'PENDING', summarySent: true })))?.notes
    ).toEqual(['Jira ticket pending'])
  })

  it('shows FIXING and IN_REVIEW only with the proof stored on the item (a workflow id, a pull request URL), never from the status alone', () => {
    expect(itemProcessing({ ...failed({}, 'FIXING'), workflowId: 'wf-9' })).toMatchObject({
      stage: 'FIXING',
      label: 'Factory running',
    })
    expect(
      itemProcessing({ ...failed({}, 'IN_REVIEW'), pullRequestUrl: 'https://github.com/acme/app/pull/7' })
    ).toMatchObject({
      stage: 'IN_REVIEW',
    })
    expect(itemProcessing(failed({}, 'FIXING'))).toBeUndefined()
    expect(itemProcessing(failed({}, 'IN_REVIEW'))).toBeUndefined()
  })

  it('never projects a resolution: a completed execution (status RESOLVED) only says Factory completed it, nothing stores a confirmed repair', () => {
    expect(itemProcessing(failed({}, 'RESOLVED'))).toBeUndefined()
    expect(
      itemProcessing({
        ...failed({}, 'RESOLVED'),
        workflowId: 'wf-9',
        pullRequestUrl: 'https://github.com/acme/app/pull/7',
      })
    ).toBeUndefined()
    // A failure that is analysed and ticketed is not resolved, nor fixed: nothing stores that.
    const ticketed = itemProcessing(failed(diagnosis({ phase: 'DIAGNOSED', ticket: 'CREATED', summarySent: true })))
    expect(ticketed?.stage).toBe('TICKETED')
  })

  it('lists the failures by treatment stage, and counts what still waits for its treatment', () => {
    const ready = failed()
    const analysing = failed(diagnosis({ phase: 'ANALYSING' }))
    const analysed = failed(diagnosis({ phase: 'DIAGNOSED', summarySent: true }))
    const completed = failed({}, 'RESOLVED')
    const all = [ready, analysing, analysed, completed]

    expect(itemsInStage(all, '')).toEqual(all)
    expect(itemsInStage(all, 'READY')).toEqual([ready])
    expect(itemsInStage(all, 'ANALYSED')).toEqual([analysed])
    expect(itemsInStage(all, 'IN_REVIEW')).toEqual([])
    // What has no treatment stage (a completed execution, a running or waiting one, a FIXING without its proof) is reachable too, and only that.
    const running = failed({}, 'DETECTED')
    const waiting = failed({}, 'BLOCKED')
    const fixingWithoutProof = failed({}, 'FIXING')
    const withNone = [...all, running, waiting, fixingWithoutProof]
    expect(itemsInStage(withNone, 'NONE')).toEqual([completed, running, waiting, fixingWithoutProof])
    expect(itemsInStage(withNone, '')).toEqual(withNone)
    expect(countToTreat(all)).toBe(2)
  })

  it('shows an execution an earlier version hid as history for what it is, to be treated at a later sweep', () => {
    const p = itemProcessing(failed({ runEvent: '' }, 'BASELINE'))
    expect(p).toMatchObject({ stage: 'HISTORY', label: 'History (not treated)' })
    expect(p?.notes[0]).toContain('treated again')
  })

  it('says nothing for what is not a failure to treat, nor for another kind', () => {
    expect(itemProcessing(failed({}, 'BLOCKED'))).toBeUndefined()
    expect(itemProcessing(failed({}, 'DETECTED'))).toBeUndefined()
    expect(itemProcessing(failed({}, 'DONE'))).toBeUndefined()
    expect(itemProcessing({ ...failed(), sourceKind: 'JIRA' })).toBeUndefined()
    expect(itemProcessing({ ...failed(), sourceKind: 'GITHUB_ACTIONS' })).toBeUndefined()
    // A failure with no event at all has nothing to treat.
    expect(itemProcessing(item({}))).toBeUndefined()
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
