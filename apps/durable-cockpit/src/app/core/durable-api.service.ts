import { HttpClient, HttpErrorResponse, HttpParams } from '@angular/common/http'
import { Injectable, inject } from '@angular/core'
import { Observable, Subject, catchError, map, of, tap, throwError } from 'rxjs'
import { ActivityPeriod, Bottlenecks, Me, RunRecord, WeekPoint } from './activity'
import {
  FALLBACK_SOURCE_KINDS,
  detectKind,
  fromDatadogInspection,
  normalizeInspect,
  normalizeSourceKinds,
} from './inspect'
import {
  AdminSettingsView,
  AgentOption,
  AuthorizationStart,
  CategoryBreakdown,
  FeedbackQuality,
  SetupView,
  ConfigChangeReport,
  ConnectionsView,
  DashboardInspection,
  FactoryWorkstreamOption,
  DetectResult,
  DurableSettings,
  Incident,
  IncidentCategory,
  IncidentStatus,
  InspectResult,
  KIND_DATADOG,
  ModuleManifest,
  NamespaceOption,
  SourceKind,
  SourceKindInfo,
  SequencingAck,
  SupervisorFeed,
  SupervisorMessageResult,
  SweepView,
  ToolDescription,
  ToolResult,
  Watch,
  WatchInput,
  WatchSummary,
  WorkflowTypeOption,
} from './models'

const BASE = '/api/durable'

function isNotFound(error: unknown): boolean {
  return error instanceof HttpErrorResponse && error.status === 404
}

/**
 * A POST on a route the service does not have yet: 404, or 405 when the service's static resource handler answers
 * instead (it only accepts GET).
 */
function isMissingRoute(error: unknown): boolean {
  return error instanceof HttpErrorResponse && (error.status === 404 || error.status === 405)
}

/** Thin HTTP client of durable-service's cockpit API. */
@Injectable({ providedIn: 'root' })
export class DurableApiService {
  private readonly http = inject(HttpClient)

  /** Whether POST /inspect exists: unknown until tried once, then remembered for the page. */
  private genericInspect: boolean | null = null

  private readonly settingsSavedSubject = new Subject<void>()
  /** Emits each time the Admin settings were saved: what the topbar shows of the configuration (GET /module) is then stale. */
  readonly settingsSaved$ = this.settingsSavedSubject.asObservable()

  module(): Observable<ModuleManifest> {
    return this.http.get<ModuleManifest>(`${BASE}/module`)
  }

  /** The source types the service can read. A service that predates the endpoint (404) only reads Datadog. */
  sourceKinds(): Observable<SourceKindInfo[]> {
    return this.http.get<unknown>(`${BASE}/source-kinds`).pipe(
      map(normalizeSourceKinds),
      catchError((e) => (isNotFound(e) ? of(FALLBACK_SOURCE_KINDS) : throwError(() => e)))
    )
  }

  /**
   * The type of a pasted address, by the service (`POST /detect`). A service that does not have the endpoint yet (or
   * does not answer) leaves it to the local guess of `detectKind`.
   */
  detect(url: string): Observable<DetectResult> {
    return this.http.post<Partial<DetectResult>>(`${BASE}/detect`, { url }).pipe(
      map((r) => ({ kind: r?.kind ?? null, label: r?.label ?? null })),
      catchError(() => of({ kind: detectKind(url), label: null }))
    )
  }

