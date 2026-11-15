import { Incident } from '../../core/models'
import { pullRequestNumber } from '../../core/links'
import { splitList } from '../../core/lists'
import { breakdownRows, jiraCountsOf, logLines } from './watch-detail.helpers'

function incident(id: string, samples: { timestamp: string; message: string }[], critical = false): Incident {
  return {
    id,
    watchId: 'w',
    fingerprint: id,
    pattern: 'p',
    category: 'CODE',
    critical,
    impact: 0,
    status: 'DETECTED',
    occurrences: 1,
    lastWindowOccurrences: 1,
    firstSeen: samples[0].timestamp,
    lastSeen: samples[0].timestamp,
    samples,
    verdicts: [],
    history: [],
    reopenCount: 0,
    createdAt: samples[0].timestamp,
    updatedAt: samples[0].timestamp,
  }
}

describe('cockpit helpers', () => {
  it('merges samples of every incident newest first, tagged with the incident', () => {
    const lines = logLines([
      incident('a', [{ timestamp: '2026-11-01T10:00:00Z', message: 'a1' }]),
      incident('b', [{ timestamp: '2026-11-01T11:00:00Z', message: 'b1' }], true),
    ])
    expect(lines.map((l) => l.message)).toEqual(['b1', 'a1'])
    expect(lines[0]).toMatchObject({ incidentId: 'b', critical: true, category: 'CODE' })
  })

  it('reads the evidence of a generic item and tolerates an item without samples', () => {
    const generic: Incident = {
      ...incident('t', [{ timestamp: '2026-11-01T09:00:00Z', message: 'old' }]),
      samples: undefined,
      evidence: [{ timestamp: '2026-11-01T12:00:00Z', message: 'summary of the ticket' }],
    }
    const bare: Incident = {
      ...incident('u', [{ timestamp: '2026-11-01T08:00:00Z', message: 'x' }]),
      samples: undefined,
    }
    expect(logLines([generic, bare]).map((l) => l.message)).toEqual(['summary of the ticket'])
  })

  it('sorts breakdown rows and scales them to the biggest', () => {
    expect(breakdownRows({ CODE: 2, INFRA: 4, NOISE: 0 })).toEqual([
      { key: 'INFRA', count: 4, pct: 100 },
      { key: 'CODE', count: 2, pct: 50 },
      { key: 'NOISE', count: 0, pct: 0 },
    ])
    expect(breakdownRows({})).toEqual([])
  })

  it('counts a Jira watch by status from the breakdown of all its items', () => {
    expect(jiraCountsOf({ NEEDS_INFO: 3, FIXING: 2, TICKETED: 1, DETECTED: 4, IN_REVIEW: 5, MUTED: 9 }, [])).toEqual({
      needsInfo: 3,
      fixing: 7,
      inReview: 5,
    })
    expect(jiraCountsOf({}, [incident('a', [{ timestamp: 't', message: 'm' }])])).toEqual({
      needsInfo: 0,
      fixing: 0,
      inReview: 0,
    })
  })

  it('falls back on the listed items when the breakdown is not there', () => {
    const listed = [
      { ...incident('a', [{ timestamp: 't', message: 'm' }]), status: 'NEEDS_INFO' as const },
      { ...incident('b', [{ timestamp: 't', message: 'm' }]), status: 'NEEDS_INFO' as const },
      { ...incident('c', [{ timestamp: 't', message: 'm' }]), status: 'FIXING' as const },
      { ...incident('d', [{ timestamp: 't', message: 'm' }]), status: 'IN_REVIEW' as const },
      incident('e', [{ timestamp: 't', message: 'm' }]),
    ]
    expect(jiraCountsOf(undefined, listed)).toEqual({ needsInfo: 2, fixing: 2, inReview: 1 })
  })

  it('splits comma or line separated lists', () => {
    expect(splitList(' error, critical ,,\nalert ')).toEqual(['error', 'critical', 'alert'])
    expect(splitList('a,b\nc', /\n/)).toEqual(['a,b', 'c'])
    expect(splitList(undefined)).toEqual([])
  })

  it('reads the number of a GitHub pull request URL', () => {
    expect(pullRequestNumber('https://github.com/org/repo/pull/42')).toBe(42)
    expect(pullRequestNumber('https://example.com/x')).toBeUndefined()
  })
})
