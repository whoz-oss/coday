import { ComponentFixture, TestBed } from '@angular/core/testing'
import type { ProjectVisibility } from '@whoz-oss/agentos-api-client'
import { ProjectVisibilityToggleComponent } from './project-visibility-toggle.component'

describe('ProjectVisibilityToggleComponent', () => {
  let fixture: ComponentFixture<ProjectVisibilityToggleComponent>
  let emitted: ProjectVisibility[]

  function render(inputs: Record<string, unknown> = {}): void {
    TestBed.configureTestingModule({ imports: [ProjectVisibilityToggleComponent] })
    fixture = TestBed.createComponent(ProjectVisibilityToggleComponent)
    emitted = []
    fixture.componentInstance.visibilityChange.subscribe((v) => emitted.push(v))
    fixture.componentRef.setInput('controlId', 'vis')
    fixture.componentRef.setInput('visibility', 'PUBLIC')
    for (const [key, value] of Object.entries(inputs)) fixture.componentRef.setInput(key, value)
    fixture.detectChanges()
  }

  const host = () => fixture.nativeElement as HTMLElement
  const toggle = () => host().querySelector('#vis') as HTMLInputElement
  const hint = () => host().querySelector('#vis-hint') as HTMLElement

  afterEach(() => TestBed.resetTestingModule())

  it('is an unchecked switch labelled Private for a public project', () => {
    render({ namespaceName: 'Acme' })

    expect(toggle().type).toBe('checkbox')
    expect(toggle().getAttribute('role')).toBe('switch')
    expect(toggle().checked).toBe(false)
    expect(host().querySelector('label')?.textContent).toContain('Private')
    expect(toggle().getAttribute('aria-describedby')).toBe('vis-hint')
  })

  it('names the namespace in the public hint, and says only members open the content', () => {
    render({ namespaceName: 'Acme' })

    expect(hint().querySelector('strong')?.textContent).toBe('Acme')
    expect(hint().textContent).toContain('Visible to everyone in Acme.')
    expect(hint().textContent).toContain('Only members can open its content')
  })

  it('introduces a personal namespace', () => {
    render({ namespaceName: 'patrice', personal: true })

    expect(hint().textContent).toContain('your personal namespace patrice')
  })

  it('says "this namespace" when the name is not known', () => {
    render({ namespaceName: null })

    expect(hint().textContent).toContain('Visible to everyone in this namespace.')
    expect(hint().querySelector('strong')).toBeNull()
  })

  it('is checked for a private project, and explains the invitation', () => {
    render({ visibility: 'PRIVATE', namespaceName: 'Acme' })

    expect(toggle().checked).toBe(true)
    expect(hint().textContent).toContain('Only members can see that this project exists')
    expect(hint().textContent).toContain('invitation')
    expect(hint().textContent).not.toContain('Acme')
  })

  it('never suggests that the namespace can read the content', () => {
    render({ namespaceName: 'Acme' })
    const publicHint = hint().textContent ?? ''
    fixture.componentRef.setInput('visibility', 'PRIVATE')
    fixture.detectChanges()
    const privateHint = hint().textContent ?? ''

    for (const text of [publicHint, privateHint]) {
      expect(text).not.toContain('anyone can')
      expect(text).not.toContain('can read')
    }
  })

  it('emits PRIVATE then PUBLIC as it is clicked', () => {
    render()

    toggle().click()
    fixture.detectChanges()
    toggle().click()
    fixture.detectChanges()

    expect(emitted).toEqual(['PRIVATE', 'PUBLIC'])
  })

  it('disables the input', () => {
    render({ disabled: true })

    expect(toggle().disabled).toBe(true)
  })
})
