import { ComponentFixture, TestBed } from '@angular/core/testing'
import { ComposerStatusComponent } from './composer-status.component'
import { ComposerStatus } from './composer-status.utils'

describe('ComposerStatusComponent', () => {
  beforeEach(() => {
    TestBed.configureTestingModule({ imports: [ComposerStatusComponent] })
  })

  function render(status: ComposerStatus): ComponentFixture<ComposerStatusComponent> {
    const fixture = TestBed.createComponent(ComposerStatusComponent)
    fixture.componentRef.setInput('status', status)
    fixture.detectChanges()
    return fixture
  }

  const el = (fixture: ComponentFixture<ComposerStatusComponent>): HTMLElement => fixture.nativeElement as HTMLElement

  it('renders each part of the hint as a key and a label', () => {
    const fixture = render({
      state: null,
      hint: {
        parts: [
          { key: '↵', label: 'send' },
          { key: '⇧↵', label: 'new line' },
        ],
      },
    })

    expect(Array.from(el(fixture).querySelectorAll('kbd')).map((kbd) => kbd.textContent)).toEqual(['↵', '⇧↵'])
    const hint = el(fixture).querySelector('.composer-status__hint')!.textContent!.replace(/\s+/g, ' ').trim()
    expect(hint).toBe('↵ send · ⇧↵ new line')
    expect(el(fixture).querySelector('.composer-status__state')).toBeNull()
  })

  it('renders an error as an alert, with Retry only when it is retryable', () => {
    const fixture = render({ state: { kind: 'error', text: 'The message was not sent.', retry: true }, hint: null })
    expect(el(fixture).querySelector('[role="alert"]')!.textContent).toContain('The message was not sent.')

    const retried: number[] = []
    fixture.componentInstance.retry.subscribe(() => retried.push(1))
    el(fixture).querySelector<HTMLButtonElement>('button')!.click()
    expect(retried).toHaveLength(1)

    fixture.componentRef.setInput('status', { state: { kind: 'error', text: 'nope', retry: false }, hint: null })
    fixture.detectChanges()
    expect(el(fixture).querySelector('button')).toBeNull()
    expect(el(fixture).querySelector('[role="alert"]')!.textContent).toContain('nope')
  })

  it('renders the agent activity with the shared activity line', () => {
    const activity = { label: 'Reading a.ts' }
    const fixture = render({
      state: { kind: 'activity', text: activity.label, activity },
      hint: { parts: [{ key: '/btw', label: 'side question' }] },
    })

    const line = el(fixture).querySelector('agentos-agent-activity')!
    expect(line.textContent).toContain('Reading a.ts')
    expect(line.classList).toContain('agent-activity-host--inline')
    expect(el(fixture).querySelector('kbd')!.textContent).toBe('/btw')
  })

  it('renders a recording as a status with its time', () => {
    const fixture = render({ state: { kind: 'recording', text: 'Recording · 00:03' }, hint: null })
    const state = el(fixture).querySelector('.composer-status__state--recording')!
    expect(state.getAttribute('role')).toBe('status')
    expect(state.textContent).toContain('Recording · 00:03')
  })

  it('renders a broadcast notice as a status with the campaign icon, next to the team hint', () => {
    const fixture = render({
      state: { kind: 'broadcast', text: '@all will notify a large number of people (12)' },
      hint: { parts: [{ key: '@', label: 'agent or teammate' }] },
    })
    const state = el(fixture).querySelector('.composer-status__state--broadcast')!

    expect(state.getAttribute('role')).toBe('status')
    expect(state.querySelector('.composer-status__icon')!.textContent).toBe('campaign')
    expect(state.textContent).toContain('@all will notify a large number of people (12)')
    expect(el(fixture).querySelector('kbd')!.textContent).toBe('@')
  })

  it('renders a warning, a hand and a guest state with their icon', () => {
    const iconOf = (status: ComposerStatus): string | null =>
      el(render(status)).querySelector('.composer-status__icon')!.textContent
    expect(iconOf({ state: { kind: 'warning', text: 'Wait' }, hint: null })).toBe('warning')
    expect(iconOf({ state: { kind: 'hand', text: 'QA raised a hand' }, hint: null })).toBe('pan_tool')
    expect(iconOf({ state: { kind: 'guest', text: 'Guest · people only' }, hint: null })).toBe('person')
  })
})
