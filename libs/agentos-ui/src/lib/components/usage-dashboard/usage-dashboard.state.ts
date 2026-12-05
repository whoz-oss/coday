import { effect, inject, Injectable, signal, untracked } from '@angular/core'
import { UsageAnalytics, UsageAnalyticsControllerService } from '@whoz-oss/agentos-api-client'
import { catchError, EMPTY, Observable, startWith, Subject, switchMap } from 'rxjs'
import { UsageConfigurationService } from '../../services/usage-configuration.service'
import {
  dateRangeToInstants,
  FilterOption,
  filterOptions,
  MAX_RANGE_DAYS,
  presetRange,
  UsageDimension,
  UsageMetric,
} from './usage-dashboard-view'

/** The three levels of the dashboard: the whole platform, one namespace, the current user. */
export type UsageScope = 'platform' | 'namespace' | 'me'

export type UsagePreset = 7 | 30 | 90 | 'custom'

export interface UsageFilters {
  preset: UsagePreset
  /** Inclusive UTC date, `YYYY-MM-DD`. */
  from: string
  /** Inclusive UTC date, `YYYY-MM-DD`. */
  to: string
  /** Empty string = no restriction, for each of the four. */
  agentName: string
  modelName: string
  userId: string
  namespaceId: string
}

const DEFAULT_PRESET = 30
const INVALID_RANGE_MESSAGE = `Select a valid date range (at most ${MAX_RANGE_DAYS} days).`
const FORBIDDEN_MESSAGE = 'You do not have permission to view this usage.'
const FAILED_MESSAGE = 'Could not load usage. Please try again.'

function initialFilters(): UsageFilters {
  return { preset: DEFAULT_PRESET, ...presetRange(DEFAULT_PRESET, new Date()), agentName: '', modelName: '', userId: '', namespaceId: '' }
}

const NO_OPTIONS: Record<UsageDimension, FilterOption[]> = { agent: [], model: [], user: [], namespace: [] }

/**
 * State of one usage dashboard: its filters, the metric it is measured in, the report and what is loading.
 *
 * Not provided in root: each dashboard provides its own instance, so the filters, the loading and the error states never
 * leak from one page to another (same reason as `NamespaceUsageReport`).
 *
 * A newer request cancels the older one, and a failed or reloading dashboard shows no stale report.
 */
@Injectable()
export class UsageDashboardState {
  private readonly api = inject(UsageAnalyticsControllerService)
  readonly configuration = inject(UsageConfigurationService)

  readonly filters = signal<UsageFilters>(initialFilters())
  /** Drives the timeline and the leaderboards, and the `rankBy` the server ranks them with. */
  readonly metric = signal<UsageMetric>('tokens')
  readonly report = signal<UsageAnalytics | null>(null)
  readonly loading = signal(false)
  readonly error = signal<string | null>(null)
  /**
   * What each filter offers: the entries of the leaderboard of its dimension, kept while that very filter narrows the
   * report (the leaderboard then lists only the selected entry).
   */
  readonly options = signal<Record<UsageDimension, FilterOption[]>>(NO_OPTIONS)

  private scope: UsageScope = 'me'
  private namespaceId = ''
  private readonly configured = signal(false)
  private readonly refresh = new Subject<void>()

  constructor() {
    effect((cleanup) => {
      if (!this.configuration.enabled() || !this.configured()) return
      // The request reads the filters: untracked, or every filter change would resubscribe on top of load().
      const subscription = untracked(() =>
        this.refresh
          .pipe(
            startWith(undefined),
            switchMap(() => this.request())
          )
          .subscribe(({ report, requested }) => {
            this.report.set(report)
            this.options.update((current) => this.mergeOptions(current, report, requested))
            this.loading.set(false)
          })
      )
      cleanup(() => subscription.unsubscribe())
    })
  }

  /** Tells the state which dashboard it serves; called once by the component, with its inputs. */
  configure(scope: UsageScope, namespaceId: string | undefined): void {
    this.scope = scope
    this.namespaceId = namespaceId ?? ''
    this.configured.set(true)
  }

