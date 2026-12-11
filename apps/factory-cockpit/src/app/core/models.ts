export interface UsageFigures { cost: number; unknownCostCount: number; totalTokens: number; inputTokens: number; outputTokens: number }
export interface WorkflowUsage extends UsageFigures { removed: boolean; status: string }
export interface UsageSummary { namespaceId: string; observedAt: string; total: UsageFigures; byWorkflow: Record<string, WorkflowUsage>; unavailableWorkflowIds: string[]; workflowStates: Record<string, { status: string; lifecycle: 'active' | 'removed' }> }
export type FrozenUsage = ({ kind: 'entry'; usage: WorkflowUsage } | { kind: 'unavailable' }) & { lifecycle: 'active' | 'removed' }

export type SandboxStatus = 'working' | 'idle' | 'failed' | 'blocked' | 'waiting_human' | 'destroyed'
export type RunStatus = 'running' | 'succeeded' | 'failed' | 'queued'
export type Tone = 'violet' | 'cyan' | 'amber' | 'green' | 'blue' | 'red' | 'neutral'

/** One segment of the phase bar (request · plan · code · build…) */
export interface PhaseSegment {
  key: string
  /** Readable step name (the backend `name` when it differs from the id, or a synthetic label). */
  label?: string
  ratio: number // share of the total duration (0–1)
  tone: Tone
  status:
    | 'done'
    | 'failed'
    | 'blocked'
    | 'cancelled'
    | 'indeterminate'
    | 'running'
    | 'waiting_human'
    | 'waiting_external'
    | 'pending'
    | 'skipped'
}

export type RunCardState = 'pending' | 'running' | 'waiting_human' | 'blocked' | 'succeeded' | 'failed'

export interface RunSummary {
  id: string
  workflow: string
  status: RunStatus
  /** Detailed card state derived from the same enriched data as SessionDetail. */
  cardState?: RunCardState
  currentPhase?: string
  /**
   * True when at least one step is in `waiting_human` state.
   * Kept separate from `status` (which stays `'running'`) so the global
   * sandbox badge is not affected — only the run detail chip changes.
   */
  waitingHuman?: boolean
  correctionExhausted?: { cycleNumber: number; maxCycles: number; triggeringStepId: string }
  goal: string
  /** Run-wide real cost; null when analytics are unavailable. */
  costUsd: number | null
  /**
   * Number of cost-incurring units whose price is unknown. Null means the
   * analytics service could not determine completeness, so cost is not exact.
   */
  unknownCostCount?: number | null
  durationSec: number
  tokens: number | null
  phases: PhaseSegment[]
  /**
   * AgentOS case to open from the dashboard Conversation button: the controller case when Factory exposes one,
   * else the run root case (case of the entry agent step attempt). Absent until the first agent step is dispatched.
   */
  mainCaseId?: string
  /**
   * Backend reason shown on the run card when a workspace pre-check refused the run (WZ-36423). Mapped from the
   * `WORKSPACE_PRECHECK_FAILED` blocker of the detail; absent when the run was not refused.
   */
  failureReason?: string
}

/**
 * One Factory run, DERIVED from a real workflow snapshot.
 *
 * The container fleet itself has no backend API; the available truth is the
 * list of workflows, so every real field below is mapped from a
 * `/api/factory/workflows` item.
 *
 * `id` (the workflow id) is the unique run identity: it is the ONLY key the UI
 * may use to target an action. `namespaceId` is the workstream attribution and
 * is carried strictly in projections/mappings.
 */
