import { HttpClient, HttpErrorResponse, HttpParams } from '@angular/common/http'
import { Injectable, inject } from '@angular/core'
import { Observable } from 'rxjs'
import {
  AuthorizationStart,
  CategoryBreakdown,
  ConnectionsView,
  DashboardInspection,
  Incident,
  IncidentCategory,
  IncidentStatus,
  ModuleManifest,
  SweepView,
  ToolDescription,
  ToolResult,
  Watch,
  WatchInput,
  WatchSummary,
} from './models'

const BASE = '/api/durable'

/** Thin HTTP client of durable-service's cockpit API. */
@Injectable({ providedIn: 'root' })
export class DurableApiService {
  private readonly http = inject(HttpClient)

  module(): Observable<ModuleManifest> {
    return this.http.get<ModuleManifest>(`${BASE}/module`)
  }

  inspect(dashboard: string, namespaceId: string): Observable<DashboardInspection> {
    return this.http.post<DashboardInspection>(`${BASE}/datadog/inspect`, { dashboard, namespaceId })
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
}

/** A readable message out of an API error (durable-service answers {error, message}). */
export function errorMessage(error: unknown): string {
  if (error instanceof HttpErrorResponse) {
    const body = error.error as { message?: string; error?: string } | null
    return body?.message ?? body?.error ?? error.message
  }
  return error instanceof Error ? error.message : String(error)
}
