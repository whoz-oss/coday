import { HttpClient, HttpErrorResponse, HttpHeaders, HttpParams } from '@angular/common/http'
import { Injectable, inject } from '@angular/core'
import { Observable, catchError, map, throwError } from 'rxjs'
import {
  AgentQuestion,
  HumanWaitsResult,
  AllowedAction,
  CorrectionDecision,
  GetActionsResponse,
  ParentRunDetail,
  WorkflowBlocker,
  UsageSummary,
} from './models'
import { extractHumanWaits } from './mappers/actions'

export type WorkflowState = 'active' | 'removed'

/** Lifecycle status of a registered workflow definition. `DEPRECATED` means archived. */
export type WorkflowDefinitionStatus = 'ACTIVE' | 'DEPRECATED'

/** Normalized error surfaced by {@link FactoryApiService}. */
export interface FactoryApiError {
  code: string
  message: string
  status: number
  details?: Record<string, unknown>
  raw: unknown
}

/** Shape of the `GET /api/factory/workflows` payload (inside the `{ data }` envelope). */
export interface WorkflowListPayload {
  namespaceId?: string
  state?: string
  items?: unknown[]
  [key: string]: unknown
}

/** Report returned by the admin garbage-collection command. */
export interface GcReport {
  reclaimedStagingKeys?: string[]
  scannedBlobKeys?: string[]
  scannedMetadataRows?: number
  anomalies?: string[]
  timestamp?: string
  [key: string]: unknown
}

/** Result of an admin artifact purge. */
export interface PurgeResult {
  status?: string
  artifactId?: string
  id?: string
  reason?: string
  metadata?: { size?: number; [key: string]: unknown }
  [key: string]: unknown
}

/** Result of an admin legal-hold command. */
export interface LegalHoldResult {
  status?: string
  id?: string
  artifactId?: string
  legalHold?: boolean
  legalHoldReason?: string
  reason?: string
  [key: string]: unknown
}

/** Instance-wide limit of parallel workflow runs (`/api/factory/admin/settings/run-concurrency`). */
export interface RunConcurrencySettings {
  maxParallelRuns: number
  defaultMaxParallelRuns: number
  min: number
  max: number
  updatedAt?: string | null
  updatedBy?: string | null
}

/**
 * A named GitHub key of the organization (`/api/factory/admin/github-keys`), used by the PR checks step of every
 * workstream it is assigned to. It never carries the token, only a masked hint.
 */
export interface GitHubKey {
  keyId: string
  name: string
  /** Always true for a stored key. */
  configured: boolean
  /** `ghp_…6789`, or `****` for a short token. */
  maskedToken: string
  /** Result of the last live verification of the token. */
  status: 'connected' | 'invalid' | 'unreachable'
  login?: string | null
  message?: string | null
  checkedAt?: string | null
  /** Workstreams using this key, sorted. */
  workstreamIds: string[]
  createdAt: string
  updatedAt: string
  updatedBy?: string | null
}

/** A workstream as listed by the GitHub keys overview, with the key it currently uses. */
export interface GitHubKeyWorkstream {
  workstreamId: string
  name: string
  namespaceId?: string | null
  status: 'active' | 'paused' | 'archived'
  /** `null` = no key: the GitHub PR checks of this workstream are refused. */
  githubKeyId: string | null
}

export interface GitHubKeysOverview {
  keys: GitHubKey[]
  workstreams: GitHubKeyWorkstream[]
}

export interface GitHubKeyAssignmentResult {
  key: GitHubKey
  workstreams: GitHubKeyWorkstream[]
  unassignedWorkstreamIds: string[]
  transferredWorkstreamIds: string[]
}

export interface GitHubKeyDeletion {
  deletedKeyId: string
  unassignedWorkstreamIds: string[]
}

/** One workstream the server refuses to take from another key without an explicit transfer (409 `details.conflicts`). */
export interface GitHubKeyTransferConflict {
  workstreamId: string
  workstreamName: string
  currentKeyId: string
  currentKeyName: string
  /** AgentOS namespace of the workstream, so the UI can show its real name. Absent on an older backend. */
  namespaceId?: string | null
}

/** Where a workflow definition lives: the organization registry and/or the repository of a destination. */
export type WorkflowDefinitionSource = 'REGISTRY' | 'REPO'

/**
 * One workflow definition of the catalog (registry and/or repository files).
 *
 * The provenance fields are additive: an older backend omits them, which reads as a registry-only, launchable,
 * conflict-free definition.
 */
export interface WorkflowDefinition {
  workflowType?: string
  version?: string
  definitionHash?: string
  status?: WorkflowDefinitionStatus
  /** Absent means `['REGISTRY']`. */
  sources?: WorkflowDefinitionSource[]
  /** Path relative to the destination config directory; `null` or absent when not in a repository. */
  repoPath?: string | null
  /** Destinations whose repository holds this exact content. */
  namespaceIds?: string[]
  /** Registry and repository hold different content for this type and version. Absent means no conflict. */
  conflict?: boolean
  /** On a conflict, the hash of the repository file (`definitionHash` is the registry one). */
  repoDefinitionHash?: string | null
  /**
   * On a repository-only row whose type and version also exist in the registry with other content (active or
   * archived), the hash of that registry copy (`definitionHash` is the repository one). Absent on an older backend.
   */
  registryDefinitionHash?: string | null
  /** Absent means launchable. */
  launchable?: boolean
  blockedReason?: string | null
  /** Full authored definition, carried by the list endpoint; its optional `inputs` drive the launch form. */
  definition?: FullWorkflowDefinition
  [key: string]: unknown
}

/** Type of a launch input declared by a workflow definition. */
export type WorkflowInputType = 'text' | 'integer' | 'ticket'

/** One launch input declared by a workflow definition (optional top-level `inputs`). */
export interface WorkflowInputDefinition {
  name: string
  label: string
  type: WorkflowInputType
  required?: boolean
  help?: string
}

export interface LegacyContract {
  adoptable: boolean
  summary: string
  entry?: string[]
  mission?: string
  exit?: string[]
}

export type CheckpointCommentRule = 'none' | 'optional' | 'required'

/** Label and comment rule of one checkpoint button; both optional (defaults: Approve / Reject, optional). */
export interface CheckpointButton {
  label?: string
  comment?: CheckpointCommentRule
}

export interface CheckpointSettings {
  approve?: CheckpointButton
  reject?: CheckpointButton
}