export interface FactoryRun {
  /** Unique run identity (workflow id). */
  id: string
  unknownCostCount?: number | null
  /** Workflow type (e.g. `adw_simple_sdlc`), when known. */
  workflowType?: string
  governed: boolean
  parentRunId?: string
  /** Lifecycle status of the run. */
  status: SandboxStatus
  /**
   * Workstream attribution of the underlying workflow, when known. Runs without
   * one are regrouped into an explicit `unassigned` workstream.
   */
  namespaceId?: string
  /** Human-readable title of the run. */
  title: string
  /** Project the run belongs to (namespace id when known). */
  project: string
  /** Jira/issue ticket carried through the workflow relations, when known. */
  ticket?: string
  branch?: string
  /**
   * ISO-8601 creation timestamp of the workflow: when the `WorkflowProjection`
   * node was first written to Neo4j, preserved across all subsequent updates.
   * Absent when the backend did not return the field (e.g. non-governed
   * declarative projections). An unparseable value is dropped at mapping time.
   */
  createdAt?: string
  /** Real run cost (USD), null when analytics are unavailable. */
  costUsd: number | null
  /** Total run duration in seconds. */
  durationSec: number
  /** Total tokens consumed by the run. */
  tokens: number | null
  /** Phase-bar segments of the run. */
  phases: PhaseSegment[]
  /**
   * AgentOS case id of the workflow controller execution (snapshot
   * `controllerExecution.caseId`). This is the STARTING case created by the
   * Factory controller to orchestrate the entire workflow run — not a
   * question/attempt case. Absent when the backend exposes no controller case
   * (normal state when no agent step has executed yet).
   */
  controllerCaseId?: string
  /**
   * AgentOS case to open from the dashboard Conversation button: controller case when Factory exposes one, else the
   * run root case (entry agent step attempt case). Absent until the first agent step is dispatched.
   */
  mainCaseId?: string
  finalCostUsd?: number // destroyed runs (only set when a real teardown exists)
  /** Full run summary (status, current phase, goal…). */
  run?: RunSummary
}

/**
 * Visible workstream: every run grouped by its `namespaceId`.
 *
 * Grouping is done STRICTLY on `namespaceId` (never on the human title), so two
 * namespaces sharing the same display name remain distinct groups (homonyms).
 */
export interface WorkstreamView {
  namespaceId: string
  title: string
  runs: FactoryRun[]
}

/** Fallback workstream id for runs whose `namespaceId` is unknown. */
export const UNASSIGNED_NAMESPACE_ID = 'unassigned'

/** @deprecated Use {@link FactoryRun}. Kept as an alias for compatibility. */
export type Sandbox = FactoryRun

export interface RecentTask {
  title: string
  log: string
  costUsd: number
}

export interface CostSummary {
  inProgress: number
  costUsd: number | null
  unknownCostCount: number | null
  /** Sum of the known run token totals; null when no active run has known tokens. */
  totalTokens: number | null
  /**
   * Number of active runs whose token total is unavailable. When > 0 the aggregated `totalTokens` is a lower
   * bound; null means no run has known tokens, so the total cannot be stated.
   */
  unknownTokenCount: number | null
}

/* ───── Session ───── */

export interface SessionStep {
  key: string
  tone: Tone
  status: 'done' | 'running' | 'failed' | 'blocked' | 'waiting_human' | 'waiting_external' | 'pending' | 'skipped'
  durationSec?: number
}

export type TimelineStepStatus =
  | 'pending'
  | 'ready'
  | 'running'
  | 'waiting_human'
  | 'waiting_external'
  | 'completed'
  | 'failed'
  | 'indeterminate'
  | 'cancelled'
  | 'skipped'

export interface TimelineBlock {
  label: string
  subCase?: boolean
  /** Identifies an observability block independently from workflow steps. */
  kind?: 'launch_request' | 'human_wait'
  waitId?: string
  waitState?: HumanWaitState
  waitUnconfirmed?: boolean
  waitEndRecorded?: boolean
  question?: string
  stackIndex?: number
  stackSize?: number
  /**
   * Stable step id (source step, not the attempt-suffixed composite id).
   * Used as the selection key so clicking any attempt of the same step
   * selects the same panel and the selection survives SSE refreshes.
   */
  stepId?: string
  description?: string
  startSec: number
  endSec: number
  status: TimelineStepStatus
  ticksSec?: number[] // instants of events (small ticks)
  errorTicksSec?: number[]
  /** Agent name of the attempt that produced this block, when known. */
  agentName?: string
  /** Attempt id of the attempt that produced this block, when known. */
  attemptId?: string
  /** Attempt number of the attempt that produced this block, when known. */
  attemptNumber?: number
  /** AgentOS case id of the attempt, when known. */
  caseId?: string
  /** Failure code of the attempt, when it failed. */
  failureCode?: string
  /** Backend execution identity, including code/human executions without an agent attempt. */
  executionId?: string
  executionNumber?: number
  cycleNumber?: number
  triggeringExecutionId?: string
  /** Authoritative active execution duration; independent from wall-clock geometry. */
  activeDurationSec?: number
  /** Authoritative human-wait duration; independent from wall-clock geometry. */
  waitingDurationSec?: number
}