  /** Reloads the report with the current filters. */
  load(): void {
    if (!this.configuration.enabled() || !this.configured()) return
    this.refresh.next()
  }

  setPreset(preset: UsagePreset): void {
    if (preset === 'custom') {
      this.filters.update((filters) => ({ ...filters, preset }))
      return
    }
    this.filters.update((filters) => ({ ...filters, preset, ...presetRange(preset, new Date()) }))
    this.load()
  }

  /** A date typed by hand: the period becomes a custom one, and is loaded when both dates make a valid range. */
  setDate(field: 'from' | 'to', value: string): void {
    this.filters.update((filters) => ({ ...filters, preset: 'custom', [field]: value }))
    this.load()
  }

  /** Narrows the report to [key] on [dimension]; an empty key lifts the restriction. */
  setFilter(dimension: UsageDimension, key: string): void {
    const field = FILTER_FIELDS[dimension]
    this.filters.update((filters) => ({ ...filters, [field]: key }))
    this.load()
  }

  setMetric(metric: UsageMetric): void {
    if (metric === this.metric()) return
    this.metric.set(metric)
    this.load()
  }

  private request(): Observable<{ report: UsageAnalytics | null; requested: UsageFilters }> {
    const requested = this.filters()
    this.error.set(null)
    this.report.set(null)
    const range = dateRangeToInstants(requested.from, requested.to)
    if (!range) {
      this.error.set(INVALID_RANGE_MESSAGE)
      this.loading.set(false)
      return EMPTY
    }
    this.loading.set(true)
    return new Observable<{ report: UsageAnalytics | null; requested: UsageFilters }>((subscriber) => {
      const inner = this.call(range, requested)
        .pipe(
          catchError((error) => {
            this.loading.set(false)
            this.error.set(error?.status === 403 ? FORBIDDEN_MESSAGE : FAILED_MESSAGE)
            return EMPTY
          })
        )
        .subscribe({
          next: (report) => subscriber.next({ report, requested }),
          complete: () => subscriber.complete(),
        })
      return () => inner.unsubscribe()
    })
  }

  private call(range: { from: string; to: string }, filters: UsageFilters): Observable<UsageAnalytics> {
    const rankBy = this.metric() === 'cost' ? 'COST' : 'TOKENS'
    const agentName = filters.agentName || undefined
    const modelName = filters.modelName || undefined
    const userId = filters.userId || undefined
    const namespaceId = filters.namespaceId || undefined
    switch (this.scope) {
      case 'platform':
        return this.api.platformUsageAnalytics(range.from, range.to, agentName, modelName, namespaceId, userId, rankBy)
      case 'namespace':
        return this.api.namespaceUsageAnalytics(this.namespaceId, range.from, range.to, agentName, modelName, userId, rankBy)
      case 'me':
        return this.api.myUsageAnalytics(range.from, range.to, agentName, modelName, namespaceId, rankBy)
    }
  }

  private mergeOptions(
    current: Record<UsageDimension, FilterOption[]>,
    report: UsageAnalytics | null,
    requested: UsageFilters
  ): Record<UsageDimension, FilterOption[]> {
    if (!report) return current
    const next = { ...current }
    // A dimension that is not narrowed lists everything the period holds: refresh its choices from the report.
    if (!requested.agentName) next.agent = filterOptions(report.agents, '', 'agent')
    if (!requested.modelName) next.model = filterOptions(report.models, '', 'model')
    if (!requested.userId) next.user = filterOptions(report.users, '', 'user')
    if (!requested.namespaceId) next.namespace = filterOptions(report.namespaces, '', 'namespace')
    return next
  }
}

const FILTER_FIELDS: Record<UsageDimension, 'agentName' | 'modelName' | 'userId' | 'namespaceId'> = {
  agent: 'agentName',
  model: 'modelName',
  user: 'userId',
  namespace: 'namespaceId',
}
