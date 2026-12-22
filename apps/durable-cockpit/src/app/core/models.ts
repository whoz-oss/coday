/** Mirrors of the durable-service REST documents (durable/durable-service, package domain + web). */

export type WatchStatus = 'ACTIVE' | 'PAUSED'
export type WatchMode = 'ALERT' | 'TICKET' | 'FIX'
export type DayOfWeek = 'MONDAY' | 'TUESDAY' | 'WEDNESDAY' | 'THURSDAY' | 'FRIDAY' | 'SATURDAY' | 'SUNDAY'

/**
 * What a watch source reads (DATADOG_LOGS, JIRA, TESTRAIL, FACTORY_RUNS, KIBANA...). Kept open on purpose: the
 * backend decides which kinds exist (GET /source-kinds) and the cockpit must not break on a new one.
 */
export type SourceKind = string

export const KIND_DATADOG: SourceKind = 'DATADOG_LOGS'
export const KIND_JIRA: SourceKind = 'JIRA'
export const KIND_GITHUB_ISSUES: SourceKind = 'GITHUB_ISSUES'
export const KIND_GITHUB_ACTIONS: SourceKind = 'GITHUB_ACTIONS'
export const KIND_FACTORY_RUNS: SourceKind = 'FACTORY_RUNS'
export const KIND_SLACK_CHANNEL: SourceKind = 'SLACK_CHANNEL'

/**
 * Kinds that never act: a CI run, a Factory execution (reported on Slack), a Slack feedback message (only shown here for now).
 * Nothing is ever started, ticketed, retried, answered or cancelled for them.
 */
export function isAlertOnlyKind(kind: SourceKind | undefined): boolean {
  return kind === KIND_GITHUB_ACTIONS || kind === KIND_FACTORY_RUNS || kind === KIND_SLACK_CHANNEL
}

/** The GitHub kinds are read-only on GitHub (no comment, rerun, assignment...); only runs are Slack-only, issues can start a Factory workflow. */
export function isGithubKind(kind: SourceKind | undefined): boolean {
  return kind === KIND_GITHUB_ISSUES || kind === KIND_GITHUB_ACTIONS
}

/** One thing a watch reads: a Datadog log query, a Jira JQL... (formerly LogSource). */
export interface WatchSource {
  id: string
  /** Absent on documents written before the generalisation = DATADOG_LOGS. */
  kind?: SourceKind
  /** Datadog only, still written by the backend. */
  widgetId?: string
  title: string
  query: string
  /** Specific to the kind (Datadog: widgetId; Jira: onlyMine). */
  config?: Record<string, unknown>
  enabled: boolean
  cursor?: string
}

/** Where the sources of a watch came from (the URL pasted in the form). */
export interface WatchOrigin {
  kind?: SourceKind
  ref?: string
  title?: string
  url?: string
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
  /** Jira tickets: readiness analysis (absent on documents written before it existed = defaults on the service). */
  readiness?: ReadinessRules
  /**
   * Opt-in baseline (absent = never set = off). Jira tickets and GitHub issues present at the first sweep are recorded as BASELINE; for a
   * Factory executions watch, the failed executions present at the first successful read (bounded list: only the failures it returned)
   * are recorded as BASELINE for good, never told, diagnosed nor ticketed, while running and waiting executions stay monitored.
   */
  baseline?: boolean
}

export interface ReadinessCriterion {
  id: string
  description?: string
  required?: boolean
}

export interface ReadinessRules {
  enabled?: boolean
  criteria?: ReadinessCriterion[]
}

/**
 * The criteria JEV checks on a Jira ticket when the watch sets none (same ids as durable-service's defaults: the judge and the
 * stored verdicts reference them).
 */
export const DEFAULT_READINESS_CRITERIA: ReadinessCriterion[] = [
  {
    id: 'symptom',
    description: 'the observed behaviour, described concretely (error message, screen, result)',
    required: true,
  },
  {
    id: 'reproduction',
    description: 'the steps to reproduce, or a precise occurrence (date, id, URL, account or tenant)',
    required: true,
  },
  { id: 'location', description: 'the area concerned: screen, feature, endpoint or service', required: true },
  { id: 'expected', description: 'the expected behaviour', required: false },
  { id: 'environment', description: 'the environment: version, browser...', required: false },
]

