import { IncidentCategory, IncidentStatus, SourceKind, SweepStatus, WatchMode } from './models'
import type { DiagnosisClass, DiagnosisPhase, FailureResponse, TicketPhase } from './models'
import { NO_TIME, formatInstantShort } from './time'

export const STATUS_LABELS: Record<IncidentStatus, string> = {
  DETECTED: 'Detected',
  TICKETED: 'Ticketed',
  FIXING: 'Fixing',
  IN_REVIEW: 'PR in review',
  RESOLVED: 'Resolved',
  MUTED: 'Ignored',
  NOT_CODE: 'Not code',
  FAILED: 'Workflow failed',
  BLOCKED: 'Blocked',
  DONE: 'Done',
  NEEDS_INFO: 'Needs info',
  BASELINE: 'Already there at start',
}

/** Status of an item in the watch, for the sources that are not logs: what it means for a ticket / issue / run. */
const SOURCE_STATUS_LABELS: Partial<Record<IncidentStatus, string>> = {
  DETECTED: 'Ready',
  TICKETED: 'Ready to start',
  FIXING: 'Factory running',
  IN_REVIEW: 'PR in review',
  NEEDS_INFO: 'Needs info',
  BLOCKED: 'Blocked',
  RESOLVED: 'Resolved',
  DONE: 'Done',
  FAILED: 'Workflow failed',
  BASELINE: 'Ignored (not ready)',
}

/**
 * Label of the status of an item inside its watch, according to what the watch reads. Logs (and an unknown kind) keep
 * the historical labels; a ticket / issue / run is described by what it means for it. A MUTED item says why when its
 * last history note ([lastNote]) tells.
 */
export function watchStatusLabel(status: IncidentStatus, kind?: SourceKind, lastNote?: string): string {
  if (!kind || kind === 'DATADOG_LOGS') return STATUS_LABELS[status]
  if (status === 'MUTED') {
    if (lastNote === 'left the source') return 'Left filter'
    if (lastNote?.startsWith('not a bug')) return 'Not a bug'
    return 'Ignored'
  }
  // A CI run or a Factory execution has no readiness to wait for: BASELINE is history (a failure present at the first check of an opt-in baseline), not a "not ready" item.
  if (status === 'BASELINE' && (kind === 'FACTORY_RUNS' || kind === 'GITHUB_ACTIONS')) return 'History (not treated)'
  // A feedback message is only read and triaged for now: nothing is ready to be done with it.
  if (status === 'DETECTED' && kind === 'SLACK_CHANNEL') return 'New'
  // A Factory execution that completed is only that (the source says it ended well): no repair is confirmed by it.
  if (status === 'RESOLVED' && kind === 'FACTORY_RUNS') return 'Completed'
  return SOURCE_STATUS_LABELS[status] ?? STATUS_LABELS[status] ?? status
}

export const CATEGORY_LABELS: Record<IncidentCategory, string> = {
  CODE: 'Code',
  INFRA: 'Infra',
  THIRD_PARTY: 'Third party',
  NOISE: 'Noise',
  UNKNOWN: 'Untriaged',
}

export const SWEEP_LABELS: Record<SweepStatus, string> = {
  RUNNING: 'Running',
  COMPLETED: 'Completed',
  STALLED: 'Stalled',
  FAILED: 'Failed',
}

export const MODE_LABELS: Record<WatchMode, string> = {
  ALERT: 'Slack alert only',
  TICKET: 'Alert + Jira ticket',
  FIX: 'Alert + ticket + factory workflow',
}

export const ACTION_LABELS: Record<string, string> = {
  CREATE_TICKET: 'Jira ticket',
  START_WORKFLOW: 'Factory workflow',
  COMMENT_TICKET: 'Jira comment',
  TRANSITION_TICKET: 'Jira transition',
  REQUEST_RETRY: 'Factory retry',
  NOTIFY: 'Slack notification',
  DIAGNOSE_FAILURE: 'Failure analysis',
  ROUTE_FEEDBACK: 'Feedback handed over',
}

export const FAILURE_RESPONSE_LABELS: Record<FailureResponse, string> = {
  ALERT_ONLY: 'Slack alert only',
  DIAGNOSE: 'Architect analysis, summary on Slack',
  DIAGNOSE_AND_TICKET: 'Architect analysis, Jira ticket if technical, summary on Slack',
}

