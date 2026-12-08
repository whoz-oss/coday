import { TestBed } from '@angular/core/testing'
import { By } from '@angular/platform-browser'
import { MatTooltip } from '@angular/material/tooltip'
import { RunProgressComponent, RunSegment } from './run-progress.component'

const segments: RunSegment[] = [
  { key: 'plan', state: 'done', label: 'Plan: completed' },
  { key: 'build', state: 'current', label: 'Build: running' },
  { key: 'review', state: 'todo', label: 'Review: waiting' },
  { key: 'backend', state: 'skipped', label: 'Backend branch: skipped, not executed' },
]

describe('RunProgressComponent', () => {
  beforeEach(async () => {
    await TestBed.configureTestingModule({ imports: [RunProgressComponent] }).compileComponents()
  })

  function render(value: RunSegment[], label = 'Steps'): HTMLElement {
    const fixture = TestBed.createComponent(RunProgressComponent)
    fixture.componentRef.setInput('segments', value)
    fixture.componentRef.setInput('label', label)
    fixture.detectChanges()
    return fixture.nativeElement as HTMLElement
  }

  it('renders one segment per step with the class of its state', () => {
    const host = render(segments)
    const items = Array.from(host.querySelectorAll('li'))

    expect(items).toHaveLength(4)
    expect(items.map((item) => item.classList.contains('segment'))).toEqual([true, true, true, true])
    const states = ['done', 'current', 'todo', 'skipped']
    expect(items.map((item) => states.filter((state) => item.classList.contains(`segment--${state}`)))).toEqual([
      ['done'],
      ['current'],
      ['todo'],
      ['skipped'],
    ])
  })

  it('gives every segment a focusable stop with an accessible label, and the list its own label', () => {
    const host = render(segments, 'Steps: Plan: completed, Build: running')
    const items = Array.from(host.querySelectorAll('li'))

    expect(items.map((item) => item.getAttribute('aria-label'))).toEqual(segments.map((segment) => segment.label))
    expect(items.every((item) => item.getAttribute('tabindex') === '0')).toBe(true)
    expect(host.querySelector('ol')?.getAttribute('aria-label')).toBe('Steps: Plan: completed, Build: running')
  })

  it('shows the same truthful label as a tooltip', () => {
    const fixture = TestBed.createComponent(RunProgressComponent)
    fixture.componentRef.setInput('segments', [segments[3]])
    fixture.detectChanges()

    const tooltip = fixture.debugElement.query(By.directive(MatTooltip)).injector.get(MatTooltip)
    expect(tooltip.message).toBe('Backend branch: skipped, not executed')
  })

  it('mutes a skipped segment instead of rendering it as done or current', () => {
    const host = render([segments[3]!])
    const item = host.querySelector('li')

    expect(item?.classList.contains('segment--skipped')).toBe(true)
    expect(item?.classList.contains('segment--done')).toBe(false)
    expect(item?.classList.contains('segment--current')).toBe(false)
    expect(item?.getAttribute('aria-label')).toBe('Backend branch: skipped, not executed')
  })

  it('renders an empty list when there is no step', () => {
    const host = render([], 'No steps')
    expect(host.querySelectorAll('li')).toHaveLength(0)
    expect(host.querySelector('ol')?.getAttribute('aria-label')).toBe('No steps')
  })
})