/** Declarative outcome routing of one step of a full workflow definition. */
export interface OutcomeTransitions {
  pass?: { action: 'continue' | 'activate'; target?: string }
  fail?: { action: 'block' | 'return'; target?: string; maxCycles?: number }
  /** Agent steps only: `return` replays an upstream step on an accepted agent NEEDS_RESEARCH, `block` parks it for a human. */
  needsResearch?: { action: 'block' | 'return'; target?: string; maxCycles?: number }
}

export interface FullWorkflowStep {
  id: string
  name: string
  responsibility?: { kind?: string; name?: string; model?: string; delegation?: boolean }
  dependsOn?: string[]
  decision?: { mode: 'single' | 'multiple'; routes: { name: string; target: string }[] }
  join?: string
  /** Declarative outcome routing. Legacy definitions omit this field. */
  outcomeTransitions?: OutcomeTransitions
  /** Human steps only: label and comment rule of the Approve / Reject buttons. Absent keeps the defaults. */
  checkpoint?: CheckpointSettings
  status?: string
  activation?: string
  routeDecision?: { selectedRoutes: string[] }
  /** Read-only backend metadata, excluded from authored payloads. */
  legacyContract?: LegacyContract
  [key: string]: unknown
}

/** Unwrapped payload of `GET /api/factory/workflow-definitions/:workflowType/:version`. */
export interface FullWorkflowDefinition {
  schemaVersion?: string
  workflowType?: string
  version?: string
  title?: string
  trustedExecution?: boolean
  /**
   * Launch inputs of the definition. Absent means the legacy contract (one optional free-text `ticket`); an empty
   * array means the definition accepts no input.
   */
  inputs?: WorkflowInputDefinition[]
  steps?: FullWorkflowStep[]
  /**
   * Read-only registry status attached from the backend wrapper. Never part of an authored payload, so it is
   * stripped before any save. Absent means the definition is active.
   */
  registryStatus?: WorkflowDefinitionStatus
  /**
   * Read-only provenance attached from the backend wrapper (`sources`). Never part of an authored payload, so it is
   * stripped before any save. Absent means the definition comes from the registry.
   */
  registrySources?: WorkflowDefinitionSource[]
  [key: string]: unknown
}

/** One AgentOS namespace exposed by `GET /api/agentos/api/namespaces`. */
export interface NamespaceItem {
  id?: string
  name?: string
  namespaceId?: string
  [key: string]: unknown
}

/** Namespace option displayed by name while submitting its stable id. */
export interface NamespaceOption {
  id: string
  name: string
}

/** Extract unique namespace options from the AgentOS namespace API payload. */
export function extractNamespaceOptions(payload: unknown): NamespaceOption[] {
  const items = Array.isArray(payload) ? payload : []
  const options = new Map<string, NamespaceOption>()
  for (const item of items) {
    if (typeof item === 'string') {
      const id = item.trim()
      if (id) options.set(id, { id, name: id })
      continue
    }
    const record = item as { namespaceId?: unknown; id?: unknown; name?: unknown } | null
    const rawId = record?.namespaceId ?? record?.id
    if (typeof rawId !== 'string' || !rawId.trim()) continue
    const id = rawId.trim()
    const name = typeof record?.name === 'string' && record.name.trim() ? record.name.trim() : id
    options.set(id, { id, name })
  }
  return Array.from(options.values()).sort((left, right) => left.name.localeCompare(right.name))
}

/** A catalog problem of one repository file (invalid JSON, invalid definition, unreadable repository…). */
export interface WorkflowDefinitionDiagnostic {
  namespaceId: string | null
  path: string | null
  code: string
  message: string
}

function recordOf(value: unknown): Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value) ? (value as Record<string, unknown>) : {}
}

/**
 * Diagnostics of a workflow-definition list payload (`{ items, diagnostics }`, possibly still wrapped in a `data`
 * envelope). Absent or malformed entries yield `[]`; nothing is fabricated.
 */
export function extractWorkflowDefinitionDiagnostics(payload: unknown): WorkflowDefinitionDiagnostic[] {
  const object = recordOf(payload)
  const nested = recordOf(object['data'])
  const raw = Array.isArray(object['diagnostics'])
    ? object['diagnostics']
    : Array.isArray(nested['diagnostics'])
      ? nested['diagnostics']
      : []
  return raw.flatMap((item: unknown): WorkflowDefinitionDiagnostic[] => {
    const entry = recordOf(item)
    const code = entry['code']
    if (typeof code !== 'string' || !code.trim()) return []
    const namespaceId = entry['namespaceId']
    const path = entry['path']
    const message = entry['message']
    return [
      {
        namespaceId: typeof namespaceId === 'string' ? namespaceId : null,
        path: typeof path === 'string' ? path : null,
        code,
        message: typeof message === 'string' ? message : '',
      },
    ]
  })
}

/** Keeps the known sources of a backend `sources` value; `undefined` when absent or empty. */
function normalizeSources(value: unknown): WorkflowDefinitionSource[] | undefined {
  if (!Array.isArray(value)) return undefined
  const sources = value.filter((item): item is WorkflowDefinitionSource => item === 'REGISTRY' || item === 'REPO')
  return sources.length > 0 ? sources : undefined
}

/** Bounded caller-owned input of the canonical create-run use case. */
export interface CreateWorkflowRunRequest {
  namespaceId: string
  workflowType: string
  definitionVersion?: string
  definitionHash?: string
  title?: string
  initialRequest?: string
  parameters?: Record<string, string | number>
}

/** Honest durable creation/submission result returned by Factory. */
export interface CreateWorkflowRunResponse {
  workflowId: string
  title: string
  created: boolean
  queued: boolean
  idempotent: boolean
  submissionId: string
  submissionStatus: string
  status: string
  revision: number
}

export interface RelaunchWorkflowRunRequest {
  namespaceId: string
  title?: string
  initialRequest?: string
}
export interface RelaunchWorkflowRunResponse extends CreateWorkflowRunResponse {
  sourceWorkflowId: string
  namespaceId: string
}

export interface CorrectionDecisionRequest {
  namespaceId: string
  interactionId: string
  expectedRevision: number
  decision: CorrectionDecision
  guidance?: string
}

export interface CorrectionDecisionResponse {
  workflowId: string
  interactionId: string
  decision: CorrectionDecision
  evidenceId: string
  revision: number
  status: string
  idempotent: boolean
  submissionId?: string
  queued?: boolean
}

/** Body of a governed research-resumption command. */
export interface ResearchResumptionRequest {
  namespaceId: string
  expectedRevision: number
  additionalContext: string
}

/** Accepted durable submission for a new attempt of the same step. */
export interface ResearchResumptionResponse {
  workflowId: string
  stepId: string
  attemptId: string
  revision: number
  idempotent: boolean
  submissionId: string
  queued: boolean
}

