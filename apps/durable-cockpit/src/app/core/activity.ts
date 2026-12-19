/**
 * The activity figures of durable-service (`/api/durable/activity`, docs/activity-metrics-design.md) and the pure
 * helpers the Activity page formats them with. A figure the service could not read is `null`: shown as a dash, never
 * as zero.
 */

export type RunOutcome = 'PULL_REQUEST' | 'FAILED' | 'CANCELLED' | 'COMPLETED'

export interface FailureGroup {
  cause: string
  runs: number
  costUsd: number
}

export interface StageStat {
  stage: string
  label: string
  medianMs: number | null
  p90Ms: number | null
  count: number
  /** Items in this stage right now; null where the service cannot count them. */
  wip?: number | null
}

/** One finding of the bottleneck view, computed by a fixed rule on the service. */
export interface Finding {
  kind: 'SLOWER_STAGE' | 'COSTLY_FAILURE' | 'HUMAN_WAIT'
  title: string
  detail: string
  runs: number
  stage: string | null
}

export interface Bottlenecks {
  from: string
  to: string
  findings: Finding[]
  notEnoughData: string[]
}

export interface FunnelLoss {
  reason: string
  count: number
}

export interface FunnelStep {
  step: string
  label: string
  count: number
  losses: FunnelLoss[]
  inProgress: number
}

export interface Quality {
  itemsWithRuns: number
  prFirstAttempt: number
  prAfterRetry: number
  failedOnly: number
  reopened: number
  reviewRoundsMedian: number | null
}

/** Supervisor cost is not measured by durable: always null. */
export interface CostSplit {
  factoryRunsUsd: number
  factoryRunsKnown: number
  judgeUsd: number | null
  judgeCalls: number | null
  supervisorUsd: number | null
  failedRunsUsd: number
}

export interface ActivityPeriod {
  from: string
  to: string
  runs: number
  byOutcome: Partial<Record<RunOutcome, number>>
  launchedByDurable: number
  pullRequests: number
  ticketsCreated: number
  agentActiveMedianMs: number | null
  humanWaitMedianMs: number | null
  timingKnown: number
  costUsd: number
  costKnown: number
  costPerPullRequest: number | null
  topFailures: FailureGroup[]
  incomplete: number
  pullRequestsMerged: number
  pullRequestsAbandoned: number
  pullRequestsOpen: number
  mergedWithoutHumanCommit: number
  mergedCommitsKnown: number
  prToFirstReviewMedianMs: number | null
  prToMergeMedianMs: number | null
  endToEndMedianMs: number | null
  stages: StageStat[]
  funnel?: FunnelStep[]
  quality?: Quality | null
  costSplit?: CostSplit | null
}

export interface WeekPoint {
  from: string
  runs: number
  failed: number
  pullRequests: number
  merged: number
  costUsd: number
  costKnown: number
}

/** One frozen run record, as much of it as the page shows. */
export interface RunRecord {
  key: string
  workflowType: string | null
  origin: 'DURABLE' | 'FACTORY'
  jiraKey: string | null
  runEndedAt: string | null
  outcome: RunOutcome
  agentActiveMs: number | null
  humanWaitMs: number | null
  costUsd: number | null
  failureCause: string | null
  pullRequestUrl: string | null
  merged: boolean | null
  prClosedAt: string | null
  missing: string[]
}

export type CockpitRole = 'OPERATOR' | 'VIEWER'

export interface Me {
  identity: string | null
  role: CockpitRole
}

export const NO_FIGURE = '—'

/** `42 s`, `12 min`, `3 h 05`, `2 d 4 h`: the precision a reader needs, no more. */
export function formatDuration(ms: number | null | undefined): string {
  if (ms === null || ms === undefined || !Number.isFinite(ms) || ms < 0) return NO_FIGURE
  const s = Math.round(ms / 1000)
  if (s < 60) return `${s} s`
  const min = Math.round(s / 60)
  if (min < 60) return `${min} min`
  const h = Math.floor(min / 60)
  if (h < 48) return `${h} h ${String(min % 60).padStart(2, '0')}`
  const d = Math.floor(h / 24)
  return `${d} d ${h % 24} h`
}

/** `$12.40`; `≥ $12.40` when some costs are unknown (the total is then a lower bound). */
export function formatUsd(value: number | null | undefined, known?: number, total?: number): string {
  if (value === null || value === undefined || !Number.isFinite(value)) return NO_FIGURE
  const text = `$${value.toFixed(2)}`
  return known !== undefined && total !== undefined && known < total ? `≥ ${text}` : text
}

/** `3 / 10 (30 %)`, or a dash when there is nothing to divide by. */
export function share(part: number, whole: number): string {
  if (!whole) return NO_FIGURE
  return `${part} / ${whole} (${Math.round((part * 100) / whole)} %)`
}

/** The ISO dates (UTC, `to` excluded) of the last [days] days, today included. */
export function lastDays(days: number, now: Date = new Date()): { from: string; to: string } {
  const end = new Date(Date.UTC(now.getUTCFullYear(), now.getUTCMonth(), now.getUTCDate() + 1))
  const start = new Date(end.getTime() - days * 86_400_000)
  return { from: start.toISOString().slice(0, 10), to: end.toISOString().slice(0, 10) }
}

/** `14 Dec`, the Monday a week starts on (en-GB, UTC). */
export function weekLabel(iso: string): string {
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return NO_FIGURE
  return new Intl.DateTimeFormat('en-GB', { day: 'numeric', month: 'short', timeZone: 'UTC' }).format(d)
}

/** Width in % of [value] against [max], for a bar that starts at zero; 0 when unknown. */
export function barPercent(value: number | null | undefined, max: number): number {
  if (value === null || value === undefined || !(max > 0) || value <= 0) return 0
  return Math.min(100, (value * 100) / max)
}

export const OUTCOME_LABELS: Record<RunOutcome, string> = {
  PULL_REQUEST: 'Pull request',
  FAILED: 'Failed',
  CANCELLED: 'Cancelled',
  COMPLETED: 'Completed',
}