/** Jira statuses (or transition names) the watch moves a ticket to. */
export interface TicketTransitions {
  onStart?: string
  onPullRequest?: string
}

/**
 * What a watch of Factory executions does when an execution FAILED, beyond the plain Slack alert. Off by default: a watch stored before it
 * existed reads ALERT_ONLY. DIAGNOSE: an architect agent analyses the failure and Slack gets its summary. DIAGNOSE_AND_TICKET: and a Jira
 * ticket is created, once, only when the diagnosis is a technical issue backed by cited evidence. Nothing is ever retried or repaired in Factory.
 */
export type FailureResponse = 'ALERT_ONLY' | 'DIAGNOSE' | 'DIAGNOSE_AND_TICKET'

export interface FailureAnalysis {
  response: FailureResponse
  /** Name of the (read-only) architect agent, in the watch namespace. Required by DIAGNOSE and DIAGNOSE_AND_TICKET unless the service has a default. */
  architectAgent?: string
  /** Jira project of the technical tickets. Required by DIAGNOSE_AND_TICKET, never guessed. */
  jiraProjectKey?: string
}

/** The analysis of one failed execution, as stored on its item (`attributes.failureDiagnosis`). Every text is already scrubbed and bounded. */
export type DiagnosisPhase = 'QUEUED' | 'STARTING' | 'ANALYSING' | 'DIAGNOSED' | 'UNAVAILABLE'
export type DiagnosisClass = 'TECHNICAL' | 'NON_TECHNICAL' | 'UNCERTAIN'
export type TicketPhase = 'NONE' | 'PENDING' | 'UNCERTAIN' | 'CREATED' | 'FAILED'

export interface FailureDiagnosis {
  phase: DiagnosisPhase
  agent?: string
  classification?: DiagnosisClass
  summary?: string
  cause?: string
  /** False = the cause is a hypothesis. */
  causeEstablished: boolean
  remediation?: string
  evidenceRefs: string[]
  evidenceComplete: boolean
  evidenceNotes: string[]
  groundingNotes: string[]
  unavailableReason?: string
  ticket: TicketPhase
  ticketKey?: string
  ticketNote?: string
  /** A Jira create may have landed: a ticket may exist although none is confirmed. */
  ticketMayExist: boolean
  label?: string
  summarySent: boolean
  /** Last failure of a step of the analysis that is retried by the next sweep (never a conclusion). */
  lastError?: string
}

/**
 * What a watch of Factory executions reads. The Factory is always the configured one: nobody gives an address.
 * ALL = every Factory workstream the watch owner may read (decided by the server, namespace by namespace, at every sweep);
 * WORKSTREAM = the one workstream named in `factoryWorkstream`; NAMESPACE = the ONE namespace of a watch stored before scopes existed.
 */
export type FactoryScope = 'NAMESPACE' | 'WORKSTREAM' | 'ALL'

export type SupervisorWakeup = 'ON_FAILURE' | 'ON_ACTIVITY' | 'EVERY_SWEEP'

export interface WatchActions {
  mode: WatchMode
  jiraProjectKey?: string
  slackChannel?: string
  /** Slack id of the user to mention. */
  notifyUser?: string
  workflowType: string
  /** Namespace of the Factory runs (needs a Git repository); absent = the watch namespace. */
  factoryNamespaceId?: string
  maxWorkflowsPerSweep: number
  maxWorkflowsPerDay: number
  stormThreshold: number
  /** Jira sources only. */
  ticketTransitions?: TicketTransitions
  /** Factory executions only; absent = ALERT_ONLY. */
  failureAnalysis?: FailureAnalysis
  /** Factory executions only. Absent = a watch stored before scopes existed: it keeps reading its ONE namespace, never more. */
  factoryScope?: FactoryScope
  /** Factory executions, scope WORKSTREAM only: the optional monitoring filter (a workstream id, name or namespace id). Not the namespace that hosts the watch. */
  factoryWorkstream?: string
  /** When the Supervisor agent wakes up automatically on scheduled sweeps (default ON_FAILURE for existing watches). */
  supervisorWakeup?: SupervisorWakeup
  /** Mode FIX: when true and 2+ unsequenced Ready items arrive together in one sweep, hold them until the Supervisor orders them. */
  holdMultiReadyForSupervisor?: boolean
  /** What the owner wants the Supervisor to do with this watch's results (at most SUPERVISOR_INSTRUCTIONS_MAX characters). */
  supervisorInstructions?: string
  /** Slack feedback channels only; absent = OFF. */
  feedbackRouting?: FeedbackRouting
}