/**
 * Body of a governed agent-continuation command. `pauseEventId` and `expectedRevision` come from the backend
 * `continue_agent` allowed action. `message` is optional (the backend defaults to "Continue", 2000 characters max).
 */
export interface ContinueAgentRequest {
  namespaceId: string
  pauseEventId: string
  expectedRevision: number
  message?: string
}

/**
 * Answer of an agent continuation: 202 `accepted`, or 200 for an idempotent replay (`accepted`) or a pause that was
 * already continued (`already_continued`).
 */
export interface ContinueAgentResponse {
  workflowId: string
  stepId: string
  attemptId: string
  pauseEventId: string
  status: string
  idempotent: boolean
}

/** Body of a governed failed-step retry command. `additionalContext` is optional (0 to 4000 characters). */
export interface FailedStepRetryRequest {
  namespaceId: string
  expectedRevision: number
  additionalContext?: string
}

/** Accepted durable submission for attempt N+1 of the same failed step, in the same run and case. */
export interface FailedStepRetryResponse {
  workflowId: string
  stepId: string
  stepKind?: 'agent' | 'code'
  previousFailureCode?: string
  attemptId?: string
  previousAttemptId?: string
  attemptNumber?: number
  revision: number
  idempotent: boolean
  submissionId: string
  queued: boolean
  executionId?: string
}

export interface SubCaseRetryResponse extends FailedStepRetryResponse {
  attemptId: string
  previousAttemptId: string
  attemptNumber: number
  caseId: string
  previousCaseId: string
  rootCaseId: string
}

/** @deprecated Compatibility request for callers still using the old start route. */
export interface StartWorkflowRequest {
  workflow: { workflowId: string; workflowType: string; title: string; ticket?: string }
  execution: { namespaceId: string; runtimeId: string; kind: string; agentId: string }
  controllerRequest: string
}

/** Body of `POST /api/factory/workflows/:id/run` (legacy explicit run). */
export interface RunWorkflowRequest {
  namespaceId: string
  ticket?: string
  repoRoot?: string
}

/** Unwrapped `{ data }` payload of `POST /api/factory/workflows/:id/run`. */
export interface RunWorkflowResponse {
  status?: string
  submissionId?: string
  workflowId?: string
  [key: string]: unknown
}

/** Unwrapped `{ data }` payload of `POST /api/factory/workflows/:id/attempts/:attemptId/cancel`. */
export interface CancelAttemptResponse {
  status?: string
  /** What AgentOS answered to the kill sent by this Stop. */
  killResult?: 'ACKNOWLEDGED' | 'REFUSED' | 'UNREACHABLE'
  /** True only when the kill was acknowledged and AgentOS reports the case killed. */
  killProven?: boolean
  idempotent?: boolean
  [key: string]: unknown
}

/** Machine codes meaning the workflow instance already exists (start is idempotent). */
export const WORKFLOW_CONFLICT_CODES = ['WORKFLOW_IDENTITY_CONFLICT', 'WORKFLOW_ALREADY_EXISTS'] as const

/**
 * True when a start failure only means the instance is already materialized
 * (identity conflict / already exists / HTTP 409), in which case the /run phase
 * may proceed for that existing instance.
 */
export function isWorkflowConflict(error: FactoryApiError | null | undefined): boolean {
  if (!error) return false
  if (error.status === 409) return true
  return (WORKFLOW_CONFLICT_CODES as readonly string[]).includes(error.code)
}

/**
 * Angular HTTP client for the Spring/Kotlin factory-service workflow surface.
 *
 * Every call:
 *  - targets `/api/factory/workflows/*` (relative, same-origin behind the gateway);
 *  - carries an `X-Correlation-Id` header (generated when the caller omits one);
 *  - carries the optional `namespaceId` query param + `X-Namespace-Id` header
 *    ONLY when a non-blank namespace is supplied;
 *  - unwraps the `{ data: … }` response envelope (or returns the raw JSON/array);
 *  - normalizes any transport/HTTP failure into a {@link FactoryApiError}.
 */
@Injectable({ providedIn: 'root' })
export class FactoryApiService {
  private readonly http = inject(HttpClient)

  /**
   * GET `/api/factory/usage/summary?namespaceId=…` → per-workflow lifetime usage of the namespace (active and removed
   * runs), the single cost source of the cockpit.
   */
  getUsageSummary(namespaceId: string): Observable<UsageSummary> {
    return this.request<UsageSummary>('/api/factory/usage/summary', {}, requireNamespaceId(namespaceId))
  }

  /** GET `/api/factory/workflows?state=active|removed&namespaceId=…` → snapshot items. */
  getWorkflows(state: WorkflowState, namespaceId: string): Observable<unknown[]> {
    return this.request<unknown>('/api/factory/workflows', { state }, requireNamespaceId(namespaceId)).pipe(
      map((payload) => {
        if (Array.isArray(payload)) return payload
        const items = (payload as WorkflowListPayload | null)?.items
        return Array.isArray(items) ? items : []
      })
    )
  }

  /** GET `/api/factory/workflows/:id?namespaceId=…`. Workflow detail reads are always namespace-scoped. */
  getWorkflow(workflowId: string, namespaceId: string): Observable<unknown> {
    return this.request<unknown>(
      `/api/factory/workflows/${encodeURIComponent(workflowId)}`,
      {},
      requireNamespaceId(namespaceId)
    )
  }

  /** GET `/api/factory/runs?namespaceId=…` — list parent Runs (Lot 5). */
  getParentRuns(namespaceId: string): Observable<ParentRunDetail[]> {
    return this.request<unknown>('/api/factory/runs', {}, requireNamespaceId(namespaceId)).pipe(
      map((payload) => {
        if (Array.isArray(payload)) return payload as ParentRunDetail[]
        const items = (payload as { items?: unknown } | null)?.items
        return Array.isArray(items) ? (items as ParentRunDetail[]) : []
      })
    )
  }

  /** GET `/api/factory/runs/:runId?namespaceId=…` — read one parent Run with its fragment chain, domainState, findings and escalation (Lot 5). */
  getParentRun(runId: string, namespaceId: string): Observable<ParentRunDetail> {
    return this.request<ParentRunDetail>(
      `/api/factory/runs/${encodeURIComponent(runId)}`,
      {},
      requireNamespaceId(namespaceId)
    )
  }

