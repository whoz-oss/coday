import { ChangeDetectionStrategy, Component, DestroyRef, OnInit, computed, inject, input, signal } from '@angular/core'
import { DecimalPipe } from '@angular/common'
import { Router, RouterLink } from '@angular/router'
import { Observable } from 'rxjs'
import { DurableApiService, errorMessage } from '../../core/durable-api.service'
import {
  ACTION_LABELS,
  CATEGORY_LABELS,
  MODE_LABELS,
  PHASE_LABELS,
  STATUS_LABELS,
  relativeTime,
  slotLabel,
} from '../../core/labels'
import {
  CategoryBreakdown,
  Incident,
  IncidentCategory,
  IncidentStatus,
  LogSample,
  SweepView,
  WatchSummary,
} from '../../core/models'
import { CategoryComponent, IncidentStatusComponent, SweepStatusComponent } from '../../shared/pills'
import { poll } from '../../shared/polling'

type Tab = 'incidents' | 'sweeps' | 'logs' | 'categories' | 'config'
type StatusFilter = 'open' | 'all' | IncidentStatus

const OPEN: IncidentStatus[] = ['DETECTED', 'TICKETED', 'FIXING', 'IN_REVIEW']

export interface LogLine extends LogSample {
  incidentId: string
  category: IncidentCategory
  critical: boolean
}

/** Newest first, every sample of every incident, tagged with its incident. */
export function logLines(incidents: Incident[]): LogLine[] {
  return incidents
    .flatMap((i) => i.samples.map((s) => ({ ...s, incidentId: i.id, category: i.category, critical: i.critical })))
    .sort((a, b) => b.timestamp.localeCompare(a.timestamp))
}

/** Rows of a breakdown map, biggest first, with the share of the biggest for the bar width. */
export function breakdownRows(map: Record<string, number>): { key: string; count: number; pct: number }[] {
  const entries = Object.entries(map).sort((a, b) => b[1] - a[1])
  const max = entries[0]?.[1] ?? 0
  return entries.map(([key, count]) => ({ key, count, pct: max ? Math.round((count / max) * 100) : 0 }))
}

@Component({
  selector: 'dc-watch-detail',
  imports: [RouterLink, DecimalPipe, IncidentStatusComponent, SweepStatusComponent, CategoryComponent],
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './watch-detail.component.html',
  styles: `
    .notice {
      margin-bottom: 16px;
    }
    .pattern {
      max-width: 460px;
      overflow-wrap: anywhere;
    }
    .phases {
      display: flex;
      gap: 4px;
      flex-wrap: wrap;
    }
    .phase {
      font-size: 11px;
      padding: 1px 6px;
      border-radius: 4px;
      background: var(--surface-2);
      color: var(--muted);
    }
    .phase.DONE {
      background: var(--ok-bg);
      color: var(--ok);
    }
    .phase.FAILED {
      background: var(--bad-bg);
      color: var(--bad);
    }
    .phase.RUNNING {
      background: var(--info-bg);
      color: var(--accent);
    }
    .log {
      display: grid;
      grid-template-columns: 150px 1fr;
      gap: 4px 12px;
      padding: 8px 0;
      border-bottom: 1px solid var(--border);
    }
    .log.critical {
      border-left: 3px solid var(--bad);
      padding-left: 8px;
    }
    .bars {
      display: grid;
      grid-template-columns: minmax(90px, 160px) 1fr 40px;
      gap: 6px 12px;
      align-items: center;
    }
    .filters select {
      width: auto;
    }
    dl {
      display: grid;
      grid-template-columns: max-content 1fr;
      gap: 6px 16px;
      margin: 0;
    }
    dt {
      color: var(--muted);
    }
    dd {
      margin: 0;
      overflow-wrap: anywhere;
    }
    @media (max-width: 640px) {
      .log {
        grid-template-columns: 1fr;
      }
    }
  `,
})
export class WatchDetailComponent implements OnInit {
  readonly id = input.required<string>()

  protected readonly api = inject(DurableApiService)
  private readonly router = inject(Router)

  protected readonly tab = signal<Tab>('incidents')
  protected readonly summary = signal<WatchSummary | null>(null)
  protected readonly incidents = signal<Incident[]>([])
  protected readonly sweeps = signal<SweepView[]>([])
  protected readonly categories = signal<CategoryBreakdown | null>(null)
  protected readonly openSweep = signal<SweepView | null>(null)
  protected readonly error = signal<string | null>(null)
  protected readonly busy = signal(false)
  protected readonly notice = signal<string | null>(null)

  protected readonly statusFilter = signal<StatusFilter>('open')
  protected readonly categoryFilter = signal<IncidentCategory | ''>('')
  protected readonly criticalOnly = signal(false)