  /**
   * What a pasted URL (or JQL) offers. `kind` is only sent when the user forced it: otherwise the service detects it
   * and answers it in `origin.kind`. A service that has no generic inspect yet only reads Datadog dashboards, through
   * its former endpoint.
   */
  inspect(kind: SourceKind | undefined, url: string, namespaceId: string): Observable<InspectResult> {
    const body = kind ? { kind, url, namespaceId } : { url, namespaceId }
    const generic$ = this.http
      .post<Partial<InspectResult>>(`${BASE}/inspect`, body)
      .pipe(map((result) => normalizeInspect(result, kind)))
    if ((kind ?? detectKind(url)) !== KIND_DATADOG) return generic$

    const legacy$ = this.http
      .post<DashboardInspection>(`${BASE}/datadog/inspect`, { dashboard: url, namespaceId })
      .pipe(map(fromDatadogInspection))
    if (this.genericInspect === false) return legacy$
    return generic$.pipe(
      tap(() => (this.genericInspect = true)),
      catchError((e) => {
        if (!isMissingRoute(e)) return throwError(() => e)
        this.genericInspect = false
        return legacy$
      })
    )
  }

  /** The AgentOS namespaces the user can read, by name. Empty when AgentOS cannot be read: the forms then keep a text field. */
  namespaces(): Observable<NamespaceOption[]> {
    return this.http.get<NamespaceOption[]>(`${BASE}/agentos/namespaces`).pipe(catchError(() => of([])))
  }

  /** The agents of an AgentOS namespace, by name. Empty when AgentOS cannot be read. */
  agents(namespaceId: string): Observable<AgentOption[]> {
    return this.http
      .get<AgentOption[]>(`${BASE}/agentos/agents`, { params: { namespaceId } })
      .pipe(catchError(() => of([])))
  }

  /** The workflow types registered in Factory, to pick the one a watch starts. Empty when Factory cannot be read: the form then keeps a text field. */
  workflowTypes(): Observable<WorkflowTypeOption[]> {
    return this.http.get<WorkflowTypeOption[]>(`${BASE}/factory/workflow-types`).pipe(catchError(() => of([])))
  }

  /**
   * The Factory workstreams the user may read (the server decides it, per namespace), for the optional filter of a Factory executions watch.
   * Empty when Factory or the authorization cannot be read: the form then keeps a text field, and the server checks what is typed anyway.
   */
  factoryWorkstreams(): Observable<FactoryWorkstreamOption[]> {
    return this.http.get<FactoryWorkstreamOption[]>(`${BASE}/factory/workstreams`).pipe(catchError(() => of([])))
  }

  adminSettings(): Observable<AdminSettingsView> {
    return this.http.get<AdminSettingsView>(`${BASE}/admin/settings`)
  }

  /** Saves the settings; `settingsSaved$` fires once the service accepted them (a refused one, 400, does not). */
  updateAdminSettings(settings: DurableSettings): Observable<AdminSettingsView> {
    return this.http
      .put<AdminSettingsView>(`${BASE}/admin/settings`, settings)
      .pipe(tap(() => this.settingsSavedSubject.next()))
  }

  connections(namespaceId: string): Observable<ConnectionsView> {
    return this.http.get<ConnectionsView>(`${BASE}/connections`, { params: { namespaceId } })
  }

  authorize(integration: string, namespaceId: string): Observable<AuthorizationStart> {
    return this.http.post<AuthorizationStart>(`${BASE}/connections/${encodeURIComponent(integration)}/authorize`, {
      namespaceId,
    })
  }

  connectionTools(integration: string, namespaceId: string): Observable<ToolDescription[]> {
    return this.http.get<ToolDescription[]>(`${BASE}/connections/${encodeURIComponent(integration)}/tools`, {
      params: { namespaceId },
    })
  }

  probe(namespaceId: string, tool: string, payload: Record<string, unknown>): Observable<ToolResult> {
    return this.http.post<ToolResult>(`${BASE}/connections/probe`, { namespaceId, tool, payload })
  }

  watches(): Observable<WatchSummary[]> {
    return this.http.get<WatchSummary[]>(`${BASE}/watches`)
  }

  watch(id: string): Observable<WatchSummary> {
    return this.http.get<WatchSummary>(`${BASE}/watches/${id}`)
  }

  create(input: WatchInput): Observable<Watch> {
    return this.http.post<Watch>(`${BASE}/watches`, input)
  }

