import { IncidentCategory, IncidentStatus, SweepStatus, WatchMode } from './models'

export const STATUS_LABELS: Record<IncidentStatus, string> = {
  DETECTED: 'Detected',
  TICKETED: 'Ticketed',
  FIXING: 'Fixing',
  IN_REVIEW: 'PR in review',
  RESOLVED: 'Resolved',
  MUTED: 'Muted',
  NOT_CODE: 'Not code',
  FAILED: 'Workflow failed',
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
}

export const PHASE_LABELS: Record<string, string> = {
  RECONCILE: 'Reconcile',
  GATHER: 'Gather',
  GATE: 'Gate',
  DEDUPE: 'Dedupe',
  RANK: 'Rank',
  TRIAGE: 'Triage',
  PLAN: 'Plan',
  ACT: 'Act',
  NOTIFY: 'Notify',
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

/** Sweep slot "20260101T1015" → "01/01 10:15" (dd/MM). */
export function slotLabel(slot: string): string {
  const match = /^(\d{4})(\d{2})(\d{2})T(\d{2})(\d{2})$/.exec(slot)
  return match ? `${match[3]}/${match[2]} ${match[4]}:${match[5]}` : slot
}
