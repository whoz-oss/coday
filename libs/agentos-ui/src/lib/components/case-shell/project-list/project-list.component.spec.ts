import { ComponentFixture, TestBed } from '@angular/core/testing'
import type { ProjectListItem } from '@whoz-oss/agentos-api-client'
import { ProjectListAction, ProjectListComponent } from './project-list.component'

describe('ProjectListComponent', () => {
  const item = (id: string, accessible = true, name = id): ProjectListItem => ({
    id,
    namespaceId: 'ns-1',
    name,
    accessible,
    role: accessible ? 'MEMBER' : null,
  })

  let fixture: ComponentFixture<ProjectListComponent>
  let actions: ProjectListAction[]

  function render(inputs: Record<string, unknown> = {}): void {
    TestBed.configureTestingModule({ imports: [ProjectListComponent] })
    fixture = TestBed.createComponent(ProjectListComponent)
    actions = []
    fixture.componentInstance.action.subscribe((action) => actions.push(action))
    for (const [name, value] of Object.entries(inputs)) fixture.componentRef.setInput(name, value)
    fixture.detectChanges()
  }

  const host = () => fixture.nativeElement as HTMLElement
  const rows = () => Array.from(host().querySelectorAll<HTMLButtonElement>('.project-list__item'))
  /** The visible label of a row: the name, without the icon ligature that sits in the same button. */
  const names = () => rows().map((row) => row.querySelector('.project-list__name')?.textContent?.trim())

  afterEach(() => TestBed.resetTestingModule())

  it('lists the Namespace row first, then every project, accessible or not', () => {
    render({ projects: [item('a'), item('b', false)] })

    expect(names()).toEqual(['Namespace', 'a', 'b'])
  })

  it('locks a project the caller is not a member of: disabled, with the reason', () => {
    render({ projects: [item('secret', false)] })
    const locked = rows()[1]

    expect(locked.disabled).toBe(true)
    expect(locked.getAttribute('title')).toBe('You are not a member of this project')
    expect(locked.textContent).toContain('lock')
  })

  it('does not emit for a locked project', () => {
    render({ projects: [item('secret', false)] })

    rows()[1].click()

    expect(actions).toEqual([])
  })

  it('selects an accessible project', () => {
    render({ projects: [item('a')] })

    rows()[1].click()

    expect(actions).toEqual([{ kind: 'select', projectId: 'a' }])
  })

  it('goes back to the namespace level', () => {
    render({ projects: [item('a')], selectedProjectId: 'a' })

    rows()[0].click()

    expect(actions).toEqual([{ kind: 'namespace' }])
  })

  it('highlights the namespace row at namespace level, and the project in view otherwise', () => {
    render({ projects: [item('a')] })
    expect(rows()[0].classList).toContain('project-list__item--active')

    fixture.componentRef.setInput('selectedProjectId', 'a')
    fixture.detectChanges()

    expect(rows()[0].classList).not.toContain('project-list__item--active')
    expect(rows()[1].classList).toContain('project-list__item--active')
    expect(rows()[1].getAttribute('aria-current')).toBe('true')
  })

  it('offers the settings gear on the project in view, for an admin only', () => {
    render({ projects: [item('a')], selectedProjectId: 'a', canAdministerSelected: false })
    expect(host().querySelector('.project-list__gear')).toBeNull()

    fixture.componentRef.setInput('canAdministerSelected', true)
    fixture.detectChanges()
    ;(host().querySelector('.project-list__gear') as HTMLButtonElement).click()

    expect(actions).toEqual([{ kind: 'configure', projectId: 'a' }])
  })

  it('offers New project to a namespace member, and hides it otherwise', () => {
    render({ projects: [] })
    ;(host().querySelector('.project-list__new') as HTMLButtonElement).click()
    expect(actions).toEqual([{ kind: 'create' }])

    fixture.componentRef.setInput('canCreate', false)
    fixture.detectChanges()
    expect(host().querySelector('.project-list__new')).toBeNull()
  })

  it('marks a private project, with a tooltip and a text for screen readers', () => {
    render({ projects: [{ ...item('secret'), visibility: 'PRIVATE' }] })
    const marker = rows()[1].querySelector('.project-list__private') as HTMLElement

    expect(marker).not.toBeNull()
    expect(marker.getAttribute('title')).toBe(
      'Private: only members of the project and namespace admins see that it exists'
    )
    expect(rows()[1].textContent).toContain('private project')
  })

  it('shows no marker on a public project, nor on one with no visibility', () => {
    render({ projects: [{ ...item('a'), visibility: 'PUBLIC' }, item('b')] })

    expect(host().querySelector('.project-list__private')).toBeNull()
  })

  it('does not filter: every project it is given is listed, private ones included', () => {
    render({ projects: [item('a'), { ...item('secret'), visibility: 'PRIVATE' }] })

    expect(names()).toEqual(['Namespace', 'a', 'secret'])
  })

  it('says there is no project yet', () => {
    render({ projects: [] })

    expect(host().textContent).toContain('No project yet.')
  })
})