  /** POST `/api/factory/runs/:runId/escalations/:escalationId/reply` — resolve a run-level human escalation (Lot 5). */
  replyParentRunEscalation(
    runId: string,
    escalationId: string,
    payload: { selectedOption: string; text?: string },
    namespaceId: string
  ): Observable<ParentRunDetail> {
    const ns = requireNamespaceId(namespaceId)
    return this.post<ParentRunDetail>(
      `/api/factory/runs/${encodeURIComponent(runId)}/escalations/${encodeURIComponent(escalationId)}/reply`,
      { ...payload, namespaceId: ns },
      ns
    )
  }

  /** GET `/api/factory/workflows/:id/timing[?namespaceId=…]`. */
  getTiming(workflowId: string, namespaceId?: string): Observable<unknown> {
    return this.request<unknown>(`/api/factory/workflows/${encodeURIComponent(workflowId)}/timing`, {}, namespaceId)
  }

  /** GET `/api/factory/workflows/:id/evidence[?namespaceId=…]`. */
  getEvidence(workflowId: string, namespaceId?: string): Observable<unknown> {
    return this.request<unknown>(`/api/factory/workflows/${encodeURIComponent(workflowId)}/evidence`, {}, namespaceId)
  }

  /** GET `/api/factory/workflows/:id/metrics[?namespaceId=…]`. */
  getMetrics(
    workflowId: string,
    namespaceId?: string,
    options: { includeCaseCosts?: boolean } = {}
  ): Observable<unknown> {
    return this.request<unknown>(
      `/api/factory/workflows/${encodeURIComponent(workflowId)}/metrics`,
      { includeCaseCosts: options.includeCaseCosts ? 'true' : undefined },
      namespaceId
    )
  }

  /**
   * GET `/api/factory/workflows/:id/interactions?state=all|open[&namespaceId=…]`.
   * Unwraps the `{ data: … }` envelope and returns the raw interaction records as
   * an array (empty when the backend exposes none).
   */
  getInteractions(workflowId: string, namespaceId?: string, state: 'all' | 'open' = 'all'): Observable<unknown[]> {
    return this.request<unknown>(
      `/api/factory/workflows/${encodeURIComponent(workflowId)}/interactions`,
      { state },
      namespaceId
    ).pipe(
      map((payload) => {
        if (Array.isArray(payload)) return payload
        const obj = payload as { items?: unknown; data?: unknown } | null
        const items = obj?.items
        if (Array.isArray(items)) return items
        const nested = obj?.data
        return Array.isArray(nested) ? nested : []
      })
    )
  }

  /**
   * GET `/api/factory/workflows/:id/attempts[?namespaceId=…]`.
   * Unwraps the `{ data: […] }` or `{ data: { items: […] } }` envelope and
   * returns the raw attempt records as an array (empty when none are exposed).
   */
  getAttempts(workflowId: string, namespaceId?: string): Observable<unknown[]> {
    return this.request<unknown>(
      `/api/factory/workflows/${encodeURIComponent(workflowId)}/attempts`,
      {},
      namespaceId
    ).pipe(
      map((payload) => {
        if (Array.isArray(payload)) return payload
        const obj = payload as { items?: unknown; data?: unknown } | null
        const items = obj?.items
        if (Array.isArray(items)) return items
        const nested = obj?.data
        return Array.isArray(nested) ? nested : []
      })
    )
  }

  /**
   * GET `/api/factory/workflows/:id/actions[?namespaceId=…]`.
   *
   * Authoritative read of what a governed workflow permits right now. Unwraps
   * the `{ data: { allowedActions, blockers } }` envelope and defensively
   * normalizes both lists to arrays so the caller can render conditionally.
   */
  getActions(workflowId: string, namespaceId?: string): Observable<GetActionsResponse> {
    return this.request<unknown>(
      `/api/factory/workflows/${encodeURIComponent(workflowId)}/actions`,
      {},
      namespaceId
    ).pipe(
      map((payload) => {
        const obj = (typeof payload === 'object' && payload !== null ? payload : {}) as {
          allowedActions?: unknown
          blockers?: unknown
        }
        return {
          allowedActions: Array.isArray(obj.allowedActions) ? (obj.allowedActions as AllowedAction[]) : [],
          blockers: Array.isArray(obj.blockers) ? (obj.blockers as WorkflowBlocker[]) : [],
        }
      })
    )
  }

  /** Canonical Factory-owned creation and durable submission for an explicit AgentOS namespace. */
  createWorkflowRun(payload: CreateWorkflowRunRequest, idempotencyKey: string): Observable<CreateWorkflowRunResponse> {
    const namespaceId = requireNamespaceId(payload.namespaceId)
    return this.post<CreateWorkflowRunResponse>(
      '/api/factory/workflows',
      { ...payload, namespaceId },
      namespaceId,
      undefined,
      idempotencyKey
    )
  }

  relaunchWorkflowRun(
    workflowId: string,
    payload: RelaunchWorkflowRunRequest,
    idempotencyKey: string
  ): Observable<RelaunchWorkflowRunResponse> {
    const namespaceId = requireNamespaceId(payload.namespaceId)
    return this.post<RelaunchWorkflowRunResponse>(
      `/api/factory/workflows/${encodeURIComponent(workflowId)}/relaunch`,
      { ...payload, namespaceId },
      namespaceId,
      undefined,
      idempotencyKey
    )
  }

  /**
   * POST `/api/factory/workflows/:id/interactions/:interactionId/reply`.
   * `actionId` and `expectedRevision` come from the backend `reply` allowed
   * action; the cockpit never invents them.
   */
  replyInteraction(
    workflowId: string,
    interactionId: string,
    payload: { actionId?: string; text?: string; expectedRevision?: number },
    namespaceId?: string
  ): Observable<unknown> {
    return this.post<unknown>(
      `/api/factory/workflows/${encodeURIComponent(workflowId)}/interactions/${encodeURIComponent(interactionId)}/reply`,
      { ...payload, namespaceId: requireNamespaceId(namespaceId ?? '') },
      namespaceId
    )
  }

  /**
   * Answer the authoritative AgentOS queryUser question through Factory's
   * trusted projection endpoint. Factory forwards to AgentOS' standard
   * POST /api/cases/{caseId}/messages contract with answerToEventId.
   */
  answerAgentQuestion(
    workflowId: string,
    questionEventId: string,
    payload: { stepId: string; answer: string },
    namespaceId?: string
  ): Observable<unknown> {
    return this.post<unknown>(
      `/api/factory/workflows/${encodeURIComponent(workflowId)}/agent-questions/${encodeURIComponent(questionEventId)}/answer`,
      { ...payload, namespaceId: requireNamespaceId(namespaceId ?? '') },
      namespaceId
    )
  }