export interface TimelineLane {
  id: string
  label: string
  subtitle: string // role or model
  kind: 'human' | 'workspace' | 'agent'
  tone: Tone
  contextPct?: number
  request?: TimelineBlock // block placed in the "request" column
  blocks: TimelineBlock[]
}

export type RunEventType = 'phase_start' | 'log' | 'agent_start' | 'thinking' | 'tool_call' | 'agent_message'

export interface RunEvent {
  time: string // HH:mm:ss
  type: RunEventType
  tool?: string // read, write, bash, ls…
  text: string
  /** Message body without the actor label, when the source exposes one. */
  messageText?: string
  /** Human-readable actor label for message detail views. */
  actorLabel?: string
  durationSec?: number
  /** Bounded structured diagnostics for Factory-owned code execution. */
  codeDiagnostic?: {
    verification?: string
    state: 'running' | 'passed' | 'failed' | 'timed_out' | 'refused'
    command?: string
    code?: string
    message?: string
    exitCode?: number
    stdout?: { excerpt: string; truncated: boolean; sha256?: string }
    stderr?: { excerpt: string; truncated: boolean; sha256?: string }
    failedTasks?: string[]
    technical?: Record<string, string | number | boolean>
  }
}

/**
 * A single real agent execution attempt, mapped from the backend
 * `DurableAgentAttemptDto` exposed by
 * `GET /api/factory/workflows/:id/attempts`.
 */
export interface AgentAttempt {
  /** Frozen mandate dispatched for this exact attempt, absent when not recorded. */
  effectiveMandate?: string
  /** Model resolved by Factory for this exact attempt, when the backend records it. */
  resolvedModel?: { provider: string; model: string }
  attemptId: string
  stepId: string
  attemptNumber: number
  agentName: string
  status: string
  caseId: string
  failureCode?: string
  resultEvidenceId?: string
  revision?: number
  createdAt?: string
  startedAt?: string
  completedAt?: string
  /** Authoritative cumulative active execution time for closed running intervals. */
  activeDurationMs?: number
  /** Start of the currently open running interval, absent/null while not running. */
  activeSince?: string
  /** Authoritative cumulative human-wait time for closed waiting intervals. */
  waitingDurationMs?: number
  /** Start of the currently open waiting interval, absent/null while not waiting. */
  waitingSince?: string
  correctionCycleId?: string
  correctionCycleNumber?: number
  triggeringExecutionId?: string
}

/** Historical execution supplied by the projection for every responsibility kind. */
export interface StepExecution {
  executionId: string
  stepId: string
  executionNumber: number
  cycleNumber?: number
  status: string
  startedAt?: string
  completedAt?: string
  attemptId?: string
  resultEvidenceId?: string
  triggeringExecutionId?: string
}

export interface CorrectionCycle {
  cycleId: string
  cycleNumber: number
  maxCycles: number
  status: string
  triggeringStepId: string
  triggeringAttemptId?: string
  triggeringExecutionId?: string
  returnTargetStepId: string
}

/**
 * Stable selection key for a clicked timeline block.
 *
 * Carries the three identifiers needed to correlate the detail panel, the
 * case link, AND the event log with the exact attempt that was clicked:
 * - `stepId`  — stable across SSE refreshes (survives attempt retries)
 * - `attemptId` — identifies the specific retry; absent for non-agent blocks
 * - `caseId`  — AgentOS case of that attempt; absent when unknown
 *
 * Using only `stepId` as the selection key (the previous behaviour) caused
 * the Events panel to always show the LAST attempt's events even when the
 * user clicked an older retry bar.
 */
