import { IncidentCategory, IncidentStatus, SweepStatus, WatchMode } from './models'

export const STATUS_LABELS: Record<IncidentStatus, string> = {
  DETECTED: 'Détecté',
  TICKETED: 'Ticket créé',
  FIXING: 'Correction en cours',
  IN_REVIEW: 'PR en review',
  RESOLVED: 'Résolu',
  MUTED: 'En sourdine',
  NOT_CODE: 'Hors code',
  FAILED: 'Échec workflow',
}

export const CATEGORY_LABELS: Record<IncidentCategory, string> = {
  CODE: 'Code',
  INFRA: 'Infra',
  THIRD_PARTY: 'Prestataire',
  NOISE: 'Bruit',
  UNKNOWN: 'Non trié',
}

export const SWEEP_LABELS: Record<SweepStatus, string> = {
  RUNNING: 'En cours',
  COMPLETED: 'Terminé',
  STALLED: 'Bloqué',
  FAILED: 'Échec',
}

export const MODE_LABELS: Record<WatchMode, string> = {
  ALERT: 'Alerte Slack seule',
  TICKET: 'Alerte + ticket Jira',
  FIX: 'Alerte + ticket + workflow factory',
}

export const PHASE_LABELS: Record<string, string> = {
  RECONCILE: 'Réconciliation',
  GATHER: 'Collecte',
  GATE: 'Filtre',
  DEDUPE: 'Dédoublonnage',
  RANK: 'Classement',
  TRIAGE: 'Tri',
  PLAN: 'Plan',
  NOTIFY: 'Notification',
}

/** "il y a 5 min" style relative time. */
export function relativeTime(iso: string | undefined, now: Date = new Date()): string {
  if (!iso) return '—'
  const seconds = Math.round((now.getTime() - new Date(iso).getTime()) / 1000)
  if (seconds < 0) return 'à venir'
  if (seconds < 60) return "à l'instant"
  const minutes = Math.round(seconds / 60)
  if (minutes < 60) return `il y a ${minutes} min`
  const hours = Math.round(minutes / 60)
  if (hours < 48) return `il y a ${hours} h`
  return `il y a ${Math.round(hours / 24)} j`
}

/** Datadog slot "20260101T1015" → "01/01 10:15". */
export function slotLabel(slot: string): string {
  const match = /^(\d{4})(\d{2})(\d{2})T(\d{2})(\d{2})$/.exec(slot)
  return match ? `${match[3]}/${match[2]} ${match[4]}:${match[5]}` : slot
}