  /** @deprecated Legacy Factory-owned step-question endpoint, kept for explicit old data only. */
  answerAgentStepQuestion(
    workflowId: string,
    interactionId: string,
    payload: { expectedRevision: number; answer: string },
    namespaceId: string
  ): Observable<unknown> {
    const namespace = requireNamespaceId(namespaceId)
    return this.post<unknown>(
      `/api/factory/workflows/${encodeURIComponent(workflowId)}/agent-step-questions/${encodeURIComponent(interactionId)}/answer`,
      { ...payload, namespaceId: namespace },
      namespace
    )
  }

  /**
   * Derive the active AgentOS questions from the authoritative attempts and
   * AgentOS case-event histories exposed by Factory. This read is replay-safe:
   * reconnect simply re-fetches durable events and AnswerEvent correlation
   * closes the question in both UIs.
   */
  getAgentQuestions(workflowId: string, namespaceId?: string): Observable<AgentQuestion[]> {
    return this.request<unknown>(
      `/api/factory/workflows/${encodeURIComponent(workflowId)}/agent-questions`,
      {},
      namespaceId
    ).pipe(map((payload) => (Array.isArray(payload) ? (payload as AgentQuestion[]) : [])))
  }

  getHumanWaits(workflowId: string, namespaceId?: string): Observable<HumanWaitsResult> {
    return this.request<unknown>(
      `/api/factory/workflows/${encodeURIComponent(workflowId)}/human-waits`,
      {},
      namespaceId
    ).pipe(map((payload) => ({ ...extractHumanWaits(payload), fetchedAt: new Date().toISOString() })))
  }

  decideCorrection(
    workflowId: string,
    payload: CorrectionDecisionRequest,
    idempotencyKey: string
  ): Observable<CorrectionDecisionResponse> {
    const namespaceId = requireNamespaceId(payload.namespaceId)
    return this.post<CorrectionDecisionResponse>(
      `/api/factory/workflows/${encodeURIComponent(workflowId)}/correction-decisions`,
      { ...payload, namespaceId },
      namespaceId,
      undefined,
      idempotencyKey
    )
  }

  /**
   * POST `/api/factory/workflows/:workflowId/steps/:stepId/research-resumptions`.
   * Starts a new attempt of the same step after the operator supplies information
   * or access outside the cockpit. The idempotency key is caller-owned so an
   * ambiguous transport failure can be retried without duplicating the attempt.
   */
  resumeResearch(
    workflowId: string,
    stepId: string,
    payload: ResearchResumptionRequest,
    idempotencyKey: string
  ): Observable<ResearchResumptionResponse> {
    const namespaceId = requireNamespaceId(payload.namespaceId)
    return this.post<ResearchResumptionResponse>(
      `/api/factory/workflows/${encodeURIComponent(workflowId)}/steps/${encodeURIComponent(stepId)}/research-resumptions`,
      { ...payload, namespaceId },
      namespaceId,
      undefined,
      idempotencyKey
    )
  }

  /**
   * POST `/api/factory/workflows/:workflowId/steps/:stepId/failed-step-retries`.
   * Reruns a FAILED agent step as a new attempt of the same run and case. The idempotency key
   * is caller-owned so an ambiguous transport failure can be retried without a second attempt.
   */
  retryFailedStep(
    workflowId: string,
    stepId: string,
    payload: FailedStepRetryRequest,
    idempotencyKey: string
  ): Observable<FailedStepRetryResponse> {
    const namespaceId = requireNamespaceId(payload.namespaceId)
    return this.post<FailedStepRetryResponse>(
      `/api/factory/workflows/${encodeURIComponent(workflowId)}/steps/${encodeURIComponent(stepId)}/failed-step-retries`,
      { ...payload, namespaceId },
      namespaceId,
      undefined,
      idempotencyKey
    )
  }

  /** Reruns a context-overflow failure in a fresh sub-case of the same root. */
  retryFailedStepInSubCase(
    workflowId: string,
    stepId: string,
    payload: FailedStepRetryRequest,
    idempotencyKey: string
  ): Observable<SubCaseRetryResponse> {
    const namespaceId = requireNamespaceId(payload.namespaceId)
    return this.post<SubCaseRetryResponse>(
      `/api/factory/workflows/${encodeURIComponent(workflowId)}/steps/${encodeURIComponent(stepId)}/sub-case-retries`,
      { ...payload, namespaceId },
      namespaceId,
      undefined,
      idempotencyKey
    )
  }

  /**
   * POST `/api/factory/workflows/:workflowId/steps/:stepId/agent-continuations`.
   * Posts one "Continue" to an agent paused on its iteration limit. The idempotency key is caller-owned so an
   * ambiguous transport failure can be retried without a second message to the agent.
   */
  continueAgent(
    workflowId: string,
    stepId: string,
    payload: ContinueAgentRequest,
    idempotencyKey: string
  ): Observable<ContinueAgentResponse> {
    const namespaceId = requireNamespaceId(payload.namespaceId)
    return this.post<ContinueAgentResponse>(
      `/api/factory/workflows/${encodeURIComponent(workflowId)}/steps/${encodeURIComponent(stepId)}/agent-continuations`,
      { ...payload, namespaceId },
      namespaceId,
      undefined,
      idempotencyKey
    )
  }

  /** POST `/api/factory/workflows/:id/attempts/:attemptId/cancel`. */
  cancelAttempt(
    workflowId: string,
    attemptId: string,
    payload: { expectedRevision?: number; reason?: string },
    namespaceId?: string
  ): Observable<CancelAttemptResponse> {
    return this.post<CancelAttemptResponse>(
      `/api/factory/workflows/${encodeURIComponent(workflowId)}/attempts/${encodeURIComponent(attemptId)}/cancel`,
      { ...payload, namespaceId: requireNamespaceId(namespaceId ?? '') },
      namespaceId
    )
  }

  /** POST `/api/factory/workflows/:id/cost/continue`. */
  continueCost(
    workflowId: string,
    payload?: { expectedThreshold?: number },
    namespaceId?: string
  ): Observable<unknown> {
    return this.post<unknown>(
      `/api/factory/workflows/${encodeURIComponent(workflowId)}/cost/continue`,
      payload ?? {},
      namespaceId
    )
  }

  /** POST `/api/factory/workflows/:id/cost/stop`. */
  stopCost(workflowId: string, namespaceId?: string): Observable<unknown> {
    return this.post<unknown>(`/api/factory/workflows/${encodeURIComponent(workflowId)}/cost/stop`, {}, namespaceId)
  }

  /** DELETE `/api/factory/workflows/:id` — soft-removes a workflow. */
  removeWorkflow(workflowId: string, namespaceId?: string): Observable<unknown> {
    return this.delete<unknown>(`/api/factory/workflows/${encodeURIComponent(workflowId)}`, namespaceId)
  }