export interface BlockSelection {
  /** Distinguishes observability selections from workflow step selections. */
  kind?: 'launch_request' | 'human_wait'
  waitId?: string
  /** Stable selection id — used as the panel key and SSE-refresh anchor. */
  stepId: string
  /** Specific attempt id of the clicked block, when known. */
  attemptId?: string
  /** AgentOS case id of the clicked attempt, when known. */
  caseId?: string
  /** Exact non-agent or agent execution identity when projected by Factory. */
  executionId?: string
}

/**
 * One concrete entry rendered inside a {@link PhaseSection} (a gate, a real
 * output/evidence item, an agent configuration line…). Only real fields are
 * carried; a missing field is left absent rather than fabricated.
 */
export interface PhaseSectionItem {
  title: string
  subtitle?: string
  status?: string
  details?: string
  actions?: Array<{ id: string; label: string }>
}

/**
 * One accordion section of the phase detail panel.
 *
 * `count` is only meaningful when the underlying collection is actually known.
 * `notAvailable` marks a section whose backend data does not exist yet: the UI
 * must show an explicit "unavailable" message and never a misleading `count: 0`.
 */
export interface PhaseSection {
  label: string
  count?: number
  body?: string
  items?: PhaseSectionItem[]
  notAvailable?: boolean
}

export interface PhaseDetail {
  name: string
  stepId?: string
  status: RunStatus
  stepStatus: TimelineStepStatus
  durationSec: number
  owner: string
  kind: string
  attempt: string
  /** Highest `attemptNumber` observed for the active step (real attempts only). */
  currentAttemptNumber?: number
  /** Number of real attempts recorded for the active step. */
  totalAttempts?: number
  /** Real attempts recorded for the active step. */
  attempts?: AgentAttempt[]
  /** Agent name of the current attempt, when known. */
  agentName?: string
  /** Status of the current attempt (e.g. running, completed, failed). */
  attemptStatus?: string
  /** Case id of the current attempt, when known. */
  caseId?: string
  /** Failure code of the current attempt, when it failed. */
  failureCode?: string
  /** The attempts read failed; retained attempts may therefore be stale. */
  attemptsLoadError?: string
  sections: PhaseSection[]
}

export type HumanWaitState = 'waiting' | 'answered' | 'interrupted'

export interface HumanWait {
  questionEventId: string
  caseId: string
  attemptId: string
  attemptNumber: number
  stepId: string
  executionId?: string
  agentName: string
  questionType: string
  question: string
  startedAt: string
  endedAt?: string
  state: HumanWaitState
  answerEventId?: string
}

export interface HumanWaitsResult {
  waits: HumanWait[]
  unreadableCaseIds: string[]
  fetchedAt: string
}

export type AgentQuestionType = 'FREE_TEXT' | 'SINGLE_CHOICE' | 'OPEN_CHOICE' | string

export interface AgentQuestion {
  questionEventId: string
  caseId: string
  attemptId: string
  stepId: string
  question: string
  questionType: AgentQuestionType
  options?: string[]
  answered: boolean
  case?: {
    id: string
    namespaceId: string
    workflowId: string
    stepId: string
  }
}

/**
 * Result of a successful supervisor case creation, returned by
 * {@link FactoryStore.openSupervisorCase}.
 */
export interface SupervisorCaseResult {
  /** The newly created AgentOS case id. */
  caseId: string
  /** The namespace id the case was created in. */
  namespaceId: string
  /**
   * The relative AgentOS UI URL (`/agentos/home?ns=...&case=...`).
   * The caller uses this to navigate an already-open window, avoiding
   * popup-blocker rejection (the window must be opened synchronously before
   * the async case-creation call).
   */
  agentOsUrl: string
}

