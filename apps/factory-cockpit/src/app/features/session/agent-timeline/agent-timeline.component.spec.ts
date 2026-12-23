import { ComponentFixture, TestBed } from '@angular/core/testing'
import { TimelineBlock, TimelineLane } from '../../../core/models'
import { AgentTimelineComponent } from './agent-timeline.component'

/** Structural view over the component's protected signals for assertions. */
interface TimelineInternals {
  effectiveNowSec: () => number
  axisEnd: () => number
  ticks: () => { sec: number; label: string; hidden: boolean }[]
  effectiveLanes: () => TimelineLane[]
  blockTooltip: (block: TimelineBlock) => string
  widthPct: (block: TimelineBlock) => number
  isSelected: (block: TimelineBlock) => boolean
  trackBlock: (block: TimelineBlock) => string
}

function lane(overrides: Partial<TimelineLane> = {}): TimelineLane {
  return {
    id: 'agent:builder',
    label: 'builder',
    subtitle: 'builder',
    kind: 'agent',
    tone: 'violet',
    blocks: [],
    ...overrides,
  }
}

describe('AgentTimelineComponent', () => {
  let fixture: ComponentFixture<AgentTimelineComponent>

  beforeEach(async () => {
    await TestBed.configureTestingModule({ imports: [AgentTimelineComponent] }).compileComponents()
    // Freeze wall time before creating the component clock signal.
    jest.useFakeTimers()
    jest.setSystemTime(new Date('2026-10-03T10:00:00.000Z'))
    fixture = TestBed.createComponent(AgentTimelineComponent)
  })

  afterEach(() => {
    jest.useRealTimers()
  })

  function render(inputs: {
    lanes: TimelineLane[]
    nowSec: number
    activelyRunning: boolean
    timelineOriginAt?: string
    selected?: import('../../../core/models').BlockSelection | null
  }): TimelineInternals {
    fixture.componentRef.setInput('lanes', inputs.lanes)
    fixture.componentRef.setInput('nowSec', inputs.nowSec)
    fixture.componentRef.setInput('activelyRunning', inputs.activelyRunning)
    if (inputs.timelineOriginAt) fixture.componentRef.setInput('timelineOriginAt', inputs.timelineOriginAt)
    if (inputs.selected !== undefined) fixture.componentRef.setInput('selected', inputs.selected)
    fixture.detectChanges()
    return fixture.componentInstance as unknown as TimelineInternals
  }

  function marker(waitId: string, startSec: number): TimelineBlock {
    return {
      label: 'Human wait',
      kind: 'human_wait',
      waitId,
      waitState: 'interrupted',
      waitEndRecorded: false,
      stepId: 'design',
      attemptId: 'a',
      startSec,
      endSec: startSec,
      status: 'cancelled',
    }
  }

  it.each([0, 2])('stacks short click targets %s seconds apart and preserves their elapsed time', (gap) => {
    const blocks = [marker('q1', 10), marker('q2', 10 + gap), marker('q3', 10), marker('q4', 10)]
    const component = render({
      lanes: [lane({ id: 'engineer', kind: 'human', tone: 'amber', blocks })],
      nowSec: 500,
      activelyRunning: false,
      selected: { kind: 'human_wait', waitId: 'q1', stepId: 'design' },
    })
    const rendered = component.effectiveLanes()[0]!.blocks
    expect(rendered.map((b) => b.stackSize)).toEqual([4, 4, 4, 4])
    expect(rendered.map((b) => b.endSec - b.startSec)).toEqual([0, 0, 0, 0])
    expect(rendered.map(component.trackBlock)).toEqual(['q1', 'q2', 'q3', 'q4'])
    expect(rendered.map((b) => component.isSelected(b))).toEqual([true, false, false, false])
    const host = fixture.nativeElement as HTMLElement
    expect(host.querySelector<HTMLElement>('.lane')?.style.height).toBe('120px')
    const buttons = Array.from(host.querySelectorAll<HTMLButtonElement>('.block--human-wait'))
    expect(new Set(buttons.map((button) => button.style.top)).size).toBe(4)
    const selected = jest.fn()
    fixture.componentInstance.blockSelect.subscribe(selected)
    buttons.forEach((button) => {
      expect(button.style.height).toBe('24px')
      expect(button.textContent).toContain('elapsed 0s')
      button.click()
    })
    expect(selected.mock.calls.map(([block]) => block.waitId)).toEqual(['q1', 'q2', 'q3', 'q4'])
    fixture.componentRef.setInput('selected', { stepId: 'design', attemptId: 'a' })
    expect(component.isSelected(rendered[0]!)).toBe(false)
  })

  it('does not stack separated human blocks or agent lanes', () => {
    const component = render({
      lanes: [
        lane({ id: 'engineer', kind: 'human', blocks: [marker('q1', 10), marker('q2', 100)] }),
        lane({ blocks: [marker('q3', 10), marker('q4', 10)] }),
      ],
      nowSec: 500,
      activelyRunning: false,
    })
    expect(
      component
        .effectiveLanes()
        .flatMap((l) => l.blocks)
        .every((b) => b.stackIndex === undefined)
    ).toBe(true)
    expect((fixture.nativeElement as HTMLElement).querySelector('.block--stacked')).toBeNull()
  })

  it('extends only live waits while an agent is suspended', () => {
    const open: TimelineBlock = { ...marker('q1', 5), waitState: 'waiting', endSec: 30, status: 'waiting_human' }
    const answered: TimelineBlock = { ...marker('q2', 15), waitState: 'answered', endSec: 19, status: 'completed' }
    const agent: TimelineBlock = {
      label: 'Agent',
      startSec: 0,
      endSec: 10,
      status: 'waiting_human',
      activeDurationSec: 5,
    }
    const lanes = [lane({ id: 'engineer', kind: 'human', blocks: [open, answered] }), lane({ blocks: [agent] })]
    const component = render({ lanes, nowSec: 30, activelyRunning: false, timelineOriginAt: '2026-10-03T09:59:30Z' })
    jest.advanceTimersByTime(4000)
    fixture.detectChanges()
    expect(component.effectiveNowSec()).toBe(34)
    expect(component.effectiveLanes()[0]?.blocks.map((b) => b.endSec)).toEqual([34, 19])
    expect(component.effectiveLanes()[1]?.blocks).toEqual([agent])
    fixture.componentRef.setInput('lanes', [
      { ...lanes[0], blocks: [{ ...open, waitUnconfirmed: true }, answered] },
      lanes[1],
    ])
    fixture.detectChanges()
    jest.advanceTimersByTime(4000)
    expect(component.effectiveNowSec()).toBe(30)
    expect(component.effectiveLanes()[0]?.blocks[0]?.endSec).toBe(30)
  })

  it('advances the effective now while running and freezes once terminal', () => {
    const timelineOriginAt = new Date('2026-10-03T09:59:30.000Z').toISOString() // 30s ago

    const component = render({ lanes: [lane()], nowSec: 5, activelyRunning: true, timelineOriginAt })
    expect(component.effectiveNowSec()).toBe(30)

    jest.advanceTimersByTime(4000)
    fixture.detectChanges()
    const running = component.effectiveNowSec()
    expect(running).toBeGreaterThanOrEqual(34)

    // Suspended status: the local active clock stops and stays frozen.
    fixture.componentRef.setInput('activelyRunning', false)
    fixture.detectChanges()
    const frozen = component.effectiveNowSec()

    jest.advanceTimersByTime(10000)
    fixture.detectChanges()
    expect(component.effectiveNowSec()).toBe(frozen)
  })

  it('does not regress when an older running snapshot arrives over SSE', () => {
    const timelineOriginAt = new Date('2026-10-03T09:59:30.000Z').toISOString()
    const component = render({ lanes: [lane()], nowSec: 28, activelyRunning: true, timelineOriginAt })
    expect(component.effectiveNowSec()).toBe(30)

    fixture.componentRef.setInput('nowSec', 20)
    fixture.detectChanges()
    expect(component.effectiveNowSec()).toBe(30)
  })

  it('keeps a non-zero axis for an empty snapshot', () => {
    const component = render({ lanes: [lane()], nowSec: 0, activelyRunning: false })
    expect(component.axisEnd()).toBeGreaterThan(0)
  })

  it('does not advance the effective now for a terminal run', () => {
    const timelineOriginAt = new Date('2026-10-03T09:59:30.000Z').toISOString()

    const component = render({ lanes: [lane()], nowSec: 42, activelyRunning: false, timelineOriginAt })
    // Any elapsed-based value would be ~30s; the input now wins as base.
    expect(component.effectiveNowSec()).toBe(42)

    jest.advanceTimersByTime(5000)
    fixture.detectChanges()
    expect(component.effectiveNowSec()).toBe(42)
  })

  it('extends running blocks up to the effective now and leaves terminal blocks untouched', () => {
    const timelineOriginAt = new Date('2026-10-03T09:59:00.000Z').toISOString() // 60s ago

    const running = lane({ blocks: [{ label: 'build', startSec: 0, endSec: 10, status: 'running' }] })
    const done = lane({
      id: 'code',
      blocks: [{ label: 'plan', startSec: 0, endSec: 5, status: 'completed' }],
    })

    const component = render({ lanes: [running, done], nowSec: 12, activelyRunning: true, timelineOriginAt })
    const effective = component.effectiveLanes()

    expect(effective[0]?.blocks[0]?.endSec).toBeGreaterThanOrEqual(12)
    expect(effective[1]?.blocks[0]?.endSec).toBe(5)
    // The original input lanes are never mutated.
    expect(running.blocks[0]?.endSec).toBe(10)
  })

  it('does not advance or extend a waiting-human block while suspended', () => {
    const architect = lane({
      label: 'Architect',
      blocks: [{ label: 'technical-design', startSec: 5, endSec: 20, status: 'waiting_human' }],
    })
    const component = render({ lanes: [architect], nowSec: 20, activelyRunning: false })

    jest.advanceTimersByTime(10000)
    fixture.detectChanges()

    expect(component.effectiveNowSec()).toBe(20)
    expect(component.effectiveLanes()[0]?.blocks[0]?.endSec).toBe(20)
    expect(fixture.nativeElement.querySelector('.block--waiting')).not.toBeNull()
  })

  it('keeps visual minimum width separate from the displayed duration', () => {
    const short = lane({
      blocks: [{ label: 'short', startSec: 0, endSec: 3, status: 'completed' }],
    })
    const component = render({ lanes: [short], nowSec: 120, activelyRunning: false })

    expect(component.widthPct(short.blocks[0]!)).toBe(3.5)
    expect(fixture.nativeElement.querySelector('.block')?.getAttribute('aria-label')).toBe('short, completed')
  })

  it('contains a long waiting-human label without changing its elapsed duration', () => {
    const waiting = lane({
      blocks: [
        {
          label: 'An intentionally very long agent attempt label that must stay inside its bar',
          startSec: 0,
          endSec: 41.2,
          status: 'waiting_human',
        },
      ],
    })
    const component = render({ lanes: [waiting], nowSec: 41.2, activelyRunning: false })

    expect(component.effectiveLanes()[0]?.blocks[0]?.endSec).toBe(41.2)
    expect(fixture.nativeElement.querySelector('.block-dur')?.textContent?.trim()).toBe('elapsed 41.20s')
    expect(fixture.nativeElement.querySelector('.sf-spacer-inline')).not.toBeNull()
  })

  describe('blockTooltip', () => {
    it('builds a minimal tooltip for a plain block', () => {
      const component = render({ lanes: [lane()], nowSec: 10, activelyRunning: false })
      const block: TimelineBlock = { label: 'build', startSec: 0, endSec: 10, status: 'completed' }
      expect(component.blockTooltip(block)).toBe('build \u00b7 completed')
    })

    it('includes stepId in the tooltip when it differs from the label', () => {
      const component = render({ lanes: [lane()], nowSec: 10, activelyRunning: false })
      const block: TimelineBlock = {
        label: 'Build \u00b7 attempt 1',
        stepId: 'build',
        startSec: 0,
        endSec: 10,
        status: 'failed',
      }
      const tooltip = component.blockTooltip(block)
      expect(tooltip).toContain('step: build')
      expect(tooltip).toContain('failed')
    })

    it('includes agentName, attemptNumber, caseId and failureCode when present', () => {
      const component = render({ lanes: [lane()], nowSec: 10, activelyRunning: false })
      const block: TimelineBlock = {
        label: 'Build \u00b7 attempt 1',
        stepId: 'build',
        startSec: 0,
        endSec: 10,
        status: 'failed',
        agentName: 'builder',
        attemptNumber: 1,
        caseId: 'case-1',
        failureCode: 'VERIFICATION_FAILED',
      }
      const tooltip = component.blockTooltip(block)
      expect(tooltip).toContain('agent: builder')
      expect(tooltip).toContain('attempt #1')
      expect(tooltip).toContain('case: case-1')
      expect(tooltip).toContain('failure: VERIFICATION_FAILED')
    })
  })

  it('renders the sub-case badge with its case ID', () => {
    render({
      lanes: [
        lane({
          blocks: [
            {
              label: 'Build',
              stepId: 'build',
              startSec: 0,
              endSec: 40,
              status: 'failed',
              caseId: 'child-case',
              subCase: true,
            },
          ],
        }),
      ],
      nowSec: 40,
      activelyRunning: false,
    })
    const host = fixture.nativeElement as HTMLElement
    expect(host.querySelector('.block-meta-item[title="child-case"]')?.textContent).toBe('sub-case')
  })

  describe('isSelected', () => {
    it('returns false when nothing is selected', () => {
      const component = render({ lanes: [lane()], nowSec: 10, activelyRunning: false })
      const block: TimelineBlock = { label: 'build', stepId: 'build', startSec: 0, endSec: 10, status: 'completed' }
      expect(component.isSelected(block)).toBe(false)
    })

    it('matches by stepId when present', () => {
      const component = render({ lanes: [lane()], nowSec: 10, activelyRunning: false, selected: { stepId: 'build' } })
      const block: TimelineBlock = {
        label: 'Build \u00b7 attempt 1',
        stepId: 'build',
        startSec: 0,
        endSec: 10,
        status: 'completed',
      }
      expect(component.isSelected(block)).toBe(true)
    })

    it('falls back to label matching when stepId is absent', () => {
      const component = render({ lanes: [lane()], nowSec: 10, activelyRunning: false, selected: { stepId: 'request' } })
      const block: TimelineBlock = { label: 'request', startSec: 0, endSec: 5, status: 'completed' }
      expect(component.isSelected(block)).toBe(true)
    })

    it('does not match a block with a different stepId', () => {
      const component = render({ lanes: [lane()], nowSec: 10, activelyRunning: false, selected: { stepId: 'plan' } })
      const block: TimelineBlock = { label: 'build', stepId: 'build', startSec: 0, endSec: 10, status: 'completed' }
      expect(component.isSelected(block)).toBe(false)
    })

    it('remains stable when the block label changes (SSE refresh scenario)', () => {
      // Simulate: user clicked on attempt 1, then SSE refresh changes label to attempt 2
      const component = render({ lanes: [lane()], nowSec: 10, activelyRunning: false, selected: { stepId: 'build' } })
      // Attempt 1 block (before refresh)
      const attempt1: TimelineBlock = {
        label: 'Build \u00b7 attempt 1',
        stepId: 'build',
        startSec: 0,
        endSec: 10,
        status: 'failed',
      }
      // Attempt 2 block (after refresh - label changed but stepId is stable)
      const attempt2: TimelineBlock = {
        label: 'Build \u00b7 attempt 2',
        stepId: 'build',
        startSec: 15,
        endSec: 30,
        status: 'running',
      }
      // Logical step selection still intentionally highlights its whole history.
      expect(component.isSelected(attempt1)).toBe(true)
      expect(component.isSelected(attempt2)).toBe(true)
    })
  })

  it('highlights only the exact clicked attempt or execution', () => {
    const component = render({
      lanes: [lane()],
      nowSec: 10,
      activelyRunning: false,
      selected: { stepId: 'build', attemptId: 'attempt-1' },
    })
    expect(
      component.isSelected({
        label: 'first',
        stepId: 'build',
        attemptId: 'attempt-1',
        startSec: 0,
        endSec: 1,
        status: 'failed',
      })
    ).toBe(true)
    expect(
      component.isSelected({
        label: 'second',
        stepId: 'build',
        attemptId: 'attempt-2',
        startSec: 2,
        endSec: 3,
        status: 'running',
      })
    ).toBe(false)
    fixture.componentRef.setInput('selected', { stepId: 'build', executionId: 'execution-1' })
    fixture.detectChanges()
    expect(
      component.isSelected({
        label: 'code one',
        stepId: 'build',
        executionId: 'execution-1',
        startSec: 0,
        endSec: 1,
        status: 'completed',
      })
    ).toBe(true)
    expect(
      component.isSelected({
        label: 'code two',
        stepId: 'build',
        executionId: 'execution-2',
        startSec: 2,
        endSec: 3,
        status: 'running',
      })
    ).toBe(false)
  })

  it('keeps a durable pending correction execution visible without showing ordinary planned work', () => {
    const correction = lane({
      blocks: [
        {
          label: 'Implement · execution 2',
          stepId: 'implement',
          executionId: 'exec-2',
          startSec: 4,
          endSec: 4,
          status: 'pending',
        },
      ],
    })
    const component = render({ lanes: [correction], nowSec: 10, activelyRunning: false })
    expect(component.effectiveLanes()[0]?.blocks).toHaveLength(1)
    expect(fixture.nativeElement.querySelector('button.block')?.getAttribute('aria-label')).toBe(
      'Implement · execution 2, waiting'
    )
  })

  it('keeps a planned Thor lane empty while Tony failed remains truthfully visible', () => {
    const tony = lane({
      id: 'agent:Tony_Starck',
      label: 'Tony_Starck',
      blocks: [{ label: 'Tony failed', startSec: 2, endSec: 4, status: 'failed' }],
    })
    const thor = lane({
      id: 'agent:Thor',
      label: 'Thor',
      subtitle: 'Thor',
      blocks: [
        { label: 'Thor pending', startSec: 4, endSec: 6, status: 'pending' },
        { label: 'Thor ready', startSec: 6, endSec: 8, status: 'ready' },
      ],
    })
    const component = render({ lanes: [tony, thor], nowSec: 60, activelyRunning: true })

    expect(component.effectiveLanes().map((candidate) => [candidate.label, candidate.blocks.length])).toEqual([
      ['Tony_Starck', 1],
      ['Thor', 0],
    ])
    expect(fixture.nativeElement.querySelectorAll('.row.lane')).toHaveLength(2)
    expect(fixture.nativeElement.textContent).toContain('Thor')
    const labels = [...fixture.nativeElement.querySelectorAll('button.block')].map((button: Element) =>
      button.getAttribute('aria-label')
    )
    expect(labels).toEqual(expect.arrayContaining([expect.stringContaining('Tony failed, failed')]))
    expect(labels.some((label: string | null) => label?.startsWith('Thor'))).toBe(false)
  })

  describe('adaptive time axis', () => {
    const originalResizeObserver = (globalThis as { ResizeObserver?: unknown }).ResizeObserver
    let resize: (width: number) => void

    beforeEach(() => {
      class FakeResizeObserver {
        constructor(callback: (entries: { contentRect: { width: number } }[]) => void) {
          resize = (width) => callback([{ contentRect: { width } }])
        }
        observe(): void {}
        disconnect(): void {}
      }
      ;(globalThis as { ResizeObserver?: unknown }).ResizeObserver = FakeResizeObserver
    })

    afterEach(() => {
      ;(globalThis as { ResizeObserver?: unknown }).ResizeObserver = originalResizeObserver
    })

    function axisLabels(): string[] {
      return Array.from((fixture.nativeElement as HTMLElement).querySelectorAll('.axis .tick')).map((tick) =>
        (tick.textContent ?? '').trim()
      )
    }

    function nowBadge(): string {
      return ((fixture.nativeElement as HTMLElement).querySelector('.axis .now-badge')?.textContent ?? '').trim()
    }

    it.each([
      [940, ['0', '30m', '1h', '1h 30m', '2h', '2h 30m'], 12600],
      [600, ['0', '1h', '2h'], 14400],
      [350, ['0', '2h'], 14400],
    ])('adapts the step to a %s px axis and hides the label under the now badge', (width, labels, axisEnd) => {
      const component = render({ lanes: [lane()], nowSec: 10733, activelyRunning: false })
      fixture.detectChanges() // the view effect observing the axis track runs once the view query is resolved
      resize(width)
      fixture.detectChanges()
      expect(axisLabels()).toEqual(labels)
      expect(axisEnd).toBe(component.axisEnd())
      expect(nowBadge()).toBe('2h 58m')
    })

    it('keeps every grid line when a label is hidden', () => {
      const component = render({ lanes: [lane()], nowSec: 10733, activelyRunning: false })
      fixture.detectChanges()
      resize(940)
      fixture.detectChanges()
      // 7 ticks (0 → 3h by 30m), the 3h one has no label under the now badge.
      expect(component.ticks().map((tick) => tick.hidden)).toEqual([false, false, false, false, false, false, true])
      expect(axisLabels()).toHaveLength(6)
    })

    it('falls back to a 10 tick budget before the axis is measured', () => {
      render({ lanes: [lane()], nowSec: 10733, activelyRunning: false })
      expect(axisLabels()).toEqual(['0', '30m', '1h', '1h 30m', '2h', '2h 30m'])
    })
  })
})
