import {
  KIND_DATADOG,
  KIND_FACTORY_RUNS,
  KIND_GITHUB_ACTIONS,
  KIND_GITHUB_ISSUES,
  KIND_JIRA,
  KIND_SLACK_CHANNEL,
  WatchMode,
} from './models'
import {
  advancedSummary,
  alertOnlyNote,
  baselineHint,
  baselineLabel,
  baselineText,
  modeLabel,
  supervisorHint,
  watchFields,
} from './watch-fields'

const ALL: WatchMode[] = ['ALERT', 'TICKET', 'FIX']

describe('watchFields', () => {
  it('shows the log rules for Datadog only, and the Jira project only when it acts', () => {
    expect(watchFields(KIND_DATADOG, 'ALERT', ALL)).toMatchObject({
      logRules: true,
      jiraProject: false,
      stormThreshold: false,
    })
    expect(watchFields(KIND_DATADOG, 'TICKET', ALL)).toMatchObject({
      jiraProject: true,
      factoryRun: false,
      stormThreshold: true,
    })
    expect(watchFields(KIND_JIRA, 'FIX', ALL).logRules).toBe(false)
    expect(watchFields(KIND_SLACK_CHANNEL, 'ALERT', ['ALERT']).logRules).toBe(false)
  })

  it('keeps readiness, statuses and transitions to the kinds and modes that read them', () => {
    expect(watchFields(KIND_JIRA, 'FIX', ALL)).toMatchObject({
      readiness: true,
      ticketStatuses: true,
      transitions: true,
      holdMultiReady: true,
      factoryRun: true,
    })
    expect(watchFields(KIND_JIRA, 'ALERT', ALL)).toMatchObject({
      transitions: false,
      holdMultiReady: false,
      factoryRun: false,
    })
    expect(watchFields(KIND_GITHUB_ISSUES, 'FIX', ['ALERT', 'FIX'])).toMatchObject({
      readiness: true,
      ticketStatuses: false,
      transitions: false,
      holdMultiReady: true,
    })
  })

  it('asks no mode question for an alert-only kind, whatever a stored watch carries', () => {
    for (const kind of [KIND_SLACK_CHANNEL, KIND_GITHUB_ACTIONS, KIND_FACTORY_RUNS]) {
      const f = watchFields(kind, 'FIX', ALL)
      expect(f.modeQuestion).toBe(false)
      expect(f.factoryRun).toBe(false)
      expect(f.stormThreshold).toBe(false)
    }
    expect(alertOnlyNote(KIND_GITHUB_ACTIONS)).toContain('Supervisor')
    expect(alertOnlyNote(KIND_FACTORY_RUNS)).toContain('Supervisor')
    // A feedback channel's messages are routed by its own setting, said below: no "never creates a ticket" note.
    expect(alertOnlyNote(KIND_SLACK_CHANNEL)).toBeNull()
    expect(alertOnlyNote(KIND_JIRA)).toBeNull()
  })
})

describe('baseline visibility', () => {
  it('shows the baseline for tickets, issues and Factory executions, whatever the mode', () => {
    expect(watchFields(KIND_JIRA, 'FIX', ALL).baseline).toBe('items')
    expect(watchFields(KIND_JIRA, 'ALERT', ALL).baseline).toBe('items')
    expect(watchFields(KIND_GITHUB_ISSUES, 'FIX', ['ALERT', 'FIX']).baseline).toBe('items')
    expect(watchFields(KIND_FACTORY_RUNS, 'ALERT', ['ALERT']).baseline).toBe('failures')
    // A stored mode the kind does not support changes nothing.
    expect(watchFields(KIND_FACTORY_RUNS, 'FIX', ALL).baseline).toBe('failures')
  })

  it('keeps the other sources unchanged: no baseline field, readiness only for tickets and issues', () => {
    for (const kind of [KIND_DATADOG, KIND_GITHUB_ACTIONS, KIND_SLACK_CHANNEL]) {
      expect(watchFields(kind, 'ALERT', ALL).baseline).toBeNull()
    }
    expect(watchFields(KIND_FACTORY_RUNS, 'ALERT', ['ALERT']).readiness).toBe(false)
    expect(watchFields(KIND_JIRA, 'FIX', ALL).readiness).toBe(true)
  })

  it('names the Factory setting after failures and explains what is still monitored', () => {
    expect(baselineLabel('failures', 'ticket')).toBe('Ignore failures already present at the first check')
    expect(baselineLabel('items', 'issue')).toBe('Ignore the issues already there at start')
    const hint = baselineHint('failures')
    expect(hint).toContain('Off (default)')
    expect(hint).toContain('for each Factory namespace')
    expect(hint).toContain('first successful read')
    expect(hint).toContain('all workstreams')
    expect(hint).toContain('in progress or waiting for a human stay monitored')
    expect(hint).toContain('does not redo a namespace already read')
    expect(hint).toContain('stays ignored, even if you turn this off')
    expect(hint).not.toContain('first check')
    expect(baselineHint('items')).toBe('Off (default): they are treated at the first check, within the caps.')
  })

  it('says the setting on the watch page, tickets as before', () => {
    expect(baselineText('items', true)).toBe('Ignored (recorded at the first check)')
    expect(baselineText('items', false)).toBe('Treated at the first check')
    expect(baselineText('items', undefined)).toBe('Treated at the first check')
    expect(baselineText('failures', true)).toContain('per Factory namespace')
    expect(baselineText('failures', true)).toContain('still monitored')
    expect(baselineText('failures', true)).toContain('does not bring that history back')
    expect(baselineText('failures', false)).toContain('treated like any other')
    expect(baselineText('failures', undefined)).toContain('already recorded')
  })
})

