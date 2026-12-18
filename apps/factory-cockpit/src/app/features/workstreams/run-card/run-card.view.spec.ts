import { FactoryRun, PhaseSegment, SessionDetail, StopFeedback } from '../../../core/models'
import { runStatusKey } from '../run-status-filter'
import { RunSegmentState, toRunCardView } from './run-card.view'

type CardState = NonNullable<NonNullable<FactoryRun['run']>['cardState']>

const phases: PhaseSegment[] = [
  { key: 'plan', ratio: 0.3, tone: 'violet', status: 'done' },
  { key: 'build', ratio: 0.4, tone: 'cyan', status: 'running' },
  { key: 'review', ratio: 0.3, tone: 'green', status: 'pending' },
]

/** `null` builds a run without any card state (as before its first enrichment). */
function createRun(
  cardState: CardState | null = 'running',
  overrides: Partial<FactoryRun> = {},
  summary: Partial<NonNullable<FactoryRun['run']>> = {}
): FactoryRun {
  return {
    governed: true,
    id: 'wf-1',
    title: 'My run',
    project: 'ns-1',
    namespaceId: 'ns-uuid-1',
    ticket: 'ABC-1',
    branch: 'feat-x',
    workflowType: 'adw_simple_sdlc',
    status: 'working',
    costUsd: 1.5,
    durationSec: 90,
    tokens: 1000,
    phases,
    run: {
      id: 'wf-1',
      workflow: 'adw_simple_sdlc',
      status: 'running',
      cardState: cardState ?? undefined,
      goal: 'Do the real thing',
      costUsd: 1.5,
      unknownCostCount: 0,
      durationSec: 90,
      tokens: 1000,
      phases,
      ...summary,
    },
    ...overrides,
  }
}

function createSession(overrides: Partial<SessionDetail> = {}): SessionDetail {
  return { id: 'wf-1', ...overrides } as SessionDetail
}

function question(text: string, answered = false): NonNullable<SessionDetail['agentQuestions']>[number] {
  return {
    questionEventId: `q-${text}`,
    caseId: 'case-1',
    attemptId: 'a-1',
    stepId: 'build',
    question: text,
    questionType: 'FREE_TEXT',
    answered,
  }
}

const destroyed = (): FactoryRun => ({ ...createRun('running'), status: 'destroyed' })