  /**
   * PUT `/api/factory/workflows/:id/title` — renames a run (display title only; the governed instance is untouched).
   * The new name is read back through `projection.title` of every snapshot.
   */
  renameWorkflow(
    workflowId: string,
    title: string,
    namespaceId: string
  ): Observable<{ workflowId: string; namespaceId: string; title: string }> {
    const namespace = requireNamespaceId(namespaceId)
    return this.put<{ workflowId: string; namespaceId: string; title: string }>(
      `/api/factory/workflows/${encodeURIComponent(workflowId)}/title`,
      { namespaceId: namespace, title },
      namespace
    )
  }

  /** POST `/api/factory/workflows/:id/restore` — restores a removed workflow. */
  restoreWorkflow(workflowId: string, namespaceId?: string): Observable<unknown> {
    return this.post<unknown>(`/api/factory/workflows/${encodeURIComponent(workflowId)}/restore`, {}, namespaceId)
  }

  /** POST `/api/factory/workflows/:id/purge` — permanently purges a removed workflow. */
  purgeWorkflow(workflowId: string, namespaceId?: string): Observable<unknown> {
    return this.post<unknown>(`/api/factory/workflows/${encodeURIComponent(workflowId)}/purge`, {}, namespaceId)
  }

  /** POST `/api/factory/admin/artifacts/gc` (admin-only garbage collection). */
  runGarbageCollection(body?: { dryRun?: boolean }, namespaceId?: string): Observable<unknown> {
    return this.post<unknown>('/api/factory/admin/artifacts/gc', body ?? {}, namespaceId)
  }

  /** POST `/api/factory/admin/artifacts/:artifactId/purge` (admin-only, destructive). */
  purgeArtifact(artifactId: string, body?: { reason?: string }, namespaceId?: string): Observable<unknown> {
    const path = `/api/factory/admin/artifacts/${encodeURIComponent(artifactId)}/purge`
    return this.post<unknown>(path, body ?? {}, namespaceId)
  }

  /** POST `/api/factory/admin/artifacts/:artifactId/legal-hold` (admin-only). */
  setLegalHold(
    artifactId: string,
    body: { legalHold: boolean; reason?: string },
    namespaceId?: string
  ): Observable<unknown> {
    const path = `/api/factory/admin/artifacts/${encodeURIComponent(artifactId)}/legal-hold`
    return this.post<unknown>(path, body, namespaceId)
  }

  /** GET `/api/factory/admin/settings/run-concurrency` — the maximum number of parallel workflow runs. */
  getRunConcurrency(): Observable<RunConcurrencySettings> {
    return this.request<RunConcurrencySettings>('/api/factory/admin/settings/run-concurrency', {})
  }

  /** PUT `/api/factory/admin/settings/run-concurrency` — changes the limit at runtime (400 `INVALID_MAX_PARALLEL_RUNS` when out of range). */
  updateRunConcurrency(maxParallelRuns: number): Observable<RunConcurrencySettings> {
    return this.put<RunConcurrencySettings>('/api/factory/admin/settings/run-concurrency', { maxParallelRuns })
  }

  /** GET `/api/factory/admin/github-keys` — the GitHub keys of the organization and its workstreams with their key. */
  getGitHubKeys(): Observable<GitHubKeysOverview> {
    return this.request<GitHubKeysOverview>('/api/factory/admin/github-keys', {})
  }

  /**
   * POST `/api/factory/admin/github-keys` — verifies the token live, then stores it encrypted. Errors: 400
   * `INVALID_GITHUB_KEY_NAME` / `INVALID_VALUE`, 409 `GITHUB_KEY_NAME_CONFLICT`, 422 `GITHUB_TOKEN_REJECTED` (not stored).
   */
  createGitHubKey(name: string, token: string): Observable<GitHubKey> {
    return this.post<GitHubKey>('/api/factory/admin/github-keys', { name, token })
  }

  /**
   * PUT `/api/factory/admin/github-keys/:keyId` — renames the key and/or replaces its token (verified first; a rejected
   * token leaves the previous one in place). The replaced token is used by the next operation of every assigned workstream.
   */
  updateGitHubKey(keyId: string, changes: { name?: string; token?: string }): Observable<GitHubKey> {
    return this.put<GitHubKey>(`/api/factory/admin/github-keys/${encodeURIComponent(keyId)}`, changes)
  }

  /**
   * PUT `/api/factory/admin/github-keys/:keyId/workstreams` — sets exactly the workstreams of the key. A workstream that
   * holds another key is refused with 409 `GITHUB_KEY_TRANSFER_REQUIRED` (`details.conflicts`) unless `transfer` is true;
   * workstreams left out of the list stay without a key.
   *
   * `namespaceIds` targets namespaces by id, even when they never had a run: the server checks that the caller can read
   * each one in AgentOS, initializes its workstream if it has none (the same idempotent call the first run makes, without
   * creating or starting any run) and assigns the key. An unknown or inaccessible namespace is refused with 404
   * `NAMESPACE_NOT_FOUND` and an unreachable AgentOS with 502 `AGENTOS_UNAVAILABLE`, nothing being written. The field is
   * only sent when non-empty, so an older backend keeps receiving the body it knows.
   */
  assignGitHubKeyWorkstreams(
    keyId: string,
    workstreamIds: string[],
    transfer: boolean,
    namespaceIds: string[] = []
  ): Observable<GitHubKeyAssignmentResult> {
    return this.put<GitHubKeyAssignmentResult>(
      `/api/factory/admin/github-keys/${encodeURIComponent(keyId)}/workstreams`,
      namespaceIds.length > 0 ? { workstreamIds, namespaceIds, transfer } : { workstreamIds, transfer }
    )
  }

  /** DELETE `/api/factory/admin/github-keys/:keyId` — the workstreams that used it are left without a key. */
  deleteGitHubKey(keyId: string): Observable<GitHubKeyDeletion> {
    return this.delete<GitHubKeyDeletion>(`/api/factory/admin/github-keys/${encodeURIComponent(keyId)}`)
  }

  /** POST `/api/factory/admin/github-keys/:keyId/test` — re-verifies the stored token against GitHub now. */
  testGitHubKey(keyId: string): Observable<GitHubKey> {
    return this.post<GitHubKey>(`/api/factory/admin/github-keys/${encodeURIComponent(keyId)}/test`, {})
  }

