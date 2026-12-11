import { ComponentFixture, TestBed } from '@angular/core/testing'
import type { MemberItem } from '@whoz-oss/agentos-api-client'
import { ProjectMembersPanelComponent } from './project-members-panel.component'

describe('ProjectMembersPanelComponent', () => {
  const member = (id: string, over: Partial<MemberItem> = {}): MemberItem =>
    ({
      id,
      email: `${id}@acme.test`,
      externalId: id,
      firstname: id,
      role: 'MEMBER',
      guest: false,
      ...over,
    }) as MemberItem

  let fixture: ComponentFixture<ProjectMembersPanelComponent>

  function render(inputs: Record<string, unknown> = {}): void {
    TestBed.configureTestingModule({ imports: [ProjectMembersPanelComponent] })
    fixture = TestBed.createComponent(ProjectMembersPanelComponent)
    for (const [name, value] of Object.entries(inputs)) fixture.componentRef.setInput(name, value)
    fixture.detectChanges()
  }

  const host = () => fixture.nativeElement as HTMLElement
  const rows = () => Array.from(host().querySelectorAll('.project-members__row'))

  afterEach(() => TestBed.resetTestingModule())

  it('lists the members with their role, and the guests apart with a guest tag', () => {
    render({
      members: [member('a', { role: 'ADMIN' }), member('b'), member('g', { guest: true })],
    })
    const sections = host().querySelectorAll('ds-panel-section')

    expect(sections[0].querySelectorAll('.project-members__row')).toHaveLength(2)
    expect(sections[0].textContent).toContain('admin')
    expect(sections[1].querySelectorAll('.project-members__row')).toHaveLength(1)
    expect(sections[1].textContent).toContain('guest')
  })

  it('says so when there is nobody yet', () => {
    render({ members: [] })

    expect(rows()).toHaveLength(0)
    expect(host().textContent).toContain('No members yet.')
    expect(host().textContent).toContain('No guests.')
  })

  it('is read-only: no role select and no remove button', () => {
    render({ members: [member('a')] })

    expect(host().querySelector('select')).toBeNull()
    expect(host().querySelector('button[title^="Remove"]')).toBeNull()
  })

  it('offers "Manage members" to an administrator only', () => {
    render({ members: [member('a')], canManage: false })
    expect(host().querySelector('[data-track="ProjectMembers-manage"]')).toBeNull()

    fixture.componentRef.setInput('canManage', true)
    fixture.detectChanges()
    const emitted: string[] = []
    fixture.componentInstance.manageRequested.subscribe(() => emitted.push('manage'))
    ;(host().querySelector('[data-track="ProjectMembers-manage"]') as HTMLButtonElement).click()

    expect(emitted).toEqual(['manage'])
  })

  it('does not repeat the email when it is the label', () => {
    render({ members: [{ id: 'x', email: 'x@acme.test', externalId: 'x', role: 'MEMBER' }] })

    expect(host().querySelectorAll('.project-members__email')).toHaveLength(0)
  })
})
