import { DecimalPipe } from '@angular/common'
import { ChangeDetectionStrategy, Component, computed, effect, inject, input } from '@angular/core'
import { DS_PAGE_KIT, SegmentedComponent, SegmentedOption } from '@whoz-oss/design-system'
import { CostPipe, PLATFORM_CURRENCY } from '../../pipes/cost.pipe'
import { TokenCountPipe } from '../../pipes/token-count.pipe'
import { stackedSegments, tokenParts } from '../case-usage/usage-breakdown'
import { UsageDashboardState, UsagePreset, UsageScope } from './usage-dashboard.state'
import {
  isEmptyReport,
  isFilterable,
  leaderboardRows,
  timelineBars,
  trend,
  trendLabel,
  UsageDimension,
  UsageMetric,
} from './usage-dashboard-view'

/**
 * A usage dashboard: filters, headline figures with their trend, a daily timeline, the composition of the tokens and
 * leaderboards of users, agents, models and namespaces. The same component serves the three levels (platform,
 * namespace, user); the `scope` decides which endpoint it reads and which leaderboards exist.
 *
 * It is only hosted by thin page components, and holds no right of its own: the server decides who may read what.
 */
@Component({
  selector: 'agentos-usage-dashboard',
  imports: [DecimalPipe, DS_PAGE_KIT, SegmentedComponent, CostPipe, TokenCountPipe],
  templateUrl: './usage-dashboard.component.html',
  styleUrl: './usage-dashboard.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
  providers: [UsageDashboardState],
})
export class UsageDashboardComponent {
  readonly scope = input.required<UsageScope>()
  readonly namespaceId = input<string>('')
  readonly heading = input.required<string>()
  readonly description = input<string>('')

  protected readonly state = inject(UsageDashboardState)
  protected readonly currency = PLATFORM_CURRENCY

  protected readonly presetOptions: SegmentedOption<UsagePreset>[] = [
    { value: 7, label: '7 days' },
    { value: 30, label: '30 days' },
    { value: 90, label: '90 days' },
    { value: 'custom', label: 'Custom' },
  ]
  protected readonly metricOptions: SegmentedOption<UsageMetric>[] = [
    { value: 'tokens', label: 'Tokens' },
    { value: 'cost', label: 'Cost' },
  ]

  protected readonly showUsers = computed(() => this.scope() !== 'me')
  protected readonly showNamespaces = computed(() => this.scope() !== 'namespace')

  protected readonly empty = computed(() => isEmptyReport(this.state.report()))
  protected readonly bars = computed(() => {
    const report = this.state.report()
    return report ? timelineBars(report.timeline, this.state.metric()) : []
  })
  protected readonly timelineSummary = computed(() => {
    const report = this.state.report()
    const bars = this.bars()
    if (!report || bars.length === 0) return ''
    const peak = bars.reduce((best, bar) => (bar.value > best.value ? bar : best), bars[0])
    return `Daily ${this.state.metric()} from ${bars[0].day} to ${bars[bars.length - 1].day}, busiest day ${peak.day}.`
  })
  protected readonly composition = computed(() => {
    const report = this.state.report()
    return report ? stackedSegments(tokenParts(report.totals)) : []
  })
  protected readonly tokensTrend = computed(() => {
    const report = this.state.report()
    return report ? trend(report.totals.totalTokens, report.previousTotals.totalTokens) : null
  })
  protected readonly costTrend = computed(() => {
    const report = this.state.report()
    return report ? trend(report.totals.cost, report.previousTotals.cost) : null
  })
  protected readonly runsTrend = computed(() => {
    const report = this.state.report()
    return report ? trend(report.totals.recordCount, report.previousTotals.recordCount) : null
  })
  protected readonly boards = computed(() => {
    const report = this.state.report()
    const metric = this.state.metric()
    const boards: { dimension: UsageDimension; title: string; rows: ReturnType<typeof leaderboardRows>; otherCount: number }[] =
      []
    if (!report) return boards
    if (this.showUsers()) {
      boards.push({ dimension: 'user', title: 'Top users', rows: leaderboardRows(report.users, metric), otherCount: report.users?.otherCount ?? 0 })
    }
    boards.push({ dimension: 'agent', title: 'Top agents', rows: leaderboardRows(report.agents, metric), otherCount: report.agents.otherCount })
    boards.push({ dimension: 'model', title: 'Top models', rows: leaderboardRows(report.models, metric), otherCount: report.models.otherCount })
    if (this.showNamespaces()) {
      boards.push({
        dimension: 'namespace',
        title: 'Top namespaces',
        rows: leaderboardRows(report.namespaces, metric),
        otherCount: report.namespaces?.otherCount ?? 0,
      })
    }
    return boards
  })

  protected readonly trendLabel = trendLabel
  protected readonly isFilterable = isFilterable

  constructor() {
    effect(() => this.state.configure(this.scope(), this.namespaceId()))
  }

  protected setDate(field: 'from' | 'to', event: Event): void {
    this.state.setDate(field, (event.target as HTMLInputElement).value)
  }

  protected setSelected(dimension: UsageDimension, event: Event): void {
    this.state.setFilter(dimension, (event.target as HTMLSelectElement).value)
  }

  protected valueOf(dimension: UsageDimension): string {
    const filters = this.state.filters()
    switch (dimension) {
      case 'agent':
        return filters.agentName
      case 'model':
        return filters.modelName
      case 'user':
        return filters.userId
      case 'namespace':
        return filters.namespaceId
    }
  }
}
