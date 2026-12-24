import {
  ChangeDetectionStrategy,
  Component,
  ElementRef,
  computed,
  effect,
  input,
  output,
  signal,
  viewChild,
} from '@angular/core'
import { MatIconModule } from '@angular/material/icon'
import { MatTooltipModule } from '@angular/material/tooltip'
import { SurfaceDirective } from '@whoz-oss/design-system'
import { BlockSelection, TimelineBlock, TimelineLane } from '../../../core/models'
import { DurationPipe, formatAxisTick, niceTickStep } from '../../../shared/pipes/format.pipes'

const MIN_WIDTH_PCT = 3.5
/** Minimal horizontal room given to one tick label. */
const TICK_MIN_SPACING_PX = 90
/** Tick budget before the axis has been measured (about a 940 px axis). */
const FALLBACK_MAX_TICKS = 10
/** A tick label closer than this to the now badge (in % of the axis) is hidden; its grid line stays. */
const NOW_LABEL_CLEARANCE_PCT = 5

/** Agent timeline with one lane per actor (human, workspace, agents). */
@Component({
  selector: 'sf-agent-timeline',
  imports: [MatIconModule, MatTooltipModule, DurationPipe, SurfaceDirective],
  templateUrl: './agent-timeline.component.html',
  styleUrl: './agent-timeline.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class AgentTimelineComponent {
  readonly lanes = input.required<TimelineLane[]>()
  readonly nowSec = input.required<number>()
  /** True only while execution is actively progressing, never while waiting for a human. */
  readonly activelyRunning = input(false)
  /** Canonical ISO origin shared with the lane mapper. */
  readonly timelineOriginAt = input<string>()
  /** Exact timeline selection: attempt/execution wins over stable logical step. */
  readonly selected = input<BlockSelection | null>(null)
  readonly blockSelect = output<TimelineBlock>()

  /** Local wall clock; read by effectiveNowSec so signal writes refresh OnPush views. */
  private readonly clockMs = signal(Date.now())

  /** Axis row track, measured to know how many tick labels fit. */
  private readonly axisTrack = viewChild<ElementRef<HTMLElement>>('axisTrack')
  private readonly trackWidthPx = signal(0)
  private readonly isOpenWait = (block: TimelineBlock): boolean =>
    block.kind === 'human_wait' && block.waitState === 'waiting' && !block.waitUnconfirmed

  protected readonly liveClock = computed(
    () => this.activelyRunning() || this.lanes().some((lane) => lane.blocks.some(this.isOpenWait))
  )

  constructor() {
    effect((onCleanup) => {
      if (!this.liveClock()) return
      this.clockMs.set(Date.now())
      const handle = setInterval(() => this.clockMs.set(Date.now()), 1000)
      onCleanup(() => clearInterval(handle))
    })
    effect((onCleanup) => {
      const track = this.axisTrack()
      if (!track || typeof ResizeObserver === 'undefined') return
      const observer = new ResizeObserver((entries) => {
        const width = Math.round(entries[0]?.contentRect.width ?? 0)
        if (width !== this.trackWidthPx()) this.trackWidthPx.set(width)
      })
      observer.observe(track.nativeElement)
      onCleanup(() => observer.disconnect())
    })
  }

  /** Active runs never regress behind their persisted snapshot; terminal runs freeze on it. */
  protected readonly effectiveNowSec = computed(() => {
    const snapshotNow = Math.max(this.nowSec(), 0)
    if (!this.liveClock()) return snapshotNow
    const originMs = Date.parse(this.timelineOriginAt() ?? '')
    if (!Number.isFinite(originMs)) return snapshotNow
    const wallNow = Math.max((this.clockMs() - originMs) / 1000, 0)
    return Math.max(snapshotNow, wallNow)
  })

  /** Visible execution lanes, with any running block stretched to the effective now. */
  protected readonly effectiveLanes = computed(() => {
    const now = this.effectiveNowSec()
    // Ordinary planned steps remain absent. A durable outcome execution is a
    // real historical/current generation even before it starts, so keep it selectable.
    const isVisible = (block: TimelineBlock): boolean =>
      (block.status !== 'pending' && block.status !== 'ready') ||
      block.executionId !== undefined ||
      block.attemptId !== undefined
    const extend = (block: TimelineBlock): TimelineBlock => {
      if (now <= block.endSec) return block
      if (block.kind === 'human_wait') return this.isOpenWait(block) ? { ...block, endSec: now } : block
      if (block.status !== 'running') return block
      const deltaSec = now - block.endSec
      return {
        ...block,
        endSec: now,
        ...(block.activeDurationSec !== undefined ? { activeDurationSec: block.activeDurationSec + deltaSec } : {}),
      }
    }
    return this.lanes().map((lane) => {
      const blocks = lane.blocks.filter(isVisible).map(extend)
      return {
        ...lane,
        request: lane.request && isVisible(lane.request) ? extend(lane.request) : undefined,
        blocks:
          lane.kind === 'human' && blocks.some((block) => block.kind === 'human_wait')
            ? this.stackHumanBlocks(blocks)
            : blocks,
      }
    })
  })

  /** Tick labels that fit the measured axis, one per `TICK_MIN_SPACING_PX`, at least two. */
  protected readonly maxTicks = computed(() => {
    const width = this.trackWidthPx()
    return width > 0 ? Math.max(2, Math.floor(width / TICK_MIN_SPACING_PX)) : FALLBACK_MAX_TICKS
  })

  /** Round tick step for the run duration and the axis width. */
  protected readonly tickStep = computed(() => niceTickStep(this.effectiveNowSec() * 1.04, this.maxTicks()))

  /** Axis end: now + ~5%, rounded up to the next tick */
  protected readonly axisEnd = computed(() => {
    const step = this.tickStep()
    return Math.max(Math.ceil((this.effectiveNowSec() * 1.04) / step) * step, step)
  })

  /** Every tick draws a grid line; the label of a tick under the now badge is hidden. */
  protected readonly ticks = computed(() => {
    const out: { sec: number; label: string; hidden: boolean }[] = []
    const step = this.tickStep()
    const nowPct = this.pct(this.effectiveNowSec())
    for (let s = 0; s < this.axisEnd(); s += step) {
      out.push({
        sec: s,
        label: formatAxisTick(s),
        hidden: Math.abs(this.pct(s) - nowPct) < NOW_LABEL_CLEARANCE_PCT,
      })
    }
    return out
  })

  protected pct(sec: number): number {
    return (sec / this.axisEnd()) * 100
  }

  protected widthPct(b: TimelineBlock): number {
    return Math.min(Math.max(this.pct(b.endSec - b.startSec), MIN_WIDTH_PCT), 100)
  }

  private stackHumanBlocks(blocks: TimelineBlock[]): TimelineBlock[] {
    const axisEnd = this.axisEnd()
    const ordered = [...blocks].sort(
      (a, b) =>
        a.startSec - b.startSec || (a.waitId ?? a.stepId ?? a.label).localeCompare(b.waitId ?? b.stepId ?? b.label)
    )
    const rowEnds: number[] = []
    const rows = new Map<TimelineBlock, number>()
    for (const block of ordered) {
      const availableRow = rowEnds.findIndex((end) => end <= block.startSec)
      const row = availableRow < 0 ? rowEnds.length : availableRow
      rowEnds[row] = block.startSec + (this.widthPct(block) / 100) * axisEnd
      rows.set(block, row)
    }
    return rowEnds.length > 1
      ? blocks.map((block) => ({ ...block, stackIndex: rows.get(block), stackSize: rowEnds.length }))
      : blocks
  }

  protected laneHeight(lane: TimelineLane): number | null {
    const rows = lane.blocks.reduce((max, block) => Math.max(max, block.stackSize ?? 0), 0)
    return rows > 1 ? Math.max(96, 16 + rows * 26) : null
  }

  protected isWaitMarker(block: TimelineBlock): boolean {
    return (
      block.kind === 'human_wait' &&
      block.endSec === block.startSec &&
      block.waitState !== 'waiting' &&
      block.waitEndRecorded === false
    )
  }

  protected trackBlock(block: TimelineBlock): string {
    // The durable outcome execution is the unique history unit. An attempt is
    // subordinate metadata and must not collapse two projected executions.
    return block.waitId ?? block.executionId ?? block.attemptId ?? block.stepId ?? block.label
  }

  protected iconFor(lane: TimelineLane): string {
    return lane.kind === 'human' ? 'person' : lane.kind === 'workspace' ? 'terminal' : 'smart_toy'
  }

  protected statusIcon(block: TimelineBlock): string | null {
    switch (block.status) {
      case 'completed':
        return 'check'
      case 'failed':
        return 'error'
      case 'indeterminate':
        return 'help'
      case 'cancelled':
        return 'cancel'
      case 'waiting_external':
        return 'schedule'
      case 'waiting_human':
        return 'person_alert'
      default:
        return null
    }
  }

  protected statusLabel(block: TimelineBlock): string {
    if (block.kind === 'human_wait') {
      if (block.waitUnconfirmed) return 'awaiting a human answer (not confirmed)'
      const state =
        block.waitState === 'waiting'
          ? 'awaiting a human answer'
          : block.waitState === 'answered'
            ? 'answered'
            : 'interrupted without answer'
      return this.isWaitMarker(block) ? `${state} (no end recorded)` : state
    }
    switch (block.status) {
      case 'pending':
        return 'waiting'
      case 'ready':
        return 'ready, waiting to be picked up'
      case 'running':
        return 'running'
      case 'waiting_human':
        return 'waiting for human intervention'
      case 'waiting_external':
        return 'polling an external condition'
      case 'completed':
        return 'completed'
      case 'failed':
        return 'failed'
      case 'indeterminate':
        return 'indeterminate state'
      case 'cancelled':
        return 'cancelled'
      case 'skipped':
        return 'skipped, not executed'
    }
  }

  /**
   * Rich tooltip for a timeline block, combining step/agent/attempt/case/failure
   * metadata so operators can identify any block without opening the detail panel.
   */
  protected blockTooltip(block: TimelineBlock): string {
    const parts: string[] = [block.label, this.statusLabel(block)]
    if (block.kind === 'human_wait' && block.question) parts.push(`question: ${block.question.slice(0, 200)}`)
    if (block.stepId && block.stepId !== block.label) parts.push(`step: ${block.stepId}`)
    if (block.agentName) parts.push(`agent: ${block.agentName}`)
    if (block.attemptNumber !== undefined) parts.push(`attempt #${block.attemptNumber}`)
    if (block.caseId) parts.push(`case: ${block.caseId}`)
    if (block.failureCode) parts.push(`failure: ${block.failureCode}`)
    if (block.cycleNumber !== undefined) parts.push(`correction cycle ${block.cycleNumber}`)
    if (block.triggeringExecutionId) parts.push(`triggered by execution: ${block.triggeringExecutionId}`)
    return parts.join(' \u00b7 ')
  }

  /** Exact attempt/execution highlighting prevents a historical click from selecting every retry bar. */
  protected isSelected(block: TimelineBlock): boolean {
    const selection = this.selected()
    if (!selection) return false
    if (selection.kind === 'human_wait') return block.kind === 'human_wait' && block.waitId === selection.waitId
    if (block.kind === 'human_wait') return false
    if (selection.kind === 'launch_request') return block.kind === 'launch_request'
    // Outcome executions are the authoritative generation identity; an attempt
    // is a linked agent detail, not a reason to broaden this highlight.
    if (selection.executionId) return block.executionId === selection.executionId
    if (selection.attemptId) return block.attemptId === selection.attemptId
    return (block.stepId ?? block.label) === selection.stepId
  }
}