  /** Existing AgentOS discovery through the same-origin gateway, scoped by namespace. */
  getAgents(namespaceId: string): Observable<{ name: string; enabled?: boolean }[]> {
    return this.request<unknown>(
      `/api/agentos/api/agent-configs/by-parentId/${encodeURIComponent(requireNamespaceId(namespaceId))}`,
      {}
    ).pipe(
      map((payload) =>
        (Array.isArray(payload) ? payload : []).filter(
          (item): item is { name: string; enabled?: boolean } =>
            typeof item?.name === 'string' && !!item.name.trim() && item.enabled !== false
        )
      )
    )
  }

  /**
   * GET `/api/factory/workflow-definitions[?includeDeprecated=true][&namespaceId=…]`. Archived definitions are
   * excluded by the backend unless `includeDeprecated` is true.
   */
  getWorkflowDefinitions(namespaceId?: string, includeDeprecated = false): Observable<unknown> {
    return this.request<unknown>(
      '/api/factory/workflow-definitions',
      includeDeprecated ? { includeDeprecated: 'true' } : {},
      namespaceId
    )
  }

  /**
   * GET `/api/factory/workflow-definitions/:workflowType/:version[?namespaceId=…]`.
   *
   * Both path segments are URL-encoded. The `{ data }` envelope is unwrapped by
   * {@link request}; the payload is then defensively normalized so a
   * double-wrapped envelope or a direct object both resolve to a
   * {@link FullWorkflowDefinition}.
   */
  getWorkflowDefinition(
    workflowType: string,
    version: string,
    namespaceId?: string
  ): Observable<FullWorkflowDefinition> {
    const path = `/api/factory/workflow-definitions/${encodeURIComponent(workflowType)}/${encodeURIComponent(version)}`
    return this.request<unknown>(path, {}, namespaceId).pipe(map((payload) => normalizeFullWorkflowDefinition(payload)))
  }

  /**
   * GET `/api/agentos/api/namespaces` → AgentOS namespaces through Coday's
   * `/api/agentos` proxy. Express strips the mount prefix before pathRewrite is
   * evaluated, so AgentOS receives its canonical `GET /api/namespaces` route.
   * Unwraps a raw array or an `{ items: […] }` payload. Transport and HTTP
   * failures remain explicit so launch screens can distinguish errors from empty access.
   */
  getNamespaces(): Observable<NamespaceItem[]> {
    return this.request<unknown>('/api/agentos/api/namespaces', {}).pipe(
      map((payload) => {
        if (Array.isArray(payload)) return payload as NamespaceItem[]
        const items = (payload as { items?: unknown } | null)?.items
        return Array.isArray(items) ? (items as NamespaceItem[]) : []
      })
    )
  }

  /**
   * POST `/api/factory/workflows/:id/start` — materializes the workflow instance
   * from a definition. A `WORKFLOW_IDENTITY_CONFLICT` / `WORKFLOW_ALREADY_EXISTS`
   * (or HTTP 409) failure is NOT swallowed here; the caller decides, via
   * {@link isWorkflowConflict}, whether it can proceed to the /run phase.
   */
  startWorkflow(workflowId: string, payload: StartWorkflowRequest, namespaceId?: string): Observable<unknown> {
    return this.post<unknown>(`/api/factory/workflows/${encodeURIComponent(workflowId)}/start`, payload, namespaceId)
  }

  /** POST `/api/factory/workflows/:id/run` — triggers the durable async run (202 Accepted). */
  runWorkflow(workflowId: string, payload: RunWorkflowRequest, namespaceId?: string): Observable<RunWorkflowResponse> {
    return this.post<RunWorkflowResponse>(
      `/api/factory/workflows/${encodeURIComponent(workflowId)}/run`,
      payload,
      namespaceId
    )
  }

  /**
   * POST `/api/factory/workflow-definitions/upload` as `multipart/form-data`.
   * The `Content-Type` header is deliberately NOT set so the browser/HttpClient
   * can attach the multipart boundary itself.
   */
  uploadWorkflowDefinition(file: File, namespaceId?: string): Observable<unknown> {
    const formData = new FormData()
    formData.append('file', file, file.name || 'definition.json')
    return this.postFormData<unknown>('/api/factory/workflow-definitions/upload', formData, namespaceId)
  }

  /** Create-only save: never overwrite a registered (possibly pinned) definition. */
  createWorkflowDefinition(definition: FullWorkflowDefinition): Observable<WorkflowDefinition> {
    return this.http
      .post<unknown>('/api/factory/workflow-definitions', definition, {
        headers: new HttpHeaders()
          .set('Content-Type', 'application/json')
          .set('X-Correlation-Id', generateCorrelationId())
          .set('If-None-Match', '*'),
      })
      .pipe(
        map((payload) => (isEnvelope(payload) ? payload.data : payload) as WorkflowDefinition),
        catchError((error: unknown) => throwError(() => normalizeError(error)))
      )
  }

  /** DELETE `/api/factory/workflow-definitions/:workflowType/:version[?namespaceId=…]`. */
  deleteWorkflowDefinition(workflowType: string, version: string, namespaceId?: string): Observable<unknown> {
    const path = `/api/factory/workflow-definitions/${encodeURIComponent(workflowType)}/${encodeURIComponent(version)}`
    return this.delete<unknown>(path, namespaceId)
  }

  /**
   * Issue a POST request and unwrap the response. Mirrors {@link request}:
   * an `X-Correlation-Id` is always sent, the optional namespace is threaded
   * as both the `namespaceId` query param and the `X-Namespace-Id` header, the
   * `{ data }` envelope is unwrapped and failures are normalized.
   */
  private post<T>(
    path: string,
    body: unknown,
    namespaceId?: string,
    correlationId?: string,
    idempotencyKey?: string
  ): Observable<T> {
    let params = new HttpParams()
    let headers = new HttpHeaders()
      .set('X-Correlation-Id', correlationId ?? generateCorrelationId())
      .set('Content-Type', 'application/json')
    if (idempotencyKey) headers = headers.set('Idempotency-Key', idempotencyKey)
    const namespace = namespaceId?.trim()
    if (namespace) {
      headers = headers.set('X-Namespace-Id', namespace)
      params = params.set('namespaceId', namespace)
    }

    return this.http.post<unknown>(path, body, { params, headers }).pipe(
      map((payload) => (isEnvelope(payload) ? (payload.data as T) : (payload as T))),
      catchError((error: unknown) => throwError(() => normalizeError(error)))
    )
  }

