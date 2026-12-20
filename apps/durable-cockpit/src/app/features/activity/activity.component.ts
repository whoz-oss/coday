import { ChangeDetectionStrategy, Component, computed, inject, signal } from '@angular/core'
import { BlueprintDirective, SectionHeaderComponent, SpinnerComponent, TableDirective } from '@whoz-oss/design-system'
import { forkJoin } from 'rxjs'
import {
  ActivityPeriod,
  Bottlenecks,
  Finding,
  NO_FIGURE,
  OUTCOME_LABELS,
  RunOutcome,
  RunRecord,
  StageStat,
  WeekPoint,
  barPercent,
  formatDuration,
  formatUsd,
  lastDays,
  share,
  weekLabel,
} from '../../core/activity'
import { DurableApiService, errorMessage } from '../../core/durable-api.service'
import { formatInstantShort } from '../../core/time'

const PERIODS = [
  { days: 7, label: '7 days' },
  { days: 28, label: '28 days' },
  { days: 90, label: '90 days' },
]
const WEEKS = 12
const RUNS_SHOWN = 100

/**
 * The activity of the Factory runs (docs/activity-metrics-design.md): how much, how fast, at what cost, and where the
 * time goes. Observation only: no target, no person, a figure the service could not read is a dash, never zero. Read by
 * the operators and by the read-only viewers (management), who see nothing else of the cockpit.
 */
