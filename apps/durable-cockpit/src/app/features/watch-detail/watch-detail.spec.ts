import { Incident } from '../../core/models'
import { breakdownRows, logLines } from './watch-detail.component'
import { splitList } from '../watch-form/watch-form.component'
import { pullRequestNumber } from '../incident/incident.component'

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

  it('sorts breakdown rows and scales them to the biggest', () => {
    expect(breakdownRows({ CODE: 2, INFRA: 4, NOISE: 0 })).toEqual([
      { key: 'INFRA', count: 4, pct: 100 },
      { key: 'CODE', count: 2, pct: 50 },
      { key: 'NOISE', count: 0, pct: 0 },
    ])
    expect(breakdownRows({})).toEqual([])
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
