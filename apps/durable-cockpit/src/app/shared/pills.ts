import { ChangeDetectionStrategy, Component, computed, input } from '@angular/core'
import { TagComponent } from '@whoz-oss/design-system'
import { sourceKindIcon, sourceKindLabel, watchStatusLabel, CATEGORY_LABELS, SWEEP_LABELS } from '../core/labels'
import { IncidentCategory, IncidentStatus, SourceKind, SweepStatus } from '../core/models'
import type { FactoryProcessing } from '../core/items'

/**
 * Semantic tones of the Coday contract, drawn by `.dc-status` (styles.scss, built on ds.status-tag):
 * ok = success, warn = warning, bad = error, info = accent. '' = neutral.
 */
export type StatusTone = 'ok' | 'warn' | 'bad' | 'info' | ''

/** Class of a status tag for a tone. */
export function statusClass(tone: StatusTone): string {
  return tone ? `dc-status dc-status--${tone}` : 'dc-status'
}

const INCIDENT_TONE: Record<IncidentStatus, StatusTone> = {
  DETECTED: 'warn',
  TICKETED: 'info',
  FIXING: 'info',
  IN_REVIEW: 'info',
  RESOLVED: 'ok',
  MUTED: '',
  NOT_CODE: '',
  FAILED: 'bad',
  BLOCKED: 'warn',
  DONE: 'ok',
  NEEDS_INFO: 'warn',
  BASELINE: '',
}

const READY_SOURCE_STATUSES = [
  'ready',
  'ready for dev',
  'ready for development',
  'ready for fix',
  'ready to dev',
  'prêt',
  'pret',
]
const ACTIVE_SOURCE_STATUSES = ['in progress', 'en cours', 'technical review', 'in review', 'review']

const FR_TO_EN_STATUS: Record<string, string> = {
  prêt: 'Ready',
  pret: 'Ready',
  'à faire': 'To Do',
  'a faire': 'To Do',
  ouvert: 'Open',
  nouveau: 'New',
  'en cours': 'In Progress',
  'en revue': 'In Review',
  'revue technique': 'Technical Review',
  bloqué: 'Blocked',
  bloque: 'Blocked',
  'en attente': 'Waiting',
  résolu: 'Resolved',
  resolu: 'Resolved',
  terminé: 'Done',
  termine: 'Done',
  fermé: 'Closed',
  ferme: 'Closed',
  annulé: 'Cancelled',
  annule: 'Cancelled',
}

/**
 * Translates common French Jira status names to English so the cockpit displays ticket statuses consistently in English.
 */
export function sourceStatusLabel(status: string): string {
  const trimmed = status.trim()
  return FR_TO_EN_STATUS[trimmed.toLowerCase()] ?? trimmed
}

/**
 * Tone of the status an item has in its source system (Jira...): a ready ticket stands out, one being worked on is
 * informative, anything else (done, closed, to do...) is neutral.
 */
export function sourceStatusTone(status: string): StatusTone {
  const normalized = sourceStatusLabel(status).toLowerCase()
  if (READY_SOURCE_STATUSES.includes(normalized)) return 'ok'
  if (ACTIVE_SOURCE_STATUSES.includes(normalized)) return 'info'
  return ''
}

const SWEEP_TONE: Record<SweepStatus, StatusTone> = { RUNNING: 'info', COMPLETED: 'ok', STALLED: 'warn', FAILED: 'bad' }

@Component({
  selector: 'dc-incident-status',
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `<span [class]="tone()" [attr.title]="title()">{{ label() }}</span>`,
})
export class IncidentStatusComponent {
  readonly status = input.required<IncidentStatus>()
  /** What the watch reads: the label of the status depends on it (absent = logs). */
  readonly kind = input<SourceKind | undefined>(undefined)
  /** Why the item has this status (last history note), shown on hover and used to tell a muted item's reason. */
  readonly note = input<string | undefined>(undefined)
  /** Where a Factory execution is in its treatment (READY, ANALYSING, ANALYSED...), when it is a failure: replaces the label of the source status. */
  readonly processing = input<FactoryProcessing | undefined>(undefined)
  protected readonly label = computed(
    () => this.processing()?.label ?? watchStatusLabel(this.status(), this.kind(), this.note())
  )
  protected readonly tone = computed(() => {
    const p = this.processing()
    return statusClass(p ? p.tone : (INCIDENT_TONE[this.status()] ?? ''))
  })
  protected readonly title = computed(() => {
    const notes = this.processing()?.notes ?? []
    return notes.length > 0 ? notes.join(' · ') : (this.note() ?? null)
  })
}

/** The status an item has in its source system (Jira status of a ticket...), not the one it has in the watch. */
@Component({
  selector: 'dc-source-status',
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `@if (label(); as s) {
      <span [class]="tone()">{{ s }}</span>
    } @else {
      —
    }`,
})
export class SourceStatusComponent {
  readonly status = input<string | undefined>(undefined)
  protected readonly label = computed(() => {
    const raw = this.status()?.trim()
    return raw ? sourceStatusLabel(raw) : undefined
  })
  protected readonly tone = computed(() => statusClass(sourceStatusTone(this.status() ?? '')))
}

@Component({
  selector: 'dc-sweep-status',
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `<span [class]="tone()">{{ label() }}</span>`,
})
export class SweepStatusComponent {
  readonly status = input.required<SweepStatus>()
  protected readonly label = computed(() => SWEEP_LABELS[this.status()] ?? this.status())
  protected readonly tone = computed(() => statusClass(SWEEP_TONE[this.status()] ?? ''))
}

@Component({
  selector: 'dc-category',
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `<span [class]="tone()">{{ label() }}</span>`,
})
export class CategoryComponent {
  readonly category = input.required<IncidentCategory>()
  readonly critical = input(false)
  protected readonly label = computed(
    () => (CATEGORY_LABELS[this.category()] ?? this.category()) + (this.critical() ? ' · critical' : '')
  )
  protected readonly tone = computed(() => statusClass(this.critical() ? 'bad' : ''))
}

/** The type of a source (Datadog logs, Jira tickets...) as an icon + name `ds-tag`. */
@Component({
  selector: 'dc-source-kind',
  imports: [TagComponent],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `<ds-tag variant="accent" [attr.title]="label()"
    ><span class="material-icons ico" aria-hidden="true">{{ icon() }}</span
    >{{ label() }}</ds-tag
  >`,
})
export class SourceKindComponent {
  readonly kind = input.required<SourceKind>()
  protected readonly label = computed(() => sourceKindLabel(this.kind()))
  protected readonly icon = computed(() => sourceKindIcon(this.kind()))
}
