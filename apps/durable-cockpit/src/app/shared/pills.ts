import { ChangeDetectionStrategy, Component, computed, input } from '@angular/core'
import { CATEGORY_LABELS, STATUS_LABELS, SWEEP_LABELS } from '../core/labels'
import { IncidentCategory, IncidentStatus, SweepStatus } from '../core/models'

const INCIDENT_TONE: Record<IncidentStatus, string> = {
  DETECTED: 'warn',
  TICKETED: 'info',
  FIXING: 'info',
  IN_REVIEW: 'info',
  RESOLVED: 'ok',
  MUTED: '',
  NOT_CODE: '',
  FAILED: 'bad',
}

const SWEEP_TONE: Record<SweepStatus, string> = { RUNNING: 'info', COMPLETED: 'ok', STALLED: 'warn', FAILED: 'bad' }

@Component({
  selector: 'dc-incident-status',
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `<span class="pill" [class]="tone()">{{ label() }}</span>`,
})
export class IncidentStatusComponent {
  readonly status = input.required<IncidentStatus>()
  protected readonly label = computed(() => STATUS_LABELS[this.status()] ?? this.status())
  protected readonly tone = computed(() => `pill ${INCIDENT_TONE[this.status()] ?? ''}`)
}

@Component({
  selector: 'dc-sweep-status',
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `<span [class]="tone()">{{ label() }}</span>`,
})
export class SweepStatusComponent {
  readonly status = input.required<SweepStatus>()
  protected readonly label = computed(() => SWEEP_LABELS[this.status()] ?? this.status())
  protected readonly tone = computed(() => `pill ${SWEEP_TONE[this.status()] ?? ''}`)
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
  protected readonly tone = computed(() => (this.critical() ? 'pill bad' : 'pill'))
}
