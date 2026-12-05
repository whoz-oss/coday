import { HttpClient, HttpParams } from '@angular/common/http'
import { Injectable, inject } from '@angular/core'
import { Observable } from 'rxjs'
import { Configuration } from '../lib/configuration'
import type { UsageAggregate } from '../lib/model/usage-aggregate'

/** How the usage leaderboards are ranked. */
export type UsageRankBy = 'TOKENS' | 'COST'

/** Usage of one UTC day (`day` is an ISO date, `2026-09-01`). */
export interface UsageTimelinePoint {
  day: string
  aggregate: UsageAggregate
}

/** One ranked row: `key` is the stable identifier (the filter value), `label` the readable name. */
export interface UsageLeaderboardEntry {
  key: string
  label: string
  aggregate: UsageAggregate
}

/** The top rows of a ranking and the number of further keys that are not listed. */
export interface UsageLeaderboard {
  entries: UsageLeaderboardEntry[]
  otherCount: number
}

/** What a usage dashboard shows for one filter. `users` is absent on the user level, `namespaces` on the namespace level. */
export interface UsageAnalytics {
  from: string
  to: string
  totals: UsageAggregate
  /** Totals of the previous period of the same length, for the trend. */
  previousTotals: UsageAggregate
  activeUsers: number
  timeline: UsageTimelinePoint[]
  users?: UsageLeaderboard
  agents: UsageLeaderboard
  models: UsageLeaderboard
  namespaces?: UsageLeaderboard
}

/**
 * Client of `GET /api/usage-analytics/*`, kept outside the generated files until the next OpenAPI regeneration
 * (`pnpm regen`). The method names and the parameter order are those the generator produces for
 * `UsageAnalyticsController` (required parameters first, then the optional ones in declaration order), so that the UI
 * can switch to `UsageAnalyticsControllerService` by changing the injected class only. Delete this file then.
 */
@Injectable({ providedIn: 'root' })
export class UsageAnalyticsApiService {
  private readonly http = inject(HttpClient)
  private readonly config = inject(Configuration)

  /** Platform level: super-admin only. */
  platformUsageAnalytics(
    from: string,
    to: string,
    agentName?: string,
    modelName?: string,
    namespaceId?: string,
    userId?: string,
    rankBy?: UsageRankBy
  ): Observable<UsageAnalytics> {
    return this.get('/api/usage-analytics/platform', { from, to, agentName, modelName, namespaceId, userId, rankBy })
  }

  /** Namespace level: namespace admin. */
  namespaceUsageAnalytics(
    namespaceId: string,
    from: string,
    to: string,
    agentName?: string,
    modelName?: string,
    userId?: string,
    rankBy?: UsageRankBy
  ): Observable<UsageAnalytics> {
    return this.get(`/api/usage-analytics/namespaces/${encodeURIComponent(namespaceId)}`, {
      from,
      to,
      agentName,
      modelName,
      userId,
      rankBy,
    })
  }

  /** User level: the caller's own usage, whoever the caller is. */
  myUsageAnalytics(
    from: string,
    to: string,
    agentName?: string,
    modelName?: string,
    namespaceId?: string,
    rankBy?: UsageRankBy
  ): Observable<UsageAnalytics> {
    return this.get('/api/usage-analytics/me', { from, to, agentName, modelName, namespaceId, rankBy })
  }

  private get(path: string, query: Record<string, string | undefined>): Observable<UsageAnalytics> {
    let params = new HttpParams()
    for (const [name, value] of Object.entries(query)) {
      if (value !== undefined && value !== null && value !== '') params = params.set(name, value)
    }
    return this.http.get<UsageAnalytics>(`${this.config.basePath}${path}`, { params })
  }
}
