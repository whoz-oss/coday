import { ComponentFixture, TestBed } from '@angular/core/testing'
import { signal } from '@angular/core'
import { AppVersionStateService } from '../../services/app-version-state.service'
import { AppVersionComponent } from './app-version.component'

describe('AppVersionComponent', () => {
  let label: ReturnType<typeof signal<string | null>>
  let fullVersion: ReturnType<typeof signal<string | null>>
  let load: jest.Mock

  function render(align?: 'start' | 'center'): ComponentFixture<AppVersionComponent> {
    TestBed.configureTestingModule({
      providers: [{ provide: AppVersionStateService, useValue: { label, fullVersion, load } }],
    })
    const fixture = TestBed.createComponent(AppVersionComponent)
    if (align) fixture.componentRef.setInput('align', align)
    fixture.detectChanges()
    return fixture
  }

  const line = (fixture: ComponentFixture<AppVersionComponent>): HTMLParagraphElement =>
    (fixture.nativeElement as HTMLElement).querySelector<HTMLParagraphElement>('p.app-version')!

  beforeEach(() => {
    label = signal<string | null>('v3.52.0')
    fullVersion = signal<string | null>('3.52.0')
    load = jest.fn()
  })

  afterEach(() => TestBed.resetTestingModule())

  it('asks the state to load the version once', () => {
    render()

    expect(load).toHaveBeenCalledTimes(1)
  })

  it('renders the label as the text of a paragraph, not inside a button', () => {
    const fixture = render()

    expect(line(fixture).textContent?.trim()).toBe('v3.52.0')
    expect(line(fixture).closest('button')).toBeNull()
  })

  it('puts the full version in the tooltip', () => {
    fullVersion.set('0.0.0-workstream-forge.12')
    label.set('v0.0.0')
    const fixture = render()

    expect(line(fixture).title).toBe('AgentOS 0.0.0-workstream-forge.12')
  })

  it('says in the tooltip that the version is unknown, since the rail can cut the line', () => {
    label.set('version unknown')
    fullVersion.set(null)
    const fixture = render()

    expect(line(fixture).textContent?.trim()).toBe('version unknown')
    expect(line(fixture).title).toBe('AgentOS version unknown')
  })

  it('keeps the raw value in the tooltip when the label is unknown but a version was returned', () => {
    label.set('version unknown')
    fullVersion.set('dev')
    const fixture = render()

    expect(line(fixture).title).toBe('AgentOS dev')
  })

  it('has a generic tooltip only before the answer', () => {
    label.set(null)
    fullVersion.set(null)
    const fixture = render()

    expect(line(fixture).title).toBe('AgentOS version')
  })

  it('is aligned at the start by default, and centred on request', () => {
    expect(line(render()).classList).not.toContain('app-version--center')
    TestBed.resetTestingModule()

    expect(line(render('center')).classList).toContain('app-version--center')
  })

  it('renders an empty line while the version is on its way, then the label', () => {
    label.set(null)
    fullVersion.set(null)
    const fixture = render()
    expect(line(fixture)).not.toBeNull()
    expect(line(fixture).textContent?.trim()).toBe('')

    label.set('v3.52.0')
    fixture.detectChanges()

    expect(line(fixture).textContent?.trim()).toBe('v3.52.0')
  })
})
