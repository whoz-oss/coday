import { ChangeDetectionStrategy, Component, computed, effect, inject, signal, viewChild } from '@angular/core'
import { RouterLink } from '@angular/router'
import { MatChipsModule } from '@angular/material/chips'
import { MatFormFieldModule } from '@angular/material/form-field'
import { MatIconModule } from '@angular/material/icon'
import { MatInputModule } from '@angular/material/input'
import { MatMenuModule } from '@angular/material/menu'
import { MatPaginator, MatPaginatorIntl, MatPaginatorModule } from '@angular/material/paginator'
import { MatSelectModule } from '@angular/material/select'
import { MatSort, MatSortModule } from '@angular/material/sort'
import { MatTableDataSource, MatTableModule } from '@angular/material/table'
import {
  ButtonDirective,
  DsStatusTone,
  EmptyStateComponent,
  IconButtonDirective,
  StatusComponent,
  SurfaceDirective,
} from '@whoz-oss/design-system'
import { FactoryStore } from '../../core/factory.store'
import { aggregateCosts, figuresOf } from '../../core/cost-aggregation'
import { FactoryRun } from '../../core/models'
import { FrPaginatorIntl } from '../../core/paginator-intl.fr'
import { ShellState } from '../../core/shell-state'
import { UsdPipe } from '../../shared/pipes/format.pipes'
import { PhaseBarComponent } from '../../shared/ui/phase-bar.component'
import { RUN_STATUS_LABELS, RUN_STATUS_OPTIONS, RunStatusKey, runStatusKey } from '../workstreams/run-status-filter'

type StatusFilter = 'all' | RunStatusKey

/** Status pill look of one effective status; only `running` spins. */
interface StatusChipPresentation {
  tone: DsStatusTone
  icon: string
  spin: boolean
}

/** Run status -> `ds-status` tone, icon and spin (the business mapping stays on this page). */
export const STATUS_CHIP: Record<RunStatusKey, StatusChipPresentation> = {
  running: { tone: 'running', icon: 'progress_activity', spin: true },
  pending: { tone: 'neutral', icon: 'schedule', spin: false },
  waiting_human: { tone: 'waiting', icon: 'person_alert', spin: false },
  blocked: { tone: 'blocked', icon: 'block', spin: false },
  failed: { tone: 'failed', icon: 'close', spin: false },
  succeeded: { tone: 'success', icon: 'check', spin: false },
  destroyed: { tone: 'neutral', icon: 'delete', spin: false },
}

interface Row extends FactoryRun {
  /**
   * Effective status, as on the Workstreams page. `FactoryRun.status` is the lifecycle (working/destroyed)
   * and says nothing about whether the run is actually running.
   */
  statusKey: RunStatusKey
  /** Pre-computed so the template never indexes a Record with the untyped `matCellDef` row. */
  statusLabel: string
  statusChip: StatusChipPresentation
  /** Null means Factory explicitly could not obtain run analytics. */
  cost: number | null
  unknownCostCount: number | null
}

