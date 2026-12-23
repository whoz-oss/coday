import { ChangeDetectionStrategy, Component, computed, input, output } from '@angular/core'
import { EmptyStateComponent } from '@whoz-oss/design-system'
import { aggregateRuns } from '../../../core/cost-aggregation'
import { buildAgentOsNamespaceUrl } from '../../../core/factory.store'
import { UNASSIGNED_NAMESPACE_ID, WorkstreamView } from '../../../core/models'
import { TokensPipe, UsdPipe } from '../../../shared/pipes/format.pipes'
import { RunAction, RunCardComponent } from '../run-card/run-card.component'

/** Action event bubbled up from a nested run, carrying the exact run identity. */
export interface WorkstreamActionEvent {
  runId: string
  action: RunAction
}

/**
 * A workstream groups every run sharing the same `namespaceId`.
 *
 * The header surfaces the workstream title (a link to the AgentOS namespace home, except for the
 * unassigned group), the run count, the aggregated workstream cost and tokens. It never shows the
 * raw namespace id, and can be hidden with `showHeader` (single-workstream view). It deliberately carries NO overall state badge:
 * independent run statuses belong exclusively to the individual {@link RunCardComponent}.
 */
@Component({
  selector: 'sf-workstream-card',
  imports: [EmptyStateComponent, RunCardComponent, UsdPipe, TokensPipe],
  templateUrl: './workstream-card.component.html',
  styleUrl: './workstream-card.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class WorkstreamCardComponent {
  readonly workstream = input.required<WorkstreamView>()
  /** Whether the group heading is displayed (hidden when a single workstream is selected). */
  readonly showHeader = input(true)
  readonly action = output<WorkstreamActionEvent>()

  /** AgentOS namespace home URL; null for the unassigned group, which has no namespace to open. */
  protected readonly namespaceUrl = computed<string | null>(() => {
    const id = this.workstream().namespaceId
    return id === UNASSIGNED_NAMESPACE_ID ? null : buildAgentOsNamespaceUrl(id)
  })

  protected readonly runCount = computed(() => this.workstream().runs.length)

  /** Aggregated on the same rule as the dashboard: known runs are summed, unavailable ones are lower bounds. */
  private readonly aggregate = computed(() => aggregateRuns(this.workstream().runs))

  /** Null only when no run in the workstream has a known cost. */
  protected readonly totalCost = computed<number | null>(() => this.aggregate().workflowsUsd)

  /** Null when the backend cannot establish cost completeness for any run. */
  protected readonly unknownCostCount = computed<number | null>(() => this.aggregate().unknownCostCount)

  /** Null when no run in the workstream has known tokens. */
  protected readonly totalTokens = computed<number | null>(() => this.aggregate().totalTokens)

  /** Number of runs whose token total is unavailable (lower-bound units). */
  protected readonly unknownTokenCount = computed<number | null>(() => this.aggregate().unknownTokenCount)

  protected onRunAction(runId: string, action: RunAction): void {
    this.action.emit({ runId, action })
  }
}
