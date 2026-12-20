import { DurableSettings } from './models'

type SettingKey = Exclude<keyof DurableSettings, 'updatedAt'>

/** The names of the AgentOS integrations and their few parameters: set once, changed only when AgentOS uses other names. */
export const INTEGRATION_KEYS: SettingKey[] = [
  'judgeIntegration',
  'judgeOperation',
  'jiraIntegration',
  'jiraSiteUrl',
  'jiraIssueType',
  'jiraMaxResults',
  'datadogIntegration',
  'datadogDefaultSite',
  'slackIntegration',
  'slackTool',
  'githubIntegration',
  'githubWebHosts',
  'factoryIntegration',
  'factoryAuthoringIntegration',
]

/** The quotas and the workflow types an agent may start. */
export const LIMIT_KEYS: SettingKey[] = [
  'judgeMaxCallsPerSweep',
  'agentWorkflowTypes',
  'diagnosisMaxStartsPerSweep',
  'diagnosisMaxInFlight',
  'diagnosisMaxPerDay',
]

export const SETTING_LABELS: Record<SettingKey, string> = {
  schedulerAgentConfigId: 'Scheduler agent',
  supervisorNamespaceId: 'Supervisor namespace',
  supervisorAgent: 'Supervisor agent',
  defaultArchitectAgent: 'Default architect',
  jiraIntegration: 'Jira integration',
  jiraSiteUrl: 'Jira site URL',
  jiraIssueType: 'Jira issue type',
  jiraMaxResults: 'Jira results per search',
  datadogIntegration: 'Datadog integration',
  datadogDefaultSite: 'Datadog site',
  githubIntegration: 'GitHub integration',
  githubWebHosts: 'GitHub hosts',
  slackIntegration: 'Slack integration',
  slackTool: 'Slack tool',
  judgeIntegration: 'Judge integration',
  judgeOperation: 'Judge operation',
  judgeModel: 'Judge model',
  judgeMaxCallsPerSweep: 'Judge calls per check',
  factoryIntegration: 'Factory integration',
  factoryAuthoringIntegration: 'Factory authoring integration',
  agentWorkflowTypes: 'Workflow types for agents',
  diagnosisMaxStartsPerSweep: 'Diagnoses per check',
  diagnosisMaxInFlight: 'Diagnoses in flight',
  diagnosisMaxPerDay: 'Diagnoses per day',
}

/** The keys of [keys] whose value differs from the service default (trimmed text, numbers as numbers). None without defaults. Pure. */
export function changedFromDefaults(
  values: Partial<Record<SettingKey, unknown>>,
  defaults: DurableSettings | null | undefined,
  keys: SettingKey[]
): SettingKey[] {
  if (!defaults) return []
  const norm = (v: unknown): string => (typeof v === 'number' ? String(v) : String(v ?? '').trim())
  return keys.filter((k) => norm(values[k]) !== norm(defaults[k]))
}

/** One line for a folded group: what was changed, or that it holds the defaults. Pure. */
export function changedSummary(changed: SettingKey[], hasDefaults: boolean): string {
  if (!hasDefaults) return ''
  if (changed.length === 0) return 'service defaults'
  return `changed: ${changed.map((k) => SETTING_LABELS[k]).join(', ')}`
}
