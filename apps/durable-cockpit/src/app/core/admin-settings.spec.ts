import { changedFromDefaults, changedSummary, INTEGRATION_KEYS, LIMIT_KEYS } from './admin-settings'
import { DurableSettings } from './models'

const DEFAULTS: DurableSettings = {
  schedulerAgentConfigId: '',
  supervisorNamespaceId: '',
  supervisorAgent: 'Supervisor',
  defaultArchitectAgent: 'Architect',
  jiraIntegration: 'ATLASSIAN_JIRA',
  jiraSiteUrl: '',
  jiraIssueType: 'Bug',
  jiraMaxResults: 50,
  datadogIntegration: 'DATADOG',
  datadogDefaultSite: 'datadoghq.eu',
  githubIntegration: 'GITHUB',
  githubWebHosts: 'github.com',
  slackIntegration: 'SLACK',
  slackTool: 'postMessage',
  judgeIntegration: 'JEV',
  judgeOperation: 'ask',
  judgeModel: 'typesafe/jev-1.14.0',
  judgeMaxCallsPerSweep: 20,
  factoryIntegration: 'FACTORY_WORKSTREAM',
  factoryAuthoringIntegration: 'FACTORY_AUTHORING',
  agentWorkflowTypes: 'bug-fix',
  diagnosisMaxStartsPerSweep: 2,
  diagnosisMaxInFlight: 3,
  diagnosisMaxPerDay: 10,
}

describe('changedFromDefaults', () => {
  it('lists only the keys of the group that differ, text trimmed', () => {
    const values = { ...DEFAULTS, slackIntegration: 'SLACK_WORK', jiraIssueType: ' Bug ', judgeMaxCallsPerSweep: 40 }
    expect(changedFromDefaults(values, DEFAULTS, INTEGRATION_KEYS)).toEqual(['slackIntegration'])
    expect(changedFromDefaults(values, DEFAULTS, LIMIT_KEYS)).toEqual(['judgeMaxCallsPerSweep'])
  })

  it('says nothing without the defaults (an older service)', () => {
    expect(changedFromDefaults({ ...DEFAULTS, slackTool: 'x' }, null, INTEGRATION_KEYS)).toEqual([])
    expect(changedSummary([], false)).toBe('')
  })

  it('sums a group up in one line', () => {
    expect(changedSummary([], true)).toBe('service defaults')
    expect(changedSummary(['slackIntegration', 'jiraSiteUrl'], true)).toBe('changed: Slack integration, Jira site URL')
  })
})