  /** Issue a PUT request and unwrap the response. Mirrors {@link post}; the namespace scoping is optional. */
  private put<T>(path: string, body: unknown, namespaceId?: string): Observable<T> {
    let params = new HttpParams()
    let headers = new HttpHeaders()
      .set('X-Correlation-Id', generateCorrelationId())
      .set('Content-Type', 'application/json')
    const namespace = namespaceId?.trim()
    if (namespace) {
      headers = headers.set('X-Namespace-Id', namespace)
      params = params.set('namespaceId', namespace)
    }
    return this.http.put<unknown>(path, body, { params, headers }).pipe(
      map((payload) => (isEnvelope(payload) ? (payload.data as T) : (payload as T))),
      catchError((error: unknown) => throwError(() => normalizeError(error)))
    )
  }

  /**
   * Issue a `multipart/form-data` POST and unwrap the response. Mirrors
   * {@link post} but never sets `Content-Type` (the boundary is owned by the
   * browser/HttpClient FormData handling).
   */
  private postFormData<T>(path: string, formData: FormData, namespaceId?: string): Observable<T> {
    let params = new HttpParams()
    let headers = new HttpHeaders().set('X-Correlation-Id', generateCorrelationId())
    const namespace = namespaceId?.trim()
    if (namespace) {
      headers = headers.set('X-Namespace-Id', namespace)
      params = params.set('namespaceId', namespace)
    }

    return this.http.post<unknown>(path, formData, { params, headers }).pipe(
      map((payload) => (isEnvelope(payload) ? (payload.data as T) : (payload as T))),
      catchError((error: unknown) => throwError(() => normalizeError(error)))
    )
  }

  /** Issue a DELETE request and unwrap the response. */
  private delete<T>(path: string, namespaceId?: string): Observable<T> {
    let params = new HttpParams()
    let headers = new HttpHeaders().set('X-Correlation-Id', generateCorrelationId())
    const namespace = namespaceId?.trim()
    if (namespace) {
      headers = headers.set('X-Namespace-Id', namespace)
      params = params.set('namespaceId', namespace)
    }

    return this.http.delete<unknown>(path, { params, headers }).pipe(
      map((payload) => (isEnvelope(payload) ? (payload.data as T) : (payload as T))),
      catchError((error: unknown) => throwError(() => normalizeError(error)))
    )
  }

  /**
   * Issue a GET request and unwrap the response. `correlationId` is optional so
   * a caller can thread an existing trace id; otherwise a fresh one is minted.
   */
  private request<T>(
    path: string,
    query: Record<string, string | undefined>,
    namespaceId?: string,
    correlationId?: string
  ): Observable<T> {
    let params = new HttpParams()
    for (const [key, value] of Object.entries(query)) {
      if (typeof value === 'string' && value.length > 0) params = params.set(key, value)
    }

    let headers = new HttpHeaders().set('X-Correlation-Id', correlationId ?? generateCorrelationId())
    const namespace = namespaceId?.trim()
    if (namespace) {
      headers = headers.set('X-Namespace-Id', namespace)
      params = params.set('namespaceId', namespace)
    }

    return this.http.get<unknown>(path, { params, headers }).pipe(
      map((payload) => (isEnvelope(payload) ? (payload.data as T) : (payload as T))),
      catchError((error: unknown) => throwError(() => normalizeError(error)))
    )
  }
}

function requireNamespaceId(namespaceId: string): string {
  const namespace = namespaceId.trim()
  if (!namespace) throw new Error('Factory workflow request requires namespaceId')
  return namespace
}

/** Generate a correlation id without assuming `crypto.randomUUID` is available. */
export function generateCorrelationId(): string {
  const cryptoRef = (globalThis as { crypto?: { randomUUID?: () => string } }).crypto
  if (typeof cryptoRef?.randomUUID === 'function') return cryptoRef.randomUUID()
  return `factory-cockpit-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`
}

function isEnvelope(value: unknown): value is { data: unknown } {
  return (
    typeof value === 'object' &&
    value !== null &&
    !Array.isArray(value) &&
    Object.prototype.hasOwnProperty.call(value, 'data')
  )
}

/**
 * Defensively coerce a workflow-definition payload into a plain object. A
 * payload that is still wrapped in one or more `{ data }` envelopes is
 * unwrapped; anything that is not an object degrades to `{}`.
 */
function normalizeFullWorkflowDefinition(payload: unknown): FullWorkflowDefinition {
  let normalized: unknown = payload
  while (isEnvelope(normalized)) {
    normalized = normalized.data
  }
  // Registry responses wrap the authored definition with its identity/hash.
  if (typeof normalized === 'object' && normalized !== null && 'definition' in normalized) {
    const response = normalized as {
      definition: FullWorkflowDefinition
      legacyContracts?: Record<string, LegacyContract>
      status?: unknown
      sources?: unknown
    }
    const definition = response.definition
    if (typeof definition !== 'object' || definition === null || Array.isArray(definition)) return {}
    const registryStatus =
      response.status === 'ACTIVE' || response.status === 'DEPRECATED' ? response.status : undefined
    const registrySources = normalizeSources(response.sources)
    return {
      ...definition,
      ...(registryStatus ? { registryStatus } : {}),
      ...(registrySources ? { registrySources } : {}),
      steps: Array.isArray(definition.steps)
        ? definition.steps.map((step) => {
            const legacyContract = response.legacyContracts?.[step.id]
            return legacyContract ? { ...step, legacyContract } : step
          })
        : undefined,
    }
  }
  return (typeof normalized === 'object' && normalized !== null ? normalized : {}) as FullWorkflowDefinition
}

/** Normalize an HTTP/transport failure into a structured, serializable error. */
export function normalizeError(error: unknown): FactoryApiError {
  if (error instanceof HttpErrorResponse) {
    const body = error.error as {
      error?: { code?: unknown; message?: unknown; details?: unknown }
      code?: unknown
      message?: unknown
      details?: unknown
    } | null
    const envelope = body?.error
    const code =
      typeof envelope?.code === 'string'
        ? envelope.code
        : typeof body?.code === 'string'
          ? body.code
          : `HTTP_${error.status}`
    const message =
      typeof envelope?.message === 'string'
        ? envelope.message
        : typeof body?.message === 'string'
          ? body.message
          : error.message || 'Factory API request failed'
    const detailsRaw = envelope?.details ?? body?.details
    const details =
      typeof detailsRaw === 'object' && detailsRaw !== null && !Array.isArray(detailsRaw)
        ? (detailsRaw as Record<string, unknown>)
        : undefined
    return { code, message, status: error.status, ...(details ? { details } : {}), raw: error }
  }
  if (error instanceof Error) {
    return { code: 'UNKNOWN_ERROR', message: error.message, status: 0, raw: error }
  }
  return { code: 'UNKNOWN_ERROR', message: 'Factory API request failed', status: 0, raw: error }
}
