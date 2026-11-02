/** Mirrors of the durable-service REST documents (durable/durable-service, package domain + web). */

export type WatchStatus = 'ACTIVE' | 'PAUSED'
export type WatchMode = 'ALERT' | 'TICKET' | 'FIX'
export type DayOfWeek = 'MONDAY' | 'TUESDAY' | 'WEDNESDAY' | 'THURSDAY' | 'FRIDAY' | 'SATURDAY' | 'SUNDAY'

export interface LogSource {
  id: string
  widgetId: string
  title: string
  query: string
  enabled: boolean
  cursor?: string
}

export interface WatchSchedule {
  everyMinutes: number
  days: DayOfWeek[]
}

export interface WatchRules {
  minOccurrences: number
  criticalServices: string[]
  statuses: string[]
  ignorePatterns: string[]
  criticalScore: number
}

export interface WatchActions {
  mode: WatchMode
  jiraProjectKey?: string
  slackChannel?: string
  workflowType: string
  maxWorkflowsPerSweep: number
  maxWorkflowsPerDay: number
  stormThreshold: number
}

export interface Watch {
  id: string
  name: string
  namespaceId: string
  owner?: string
  dashboard: { dashboardId: string; title?: string; url?: string }
  sources: LogSource[]
  schedule: WatchSchedule
  rules: WatchRules
  actions: WatchActions
  status: WatchStatus
  scheduledPromptId?: string
  agentConfigId?: string
  createdAt: string
  updatedAt: string
  lastSweepAt?: string
}

export type SweepStatus = 'RUNNING' | 'COMPLETED' | 'STALLED' | 'FAILED'
export type PhaseStatus = 'PENDING' | 'RUNNING' | 'DONE' | 'FAILED'
export type ActionKind = 'CREATE_TICKET' | 'START_WORKFLOW'

export interface PhaseState {
  phase: string
  status: PhaseStatus
  startedAt?: string
  endedAt?: string
  note?: string
}

export interface RequiredAction {
  incidentId: string
  kind: ActionKind
  doneRef?: string
  skippedReason?: string
  /** Last failure of a direct attempt; the action is planned again next sweep. */
  error?: string
}

export interface Sweep {
  id: string
  watchId: string
  slot: string
  trigger: 'AGENT' | 'MANUAL'
  /** DIRECT: coday-durable performs the actions itself; AGENT: the Durablay agent does and reports them. */
  executor: 'DIRECT' | 'AGENT'
  status: SweepStatus
  phases: PhaseState[]
  counts: {
    events: number
    groups: number
    gated: number
    duplicates: number
    newIncidents: number
    critical: number
    truncatedSources: number
  }
  windowFrom?: string
  windowTo?: string
  incidentIds: string[]
  actions: RequiredAction[]
  cost: { judgeCalls: number; tokensIn: number; tokensOut: number; judgeUsd: number }
  summary?: string
  error?: string
  createdAt: string
  updatedAt: string
  endedAt?: string
}

export interface SweepAudit {
  expected: string[]
  done: string[]
  missing: string[]
}

export interface JudgeCall {
  id: string
  command: string
  version: string
  model: string
  tokensIn: number
  tokensOut: number
  usd: number
  ok: boolean
  answer?: string
  error?: string
  at: string
}

export interface SweepView {
  sweep: Sweep
  audit: SweepAudit
  judgeCalls?: JudgeCall[]
}

export interface WatchSummary {
  watch: Watch
  openIncidents: number
  criticalOpen: number
  lastSweep?: SweepView
  costTodayUsd: number
}

export type IncidentStatus =
  | 'DETECTED'
  | 'TICKETED'
  | 'FIXING'
  | 'IN_REVIEW'
  | 'RESOLVED'
  | 'MUTED'
  | 'NOT_CODE'
  | 'FAILED'
export type IncidentCategory = 'CODE' | 'INFRA' | 'THIRD_PARTY' | 'NOISE' | 'UNKNOWN'

export interface LogSample {
  timestamp: string
  service?: string
  status?: string
  message: string
  host?: string
  logId?: string
}

export interface JudgeVerdict {
  command: string
  version: string
  value: string
  score?: number
  reason?: string
  at: string
}

export interface Incident {
  id: string
  watchId: string
  fingerprint: string
  service?: string
  errorType?: string
  pattern: string
  sourceId?: string
  category: IncidentCategory
  criticality?: number
  critical: boolean
  impact: number
  status: IncidentStatus
  occurrences: number
  lastWindowOccurrences: number
  firstSeen: string
  lastSeen: string
  samples: LogSample[]
  verdicts: JudgeVerdict[]
  history: { status: IncidentStatus; at: string; note?: string }[]
  jiraKey?: string
  workflowId?: string
  pullRequestUrl?: string
  pullRequestNumber?: number
  reopenCount: number
  datadogUrl?: string
  createdAt: string
  updatedAt: string
}

export interface CategoryBreakdown {
  byCategory: Record<string, number>
  byStatus: Record<string, number>
  byService: Record<string, number>
  critical: number
  total: number
}

export interface DashboardInspection {
  dashboardId: string
  title: string
  url?: string
  sources: LogSource[]
  ignoredWidgets: string[]
}

export interface WatchInput {
  name: string
  namespaceId: string
  dashboard: string
  sourceIds: string[]
  schedule: WatchSchedule
  rules: WatchRules
  actions: WatchActions
  agentConfigId?: string
}

export interface ModuleManifest {
  id: string
  name: string
  version: string
  status: string
  cockpitPath: string
  configured: { datadog: boolean; datadogMode: 'api' | 'agentos'; judge: boolean; slack: boolean; agentConfig: boolean }
}

export type ConnectionStatus = 'CONNECTED' | 'AUTHORIZATION_REQUIRED' | 'NOT_NEEDED' | 'NOT_CONFIGURED'

/** One AgentOS integration coday-durable depends on, as AgentOS sees it for the current user. */
export interface Connection {
  integration: string
  status: ConnectionStatus
  authSettingName?: string | null
  authType?: string | null
  canAuthorize: boolean
  expiresAt?: string | null
  detail?: string | null
}

export interface ConnectionsView {
  namespaceId: string
  datadogMode: 'api' | 'agentos'
  datadogIntegration: string
  jiraIntegration: string
  connections: Connection[]
}

export interface AuthorizationStart {
  authorizationUrl?: string | null
  error?: string | null
}

export interface ToolDescription {
  name: string
  description: string
  inputSchema: string
}

export interface ToolResult {
  success: boolean
  output: string
  structuredOutput?: unknown
  errorType?: string | null
  errorMessage?: string | null
}

export interface ApiError {
  error: string
  message?: string
}
