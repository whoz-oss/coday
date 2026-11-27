import { itemHeldBy, itemSequencing } from './items'
import { Incident } from './models'

function item(key: string, extra: Partial<Incident> = {}): Incident {
  return {
    id: `id-${key}`,
    watchId: 'w1',
    fingerprint: `jira:${key}`,
    sourceKind: 'JIRA',
    externalKey: key,
    jiraKey: key,
    category: 'CODE',
    critical: true,
    impact: 0,
    status: 'TICKETED',
    occurrences: 1,
    lastWindowOccurrences: 1,
    firstSeen: 't',
    lastSeen: 't',
    verdicts: [],
    history: [],
    reopenCount: 0,
    createdAt: 't',
    updatedAt: 't',
    ...extra,
  }
}

function sequenced(key: string, waitFor: Incident[], extra: Record<string, unknown> = {}): Incident {
  return item(key, {
    attributes: {
      sequencing: {
        footprint: { modules: ['ActionPlanner'], files: ['ActionPlanner.kt'], summary: 'Export fails' },
        waitForIds: waitFor.map((w) => w.id),
        waitForKeys: waitFor.map((w) => w.externalKey),
        reason: 'touches the same files',
        manual: false,
        ...extra,
      },
    },
  })
}

describe('item sequencing', () => {
  it('reads the state the supervisor stored, tolerating anything missing', () => {
    const a = item('A-1', { status: 'IN_REVIEW' })
    const s = itemSequencing(sequenced('B-2', [a]))

    expect(s?.waitForKeys).toEqual(['A-1'])
    expect(s?.footprint.files).toEqual(['ActionPlanner.kt'])
    expect(s?.reason).toBe('touches the same files')
    expect(itemSequencing(item('C-3'))).toBeUndefined()
    expect(itemSequencing(item('C-3', { attributes: { sequencing: 'nope' } }))).toBeUndefined()
    expect(itemSequencing(item('C-3', { attributes: { sequencing: {} } }))).toBeUndefined()
  })

  it('reads an open question and its options', () => {
    const s = itemSequencing(
      sequenced('B-2', [], {
        question: {
          id: 'overlap-x',
          prompt: 'Sequence?',
          options: [{ id: 'SEQUENCE', label: 'Sequence' }, { label: 'no id' }],
        },
      })
    )
    expect(s?.question).toMatchObject({
      id: 'overlap-x',
      prompt: 'Sequence?',
      options: [{ id: 'SEQUENCE', label: 'Sequence' }],
    })
  })

  it('holds an item while a blocker has not merged, releases it once it is resolved or done', () => {
    const blocker = (status: Incident['status']) => item('A-1', { status })
    for (const status of ['DETECTED', 'TICKETED', 'FIXING', 'IN_REVIEW', 'BLOCKED', 'NEEDS_INFO', 'FAILED'] as const) {
      const a = blocker(status)
      expect(itemHeldBy(sequenced('B-2', [a]), [a])?.keys).toEqual(['A-1'])
    }
    for (const status of ['RESOLVED', 'DONE'] as const) {
      const a = blocker(status)
      expect(itemHeldBy(sequenced('B-2', [a]), [a])).toBeUndefined()
    }
  })

  it('holds an item for an unanswered question, not for an answered one, and never one already running', () => {
    const open = { id: 'q', prompt: 'p', options: [] }
    expect(itemHeldBy(sequenced('B-2', [], { question: open }), [])).toEqual({ keys: [], question: true })
    expect(itemHeldBy(sequenced('B-2', [], { question: { ...open, answeredChoice: 'PARALLEL' } }), [])).toBeUndefined()
    const running = { ...sequenced('B-2', [item('A-1')]), status: 'FIXING' as const, workflowId: 'wf' }
    expect(itemHeldBy(running, [item('A-1')])).toBeUndefined()
  })
})