/**
 * What a watch of a Slack feedback channel does with a triaged message. OFF: nothing, the triage is only shown. SIMULATE: the item shows
 * what would be sent, nothing is sent. ON: evolutions and questions go to the architect, its checked answer goes in the message's thread.
 */
export type FeedbackRoutingMode = 'OFF' | 'SIMULATE' | 'ON'

export interface FeedbackRouting {
  mode: FeedbackRoutingMode
  /** Empty = the default architect of the Admin page. */
  architectAgent?: string
  /** Where the architect looks for and creates tickets; empty = its own configuration. */
  jiraProjectKey?: string
  /** AgentOS integration the replies go out through; empty = the one of the Admin page. */
  slackIntegration?: string
  /** Factory workflow a bug report starts; empty = `bug-analysis`. */
  bugWorkflowType?: string
  maxPerDay?: number
  /** Slack member ids whose reactions correct the triage. */
  triagers?: string[]
  /** Under ON, minutes a message waits for the triagers before it is handed over. */
  holdMinutes?: number
  /** The architect or the bug-analysis run may ask the author one question in the thread. */
  askAuthor?: boolean
  /** Hours the author has to answer that question. */
  infoWaitHours?: number
  /** Emoji put on a message taken in charge (under On); empty = none. */
  ackReaction?: string
  /** AgentOS integration of coday-memory where the corrections are kept and looked up; empty = none. */
  memoryIntegration?: string
  /** What to do with each message, in the owner's words. */
  instructions?: string
  /** When the watch went live (set by the service): messages seen before are not answered. */
  liveSince?: string
}

/** Upper bound of FeedbackRouting.instructions (same as the service). */
export const FEEDBACK_INSTRUCTIONS_MAX = 1500

/** Upper bound of WatchActions.supervisorInstructions (same as the service). */
export const SUPERVISOR_INSTRUCTIONS_MAX = 1500

export interface Watch {
  id: string
  name: string
  namespaceId: string
  owner?: string
  /** Where the sources came from. Written by the generic backend. */
  origin?: WatchOrigin
  /** Former shape of a Datadog origin, still written by the backend for Datadog watches. */
  dashboard?: { dashboardId: string; title?: string; url?: string }
  sources: WatchSource[]
  schedule: WatchSchedule
  rules: WatchRules
  actions: WatchActions
  lifecycle?: 'RECURRING' | 'FINITE'
  status: WatchStatus
  scheduledPromptId?: string
  agentConfigId?: string
  createdAt: string
  updatedAt: string
  lastSweepAt?: string
}

export type SweepStatus = 'RUNNING' | 'COMPLETED' | 'STALLED' | 'FAILED'
export type PhaseStatus = 'PENDING' | 'RUNNING' | 'DONE' | 'FAILED'
export type ActionKind =
  | 'CREATE_TICKET'
  | 'START_WORKFLOW'
  | 'COMMENT_TICKET'
  | 'TRANSITION_TICKET'
  | 'REQUEST_RETRY'
  | 'NOTIFY'
  | 'DIAGNOSE_FAILURE'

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
  /** Next run of the AgentOS ScheduledPrompt (ISO instant); only for an ACTIVE watch AgentOS could be read for. */
  nextSweepAt?: string
  /** False when the ScheduledPrompt is disabled in AgentOS although the watch is ACTIVE. */
  scheduleEnabled?: boolean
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
  | 'BLOCKED'
  | 'DONE'
  | 'NEEDS_INFO'
  | 'BASELINE'
