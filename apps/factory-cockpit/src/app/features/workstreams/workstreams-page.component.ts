import { ChangeDetectionStrategy, Component, DestroyRef, computed, inject, signal } from '@angular/core'
import { ActivatedRoute, Router, RouterLink } from '@angular/router'
import { takeUntilDestroyed } from '@angular/core/rxjs-interop'
import { summarizeRuns } from '../../core/cost-aggregation'
import { MatChipsModule } from '@angular/material/chips'
import { MatDialog } from '@angular/material/dialog'
import { MatIconModule } from '@angular/material/icon'
import { MatFormFieldModule } from '@angular/material/form-field'
import { MatSelectModule } from '@angular/material/select'
import {
  ButtonDirective,
  dsDialogSize,
  EmptyStateComponent,
  NoticeComponent,
  SurfaceDirective,
} from '@whoz-oss/design-system'
import { FactoryStore } from '../../core/factory.store'
import { RelaunchRunDialogComponent } from '../../shared/relaunch-run-dialog/relaunch-run-dialog.component'
import { WorkstreamView } from '../../core/models'
import { ShellState } from '../../core/shell-state'
import { TokensPipe, UsdPipe } from '../../shared/pipes/format.pipes'
import { ConfirmDialogComponent, ConfirmDialogData } from '../admin/confirm-dialog.component'
import {
  ALL_STATUSES,
  RUN_STATUS_OPTIONS,
  RunStatusKey,
  nextStatusSelection,
  readStoredStatusFilter,
  runStatusKey,
  writeStoredStatusFilter,
} from './run-status-filter'
import { WorkstreamActionEvent, WorkstreamCardComponent } from './workstream-card/workstream-card.component'

@Component({
  selector: 'sf-workstreams-page',
  imports: [
    RouterLink,
    ButtonDirective,
    EmptyStateComponent,
    MatChipsModule,
    MatIconModule,
    MatFormFieldModule,
    MatSelectModule,
    NoticeComponent,
    SurfaceDirective,
    WorkstreamCardComponent,
    UsdPipe,
    TokensPipe,
  ],
  templateUrl: './workstreams-page.component.html',
  styleUrl: './workstreams-page.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class WorkstreamsPageComponent {
  protected readonly store = inject(FactoryStore)
  private readonly dialog = inject(MatDialog)
  private readonly route = inject(ActivatedRoute)
  private readonly router = inject(Router)
  private readonly destroyRef = inject(DestroyRef)

  /** Stored selection can include a hidden Destroyed status. */
  protected readonly status = signal<RunStatusKey[]>(readStoredStatusFilter())

  /** No active statuses means All. */
  protected readonly activeStatuses = computed<RunStatusKey[]>(() =>
    this.store.showDestroyed() ? this.status() : this.status().filter((status) => status !== 'destroyed')
  )

  /** A new array re-synchronises the listbox after every user change. */
  protected readonly chipValue = computed<string[]>(() =>
    this.activeStatuses().length === 0 ? [ALL_STATUSES] : [...this.activeStatuses()]
  )

  protected readonly statusOptions = computed(() =>
    RUN_STATUS_OPTIONS.filter((option) => option.value !== 'destroyed' || this.store.showDestroyed())
  )

  /** Run counts per status over the runs visible on the page, before the status filter. */
  protected readonly statusCounts = computed<Record<RunStatusKey | 'all', number>>(() => {
    const counts: Record<RunStatusKey | 'all', number> = {
      all: 0,
      running: 0,
      pending: 0,
      waiting_human: 0,
      blocked: 0,
      failed: 0,
      succeeded: 0,
      destroyed: 0,
    }
    for (const workstream of this.store.workstreams()) {
      for (const run of workstream.runs) {
        counts.all++
        counts[runStatusKey(run)]++
      }
    }
    return counts
  })

  /** With no active status the store reference stays untouched, keeping the stable refresh of #1705. */
  protected readonly filteredWorkstreams = computed<WorkstreamView[]>(() => {
    const active = this.activeStatuses()
    const workstreams = this.store.workstreams()
    if (active.length === 0) return workstreams
    const selected = new Set(active)
    return workstreams
      .map((workstream) => ({ ...workstream, runs: workstream.runs.filter((run) => selected.has(runStatusKey(run))) }))
      .filter((workstream) => workstream.runs.length > 0)
  })

  protected readonly kpis = computed(() => summarizeRuns(this.filteredWorkstreams().flatMap((ws) => ws.runs)))
  protected readonly kpiScope = computed(() => {
    const id = this.store.selectedNamespaceId()
    const name = id ? (this.store.namespaces().get(id) ?? id) : 'All workstreams'
    const statusScope = this.activeStatuses().length ? ' · filtered by status' : ''
    const destroyedScope = this.store.showDestroyed() ? ' · destroyed runs included' : ''
    return name + statusScope + destroyedScope
  })

  constructor() {
    inject(ShellState).crumbs.set([{ label: 'Workstreams', link: '/workstreams' }])
    this.route.queryParamMap.pipe(takeUntilDestroyed(this.destroyRef)).subscribe((params) => {
      const namespaceId = params.get('namespaceId')?.trim()
      if (namespaceId && namespaceId !== this.store.selectedNamespaceId()) this.store.selectNamespace(namespaceId)
    })
  }

  /** Persist user changes and always re-synchronise the listbox. */
  protected selectStatuses(chipValues: unknown): void {
    const values = Array.isArray(chipValues) ? chipValues : []
    const next = nextStatusSelection(values, this.activeStatuses(), this.status(), this.store.showDestroyed())
    writeStoredStatusFilter(next)
    this.status.set([...next])
  }

  protected selectNamespace(namespaceId: string): void {
    this.store.selectNamespace(namespaceId || null, { remember: true })
    void this.router.navigate([], {
      relativeTo: this.route,
      queryParams: { namespaceId: namespaceId || null },
      queryParamsHandling: 'merge',
      replaceUrl: true,
    })
  }

  /** Actions are always targeted by the exact run identity, never a display name. */
  protected onAction(event: WorkstreamActionEvent): void {
    const { runId, action } = event
    switch (action) {
      case 'relaunch': {
        const run = this.store.runs().find((r) => r.id === runId)
        if (run)
          this.dialog.open(RelaunchRunDialogComponent, {
            ...dsDialogSize('md'),
            data: { workflowId: run.id, namespaceId: run.namespaceId },
          })
        return
      }
      case 'stop':
        this.store.stop(runId)
        return
      case 'remove':
        this.confirmRemove(runId)
        return
      case 'restore':
        this.store.restore(runId)
        return
      case 'conversation':
        // The run card opens the main case link itself.
        return
    }
  }

  /** Soft-remove a run only after an explicit, destructive confirmation. */
  private confirmRemove(runId: string): void {
    const data: ConfirmDialogData = {
      title: 'Remove run',
      message: 'Are you sure you want to remove this run? The action is recoverable via the destroyed runs toggle.',
      confirmLabel: 'Remove',
      destructive: true,
    }
    this.dialog
      .open<ConfirmDialogComponent, ConfirmDialogData, boolean>(ConfirmDialogComponent, {
        ...dsDialogSize('sm'),
        data,
      })
      .afterClosed()
      .subscribe((confirmed) => {
        if (confirmed === true) this.store.remove(runId)
      })
  }
}
