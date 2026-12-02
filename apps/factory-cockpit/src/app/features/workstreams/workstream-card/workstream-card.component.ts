import { ChangeDetectionStrategy, Component, computed, input, output } from '@angular/core'
import { aggregateRuns } from '../../../core/cost-aggregation'
import { WorkstreamView } from '../../../core/models'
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
 * The header surfaces the workstream title, its `namespaceId`, the run count and
 * the aggregated workstream cost. It deliberately carries NO overall state badge:
 * independent run statuses belong exclusively to the individual {@link RunCardComponent}.
 */
@Component({
  selector: 'sf-workstream-card',
  imports: [RunCardComponent, UsdPipe, TokensPipe],
  templateUrl: './workstream-card.component.html',
  styleUrl: './workstream-card.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class WorkstreamCardComponent {
  readonly workstream = input.required<WorkstreamView>()
  readonly action = output<WorkstreamActionEvent>()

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