export type IncidentCategory = 'CODE' | 'INFRA' | 'THIRD_PARTY' | 'NOISE' | 'UNKNOWN'

/** One piece of evidence of an item: for logs a scrubbed log line, for a ticket its summary / description... */
export interface LogSample {
  timestamp: string
  service?: string
  status?: string
  message: string
  host?: string
  logId?: string
  attributes?: Record<string, unknown>
}

export type EvidenceSample = LogSample

export interface JudgeVerdict {
  command: string
  version: string
  value: string
  score?: number
  reason?: string
  at: string
}

/**
 * What a watch tracks (WorkItem on the backend, still called Incident here). The generic fields (`title`,
 * `sourceKind`, `externalKey`, `attributes`, `evidence`) are all optional: an item written before the
 * generalisation only has the log-shaped ones (`service`, `errorType`, `pattern`, `samples`, `datadogUrl`).
 */
export interface Incident {
  id: string
  watchId: string
  fingerprint: string
  sourceKind?: SourceKind
  title?: string
  /** Key of the thing in its own system: source Jira ticket, TestRail case, supervised workflow. */
  externalKey?: string
  service?: string
  errorType?: string
  pattern?: string
  attributes?: Record<string, unknown>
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
  samples?: LogSample[]
  evidence?: EvidenceSample[]
  verdicts: JudgeVerdict[]
  history: { status: IncidentStatus; at: string; note?: string }[]
  jiraKey?: string
  workflowId?: string
  pullRequestUrl?: string
  pullRequestNumber?: number
  /** Shape not fixed by the backend yet: read defensively. */
  links?: unknown
  reopenCount: number
  datadogUrl?: string
  createdAt: string
  updatedAt: string
}

/** How the judge's triage of a Slack feedback watch compares with its triagers (GET /watches/{id}/feedback-quality). */
export interface FeedbackQuality {
  triaged: number
  /** Messages a triager reacted on: only these say something about the judge. */
  checked: number
  agreed: number
  /** agreed / checked, null while nothing is checked. */
  agreement: number | null
  /** Corrections that came after the hand-over. */
  late: number
  byClass: FeedbackQualityRow[]
  byConfidence: FeedbackQualityRow[]
  mistakes: { judgeSaid: string; triagerSaid: string; count: number }[]
  examples: { itemId: string; title?: string; judgeSaid: string; triagerSaid: string; at?: string; late: boolean }[]
}

export interface FeedbackQualityRow {
  key: string
  checked: number
  agreed: number
}

export interface CategoryBreakdown {
  byCategory: Record<string, number>
  byStatus: Record<string, number>
  byService: Record<string, number>
  critical: number
  total: number
}

/** Answer of the former Datadog-only inspect endpoint. */
export interface DashboardInspection {
  dashboardId: string
  title: string
  url?: string
  sources: WatchSource[]
  ignoredWidgets: string[]
}

/** Answer of POST /api/durable/inspect: what a pasted URL offers. */
export interface InspectResult {
  origin: WatchOrigin
  sources: WatchSource[]
  ignored: string[]
}

/** Answer of POST /api/durable/detect: the kind an address belongs to (null when unrecognized). */
export interface DetectResult {
  kind: SourceKind | null
  label: string | null
}

/** One per-source option a kind offers (a field of the watch form, stored in `WatchSource.config`). */
export interface SourceOptionInfo {
  key: string
  label: string
  type: 'boolean' | 'string' | string
  default?: unknown
}

/** One source type offered by GET /api/durable/source-kinds. */
export interface SourceKindInfo {
  kind: SourceKind
  profile?: string
  label?: string
  description?: string
  /** What can be pasted for this kind: addresses and queries (placeholder of the form). */
  examples?: string[]
  /** What Inspect reads for this kind, shown under the detected type. */
  inspectHint?: string
  options?: Record<string, unknown>
  /** The options as the service describes them (a list), for the kinds whose options are plain fields. */
  optionFields?: SourceOptionInfo[]
  /** The modes the kind supports; absent = every mode. GitHub Actions is ALERT only, GitHub issues ALERT or FIX. */
  modes?: WatchMode[]
  /** Why the other modes are refused. */
  modesNote?: string
}