  update(id: string, input: WatchInput): Observable<Watch> {
    return this.http.put<Watch>(`${BASE}/watches/${id}`, input)
  }

  delete(id: string): Observable<void> {
    return this.http.delete<void>(`${BASE}/watches/${id}`)
  }

  start(id: string): Observable<Watch> {
    return this.http.post<Watch>(`${BASE}/watches/${id}/start`, {})
  }

  /** A Slack feedback watch leaves the preview and answers for real, from now on. */
  goLive(id: string): Observable<Watch> {
    return this.http.post<Watch>(`${BASE}/watches/${id}/go-live`, {})
  }

  stop(id: string): Observable<Watch> {
    return this.http.post<Watch>(`${BASE}/watches/${id}/stop`, {})
  }

  refreshSources(id: string): Observable<Watch> {
    return this.http.post<Watch>(`${BASE}/watches/${id}/refresh-sources`, {})
  }

  sweepNow(id: string): Observable<SweepView> {
    return this.http.post<SweepView>(`${BASE}/watches/${id}/sweeps`, {})
  }

  sweeps(watchId: string, limit = 50): Observable<SweepView[]> {
    return this.http.get<SweepView[]>(`${BASE}/watches/${watchId}/sweeps`, { params: { limit } })
  }

  sweep(id: string): Observable<SweepView> {
    return this.http.get<SweepView>(`${BASE}/sweeps/${id}`)
  }

  incidents(
    watchId: string,
    filters: { status?: IncidentStatus[]; category?: IncidentCategory[]; criticalOnly?: boolean } = {}
  ): Observable<Incident[]> {
    let params = new HttpParams()
    filters.status?.forEach((s) => (params = params.append('status', s)))
    filters.category?.forEach((c) => (params = params.append('category', c)))
    if (filters.criticalOnly) params = params.set('criticalOnly', true)
    return this.http.get<Incident[]>(`${BASE}/watches/${watchId}/incidents`, { params })
  }

  /** "Ready to run?": what the watch needs against what exists for its owner (AgentOS grants, agents, workflows, judge, Slack). */
  setup(watchId: string): Observable<SetupView> {
    return this.http.get<SetupView>(`${BASE}/watches/${watchId}/setup`)
  }

  feedbackQuality(watchId: string): Observable<FeedbackQuality> {
    return this.http.get<FeedbackQuality>(`${BASE}/watches/${watchId}/feedback-quality`)
  }

  categories(watchId: string): Observable<CategoryBreakdown> {
    return this.http.get<CategoryBreakdown>(`${BASE}/watches/${watchId}/categories`)
  }

  incident(id: string): Observable<Incident> {
    return this.http.get<Incident>(`${BASE}/incidents/${id}`)
  }

  incidentAction(id: string, action: 'mute' | 'reopen' | 'resolve'): Observable<Incident> {
    return this.http.post<Incident>(`${BASE}/incidents/${id}/${action}`, {})
  }

  /** Declares the PR by hand while the factory delivery adapter is a stub. */
  declarePullRequest(id: string, url: string, number?: number): Observable<Incident> {
    return this.http.post<Incident>(`${BASE}/incidents/${id}/pull-request`, { url, number })
  }

  /** The Agent drawer: what the supervisor did, what it asks, and the conversation (of one watch, or of every watch in mode Fix). */
  supervisor(watchId?: string): Observable<SupervisorFeed> {
    const params = watchId ? new HttpParams().set('watchId', watchId) : new HttpParams()
    return this.http.get<SupervisorFeed>(`${BASE}/supervisor`, { params })
  }

  sendSupervisorMessage(
    content: string,
    watchId?: string,
    whenBusy: 'follow-up' | 'interrupt' = 'follow-up',
    answerToEventId?: string
  ): Observable<SupervisorMessageResult> {
    return this.http.post<SupervisorMessageResult>(`${BASE}/supervisor/messages`, {
      watchId,
      content,
      whenBusy,
      ...(answerToEventId ? { answerToEventId } : {}),
    })
  }

