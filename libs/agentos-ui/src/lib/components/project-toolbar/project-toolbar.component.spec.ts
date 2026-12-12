import { ComponentFixture, TestBed } from '@angular/core/testing'
import type { MemberItem } from '@whoz-oss/agentos-api-client'
import { MAX_TOOLBAR_AVATARS, ProjectToolbarComponent } from './project-toolbar.component'

describe('ProjectToolbarComponent', () => {
  const member = (id: string, over: Partial<MemberItem> = {}): MemberItem =>
    ({ id, email: '', externalId: id, firstname: id, role: 'MEMBER', guest: false, ...over }) as MemberItem

  let fixture: ComponentFixture<ProjectToolbarComponent>

  function render(inputs: Record<string, unknown> = {}): void {
    TestBed.configureTestingModule({ imports: [ProjectToolbarComponent] })
    fixture = TestBed.createComponent(ProjectToolbarComponent)
    for (const [name, value] of Object.entries(inputs)) fixture.componentRef.setInput(name, value)
    fixture.detectChanges()
  }

  const host = () => fixture.nativeElement as HTMLElement
  const persons = () => Array.from(host().querySelectorAll('.project-toolbar__person'))

  afterEach(() => TestBed.resetTestingModule())

  it('names the project', () => {
    render({ projectName: 'Alpha' })

    expect(host().querySelector('.project-toolbar__title')?.textContent?.trim()).toBe('Alpha')
  })

  it('draws an avatar for each member, guests included', () => {
    render({ members: [member('a'), member('b'), member('g', { guest: true })] })

    expect(persons()).toHaveLength(3)
  })

  it('shows the initials of a member who has no Gravatar', () => {
    render({ members: [member('ada', { firstname: 'Ada', lastname: 'Lovelace' })] })

    expect(persons()[0].textContent).toContain('AL')
  })

  it('caps the avatars and counts the others', () => {
    const many = Array.from({ length: MAX_TOOLBAR_AVATARS + 3 }, (_, i) => member(`u${i}`))
    render({ members: many })

    expect(persons()).toHaveLength(MAX_TOOLBAR_AVATARS)
    expect(host().querySelector('.project-toolbar__more')?.textContent?.trim()).toBe('+3')
  })

  it('names everybody in the tooltip of the avatars, the hidden ones included', () => {
    const many = Array.from({ length: MAX_TOOLBAR_AVATARS + 1 }, (_, i) => member(`u${i}`))
    render({ members: many })

    const title = host().querySelector('.project-toolbar__members')?.getAttribute('title') ?? ''
    expect(title).toContain(`u${MAX_TOOLBAR_AVATARS}`)
  })

  it('shows no avatar row without members', () => {
    render({ members: [] })

    expect(host().querySelector('.project-toolbar__members')).toBeNull()
  })

  it('asks for the files and for the members', () => {
    render({ members: [member('a')] })
    const emitted: string[] = []
    fixture.componentInstance.filesRequested.subscribe(() => emitted.push('files'))
    fixture.componentInstance.membersRequested.subscribe(() => emitted.push('members'))

    const buttons = host().querySelectorAll('ds-icon-button')
    ;(buttons[0].querySelector('button') as HTMLButtonElement).click()
    ;(buttons[1].querySelector('button') as HTMLButtonElement).click()
    ;(host().querySelector('.project-toolbar__members') as HTMLButtonElement).click()

    expect(emitted).toEqual(['files', 'members', 'members'])
  })

  it('hides the Files button when it is not offered', () => {
    render({ canOpenFiles: false })

    expect(host().querySelectorAll('ds-icon-button')).toHaveLength(1)
  })
})