export interface HumanInteraction {
  interactionId: string
  workflowId?: string
  stepId: string
  interactionType: string
  status: string
  revision?: number
  prompt?: string
  questionType?: AgentQuestionType
  options?: string[]
  actions?: HumanInteractionAction[]
  recipient?: string
  recipientRole?: string
  namespaceId?: string
  /** Backend-pinned execution generation for outcome-managed checkpoints. */
  executionId?: string
  createdAt?: string
  /** What the reviewer is asked to judge, copied from the steps before the gate when it opened. */
  submission?: CheckpointSubmission
}

/** Whether a checkpoint button asks for a reviewer comment. */
export type CheckpointCommentRule = 'none' | 'optional' | 'required'

/** One button of a human gate. `comment` is absent on a gate opened before comment rules existed (optional). */
export interface HumanInteractionAction {
  id: string
  label: string
  comment?: CheckpointCommentRule
}

/** The summary and links of the work submitted to a human gate. */
export interface CheckpointSubmission {
  items: CheckpointSubmissionItem[]
  /** The mission of the gate step, shown as reviewer instructions. */
  instructions?: string
}

/** The accepted summary and markdown artifacts of one step before the gate. */
export interface CheckpointSubmissionItem {
  stepId: string
  /** The attempt that produced this work, and its AgentOS case (to open the agent conversation). */
  attemptId?: string
  caseId?: string
  summary?: string
  artifacts: Array<{ kind?: string; content: string }>
}

/* ───── Governed actions & blockers (backend authority) ───── */

/** Stable `type` values of an {@link AllowedAction} (backend `WorkflowActionTypes`). */
export type AllowedActionType =
  | 'reply'
  | 'retry'
  | 'retry_in_sub_case'
  | 'resume_research'
  | 'cancel_attempt'
  | 'continue_cost'
  | 'stop_cost'
  | 'continue_agent'
  | 'continue_correction'
  | 'stop_correction'
  | 'recheck_ci'

export type CorrectionDecision = 'continue_correction' | 'stop_correction' | 'recheck_ci'

/**
 * One action the backend explicitly authorizes from the workflow's current
 * state. The cockpit may ONLY display/trigger actions present in
 * `allowedActions`; it never derives one itself and never fabricates the target
 * identity or the expected revision it must be fenced on.
 */
export interface AllowedAction {
  type: AllowedActionType
  stepKind?: 'agent' | 'code'
  label?: string
  interactionId?: string
  stepId?: string
  attemptId?: string
  caseId?: string
  questionEventId?: string
  /**
   * Id of the agent pause event a `continue_agent` action resumes (the command is fenced on it). It is never
   * carried by `questionEventId`, which only identifies an AgentOS queryUser question.
   */
  pauseEventId?: string
  /** Revision the executing command must carry (interaction/attempt/workflow). */
  expectedRevision?: number
}

/** Stable `code` values of a {@link WorkflowBlocker} (backend `WorkflowBlockerCodes`). */
export type BlockerCode =
  | 'WAITING_HUMAN_INTERACTION'
  | 'NEEDS_RESEARCH'
  | 'STEP_BLOCKED'
  | 'ATTEMPT_FAILED'
  | 'REAL_COST_PAUSED'
  | 'VERIFICATION_FAILED'
  | 'UNKNOWN_RUNTIME'
  | 'AGENT_KILL_UNCONFIRMED'
  | 'WORKSPACE_PRECHECK_FAILED'
  | 'PROCESSING_HUMAN_DECISION'

/**
 * Outcome of the last Stop of a run, when it was refused, not confirmed or failed. A Stop that AgentOS refuses
 * (`not_authorized`) or cannot be asked (`error`) changes nothing; `unconfirmed` means the run was sealed but the
 * agents are not proven stopped yet, so the Stop can be retried.
 */
export interface StopFeedback {
  workflowId: string
  kind: 'not_authorized' | 'unconfirmed' | 'error'
  message: string
}