export interface WatchInput {
  name: string
  namespaceId: string
  kind: SourceKind
  /** The pasted dashboard id / URL / filter URL / JQL. */
  dashboard: string
  /** Every inspected source, `enabled` telling which ones are watched (queries may have been edited). */
  sources: WatchSource[]
  /** Ids of the watched sources (backends that predate `sources` only read this). */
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
  /** Absent on a service that predates the GitHub sources. */
  githubIntegration?: string
  /** Absent on a service that predates the Admin settings. */
  slackIntegration?: string
  judgeIntegration?: string
  factoryIntegration?: string
  factoryAuthoringIntegration?: string
  connections: Connection[]
}

export type JudgeOperation = 'askChat' | 'ask'

/**
 * The runtime configuration of durable-service (GET / PUT /api/durable/admin/settings). It only NAMES the AgentOS integrations and
 * sets the quotas: every credential stays in the AgentOS Auth Settings.
 */
export interface DurableSettings {
  schedulerAgentConfigId: string
  supervisorNamespaceId: string
  supervisorAgent: string
  defaultArchitectAgent: string
  jiraIntegration: string
  jiraSiteUrl: string
  jiraIssueType: string
  jiraMaxResults: number
  datadogIntegration: string
  datadogDefaultSite: string
  githubIntegration: string
  githubWebHosts: string
  slackIntegration: string
  slackTool: string
  judgeIntegration: string
  judgeOperation: JudgeOperation
  judgeModel: string
  judgeMaxCallsPerSweep: number
  factoryIntegration: string
  factoryAuthoringIntegration: string
  agentWorkflowTypes: string
  diagnosisMaxStartsPerSweep: number
  diagnosisMaxInFlight: number
  diagnosisMaxPerDay: number
  updatedAt?: string | null
}

/** What the service was started with: read-only in the cockpit. */
export interface AdminEnvironmentView {
  agentOsUrl: string
  factoryUrl: string
  localSteeringEnabled: boolean
  localOwner?: string | null
  persistenceMode: string
}