  updateSupervisorModel(modelName: string, watchId?: string): Observable<{ modelName: string }> {
    return this.http.post<{ modelName: string }>(`${BASE}/supervisor/model`, { watchId, modelName })
  }

  /** Answers a `THE AGENT ASKS` card: SEQUENCE / PARALLEL / MUTE (HOLD is accepted for SEQUENCE). */
  answerSupervisorQuestion(incidentId: string, choice: string): Observable<SequencingAck> {
    return this.http.post<SequencingAck>(`${BASE}/supervisor/questions/${incidentId}/answer`, { choice })
  }

  /** Applies a frozen AgentOS configuration plan (`AGENTOS_CONFIG__propose`) shown in the supervisor drawer. */
  applySupervisorConfigChange(
    questionId: string,
    expectedPlanHash: string,
    secrets: Record<string, string>,
    watchId?: string
  ): Observable<ConfigChangeReport> {
    return this.http.post<ConfigChangeReport>(`${BASE}/supervisor/config-changes/${questionId}/apply`, {
      watchId,
      expectedPlanHash,
      secrets,
    })
  }

  /** Rejects a frozen AgentOS configuration plan (`AGENTOS_CONFIG__propose`) shown in the supervisor drawer. */
  rejectSupervisorConfigChange(questionId: string, comment?: string, watchId?: string): Observable<void> {
    return this.http.post<void>(`${BASE}/supervisor/config-changes/${questionId}/reject`, {
      watchId,
      ...(comment?.trim() ? { comment: comment.trim() } : {}),
    })
  }

  /** Who the service sees behind the proxy, and whether it is a read-only viewer (management). */
  me(): Observable<Me> {
    return this.http.get<Me>(`${BASE}/me`)
  }

  /** The figures of a period; [from] and [to] are ISO dates (UTC, `to` excluded). */
  activitySummary(from: string, to: string): Observable<ActivityPeriod> {
    return this.http.get<ActivityPeriod>(`${BASE}/activity/summary`, { params: { from, to } })
  }

  /** The last [weeks] ISO weeks, oldest first. */
  activityWeekly(weeks: number): Observable<WeekPoint[]> {
    return this.http.get<WeekPoint[]>(`${BASE}/activity/weekly`, { params: { weeks } })
  }

  /** At most three findings over the last four weeks, by fixed rules. */
  activityBottlenecks(): Observable<Bottlenecks> {
    return this.http.get<Bottlenecks>(`${BASE}/activity/bottlenecks`)
  }

  activityRuns(from: string, to: string): Observable<RunRecord[]> {
    return this.http.get<RunRecord[]>(`${BASE}/activity/runs`, { params: { from, to } })
  }

  /** The weekly digest as it would be posted (plain text); posts nothing. */
  activityDigest(): Observable<string> {
    return this.http.get(`${BASE}/activity/digest`, { responseType: 'text' })
  }

  /** The CSV export of a period, for a plain download link. */
  activityCsvUrl(from: string, to: string): string {
    return `${BASE}/activity/runs.csv?from=${encodeURIComponent(from)}&to=${encodeURIComponent(to)}`
  }

  /** Makes an item wait for others to merge; an empty list releases it. */
  sequence(incidentId: string, waitFor: string[]): Observable<SequencingAck> {
    return this.http.post<SequencingAck>(`${BASE}/incidents/${incidentId}/sequence`, { waitFor })
  }
}

/** A readable message out of an API error (durable-service answers {error, message}). */
export function errorMessage(error: unknown): string {
  if (error instanceof HttpErrorResponse) {
    const body = error.error as { message?: string; error?: string } | null
    return body?.message ?? body?.error ?? error.message
  }
  return error instanceof Error ? error.message : String(error)
}