@Component({
  selector: 'sf-history-page',
  imports: [
    RouterLink,
    ButtonDirective,
    EmptyStateComponent,
    IconButtonDirective,
    MatChipsModule,
    MatFormFieldModule,
    MatIconModule,
    MatInputModule,
    MatMenuModule,
    MatPaginatorModule,
    MatSelectModule,
    MatSortModule,
    MatTableModule,
    StatusComponent,
    SurfaceDirective,
    PhaseBarComponent,
    UsdPipe,
  ],
  templateUrl: './history-page.component.html',
  styleUrl: './history-page.component.scss',
  providers: [{ provide: MatPaginatorIntl, useClass: FrPaginatorIntl }],
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class HistoryPageComponent {
  protected readonly store = inject(FactoryStore)

  protected readonly statusOptions = RUN_STATUS_OPTIONS

  protected readonly columns = ['run', 'namespace', 'branch', 'status', 'phases', 'cost', 'actions']
  protected readonly query = signal('')
  protected readonly status = signal<StatusFilter>('all')

  /** Run-oriented history: one row per real Factory run. */
  protected readonly rows = computed<Row[]>(() =>
    this.store.runs().map((run) => {
      const statusKey = runStatusKey(run)
      const figures = figuresOf(run)
      return {
        ...run,
        statusKey,
        statusLabel: RUN_STATUS_LABELS[statusKey],
        statusChip: STATUS_CHIP[statusKey],
        cost: figures.cost,
        unknownCostCount: figures.unknownCostCount,
      }
    })
  )

  protected readonly counts = computed<Record<StatusFilter, number>>(() => {
    const counts: Record<StatusFilter, number> = {
      all: 0,
      running: 0,
      pending: 0,
      waiting_human: 0,
      blocked: 0,
      failed: 0,
      succeeded: 0,
      destroyed: 0,
    }
    for (const row of this.rows()) {
      counts.all++
      counts[row.statusKey]++
    }
    return counts
  })

  protected readonly filtered = computed(() => {
    const q = this.query().trim().toLowerCase()
    const st = this.status()
    return this.rows().filter(
      (r) =>
        (st === 'all' || r.statusKey === st) &&
        (!q || [r.title, r.branch, r.id, r.run?.workflow].some((v) => v?.toLowerCase().includes(q)))
    )
  })

  /**
   * Footer totals of the filtered rows, on the shared rule: a row with an unavailable cost is a lower-bound unit,
   * not a collapse of the whole total.
   */
  private readonly filteredAggregate = computed(() =>
    aggregateCosts(
      this.filtered().map((row) => ({ cost: row.cost, unknownCostCount: row.unknownCostCount, tokens: row.tokens }))
    )
  )

  protected readonly totalCost = computed<number | null>(() => this.filteredAggregate().workflowsUsd)

  /**
   * Completeness of {@link totalCost}: the sum of the rows' unknown-cost counts, or null when any
   * row cannot establish its own completeness (the total is then not known to be exact).
   */
  protected readonly totalUnknownCostCount = computed<number | null>(() => this.filteredAggregate().unknownCostCount)

  /** Cost bars per run, sorted from highest to lowest cost. */
  protected readonly costBars = computed(() => {
    // Unknown costs have no meaningful bar height, so leave them out rather
    // than visually treating them as zero-cost runs.
    const rows = this.filtered().filter((row): row is Row & { cost: number } => row.cost !== null)
    const sorted = [...rows].sort((a, b) => b.cost - a.cost)
    const max = Math.max(...sorted.map((row) => row.cost), 0.0001)
    return sorted.map((row) => ({
      name: row.title,
      cost: row.cost,
      unknownCostCount: row.unknownCostCount,
      running: row.statusKey === 'running',
      pct: Math.max((row.cost / max) * 100, 0.5),
    }))
  })

  protected readonly dataSource = this.createDataSource()
  private readonly sort = viewChild(MatSort)
  private readonly paginator = viewChild(MatPaginator)

  constructor() {
    inject(ShellState).crumbs.set([{ label: 'Run history', link: '/history' }])
    effect(() => {
      this.dataSource.data = this.filtered()
    })
    effect(() => {
      this.dataSource.sort = this.sort() ?? null
      this.dataSource.paginator = this.paginator() ?? null
    })
  }

  /** Only the status column is overridden (effective status, chip order); every other column keeps Material's default. */
  private createDataSource(): MatTableDataSource<Row> {
    const dataSource = new MatTableDataSource<Row>([])
    const defaultAccessor = dataSource.sortingDataAccessor
    const rank = new Map(RUN_STATUS_OPTIONS.map((option, index) => [option.value, index]))
    dataSource.sortingDataAccessor = (row, column) =>
      column === 'status' ? (rank.get(row.statusKey) ?? 0) : defaultAccessor(row, column)
    return dataSource
  }

  /** CSV status is the effective status key (running, waiting_human, failed, destroyed…), not the lifecycle one. */
  protected exportCsv(): void {
    const lines = [
      'run_id;namespace_id;project;branch;status;workflow;cost_usd',
      ...this.filtered().map((r) =>
        [
          r.id,
          r.namespaceId ?? '',
          r.project,
          r.branch ?? '',
          r.statusKey,
          r.run?.workflow ?? r.title,
          r.cost?.toFixed(4) ?? '',
        ].join(';')
      ),
    ]
    const url = URL.createObjectURL(new Blob([lines.join('\n')], { type: 'text/csv' }))
    Object.assign(document.createElement('a'), { href: url, download: 'runs.csv' }).click()
    URL.revokeObjectURL(url)
  }
}