export interface AdminSettingsView {
  settings: DurableSettings
  environment: AdminEnvironmentView
  /** What the service uses with nothing saved; absent from an older service. */
  defaults?: DurableSettings | null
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

/** An AgentOS namespace the user can read (GET /api/durable/agentos/namespaces), to pick instead of typing its UUID. */
export interface NamespaceOption {
  id: string
  name: string
  default?: boolean
}

/** An agent stored in an AgentOS namespace (GET /api/durable/agentos/agents), to pick instead of typing its UUID. */
export interface AgentOption {
  id: string
  name: string
  namespaceId?: string | null
  description?: string | null
}

/** A Factory workstream the caller may read (GET /api/durable/factory/workstreams), to pick the optional filter of a Factory executions watch. */
export interface FactoryWorkstreamOption {
  workstreamId: string
  name?: string | null
  status: string
  namespaceId?: string | null
}

/** One workflow definition registered in Factory (GET /api/durable/factory/workflow-types): a type at one version. */
export interface WorkflowTypeOption {
  workflowType: string
  version: string
  definitionHash?: string | null
  title?: string | null
}

export interface ApiError {
  error: string
  message?: string
}

/** One answer of a `THE AGENT ASKS` card: SEQUENCE (hold behind the blocker), PARALLEL (run now), MUTE (stop following the item). */
export type SequencingChoice = 'SEQUENCE' | 'PARALLEL' | 'MUTE'

export interface SequencingOption {
  id: SequencingChoice | string
  label: string
}

/** What a ticket's implementation plan touches, as the supervisor digested it (bounded). */
export interface Footprint {
  modules: string[]
  files: string[]
  summary: string
}

/** The sequencing of one item (`attributes.sequencing`): what it waits for to be merged, and why. */
export interface ItemSequencing {
  footprint: Footprint
  waitForIds: string[]
  waitForKeys: string[]
  reason?: string
  question?: { id: string; prompt: string; options: SequencingOption[]; answeredChoice?: string; answeredAt?: string }
  decidedAt?: string
  manual: boolean
}

/** One compact tool call of the supervisor: `sequence_after`, `start_workflow`, `ask_user`, `complete_sweep`. */
export interface SupervisorToolCall {
  tool: string
  status: string
  summary: string
  durationMs?: number
  tokens?: number
}

export interface SupervisorEntry {
  id: string
  at: string
  watchId: string
  watchName: string
  kind: 'sweep' | 'sequencing' | string
  toolCalls: SupervisorToolCall[]
  /** Markdown. */
  narrative?: string
}

/** An open `THE AGENT ASKS` card. */
export interface SupervisorQuestion {
  incidentId: string
  watchId: string
  ticketKey: string
  title: string
  prompt: string
  options: SequencingOption[]
  questionId: string
}

/** Mirrors AgentOS `ConfigFieldChangeDto`, `ConfigOperationViewDto` and `ConfigChangeViewDto`. */
export interface ConfigFieldChange {
  path: string
  before?: unknown
  after?: unknown
  remove?: boolean
}

export interface ConfigSecretInput {
  key: string
  label: string
}

export interface ConfigOperationView {
  ref: string
  order: number
  action: string
  kind: string
  name: string
  affects?: string
  namespaceName?: string | null
  status: string
  copyFrom?: string | null
  deployTo?: string | null
  value?: Record<string, unknown> | null
  changes?: ConfigFieldChange[]
  secretInputs?: ConfigSecretInput[]
}

export interface ConfigChangeView {
  questionId: string
  caseId: string
  agentName: string
  summary: string
  planHash: string
  state: 'OPEN' | 'IN_PROGRESS' | 'ANSWERED' | 'EXPIRED' | 'SUPERSEDED' | string
  canApply: boolean
  canReject?: boolean
  operations: ConfigOperationView[]
  warnings?: string[]
}

export interface ConfigChangeReport {
  decision: 'APPLIED' | 'PARTIAL' | 'FAILED' | 'REJECTED' | string
  results?: { ref: string; status: string; message?: string | null }[]
  answerPosted?: boolean
}

/** An unanswered `queryUser` question (`QUESTION`), AgentOS configuration plan (`CONFIG_CHANGE`), or tool confirmation (`CONFIRMATION`). */
export interface SupervisorCasePrompt {
  kind: 'QUESTION' | 'CONFIG_CHANGE' | 'CONFIRMATION' | string
  eventId: string
  prompt: string
  questionType?: 'FREE_TEXT' | 'SINGLE_CHOICE' | 'OPEN_CHOICE' | string
  options: string[]
  allowCustomAnswer: boolean
  toolName?: string
  inputPreview?: string
  configChange?: ConfigChangeView | null
}

export interface SupervisorMessage {
  id: string
  role: 'user' | 'supervisor' | 'agent' | 'question' | 'tool' | string
  content: string
  at: string
  toolCall?: SupervisorToolCall
}

export interface SupervisorFeed {
  caseId?: string
  agentName?: string
  modelName?: string
  availableModels?: string[]
  busy?: boolean
  entries: SupervisorEntry[]
  questions: SupervisorQuestion[]
  casePrompts?: SupervisorCasePrompt[]
  messages: SupervisorMessage[]
}

export interface SupervisorMessageResult {
  reply: string
  applied: boolean
  posted: boolean
}

export interface SequencingAck {
  incidentId: string
  ticketKey: string
  held: boolean
  waitFor: string[]
  message: string
}

/** One line of the "Ready to run?" list of a watch (GET /watches/{id}/setup). */
export type CheckState = 'OK' | 'MISSING' | 'UNKNOWN'

export interface SetupCheck {
  id: string
  state: CheckState
  label: string
  fix?: string | null
  copy?: string | null
}

export interface SetupView {
  watchId: string
  checks: SetupCheck[]
  checkedAt: string
  problems: number
  ready: boolean
}