describe('toRunCardView', () => {
  describe('running', () => {
    const view = toRunCardView(createRun('running'), createSession({ activeAttemptId: 'attempt-1' }))

    it('uses the accent tone with a spinning state and names the current step', () => {
      expect(view.tone).toBe('accent')
      expect(view.stateLabel).toBe('Running')
      expect(view.stateIcon).toBe('progress_activity')
      expect(view.spinning).toBe(true)
      expect(view.stepLabel).toBe('2/3 build')
    })

    it('maps each step to a segment with a readable label', () => {
      expect(view.segments).toEqual([
        { key: 'plan', state: 'done', label: 'plan: completed' },
        { key: 'build', state: 'current', label: 'build: running' },
        { key: 'review', state: 'todo', label: 'review: waiting' },
      ])
      expect(view.progressLabel).toBe('Steps: plan: completed, build: running, review: waiting')
    })

    it('offers Stop as the contextual action and keeps Relaunch in the menu', () => {
      expect(view.contextualAction).toEqual({ kind: 'emit', action: 'stop', label: 'Stop' })
      expect(view.menuItems).toEqual(['trace', 'relaunch', 'copy-id', 'remove'])
    })

    it('prefers the readable step name over the key, and does not mark a step without status as current', () => {
      const named = toRunCardView(
        createRun('running', {}, { phases: [{ ...phases[1]!, label: 'Build the thing' }, phases[2]!] })
      )
      expect(named.stepLabel).toBe('1/2 Build the thing')
      expect(named.segments[0]?.label).toBe('Build the thing: running')
      const idle = toRunCardView(createRun('running', {}, { phases: [phases[0]!, phases[2]!] }))
      expect(idle.stepLabel).toBeUndefined()
    })

    it('falls back to the run phases when there is no summary, and shows No steps without any', () => {
      expect(toRunCardView({ ...createRun(), run: undefined }).segments).toHaveLength(3)
      const empty = toRunCardView({ ...createRun(), run: undefined, phases: [] })
      expect(empty.segments).toEqual([])
      expect(empty.progressLabel).toBe('No steps')
    })

    it('has no Stop without a resolvable active attempt', () => {
      expect(toRunCardView(createRun('running')).contextualAction).toBeUndefined()
    })
  })

  describe('Stop', () => {
    it('offers Retry stop when the kill is reported unconfirmed by the backend', () => {
      const session = createSession({
        activeAttemptId: 'attempt-1',
        blockers: [{ code: 'AGENT_KILL_UNCONFIRMED', label: 'Stop not confirmed', stepId: 'build' }],
      })
      expect(toRunCardView(createRun('running'), session).contextualAction).toEqual({
        kind: 'emit',
        action: 'stop',
        label: 'Retry stop',
      })
    })

    it('offers Retry stop when the last Stop was not confirmed', () => {
      const feedback: StopFeedback = { workflowId: 'wf-1', kind: 'unconfirmed', message: 'Not confirmed. Retry stop.' }
      const view = toRunCardView(createRun('running'), createSession({ activeAttemptId: 'attempt-1' }), feedback)
      expect(view.contextualAction).toMatchObject({ action: 'stop', label: 'Retry stop' })
      expect(view.reason).toEqual({ kind: 'stop', text: 'Not confirmed. Retry stop.' })
    })

    it('shows the Stop feedback as the reason, ahead of a failure reason', () => {
      const feedback: StopFeedback = { workflowId: 'wf-1', kind: 'not_authorized', message: 'You may not stop this.' }
      const view = toRunCardView(createRun('failed', {}, { failureReason: 'Agents missing' }), undefined, feedback)
      expect(view.reason).toEqual({ kind: 'stop', text: 'You may not stop this.' })
    })
  })

  describe('waiting for a human', () => {
    it('offers Reply and shows the question when the backend exposes an unanswered agent question', () => {
      const view = toRunCardView(
        createRun('waiting_human'),
        createSession({ activeAttemptId: 'attempt-1', agentQuestions: [question('Which database?')] })
      )
      expect(view.tone).toBe('amber')
      expect(view.stateLabel).toBe('Waiting for human')
      expect(view.stateIcon).toBe('person_alert')
      expect(view.spinning).toBe(false)
      expect(view.contextualAction).toEqual({ kind: 'attention', label: 'Reply' })
      expect(view.reason).toEqual({ kind: 'question', text: 'Which database?' })
    })

    it('ignores an answered question', () => {
      const view = toRunCardView(
        createRun('waiting_human'),
        createSession({ agentQuestions: [question('Done already', true)] })
      )
      expect(view.contextualAction).toBeUndefined()
      expect(view.reason).toBeUndefined()
    })

    it('offers Reply for an allowed reply action', () => {
      const view = toRunCardView(
        createRun('waiting_human'),
        createSession({ allowedActions: [{ type: 'reply', interactionId: 'i-1' }] })
      )
      expect(view.contextualAction).toEqual({ kind: 'attention', label: 'Reply' })
    })

    it('offers Decide for an allowed decision action', () => {
      const view = toRunCardView(
        createRun('waiting_human'),
        createSession({ allowedActions: [{ type: 'continue_cost' }] })
      )
      expect(view.contextualAction).toEqual({ kind: 'attention', label: 'Decide' })
    })

    it('shows no contextual action when only a blocker is exposed, without any allowed action', () => {
      const view = toRunCardView(
        createRun('waiting_human'),
        createSession({ blockers: [{ code: 'WAITING_HUMAN_INTERACTION', label: 'Waiting for human' }] })
      )
      expect(view.contextualAction).toBeUndefined()
    })

    it('does not offer Reply on a run that is not waiting for a human', () => {
      const view = toRunCardView(createRun('running'), createSession({ agentQuestions: [question('Still open')] }))
      expect(view.contextualAction).toBeUndefined()
      expect(view.reason).toBeUndefined()
    })
  })

  describe('blocked', () => {
    it('is amber and labelled Blocked, with no invented action', () => {
      const view = toRunCardView(createRun('blocked'))
      expect(view.tone).toBe('amber')
      expect(view.stateLabel).toBe('Blocked')
      expect(view.stateIcon).toBe('block')
      expect(view.contextualAction).toBeUndefined()
    })
  })

  describe('correction budget exhausted', () => {
    const exhausted = { cycleNumber: 2, maxCycles: 2, triggeringStepId: 'review' }
    const view = toRunCardView(
      createRun('waiting_human', {}, { waitingHuman: true, correctionExhausted: exhausted }),
      createSession({ allowedActions: [{ type: 'continue_correction' }, { type: 'stop_correction' }] })
    )

    it('reads Needs you, in amber, with the budget as the reason', () => {
      expect(view.stateLabel).toBe('Needs you')
      expect(view.tone).toBe('amber')
      expect(view.spinning).toBe(false)
      expect(view.reason).toEqual({
        kind: 'budget',
        text: 'Correction budget exhausted (2/2) · decision required · review',
      })
    })

    it('offers Decide', () => {
      expect(view.contextualAction).toEqual({ kind: 'attention', label: 'Decide' })
    })

    it('keeps the filter bucket of the run (waiting_human) while the label is Needs you', () => {
      expect(view.statusKey).toBe('waiting_human')
    })
  })

  describe('failed', () => {
    it('is red, shows the failure reason and offers Relaunch as the contextual action, not in the menu', () => {
      const view = toRunCardView(createRun('failed', {}, { failureReason: 'Required agent(s) reviewer are missing.' }))
      expect(view.tone).toBe('red')
      expect(view.stateLabel).toBe('Failed')
      expect(view.stateIcon).toBe('close')
      expect(view.reason).toEqual({ kind: 'failure', text: 'Required agent(s) reviewer are missing.' })
      expect(view.contextualAction).toEqual({ kind: 'emit', action: 'relaunch', label: 'Relaunch' })
      expect(view.menuItems).toEqual(['trace', 'copy-id', 'remove'])
    })

    it('has no reason when none is set', () => {
      expect(toRunCardView(createRun('failed')).reason).toBeUndefined()
    })

    it('offers no Relaunch to a non governed run or to a run launched by a parent run', () => {
      const plain = toRunCardView(createRun('failed', { governed: false }))
      expect(plain.contextualAction).toBeUndefined()
      expect(plain.menuItems).toEqual(['trace', 'copy-id', 'remove'])
      const child = toRunCardView(createRun('failed', { parentRunId: 'parent' }))
      expect(child.contextualAction).toBeUndefined()
      expect(child.menuItems).toEqual(['trace', 'copy-id', 'remove'])
    })

    it('prefers Stop when an active attempt is still resolvable', () => {
      const view = toRunCardView(createRun('failed'), createSession({ activeAttemptId: 'attempt-1' }))
      expect(view.contextualAction).toMatchObject({ action: 'stop' })
      expect(view.menuItems).toContain('relaunch')
    })
  })

  describe('pending without a conversation', () => {
    it('is neutral, reads Waiting and has no conversation url', () => {
      const view = toRunCardView(createRun('pending'))
      expect(view.tone).toBe('neutral')
      expect(view.stateLabel).toBe('Waiting')
      expect(view.stateIcon).toBe('schedule')
      expect(view.conversationUrl).toBeNull()
    })

    it('defaults a run without card state to Waiting', () => {
      expect(toRunCardView(createRun(null)).stateLabel).toBe('Waiting')
    })
  })

  describe('conversation url', () => {
    it('prefers the main case, falls back to the controller case and omits the namespace when unknown', () => {
      const urlOf = (overrides: Partial<FactoryRun>): string | null =>
        toRunCardView(createRun('running', overrides)).conversationUrl
      expect(urlOf({ mainCaseId: 'case-main', controllerCaseId: 'case-ctl' })).toBe(
        '/agentos/home?ns=ns-uuid-1&case=case-main'
      )
      expect(urlOf({ controllerCaseId: 'case-ctl' })).toBe('/agentos/home?ns=ns-uuid-1&case=case-ctl')
      expect(urlOf({ mainCaseId: 'case-7', namespaceId: undefined })).toBe('/agentos/home?case=case-7')
    })
  })

  describe('succeeded', () => {
    it('is green and reads Completed', () => {
      const view = toRunCardView(createRun('succeeded'))
      expect(view.tone).toBe('green')
      expect(view.stateLabel).toBe('Completed')
      expect(view.stateIcon).toBe('check')
      expect(view.spinning).toBe(false)
    })
  })

  describe('destroyed', () => {
    const view = toRunCardView(destroyed(), createSession({ activeAttemptId: 'attempt-1' }))

    it('is neutral and reads Destroyed', () => {
      expect(view.statusKey).toBe('destroyed')
      expect(view.tone).toBe('neutral')
      expect(view.stateLabel).toBe('Destroyed')
    })

    it('offers Restore only: no Stop, no Relaunch and no menu', () => {
      expect(view.contextualAction).toEqual({ kind: 'emit', action: 'restore', label: 'Restore' })
      expect(view.menuItems).toEqual([])
    })

    it('shows summary cost for a destroyed run and a dash when unavailable', () => {
      const gone = toRunCardView({ ...destroyed(), run: undefined, costUsd: 3.25, unknownCostCount: 0 })
      expect(gone.meta).toContain('$3.25')
      expect(toRunCardView({ ...destroyed(), run: undefined, costUsd: null }).meta).toContain('—')
    })
  })

  describe('meta line', () => {
    it('lists ticket › branch, workflow type, cost and duration, and keeps only tokens in the tooltip', () => {
      const view = toRunCardView(createRun('running'))
      expect(view.meta).toEqual(['ABC-1 › feat-x', 'adw_simple_sdlc', '$1.50', '1m 30s'])
      expect(view.metaTitle).toBe('Tokens: 1.0k')
      expect(view.metaTitle).not.toContain('ns-1')
      expect(view.metaTitle).not.toContain('ns-uuid-1')
    })

    it('shows the ticket alone when the branch equals the ticket', () => {
      const view = toRunCardView(createRun('running', { ticket: 'ABC-1', branch: 'ABC-1' }))
      expect(view.meta[0]).toBe('ABC-1')
    })

    it('shows the branch alone when there is no ticket', () => {
      const view = toRunCardView(createRun('running', { ticket: undefined, branch: 'feat-x' }))
      expect(view.meta[0]).toBe('feat-x')
    })

    it('omits a missing ticket, branch and workflow type', () => {
      const view = toRunCardView(
        createRun('running', { ticket: undefined, branch: undefined, workflowType: undefined })
      )
      expect(view.meta).toEqual(['$1.50', '1m 30s'])
    })

    it('marks a lower bound with ≥ when some costs are unknown', () => {
      expect(toRunCardView(createRun('running', {}, { unknownCostCount: 2 })).meta).toContain('≥ $1.50')
    })

    it('marks an uncertain cost with ? when completeness is unknown', () => {
      expect(toRunCardView(createRun('running', {}, { unknownCostCount: null })).meta).toContain('? $1.50')
    })

    it('shows a dash for an unavailable cost', () => {
      expect(toRunCardView(createRun('running', {}, { costUsd: null })).meta).toContain('—')
    })

    it('reads the run figures when there is no summary', () => {
      const view = toRunCardView({ ...createRun('running'), run: undefined, costUsd: 4, durationSec: 12 })
      expect(view.meta).toEqual(['ABC-1 › feat-x', 'adw_simple_sdlc', '? $4.00', '12.00s'])
    })
  })

  describe('creation date', () => {
    it('carries the ISO date and an absolute date for the tooltip', () => {
      const view = toRunCardView(createRun('running', { createdAt: '2026-03-20T12:00:00Z' }))
      expect(view.createdAt).toBe('2026-03-20T12:00:00Z')
      expect(view.createdAtTitle).toMatch(/^Mar \d{1,2}, 2026 at \d{2}:\d{2}$/)
    })

    it('has none when the run has no creation date', () => {
      expect(toRunCardView(createRun('running')).createdAt).toBeUndefined()
    })
  })

  describe('segments of every step status', () => {
    // Typed on PhaseSegment['status']: a new status makes this table fail to compile until it is covered.
    const expectations: Record<PhaseSegment['status'], [RunSegmentState, string]> = {
      done: ['done', 'completed'],
      skipped: ['skipped', 'skipped, not executed'],
      running: ['current', 'running'],
      waiting_human: ['current', 'waiting for human'],
      waiting_external: ['current', 'polling an external condition'],
      blocked: ['current', 'blocked'],
      failed: ['current', 'failed'],
      indeterminate: ['current', 'indeterminate'],
      cancelled: ['todo', 'cancelled'],
      pending: ['todo', 'waiting'],
    }

    it.each(Object.entries(expectations) as Array<[PhaseSegment['status'], [RunSegmentState, string]]>)(
      'maps a %s step to its segment state and readable label',
      (status, [state, label]) => {
        const view = toRunCardView(
          createRun('running', {}, { phases: [{ key: 'step', ratio: 1, tone: 'cyan', status }] })
        )

        expect(view.segments).toEqual([{ key: 'step', state, label: `step: ${label}` }])
        expect(view.progressLabel).toBe(`Steps: step: ${label}`)
      }
    )

    it('keeps a skipped step muted, never done or current, and out of the current step label', () => {
      const view = toRunCardView(
        createRun(
          'running',
          {},
          {
            phases: [
              { key: 'backend', label: 'Backend branch', ratio: 0.5, tone: 'green', status: 'skipped' },
              { key: 'frontend', ratio: 0.5, tone: 'cyan', status: 'running' },
            ],
          }
        )
      )

      expect(view.segments[0]).toEqual({
        key: 'backend',
        state: 'skipped',
        label: 'Backend branch: skipped, not executed',
      })
      expect(view.stepLabel).toBe('2/2 frontend')
    })

    it('names the first current step among several', () => {
      const view = toRunCardView(
        createRun(
          'blocked',
          {},
          {
            phases: [
              { key: 'a', ratio: 0.3, tone: 'violet', status: 'done' },
              { key: 'b', ratio: 0.3, tone: 'amber', status: 'waiting_external' },
              { key: 'c', ratio: 0.4, tone: 'red', status: 'failed' },
            ],
          }
        )
      )

      expect(view.stepLabel).toBe('2/3 b')
    })
  })

  describe('parity with the status filter', () => {
    it.each<[string, FactoryRun]>([
      ['running', createRun('running')],
      ['waiting_human', createRun('waiting_human')],
      ['blocked', createRun('blocked')],
      ['failed', createRun('failed')],
      ['succeeded', createRun('succeeded')],
      ['pending', createRun('pending')],
      ['no card state', createRun(null)],
      ['destroyed', destroyed()],
    ])('derives the state of a %s run from runStatusKey', (_label, run) => {
      expect(toRunCardView(run).statusKey).toBe(runStatusKey(run))
    })
  })
})