/** A human checkpoint decision that is recorded and being applied by the run. */
export interface BlockerDecision {
  /** `approve` or `reject`. */
  actionId: string
  actorId?: string
  decidedAt?: string
  /** The step the work is sent back to (a Reject of a step declaring `fail.return`). */
  targetStepId?: string
}

/** One active blocker preventing a workflow from progressing unattended. */
export interface WorkflowBlocker {
  code: BlockerCode
  /** Human-readable label (backend `message`, falling back to the code). */
  label: string
  stepId?: string
  message?: string
  details?: string
  /** Only on `PROCESSING_HUMAN_DECISION`. */
  decision?: BlockerDecision
}

/** Normalized payload of `GET /api/factory/workflows/:id/actions`. */
export interface GetActionsResponse {
  allowedActions: AllowedAction[]
  blockers: WorkflowBlocker[]
}

/* ───── Parent Run (Lot 5) ───── */

export interface ParentRunFinding {
  id: string
  code: string
  severity: 'CRITICAL' | 'MAJOR' | 'MINOR' | 'INFO' | string
  status: 'OPEN' | 'RESOLVED' | 'SUPERSEDED' | 'WONT_FIX' | string
  message: string
  sourceFragmentId?: string
  stepId?: string
  filePath?: string
  openedAtRevision?: number
  resolutionReason?: string
}

export interface ParentRunFragment {
  fragmentId: string
  ordinal: number
  flowType: string
  status: string
  inputs?: Record<string, unknown>
  decisionReason?: string
  loopKey?: string
  createdAt?: string
  completedAt?: string
}

export interface ParentRunEscalation {
  escalationId: string
  question: string
  options: string[]
  reason: string
  status: string
  selectedOption?: string
  responseText?: string
  actorId?: string
}

export interface ParentRunDetail {
  runId: string
  namespaceId: string
  runType: string
  selectorVersion?: string
  title: string
  ticket?: string
  status: string
  revision: number
  rootCaseId?: string
  domainRevision: number
  amendmentSeq?: number
  domainState: Record<string, unknown>
  findings: ParentRunFinding[]
  fragments: ParentRunFragment[]
  loopCounts: Record<string, number>
  activeEscalation?: ParentRunEscalation | null
}

export interface CaseCost {
  cost: number | null
  unknownCostCount: number | null
  totalTokens: number | null
}

