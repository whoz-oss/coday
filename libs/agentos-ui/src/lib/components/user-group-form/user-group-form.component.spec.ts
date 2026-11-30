import { ComponentFixture, TestBed } from '@angular/core/testing'
import { ActivatedRoute, Router } from '@angular/router'
import { AgentConfigControllerService, UserGroupControllerService } from '@whoz-oss/agentos-api-client'
import { of } from 'rxjs'
import { UserGroupFormComponent } from './user-group-form.component'

describe('UserGroupFormComponent agent sharing', () => {
  let fixture: ComponentFixture<UserGroupFormComponent>
  let groupId: string | null
  let existingAgentIds: string[]
  /** The agents each block lists, in the order the API returns them. Read when the form loads. */
  let platformAgents: Array<{ id: string; name: string }>
  let namespaceAgents: Array<{ id: string; namespaceId: string; name: string }>
  let groups: {
    findByNamespaceIdUserGroup: jest.Mock
    getByIdUserGroup: jest.Mock
    getMembersUserGroup: jest.Mock
    createUserGroup: jest.Mock
    updateUserGroup: jest.Mock
  }

  beforeEach(() => {
    groupId = null
    existingAgentIds = []
    platformAgents = [{ id: 'platform-agent', name: 'Platform assistant' }]
    namespaceAgents = [{ id: 'namespace-agent', namespaceId: 'ns-1', name: 'Namespace assistant' }]
    groups = {
      findByNamespaceIdUserGroup: jest.fn().mockReturnValue(
        of([
          {
            userGroupId: 'sales',
            namespaceId: 'ns-1',
            name: 'Sales',
            agentIds: ['platform-agent', 'namespace-agent'],
          },
        ])
      ),
      getByIdUserGroup: jest
        .fn()
        .mockImplementation(() => of({ userGroupId: groupId, name: 'Presales', agentIds: existingAgentIds })),
      getMembersUserGroup: jest.fn().mockReturnValue(of([])),
      createUserGroup: jest.fn().mockReturnValue(of({})),
      updateUserGroup: jest.fn().mockReturnValue(of({})),
    }
    TestBed.configureTestingModule({
      imports: [UserGroupFormComponent],
      providers: [
        {
          provide: ActivatedRoute,
          useValue: {
            snapshot: {
              params: { namespaceId: 'ns-1' },
              paramMap: { get: () => groupId },
              queryParamMap: { get: () => null },
            },
          },
        },
        { provide: Router, useValue: { navigate: jest.fn() } },
        { provide: UserGroupControllerService, useValue: groups },
        {
          provide: AgentConfigControllerService,
          useValue: {
            listByParentAgentConfig: jest.fn().mockImplementation(() => of(namespaceAgents)),
            listPlatformAgentsAgentConfig: jest.fn().mockImplementation(() => of(platformAgents)),
          },
        },
      ],
    })
  })

  function render(): HTMLInputElement[] {
    fixture = TestBed.createComponent(UserGroupFormComponent)
    fixture.detectChanges()
    return Array.from(
      (fixture.nativeElement as HTMLElement).querySelectorAll<HTMLInputElement>('form input[type="checkbox"]')
    )
  }

  function submit(): void {
    const element = fixture.nativeElement as HTMLElement
    const name = element.querySelector<HTMLInputElement>('#user-group-name')!
    name.value = 'Presales'
    name.dispatchEvent(new Event('input'))
    element.querySelector('form')!.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }))
    fixture.detectChanges()
  }

  it.each(['create', 'edit'])('allows sharing platform and namespace agents with another group on %s', (mode) => {
    groupId = mode === 'edit' ? 'presales' : null
    const checkboxes = render()

    expect(checkboxes).toHaveLength(2)
    for (const checkbox of checkboxes) {
      expect(checkbox.disabled).toBe(false)
      expect(checkbox.checked).toBe(false)
      checkbox.click()
    }
    fixture.detectChanges()
    expect(checkboxes.every((checkbox) => checkbox.checked)).toBe(true)
    submit()

    const payload = {
      name: 'Presales',
      agentIds: ['platform-agent', 'namespace-agent'],
      userExternalIdsToAdd: [],
      adminExternalIds: [],
    }
    if (mode === 'create') {
      expect(groups.createUserGroup).toHaveBeenCalledWith({ ...payload, namespaceId: 'ns-1' })
      expect(groups.updateUserGroup).not.toHaveBeenCalled()
    } else {
      expect(groups.updateUserGroup).toHaveBeenCalledWith('presales', { ...payload, userExternalIdsToRemove: [] })
      expect(groups.createUserGroup).not.toHaveBeenCalled()
    }
  })

  it('lists the agents already in the edited group first, and keeps that order while ticking', () => {
    groupId = 'presales'
    // Each block holds an added agent that sorts AFTER the others. The API order is neither the expected order nor
    // plain A to Z, so only a real "added first, then A to Z" ordering produces the expected rows.
    platformAgents = [
      { id: 'p-alpha', name: 'Platform Alpha' },
      { id: 'p-zeta', name: 'Platform Zeta' },
    ]
    namespaceAgents = [
      { id: 'n-alpha', namespaceId: 'ns-1', name: 'Namespace Alpha' },
      { id: 'n-charlie', namespaceId: 'ns-1', name: 'Namespace Charlie' },
      { id: 'n-zeta', namespaceId: 'ns-1', name: 'Namespace Zeta' },
    ]
    existingAgentIds = ['p-zeta', 'n-zeta']
    const checkboxes = render()
    const labelsOf = () =>
      Array.from((fixture.nativeElement as HTMLElement).querySelectorAll('form label[dsCheck]')).map((label) =>
        label.textContent?.trim()
      )
    const expectedOrder = ['Platform Zeta', 'Platform Alpha', 'Namespace Zeta', 'Namespace Alpha', 'Namespace Charlie']
    const checkedOf = () => checkboxes.map((checkbox) => checkbox.checked)

    expect(labelsOf()).toEqual(expectedOrder)
    expect(checkedOf()).toEqual([true, false, true, false, false])

    // Unticking an added agent and ticking another one must not move any row.
    checkboxes[2].click()
    checkboxes[3].click()
    fixture.detectChanges()

    expect(checkedOf()).toEqual([true, false, false, true, false])
    expect(labelsOf()).toEqual(expectedOrder)
  })

  it('lists each block A to Z when nothing is added yet (create mode)', () => {
    platformAgents = [
      { id: 'p-zeta', name: 'Platform Zeta' },
      { id: 'p-alpha', name: 'Platform Alpha' },
    ]
    namespaceAgents = [
      { id: 'n-zeta', namespaceId: 'ns-1', name: 'Namespace Zeta' },
      { id: 'n-alpha', namespaceId: 'ns-1', name: 'Namespace Alpha' },
    ]
    render()

    const labels = Array.from((fixture.nativeElement as HTMLElement).querySelectorAll('form label[dsCheck]')).map(
      (label) => label.textContent?.trim()
    )
    expect(labels).toEqual(['Platform Alpha', 'Platform Zeta', 'Namespace Alpha', 'Namespace Zeta'])
  })

  it('allows removing shared agents from the edited group without updating the other group', () => {
    groupId = 'presales'
    existingAgentIds = ['platform-agent', 'namespace-agent']
    const checkboxes = render()

    expect(checkboxes).toHaveLength(2)
    for (const checkbox of checkboxes) {
      expect(checkbox.checked).toBe(true)
      expect(checkbox.disabled).toBe(false)
      checkbox.click()
    }
    fixture.detectChanges()
    expect(checkboxes.every((checkbox) => !checkbox.checked)).toBe(true)
    submit()

    expect(groups.updateUserGroup).toHaveBeenCalledTimes(1)
    expect(groups.updateUserGroup).toHaveBeenCalledWith('presales', expect.objectContaining({ agentIds: [] }))
    expect(groups.createUserGroup).not.toHaveBeenCalled()
  })
})