  protected readonly statusOptions = Object.entries(STATUS_LABELS) as [IncidentStatus, string][]
  protected readonly categoryOptions = Object.entries(CATEGORY_LABELS) as [IncidentCategory, string][]
  protected readonly categoryLabels = CATEGORY_LABELS as Record<string, string>
  protected readonly statusLabels = STATUS_LABELS as Record<string, string>
  protected readonly phaseLabels = PHASE_LABELS
  protected readonly actionLabels = ACTION_LABELS
  protected readonly modeLabels = MODE_LABELS

  protected readonly logs = computed(() => logLines(this.incidents()))
  protected readonly byCategory = computed(() => breakdownRows(this.categories()?.byCategory ?? {}))
  protected readonly byStatus = computed(() => breakdownRows(this.categories()?.byStatus ?? {}))
  protected readonly byService = computed(() => breakdownRows(this.categories()?.byService ?? {}).slice(0, 15))

  private readonly destroyRef = inject(DestroyRef)

  ngOnInit(): void {
    poll(this.destroyRef, () => this.load())
  }

  protected load(): void {
    const id = this.id()
    this.api.watch(id).subscribe({
      next: (s) => {
        this.summary.set(s)
        this.error.set(null)
      },
      error: (e) => this.error.set(errorMessage(e)),
    })
    this.loadIncidents()
    this.api.sweeps(id).subscribe({ next: (list) => this.sweeps.set(list) })
    this.api.categories(id).subscribe({ next: (c) => this.categories.set(c) })
  }

  protected loadIncidents(): void {
    const status = this.statusFilter()
    const category = this.categoryFilter()
    this.api
      .incidents(this.id(), {
        status: status === 'all' ? undefined : status === 'open' ? OPEN : [status],
        category: category ? [category] : undefined,
        criticalOnly: this.criticalOnly(),
      })
      .subscribe({ next: (list) => this.incidents.set(list), error: (e) => this.error.set(errorMessage(e)) })
  }

  protected setStatusFilter(value: string): void {
    this.statusFilter.set(value as StatusFilter)
    this.loadIncidents()
  }

  protected setCategoryFilter(value: string): void {
    this.categoryFilter.set(value as IncidentCategory | '')
    this.loadIncidents()
  }

  protected setCriticalOnly(value: boolean): void {
    this.criticalOnly.set(value)
    this.loadIncidents()
  }

  protected start(): void {
    this.run(this.api.start(this.id()), 'Watch started.')
  }

  protected stop(): void {
    this.run(this.api.stop(this.id()), 'Watch paused.')
  }

  protected refreshSources(): void {
    this.run(this.api.refreshSources(this.id()), 'Sources re-read: new widgets are added unselected.')
  }

  protected sweepNow(): void {
    this.busy.set(true)
    this.api.sweepNow(this.id()).subscribe({
      next: (view) => {
        this.busy.set(false)
        this.notice.set(view.sweep.summary ?? `Sweep ${slotLabel(view.sweep.slot)} : ${view.sweep.status}`)
        this.openSweep.set(view)
        this.load()
      },
      error: (e) => {
        this.busy.set(false)
        this.error.set(errorMessage(e))
      },
    })
  }

  protected remove(): void {
    const name = this.summary()?.watch.name ?? this.id()
    if (!confirm(`Delete "${name}" and its AgentOS ScheduledPrompt? Incidents are kept.`)) return
    this.api.delete(this.id()).subscribe({
      next: () => this.router.navigate(['/watches']),
      error: (e) => this.error.set(errorMessage(e)),
    })
  }

  protected showSweep(view: SweepView): void {
    if (this.openSweep()?.sweep.id === view.sweep.id) {
      this.openSweep.set(null)
      return
    }
    this.openSweep.set(view)
    this.api.sweep(view.sweep.id).subscribe({ next: (full) => this.openSweep.set(full) })
  }

  protected openIncident(id: string): void {
    this.router.navigate(['/incidents', id])
  }

  protected ago(iso: string | undefined): string {
    return relativeTime(iso)
  }

  protected slot(slot: string): string {
    return slotLabel(slot)
  }

  protected time(iso: string | undefined): string {
    return iso ? new Date(iso).toLocaleString('en-GB') : '—'
  }

  private run(call: Observable<unknown>, done: string): void {
    this.busy.set(true)
    this.error.set(null)
    call.subscribe({
      next: () => {
        this.busy.set(false)
        this.notice.set(done)
        this.load()
      },
      error: (e) => {
        this.busy.set(false)
        this.error.set(errorMessage(e))
      },
    })
  }
}
