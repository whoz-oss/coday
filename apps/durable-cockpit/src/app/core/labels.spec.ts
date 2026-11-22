import { ACTION_LABELS, STATUS_LABELS, watchStatusLabel } from './labels'
import { IncidentStatus } from './models'

describe('labels of the readiness analysis', () => {
  it('names the statuses of a ticket waiting for information and of a baseline ticket', () => {
    expect(STATUS_LABELS.NEEDS_INFO).toBe('Needs info')
    expect(STATUS_LABELS.BASELINE).toBe('Baseline')
  })

  it('names the Jira comment and the Slack notification actions', () => {
    expect(ACTION_LABELS['COMMENT_TICKET']).toBe('Jira comment')
    expect(ACTION_LABELS['NOTIFY']).toBe('Slack notification')
  })
})

describe('watchStatusLabel', () => {
  it('keeps the historical labels for logs, and when the kind is unknown', () => {
    for (const status of Object.keys(STATUS_LABELS) as IncidentStatus[]) {
      expect(watchStatusLabel(status)).toBe(STATUS_LABELS[status])
      expect(watchStatusLabel(status, 'DATADOG_LOGS')).toBe(STATUS_LABELS[status])
    }
    // The note only matters outside of logs.
    expect(watchStatusLabel('MUTED', 'DATADOG_LOGS', 'left the source')).toBe('Muted')
  })

  it('describes a ticket by what it means for it', () => {
    const label = (status: IncidentStatus) => watchStatusLabel(status, 'JIRA')
    expect(label('DETECTED')).toBe('Ready')
    expect(label('TICKETED')).toBe('Ready to start')
    expect(label('FIXING')).toBe('Factory running')
    expect(label('IN_REVIEW')).toBe('PR in review')
    expect(label('NEEDS_INFO')).toBe('Needs info')
    expect(label('BLOCKED')).toBe('Blocked')
    expect(label('RESOLVED')).toBe('Resolved')
    expect(label('DONE')).toBe('Done')
    expect(label('FAILED')).toBe('Workflow failed')
    expect(label('BASELINE')).toBe('Ignored (not ready)')
  })

  it('says why a ticket is muted', () => {
    expect(watchStatusLabel('MUTED', 'JIRA', 'left the source')).toBe('Left filter')
    expect(watchStatusLabel('MUTED', 'JIRA', 'not a bug: feature request')).toBe('Not a bug')
    expect(watchStatusLabel('MUTED', 'JIRA', 'muted from the cockpit')).toBe('Muted')
    expect(watchStatusLabel('MUTED', 'JIRA')).toBe('Muted')
    // The reason only applies to a muted item.
    expect(watchStatusLabel('RESOLVED', 'JIRA', 'left the source')).toBe('Resolved')
  })

  it('applies to every kind that is not logs', () => {
    expect(watchStatusLabel('BASELINE', 'GITHUB_ISSUES')).toBe('Ignored (not ready)')
    expect(watchStatusLabel('MUTED', 'SOME_NEW_KIND', 'left the source')).toBe('Left filter')
  })

  it('does not call the history of a CI run or a Factory execution "not ready": it has no readiness to wait for', () => {
    expect(watchStatusLabel('BASELINE', 'FACTORY_RUNS')).toBe('History (not treated)')
    expect(watchStatusLabel('BASELINE', 'GITHUB_ACTIONS')).toBe('History (not treated)')
    expect(watchStatusLabel('BASELINE', 'JIRA')).toBe('Ignored (not ready)')
  })

  it('calls a completed Factory execution Completed, not Resolved: the source ending well is no confirmed repair', () => {
    expect(watchStatusLabel('RESOLVED', 'FACTORY_RUNS')).toBe('Completed')
    expect(watchStatusLabel('RESOLVED', 'JIRA')).toBe('Resolved')
    expect(watchStatusLabel('RESOLVED', 'GITHUB_ACTIONS')).toBe('Resolved')
  })
})