export const DIAGNOSIS_PHASE_LABELS: Record<DiagnosisPhase, string> = {
  QUEUED: 'Queued',
  STARTING: 'Starting',
  ANALYSING: 'Architect analysing',
  DIAGNOSED: 'Diagnosed',
  UNAVAILABLE: 'Analysis unavailable',
}

export const DIAGNOSIS_CLASS_LABELS: Record<DiagnosisClass, string> = {
  TECHNICAL: 'Technical issue',
  NON_TECHNICAL: 'Not a technical issue',
  UNCERTAIN: 'Undetermined',
}

export const TICKET_PHASE_LABELS: Record<TicketPhase, string> = {
  NONE: 'No ticket',
  PENDING: 'Ticket pending',
  UNCERTAIN: 'Ticket unconfirmed',
  CREATED: 'Ticket created',
  FAILED: 'Ticket failed',
}

export const PHASE_LABELS: Record<string, string> = {
  RECONCILE: 'Reconcile',
  GATHER: 'Gather',
  GATE: 'Gate',
  DEDUPE: 'Dedupe',
  RANK: 'Rank',
  TRIAGE: 'Sorting',
  PLAN: 'Plan',
  ACT: 'Act',
  NOTIFY: 'Notify',
}

const SOURCE_KIND_LABELS: Record<string, string> = {
  DATADOG_LOGS: 'Datadog logs',
  JIRA: 'Jira tickets',
  TESTRAIL: 'TestRail cases',
  FACTORY_RUNS: 'Factory executions',
  KIBANA: 'Kibana logs',
  GITHUB_ISSUES: 'GitHub issues',
  GITHUB_ACTIONS: 'GitHub Actions runs',
  SLACK_CHANNEL: 'Slack feedback',
}

/** Material icon of each source kind (the icon font is loaded in index.html, as in Coday). */
const SOURCE_KIND_ICONS: Record<string, string> = {
  DATADOG_LOGS: 'receipt_long',
  JIRA: 'confirmation_number',
  TESTRAIL: 'fact_check',
  FACTORY_RUNS: 'precision_manufacturing',
  KIBANA: 'manage_search',
  GITHUB_ISSUES: 'bug_report',
  GITHUB_ACTIONS: 'play_circle',
  SLACK_CHANNEL: 'forum',
}

/** Readable name of a source kind; an unknown kind is shown as sent ("MY_KIND" → "My kind"). */
export function sourceKindLabel(kind: SourceKind): string {
  const known = SOURCE_KIND_LABELS[kind]
  if (known) return known
  const words = kind.toLowerCase().replace(/_/g, ' ')
  return words.charAt(0).toUpperCase() + words.slice(1)
}

export function sourceKindIcon(kind: SourceKind): string {
  return SOURCE_KIND_ICONS[kind] ?? 'dataset'
}

/** "5 min ago" style relative time. */
export function relativeTime(iso: string | undefined, now: Date = new Date()): string {
  if (!iso) return '—'
  const seconds = Math.round((now.getTime() - new Date(iso).getTime()) / 1000)
  if (seconds < 0) return 'upcoming'
  if (seconds < 60) return 'just now'
  const minutes = Math.round(seconds / 60)
  if (minutes < 60) return `${minutes} min ago`
  const hours = Math.round(minutes / 60)
  if (hours < 48) return `${hours} h ago`
  return `${Math.round(hours / 24)} d ago`
}

/**
 * Sweep slot "20260101T1015" (the service names a slot after its start in UTC) → "01/01 10:15 UTC", read in the time
 * zone of the browser (or in [timeZone], an IANA name): "01/01 11:15 GMT+1" in Paris in winter. A slot that is not of
 * that shape is returned as it is.
 */
export function slotLabel(slot: string, timeZone?: string): string {
  const match = /^(\d{4})(\d{2})(\d{2})T(\d{2})(\d{2})$/.exec(slot)
  if (!match) return slot
  const label = formatInstantShort(`${match[1]}-${match[2]}-${match[3]}T${match[4]}:${match[5]}:00Z`, timeZone)
  return label === NO_TIME ? slot : label
}