export interface SessionDetail {
  /** Undefined before the detail read; null when unavailable. */
  caseCostsByCaseId?: Record<string, CaseCost> | null
  /** Authoritative routing diagram including inactive never-executed steps. */
  routingSteps?: import('./factory-api.service').FullWorkflowStep[]
  id: string
  sandbox: string
  goal: string
  /**
   * AgentOS case id of the workflow controller execution (snapshot
   * `controllerExecution.caseId`). Same source as {@link Sandbox.controllerCaseId}.
   * Absent when the backend exposes no controller case.
   */
  controllerCaseId?: string
  /**
   * AgentOS case to open for this run: controller case when Factory exposes one, else the run root case (entry agent
   * step attempt case). Absent until the first agent step is dispatched.
   */
  mainCaseId?: string
  status: RunStatus
  /** Authoritative execution state, kept separate from the coarse run status. */
  executionState: TimelineStepStatus
  /** True only while execution is actively progressing (never while waiting for a human). */
  activelyRunning: boolean
  startedAt: string // ISO
  /** Canonical absolute origin used for every relative timeline coordinate. */
  timelineOriginAt?: string
  workflow: string
  /** Run-wide real cost; null when analytics are unavailable. */
  costUsd: number | null
  /** Null means analytics cannot establish whether this cost is complete. */
  unknownCostCount?: number | null
  durationSec: number
  /** Run-wide cumulative token total, undefined when not provided by realCost. */
  tokens: number | null
  /** Run-wide input tokens, undefined when not provided by realCost. */
  tokensRead: number | null
  /** Run-wide output tokens, undefined when not provided by realCost. */
  tokensWritten: number | null
  cacheReadTokens?: number | null
  cacheWriteTokens?: number | null
  steps: SessionStep[]
  lanes: TimelineLane[]
  nowSec: number
  events: RunEvent[]
  phase: PhaseDetail
  /** Detail of the real run-creation request, independent from AgentOS attempts. */
  launchRequest?: PhaseDetail
  /**
   * Human interactions (gates/approvals/checkpoints) attached to the workflow,
   * surfaced read-only. Absent when the backend exposes none (or when the
   * enrichment call failed and degraded gracefully).
   */
  interactions?: HumanInteraction[]
  /**
   * Real agent execution attempts attached to the workflow, surfaced read-only.
   * Absent when the backend exposes none (or when the enrichment failed).
   */
  attempts?: AgentAttempt[]
  /** Attempts could not be refreshed. Existing attempts, if any, may be stale. */
  attemptsLoadError?: string
  /** Historical executions supplied by the projection, including code/human work. */
  stepExecutions?: StepExecution[]
  /** Current bounded correction cycle, when Factory exposes one. */
  correction?: CorrectionCycle
  /**
   * Attempt id the cockpit may cancel right now, resolved from real state
   * (a `cancel_attempt` allowed action, else a running attempt). Absent when no
   * active attempt is resolvable: the stop action is then unavailable and the
   * cockpit must never fabricate an id.
   */
  activeAttemptId?: string
  /**
   * Revision the cancel command must be fenced on for {@link activeAttemptId},
   * taken verbatim from the backend. Undefined when the backend exposes none.
   */
  activeAttemptRevision?: number
  /**
   * Actions the backend explicitly authorizes from the current state (see
   * `GET /api/factory/workflows/:id/actions`). The cockpit renders an action
   * button ONLY when it is present here. Absent/empty means nothing is allowed.
   */
  allowedActions?: AllowedAction[]
  /**
   * Active blockers that prevent the workflow from progressing unattended.
   * Empty when none are active or when the fetch degraded gracefully.
   */
  blockers?: WorkflowBlocker[]
  /** Active durable AgentOS queryUser questions projected for this workflow. */
  agentQuestions?: AgentQuestion[]
  humanWaits?: HumanWait[]
  humanWaitsUnreadableCaseIds?: string[]
  phaseByWaitId?: Map<string, PhaseDetail>
  /** Read failure of the question projection; case metadata enables a safe fallback link. */
  agentQuestionsError?: {
    code: string
    message: string
    caseId?: string
    namespaceId?: string
    workflowId?: string
    stepId?: string
  }
  /**
   * Per-step phase details indexed by stepId, built from the full steps list.
   * Populated after enrichment so the UI can show the correct detail for the
   * selected step instead of always showing the "active" phase.
   */
  phaseByStepId?: Map<string, PhaseDetail>

  /** Attempt-specific phase details, keyed by durable attempt id. */
  phaseByAttemptId?: Map<string, PhaseDetail>
  /** Execution-specific details for projected code/human/agent history. */
  phaseByExecutionId?: Map<string, PhaseDetail>

  /**
   * Events filtered by stepId, pre-computed from evidence + interactions.
   *
   * Keyed by stepId (same key used for panel selection). Each entry contains
   * only the events that belong to that step (across all its attempts).
   * Used by the Events panel when a step is selected but no specific attempt
   * is targeted.
   *
   * Absent when no enrichment data is available (evidence not yet loaded).
   */
  eventsByStepId?: Map<string, RunEvent[]>

  /**
   * Events filtered by attemptId, pre-computed from evidence.
   *
   * Keyed by attemptId. Each entry contains only the events that can be
   * correlated to that specific attempt (via `resultEvidenceId` or
   * `attemptId` field on the evidence item).
   *
   * When an attempt has no correlated evidence the map entry is an empty
   * array — this is distinct from the key being absent (which means the
   * attempt was unknown at map-build time).
   */
  eventsByAttemptId?: Map<string, RunEvent[]>
  /** Exact execution-scoped events for projected code/human/agent executions. */
  eventsByExecutionId?: Map<string, RunEvent[]>
}