@Component({
  selector: 'dc-activity',
  imports: [SectionHeaderComponent, SpinnerComponent, BlueprintDirective, TableDirective],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <ds-section-header
      class="section"
      title="Activity"
      description="Factory runs over the period: volume, outcome, time and cost. Figures that could not be read are left out, never counted as zero."
    >
      <div class="row" role="group" aria-label="Period">
        @for (p of periods; track p.days) {
          <button
            class="btn btn-secondary btn-sm"
            [class.on]="days() === p.days"
            [attr.aria-pressed]="days() === p.days"
            (click)="select(p.days)"
          >
            {{ p.label }}
          </button>
        }
        <a class="btn btn-secondary btn-sm" [href]="csvUrl()" download>CSV</a>
      </div>
    </ds-section-header>

    @if (error()) {
      <div class="alert" role="alert">{{ error() }}</div>
    }

    @if (bottlenecks(); as b) {
      <section class="card-blueprint stack" dsBlueprint aria-labelledby="bottlenecks-title">
        <div class="row">
          <h2 id="bottlenecks-title">Bottlenecks</h2>
          <span class="muted"
            >last four weeks, against the four before · fixed rules, same figures give the same findings</span
          >
        </div>
        @if (b.findings.length) {
          <ol class="findings">
            @for (f of b.findings; track f.kind) {
              <li>
                <span class="material-icons ico lg" aria-hidden="true">{{ findingIcon(f) }}</span>
                <div>
                  <b>{{ f.title }}</b>
                  <div class="muted">{{ f.detail }}</div>
                </div>
              </li>
            }
          </ol>
        } @else {
          <p class="muted">Nothing stands out over the last four weeks.</p>
        }
        @if (b.notEnoughData.length) {
          <details>
            <summary class="muted">Not enough data for {{ b.notEnoughData.length }} rule(s)</summary>
            <ul class="muted small">
              @for (n of b.notEnoughData; track $index) {
                <li>{{ n }}</li>
              }
            </ul>
          </details>
        }
      </section>
    }

    @if (period(); as p) {
      @if (p.incomplete > 0) {
        <div class="note">
          {{ p.incomplete }} of {{ p.runs }} runs have figures that could not be read: medians are computed on the runs
          where they are known, totals are lower bounds.
        </div>
      }

      <section class="card-blueprint stack" dsBlueprint>
        <div class="stats">
          <div class="stat">
            <b>{{ p.runs }}</b>
            <span>runs</span>
          </div>
          <div class="stat" [title]="'Launched by durable: ' + p.launchedByDurable">
            <b>{{ p.pullRequests }}</b>
            <span>pull requests</span>
          </div>
          <div class="stat">
            <b>{{ p.pullRequestsMerged }}</b>
            <span>merged</span>
          </div>
          <div class="stat">
            <b>{{ p.ticketsCreated }}</b>
            <span>tickets created</span>
          </div>
          <div class="stat" [title]="'Cost known for ' + p.costKnown + ' of ' + p.runs + ' runs'">
            <b>{{ usd(p.costUsd, p.costKnown, p.runs) }}</b>
            <span>cost</span>
          </div>
          <div class="stat" title="Total cost of the period, failed runs included, divided by its pull requests">
            <b>{{ usd(p.costPerPullRequest) }}</b>
            <span>per pull request</span>
          </div>
        </div>
        <div class="stats">
          <div class="stat" [title]="'On ' + p.timingKnown + ' runs'">
            <b>{{ duration(p.agentActiveMedianMs) }}</b>
            <span>agent time (median)</span>
          </div>
          <div class="stat" [title]="'On ' + p.timingKnown + ' runs'">
            <b>{{ duration(p.humanWaitMedianMs) }}</b>
            <span>waiting for a human (median)</span>
          </div>
          <div class="stat">
            <b>{{ duration(p.prToMergeMedianMs) }}</b>
            <span>PR to merge (median)</span>
          </div>
          <div class="stat" title="From the detection by durable to the merge">
            <b>{{ duration(p.endToEndMedianMs) }}</b>
            <span>end to end (median)</span>
          </div>
        </div>
      </section>

      @if (p.funnel?.length) {
        <section class="card-blueprint stack" dsBlueprint aria-labelledby="funnel-title">
          <div class="row">
            <h2 id="funnel-title">Funnel</h2>
            <span class="muted">findings detected over the period, and where each one stopped</span>
          </div>
          <ol class="funnel">
            @for (f of p.funnel; track f.step) {
              <li>
                <div class="row stage-head">
                  <span>{{ f.label }}</span>
                  <b class="figures">{{ f.count }}</b>
                </div>
                <div class="track" aria-hidden="true">
                  <div class="fill" [style.width.%]="bar(f.count, funnelMax(p))"></div>
                </div>
                @if (f.losses.length || f.inProgress) {
                  <div class="muted small">
                    @for (l of f.losses; track l.reason) {
                      <span class="loss">−{{ l.count }} {{ l.reason }}</span>
                    }
                    @if (f.inProgress) {
                      <span class="loss">{{ f.inProgress }} on their way</span>
                    }
                  </div>
                }
              </li>
            }
          </ol>
        </section>
      }

      <div class="grid two">
        <section class="card-blueprint stack" dsBlueprint aria-labelledby="stages-title">
          <h2 id="stages-title">Where the time goes</h2>
          <p class="muted">
            Median (bar) and 90th percentile (tick) of each stage, over the runs where both ends are known. A long tick
            means a few items stay stuck there.
          </p>
          @if (knownStages(p).length) {
            <ul class="stages">
              @for (s of p.stages; track s.stage) {
                <li [title]="stageTitle(s)">
                  <div class="row stage-head">
                    <span>{{ s.label }}</span>
                    <span class="muted figures">
                      {{ duration(s.medianMs) }} · p90 {{ duration(s.p90Ms) }} · {{ s.count }} run(s)
                      @if (s.wip !== null && s.wip !== undefined) {
                        · <b [title]="'In this stage right now'">{{ s.wip }} now</b>
                      }
                    </span>
                  </div>
                  <div class="track" aria-hidden="true">
                    <div class="fill" [style.width.%]="bar(s.medianMs, stageMax(p))"></div>
                    @if (s.p90Ms !== null) {
                      <div class="tick" [style.left.%]="bar(s.p90Ms, stageMax(p))"></div>
                    }
                  </div>
                </li>
              }
            </ul>
          } @else {
            <p class="empty">No stage with both ends known over the period.</p>
          }
        </section>

        <section class="card-blueprint stack" dsBlueprint aria-labelledby="outcome-title">
          <h2 id="outcome-title">Outcomes</h2>
          <dl class="facts">
            @for (o of outcomes; track o) {
              <dt>{{ outcomeLabel(o) }}</dt>
              <dd>{{ ratio(p.byOutcome[o] ?? 0, p.runs) }}</dd>
            }
            <dt>PRs merged</dt>
            <dd>{{ ratio(p.pullRequestsMerged, p.pullRequests) }}</dd>
            <dt>PRs closed without merge</dt>
            <dd>{{ ratio(p.pullRequestsAbandoned, p.pullRequests) }}</dd>
            <dt>PRs still open</dt>
            <dd>{{ ratio(p.pullRequestsOpen, p.pullRequests) }}</dd>
            <dt title="Merged PRs nobody but the agent committed to, among the merged PRs whose commits are known">
              Merged without a human commit
            </dt>
            <dd>{{ ratio(p.mergedWithoutHumanCommit, p.mergedCommitsKnown) }}</dd>
            <dt>PR to first review (median)</dt>
            <dd>{{ duration(p.prToFirstReviewMedianMs) }}</dd>
          </dl>
          @if (p.quality; as q) {
            <h2>Quality</h2>
            <dl class="facts">
              <dt title="Findings durable launched a run for, with a run recorded over the period">
                PR at the first attempt
              </dt>
              <dd>{{ ratio(q.prFirstAttempt, q.itemsWithRuns) }}</dd>
              <dt>PR after a failed attempt</dt>
              <dd>{{ ratio(q.prAfterRetry, q.itemsWithRuns) }}</dd>
              <dt>Only failures so far</dt>
              <dd>{{ ratio(q.failedOnly, q.itemsWithRuns) }}</dd>
              <dt title="Findings of the period that came back after being resolved">Came back after resolution</dt>
              <dd>{{ q.reopened }}</dd>
              <dt>Changes requested per merged PR (median)</dt>
              <dd>{{ q.reviewRoundsMedian ?? dash }}</dd>
            </dl>
          }
          @if (p.costSplit; as c) {
            <h2>Cost</h2>
            <dl class="facts">
              <dt [title]="'Cost known for ' + c.factoryRunsKnown + ' of ' + p.runs + ' runs'">Factory runs</dt>
              <dd>{{ usd(c.factoryRunsUsd, c.factoryRunsKnown, p.runs) }}</dd>
              <dt>of which on failed runs</dt>
              <dd>{{ usd(c.failedRunsUsd) }}</dd>
              <dt>Judge</dt>
              <dd>{{ usd(c.judgeUsd) }}{{ c.judgeCalls !== null ? ' · ' + c.judgeCalls + ' calls' : '' }}</dd>
              <dt title="The supervisor agent runs in AgentOS: durable does not measure its cost">Supervisor</dt>
              <dd>not measured</dd>
            </dl>
          }
        </section>
      </div>
    } @else if (!error()) {
      <ds-spinner />
    }

    @if (weeks(); as list) {
      <section class="card-blueprint stack" dsBlueprint aria-labelledby="trend-title">
        <div class="row">
          <h2 id="trend-title">Runs per week</h2>
          <span class="muted">last {{ list.length }} weeks, the current one included</span>
        </div>
        <div class="chart" role="img" [attr.aria-label]="trendLabel(list)">
          <div class="readout muted" aria-hidden="true">{{ hovered() ? weekText(hovered()!) : ' ' }}</div>
          <div class="bars">
            @for (w of list; track w.from) {
              <div
                class="col"
                tabindex="0"
                (mouseenter)="hovered.set(w)"
                (focus)="hovered.set(w)"
                (mouseleave)="hovered.set(null)"
                (blur)="hovered.set(null)"
              >
                <div class="plot">
                  <div class="bar-v" [style.height.%]="bar(w.runs, weekMax(list))"></div>
                </div>
                <span class="axis">{{ week(w.from) }}</span>
              </div>
            }
          </div>
        </div>
        <details>
          <summary>Table</summary>
          <div class="table-wrap">
            <table dsTable role="table" aria-label="Runs per week">
              <thead role="rowgroup">
                <tr role="row">
                  <th role="columnheader">Week of</th>
                  <th role="columnheader">Runs</th>
                  <th role="columnheader">Failed</th>
                  <th role="columnheader">Pull requests</th>
                  <th role="columnheader">Merged</th>
                  <th role="columnheader">Cost</th>
                </tr>
              </thead>
              <tbody role="rowgroup">
                @for (w of list; track w.from) {
                  <tr role="row">
                    <td role="cell" data-label="Week of" data-title>{{ week(w.from) }}</td>
                    <td role="cell" data-label="Runs">{{ w.runs }}</td>
                    <td role="cell" data-label="Failed">{{ w.failed }}</td>
                    <td role="cell" data-label="Pull requests">{{ w.pullRequests }}</td>
                    <td role="cell" data-label="Merged">{{ w.merged }}</td>
                    <td role="cell" data-label="Cost">{{ usd(w.costUsd, w.costKnown, w.runs) }}</td>
                  </tr>
                }
              </tbody>
            </table>
          </div>
        </details>
      </section>
    }

    @if (period(); as p) {
      @if (p.topFailures.length) {
        <section class="card-blueprint stack" dsBlueprint aria-labelledby="failures-title">
          <h2 id="failures-title">Most frequent failure causes</h2>
          <div class="table-wrap">
            <table dsTable role="table" aria-label="Failure causes">
              <thead role="rowgroup">
                <tr role="row">
                  <th role="columnheader">Cause</th>
                  <th role="columnheader">Runs</th>
                  <th role="columnheader">Cost</th>
                </tr>
              </thead>
              <tbody role="rowgroup">
                @for (f of p.topFailures; track $index) {
                  <tr role="row">
                    <td role="cell" data-label="Cause" data-title class="cause">{{ f.cause }}</td>
                    <td role="cell" data-label="Runs">{{ f.runs }}</td>
                    <td role="cell" data-label="Cost">{{ usd(f.costUsd) }}</td>
                  </tr>
                }
              </tbody>
            </table>
          </div>
        </section>
      }
    }

    @if (runs(); as list) {
      <section class="card-blueprint stack" dsBlueprint aria-labelledby="runs-title">
        <div class="row">
          <h2 id="runs-title">Runs</h2>
          <span class="muted">
            {{ list.length > shown ? 'the ' + shown + ' latest of ' + list.length : list.length }} · the CSV has them
            all
          </span>
        </div>
        @if (list.length) {
          <div class="table-wrap">
            <table dsTable role="table" aria-label="Runs">
              <thead role="rowgroup">
                <tr role="row">
                  <th role="columnheader">Ended</th>
                  <th role="columnheader">Ticket</th>
                  <th role="columnheader">Workflow</th>
                  <th role="columnheader">Outcome</th>
                  <th role="columnheader">Agent</th>
                  <th role="columnheader">Waiting</th>
                  <th role="columnheader">Cost</th>
                  <th role="columnheader">Pull request</th>
                </tr>
              </thead>
              <tbody role="rowgroup">
                @for (r of latest(list); track r.key) {
                  <tr role="row" [title]="r.missing.length ? 'Not read: ' + r.missing.join(', ') : ''">
                    <td role="cell" data-label="Ended" data-title class="muted">{{ time(r.runEndedAt) }}</td>
                    <td role="cell" data-label="Ticket">{{ r.jiraKey ?? dash }}</td>
                    <td role="cell" data-label="Workflow">
                      {{ r.workflowType ?? dash }}
                      @if (r.origin === 'DURABLE') {
                        <span class="muted">· durable</span>
                      }
                    </td>
                    <td role="cell" data-label="Outcome" [title]="r.failureCause ?? ''">
                      {{ outcomeLabel(r.outcome) }}
                    </td>
                    <td role="cell" data-label="Agent">{{ duration(r.agentActiveMs) }}</td>
                    <td role="cell" data-label="Waiting">{{ duration(r.humanWaitMs) }}</td>
                    <td role="cell" data-label="Cost">{{ usd(r.costUsd) }}</td>
                    <td role="cell" data-label="Pull request">
                      @if (r.pullRequestUrl) {
                        <a [href]="r.pullRequestUrl" target="_blank" rel="noopener">{{ prState(r) }}</a>
                      } @else {
                        {{ dash }}
                      }
                    </td>
                  </tr>
                }
              </tbody>
            </table>
          </div>
        } @else {
          <p class="empty">No run ended over the period.</p>
        }
      </section>
    }

    <section class="card-blueprint stack" dsBlueprint>
      <details (toggle)="loadDigest($event)">
        <summary>Weekly digest (last complete week, as it would be posted)</summary>
        @if (digest(); as d) {
          <pre class="digest">{{ d }}</pre>
        }
      </details>
    </section>
  `,
  styles: `
    :host {
      display: grid;
      gap: 16px;
    }
    h2 {
      margin: 0;
      font-size: 16px;
    }
    p {
      margin: 0;
    }
    .btn.on {
      border-color: var(--color-accent, #5980a6);
      background: var(--color-accent-100, #eef6ff);
    }
    .card-blueprint.stack {
      align-content: start;
    }
    .findings {
      display: grid;
      gap: 12px;
      margin: 0;
      padding: 0;
      list-style: none;
    }
    .findings li {
      display: flex;
      gap: 10px;
      align-items: flex-start;
    }
    .findings .material-icons {
      color: var(--color-accent-700, #416180);
    }
    .funnel {
      display: grid;
      gap: 12px;
      margin: 0;
      padding: 0;
      list-style: none;
    }
    .loss {
      margin-right: 12px;
    }
    .small {
      margin: 8px 0 0;
      font-size: 12px;
    }
    .grid.two {
      grid-template-columns: repeat(auto-fit, minmax(min(420px, 100%), 1fr));
    }
    .stages {
      display: grid;
      gap: 12px;
      margin: 0;
      padding: 0;
      list-style: none;
    }
    .stage-head {
      justify-content: space-between;
      font-size: 13px;
    }
    .figures {
      font-size: 12px;
      font-variant-numeric: tabular-nums;
    }
    .track {
      position: relative;
      height: 8px;
      margin-top: 4px;
      border-radius: 4px;
      background: var(--color-surface-muted, #e6e6e8);
    }
    .fill {
      height: 100%;
      border-radius: 4px;
      background: var(--color-accent, #5980a6);
    }
    .tick {
      position: absolute;
      top: -3px;
      width: 2px;
      height: 14px;
      margin-left: -1px;
      background: var(--color-text, #1d1f20);
    }
    .facts {
      display: grid;
      grid-template-columns: 1fr auto;
      gap: 8px 16px;
      margin: 0;
      font-size: 13px;
    }
    .facts dd {
      margin: 0;
      font-variant-numeric: tabular-nums;
      text-align: right;
    }
    .chart {
      display: grid;
      gap: 6px;
      padding-bottom: 22px;
    }
    .readout {
      min-height: 18px;
      font-size: 12px;
    }
    .bars {
      display: flex;
      gap: 2px;
      height: 160px;
      border-bottom: 1px solid var(--color-divider, rgba(29, 31, 32, 0.16));
    }
    .col {
      display: flex;
      flex: 1 1 0;
      flex-direction: column;
      min-width: 0;
      outline: none;
      cursor: default;
    }
    .col:hover .bar-v,
    .col:focus-visible .bar-v {
      background: var(--color-accent-700, #416180);
    }
    .plot {
      display: flex;
      flex: 1 1 auto;
      align-items: flex-end;
      justify-content: center;
    }
    .bar-v {
      width: min(28px, 70%);
      min-height: 0;
      border-radius: 4px 4px 0 0;
      background: var(--color-accent, #5980a6);
    }
    .axis {
      margin-bottom: -22px;
      padding-top: 4px;
      color: var(--color-text-secondary, #5c5c5f);
      font-size: 11px;
      text-align: center;
      white-space: nowrap;
    }
    .cause {
      overflow-wrap: anywhere;
    }
    summary {
      cursor: pointer;
    }
    .digest {
      margin: 12px 0 0;
      padding: 12px;
      border-radius: var(--radius-md, 0);
      background: var(--color-code-bg, #f2f2f3);
      color: var(--color-code-text, #1d1f20);
      font-size: 12px;
      white-space: pre-wrap;
    }
  `,
})
export class ActivityComponent {
  private readonly api = inject(DurableApiService)
  protected readonly periods = PERIODS
  protected readonly shown = RUNS_SHOWN
  protected readonly dash = NO_FIGURE
  protected readonly outcomes: RunOutcome[] = ['PULL_REQUEST', 'FAILED', 'CANCELLED', 'COMPLETED']
  protected readonly days = signal(28)
  protected readonly range = computed(() => lastDays(this.days()))
  protected readonly csvUrl = computed(() => this.api.activityCsvUrl(this.range().from, this.range().to))
  protected readonly period = signal<ActivityPeriod | null>(null)
  protected readonly runs = signal<RunRecord[] | null>(null)
  protected readonly weeks = signal<WeekPoint[] | null>(null)
  protected readonly bottlenecks = signal<Bottlenecks | null>(null)
  protected readonly hovered = signal<WeekPoint | null>(null)
  protected readonly digest = signal<string | null>(null)
  protected readonly error = signal<string | null>(null)

  protected readonly duration = formatDuration
  protected readonly usd = formatUsd
  protected readonly ratio = share
  protected readonly bar = barPercent
  protected readonly week = weekLabel

  constructor() {
    this.load()
    this.api.activityBottlenecks().subscribe({
      next: (b) => this.bottlenecks.set(b),
      error: () => this.bottlenecks.set(null),
    })
    this.api.activityWeekly(WEEKS).subscribe({
      next: (list) => this.weeks.set(list),
      error: (e) => this.error.set(errorMessage(e)),
    })
  }

  protected select(days: number): void {
    if (days === this.days()) return
    this.days.set(days)
    this.load()
  }

  private load(): void {
    const { from, to } = this.range()
    this.period.set(null)
    this.runs.set(null)
    forkJoin([this.api.activitySummary(from, to), this.api.activityRuns(from, to)]).subscribe({
      next: ([period, runs]) => {
        this.period.set(period)
        this.runs.set(runs)
        this.error.set(null)
      },
      error: (e) => this.error.set(errorMessage(e)),
    })
  }

  protected loadDigest(event: Event): void {
    if (!(event.target as HTMLDetailsElement).open || this.digest() !== null) return
    this.api.activityDigest().subscribe({
      next: (text) => this.digest.set(text),
      error: (e) => this.digest.set(`Could not read the digest: ${errorMessage(e)}`),
    })
  }

  /** The bars of the funnel are against the items detected (its first step). */
  protected funnelMax(p: ActivityPeriod): number {
    return p.funnel?.[0]?.count ?? 0
  }

  protected findingIcon(f: Finding): string {
    return f.kind === 'SLOWER_STAGE' ? 'trending_up' : f.kind === 'COSTLY_FAILURE' ? 'replay' : 'hourglass_top'
  }

  protected knownStages(p: ActivityPeriod): StageStat[] {
    return p.stages.filter((s) => s.count > 0)
  }

  /** One scale for every stage, so that their bars compare: the longest 90th percentile (or median). */
  protected stageMax(p: ActivityPeriod): number {
    return Math.max(0, ...p.stages.map((s) => s.p90Ms ?? s.medianMs ?? 0))
  }

  protected stageTitle(s: StageStat): string {
    return s.count
      ? `${s.label}: median ${formatDuration(s.medianMs)}, 90th percentile ${formatDuration(s.p90Ms)}, on ${s.count} run(s)`
      : `${s.label}: no run with both ends known`
  }

  protected weekMax(list: WeekPoint[]): number {
    return Math.max(0, ...list.map((w) => w.runs))
  }

  protected weekText(w: WeekPoint): string {
    return `Week of ${weekLabel(w.from)}: ${w.runs} runs, ${w.failed} failed, ${w.pullRequests} PRs, ${w.merged} merged, ${formatUsd(w.costUsd, w.costKnown, w.runs)}`
  }

  protected trendLabel(list: WeekPoint[]): string {
    return `Runs per week: ${list.map((w) => `${weekLabel(w.from)} ${w.runs}`).join(', ')}`
  }

  protected latest(list: RunRecord[]): RunRecord[] {
    return [...list].sort((a, b) => (b.runEndedAt ?? '').localeCompare(a.runEndedAt ?? '')).slice(0, RUNS_SHOWN)
  }

  protected outcomeLabel(o: RunOutcome): string {
    return OUTCOME_LABELS[o] ?? o
  }

  protected prState(r: RunRecord): string {
    if (r.merged === true) return 'Merged'
    if (r.prClosedAt) return 'Closed'
    return r.merged === false ? 'Open' : 'Pull request'
  }

  protected time(iso: string | null): string {
    return formatInstantShort(iso ?? undefined)
  }
}