describe('modeLabel', () => {
  it('says each mode in plain words for the kind', () => {
    expect(modeLabel(KIND_DATADOG, 'ALERT')).toBe('Tell us on Slack')
    expect(modeLabel(KIND_DATADOG, 'TICKET')).toContain('Jira ticket')
    expect(modeLabel(KIND_JIRA, 'TICKET')).toContain('comment')
    expect(modeLabel(KIND_GITHUB_ISSUES, 'FIX')).toContain('issue')
  })
})

describe('supervisorHint', () => {
  it('warns when instructions would never be read', () => {
    expect(supervisorHint(KIND_SLACK_CHANNEL, 'ALERT', 'ON_FAILURE', 'Group the bugs')).toContain('never wakes')
    expect(supervisorHint(KIND_SLACK_CHANNEL, 'ALERT', 'ON_ACTIVITY', 'Group the bugs')).toBeNull()
    expect(supervisorHint(KIND_JIRA, 'FIX', 'ON_FAILURE', 'Group the bugs')).toBeNull()
    expect(supervisorHint(KIND_SLACK_CHANNEL, 'ALERT', 'ON_FAILURE', '  ')).toBeNull()
  })
})

describe('advancedSummary', () => {
  it('says what the collapsed block holds', () => {
    const v = {
      agentConfigId: '',
      maxWorkflowsPerSweep: 2,
      maxWorkflowsPerDay: 5,
      stormThreshold: 10,
      ignorePatterns: '^a\n\n^b',
      baseline: false,
    }
    expect(advancedSummary(watchFields(KIND_DATADOG, 'FIX', ALL), v, false)).toBe(
      'default scheduler agent · 2 runs per check, 5 per day · too many at once above 10 · 2 ignored patterns'
    )
    expect(
      advancedSummary(watchFields(KIND_SLACK_CHANNEL, 'ALERT', ['ALERT']), { ...v, agentConfigId: 'A1' }, true)
    ).toBe('scheduler agent A1 · feedback limits and integrations')
  })

  it('says the baseline of the kinds that have one, and nothing for the others', () => {
    const v = {
      agentConfigId: '',
      maxWorkflowsPerSweep: 2,
      maxWorkflowsPerDay: 5,
      stormThreshold: 10,
      ignorePatterns: '',
      baseline: false,
    }
    const factory = watchFields(KIND_FACTORY_RUNS, 'ALERT', ['ALERT'])
    expect(advancedSummary(factory, v, false)).toBe(
      'default scheduler agent · failures already there at first read: treated'
    )
    expect(advancedSummary(factory, { ...v, baseline: true }, false)).toBe(
      'default scheduler agent · failures already there at first read: ignored'
    )
    expect(advancedSummary(watchFields(KIND_JIRA, 'ALERT', ALL), { ...v, baseline: true }, false)).toBe(
      'default scheduler agent · already there at start: ignored'
    )
    const actions = watchFields(KIND_GITHUB_ACTIONS, 'ALERT', ['ALERT'])
    expect(advancedSummary(actions, { ...v, baseline: true }, false)).toBe('default scheduler agent')
  })
})
