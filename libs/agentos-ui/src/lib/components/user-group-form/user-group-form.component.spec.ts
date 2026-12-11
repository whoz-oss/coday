import { ComponentFixture, TestBed } from '@angular/core/testing'
import { By } from '@angular/platform-browser'
import { ActivatedRoute, Router } from '@angular/router'
import { AgentConfigControllerService, UserGroupControllerService } from '@whoz-oss/agentos-api-client'
import { of, Subject, throwError } from 'rxjs'
import { AutocompleteInputComponent } from '@whoz-oss/design-system'
import { UserGroupFormComponent } from './user-group-form.component'

const member = (externalId: string, role = 'MEMBER') => ({ externalId, userId: `id-${externalId}`, role })
const page = (data: ReturnType<typeof member>[], next: string | null) => ({ data, metadata: { next } })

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
    listMembersUserGroup: jest.Mock
    countMembersUserGroup: jest.Mock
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
      listMembersUserGroup: jest.fn().mockReturnValue(of(page([], null))),
      countMembersUserGroup: jest.fn().mockReturnValue(of({ totalCount: 0 })),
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
        {
          provide: Router,
          useValue: { navigate: jest.fn().mockResolvedValue(true), navigateByUrl: jest.fn().mockResolvedValue(true) },
        },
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
      expect(groups.updateUserGroup).toHaveBeenCalledWith('presales', {
        ...payload,
        userExternalIdsToRemove: [],
        adminExternalIdsToAdd: [],
        adminExternalIdsToRemove: [],
      })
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

  describe('member count', () => {
    const status = () => (fixture.nativeElement as HTMLElement).querySelector('[role="status"]')!.textContent!.trim()
    const errorBanner = () => (fixture.nativeElement as HTMLElement).querySelector('.user-group-form__error')

    beforeEach(() => {
      groupId = 'presales'
      groups.listMembersUserGroup.mockReturnValue(of(page([member('alice'), member('bob')], 'cursor-1')))
    })

    it('shows the server count next to the loaded rows, fetched with the first page', () => {
      groups.countMembersUserGroup.mockReturnValue(of({ totalCount: 300 }))
      render()

      expect(groups.countMembersUserGroup).toHaveBeenCalledWith('presales')
      expect(groups.countMembersUserGroup).toHaveBeenCalledTimes(1)
      expect(status()).toBe('Showing 2 of 300')
    })

    it('does not count a group being created', () => {
      groupId = null
      render()

      expect(groups.countMembersUserGroup).not.toHaveBeenCalled()
    })

    it('shows the loaded rows alone, with no error banner, when the count fails', () => {
      jest.spyOn(console, 'error').mockImplementation()
      groups.countMembersUserGroup.mockReturnValue(throwError(() => new Error('boom')))
      render()

      expect(status()).toBe('Showing 2')
      expect(errorBanner()).toBeNull()
      expect(groups.updateUserGroup).not.toHaveBeenCalled()
    })

    it('renders the form without waiting for the count', () => {
      groups.countMembersUserGroup.mockReturnValue(new Subject())
      render()

      expect((fixture.nativeElement as HTMLElement).querySelector('form')).not.toBeNull()
      expect(status()).toBe('Showing 2')
    })

    it('counts only server rows: a locally added member does not inflate it, and nothing is clamped', () => {
      groups.countMembersUserGroup.mockReturnValue(of({ totalCount: 1 }))
      render()
      ;(fixture.componentInstance as unknown as { onMemberSelected: (item: object) => void }).onMemberSelected({
        id: 'zed',
        name: 'zed',
      })
      fixture.detectChanges()

      expect(status()).toBe('Showing 2 of 1')
    })
  })

  it('appends the next page with the cursor, and a failed load-more retries the same cursor', () => {
    groupId = 'presales'
    jest.spyOn(console, 'error').mockImplementation()
    groups.listMembersUserGroup
      .mockReturnValueOnce(of(page([member('alice')], 'cursor-1')))
      .mockReturnValueOnce(throwError(() => new Error('boom')))
      .mockReturnValueOnce(of(page([member('bob')], null)))
    render()
    const loadMore = () => (fixture.componentInstance as unknown as { loadMoreMembers: () => void }).loadMoreMembers()

    loadMore()
    loadMore()

    expect(groups.listMembersUserGroup).toHaveBeenNthCalledWith(2, 'presales', { next: 'cursor-1' })
    expect(groups.listMembersUserGroup).toHaveBeenNthCalledWith(3, 'presales', { next: 'cursor-1' })
  })

  it('partial roster edit sends a delta, never the full admin set, and no removals for unloaded members', () => {
    groupId = 'presales'
    groups.listMembersUserGroup.mockReturnValue(of(page([member('alice', 'ADMIN'), member('bob')], 'cursor-1')))
    render()
    const [alice, bob] = Array.from(
      (fixture.nativeElement as HTMLElement).querySelectorAll<HTMLSelectElement>('.user-group-form__member-role')
    )
    alice!.value = 'MEMBER'
    alice!.dispatchEvent(new Event('change'))
    bob!.value = 'ADMIN'
    bob!.dispatchEvent(new Event('change'))
    submit()

    expect(groups.updateUserGroup).toHaveBeenCalledWith('presales', {
      name: 'Presales',
      agentIds: [],
      userExternalIdsToAdd: [],
      userExternalIdsToRemove: [],
      adminExternalIds: [],
      adminExternalIdsToAdd: ['bob'],
      adminExternalIdsToRemove: ['alice'],
    })
  })

  describe('member picked while other pages are not loaded', () => {
    const pick = (externalId: string) => {
      const form = fixture.componentInstance as unknown as {
        onMemberSelected: (item: { id: string; name: string }) => void
      }
      form.onMemberSelected({ id: externalId, name: externalId })
      fixture.detectChanges()
    }
    const selects = () =>
      Array.from(
        (fixture.nativeElement as HTMLElement).querySelectorAll<HTMLSelectElement>('.user-group-form__member-role')
      )
    const loadMore = () => (fixture.componentInstance as unknown as { loadMoreMembers: () => void }).loadMoreMembers()

    beforeEach(() => {
      groupId = 'presales'
      groups.listMembersUserGroup.mockReturnValue(of(page([member('alice', 'ADMIN')], 'cursor-1')))
      render()
    })

    it('sends no demotion for an unloaded member picked without changing its role', () => {
      pick('zed')
      submit()

      expect(groups.updateUserGroup).toHaveBeenCalledWith(
        'presales',
        expect.objectContaining({
          userExternalIdsToAdd: ['zed'],
          adminExternalIdsToAdd: [],
          adminExternalIdsToRemove: [],
        })
      )
    })

    it('promotes it when picked as ADMIN', () => {
      pick('zed')
      const zed = selects()[1]!
      zed.value = 'ADMIN'
      zed.dispatchEvent(new Event('change'))
      submit()

      expect(groups.updateUserGroup).toHaveBeenCalledWith(
        'presales',
        expect.objectContaining({ adminExternalIdsToAdd: ['zed'], adminExternalIdsToRemove: [] })
      )
    })

    it('shows the server role when the page holding the picked member loads later, and sends no demotion', () => {
      pick('zed')
      groups.listMembersUserGroup.mockReturnValue(of(page([member('zed', 'ADMIN')], null)))
      loadMore()
      fixture.detectChanges()
      submit()

      expect(selects().map((select) => select.value)).toEqual(['ADMIN', 'ADMIN'])
      expect(groups.updateUserGroup).toHaveBeenCalledWith(
        'presales',
        expect.objectContaining({
          userExternalIdsToAdd: [],
          adminExternalIdsToAdd: [],
          adminExternalIdsToRemove: [],
        })
      )
    })

    it('keeps a known admin removed then re-picked as ADMIN, with no role or membership request', () => {
      const remove = () =>
        (fixture.componentInstance as unknown as { removeMember: (id: string) => void }).removeMember('alice')
      remove()
      pick('alice')
      submit()

      expect(selects().map((select) => select.value)).toEqual(['ADMIN'])
      expect(groups.updateUserGroup).toHaveBeenCalledWith(
        'presales',
        expect.objectContaining({
          userExternalIdsToAdd: [],
          userExternalIdsToRemove: [],
          adminExternalIdsToAdd: [],
          adminExternalIdsToRemove: [],
        })
      )
    })

    it('sends no demotion for an explicit MEMBER choice saved before the unloaded page loads (safe direction, intended)', () => {
      pick('zed')
      const zed = selects()[1]!
      zed.value = 'MEMBER'
      zed.dispatchEvent(new Event('change'))
      submit()

      expect(groups.updateUserGroup).toHaveBeenCalledWith(
        'presales',
        expect.objectContaining({ userExternalIdsToAdd: ['zed'], adminExternalIdsToRemove: [] })
      )
    })

    it('demotes a member loaded as ADMIN that is explicitly toggled to MEMBER', () => {
      const alice = selects()[0]!
      alice.value = 'MEMBER'
      alice.dispatchEvent(new Event('change'))
      submit()

      expect(groups.updateUserGroup).toHaveBeenCalledWith(
        'presales',
        expect.objectContaining({ adminExternalIdsToAdd: [], adminExternalIdsToRemove: ['alice'] })
      )
    })

    it('leaves loaded members unchanged', () => {
      pick('zed')
      submit()

      expect(groups.updateUserGroup).toHaveBeenCalledWith(
        'presales',
        expect.objectContaining({ adminExternalIdsToRemove: [], userExternalIdsToRemove: [] })
      )
    })
  })

  describe('per-request limit', () => {
    const ids = (prefix: string, count: number) => Array.from({ length: count }, (_, i) => `${prefix}${i}`)
    const el = () => fixture.nativeElement as HTMLElement
    const internals = () =>
      fixture.componentInstance as unknown as {
        onMemberSelected: (item: { id: string; name: string }) => void
        removeMember: (id: string) => void
        setMemberRole: (id: string, role: string) => void
        toggleAgent: (agent: { id: string }) => void
      }
    const message = () => el().querySelector('[role="status"] .user-group-form__limit')?.textContent?.trim() ?? null
    const saveDisabled = () => el().querySelector<HTMLButtonElement>('button[type="submit"]')!.disabled

    function renderEditing(loaded: string[], role = 'MEMBER'): void {
      groupId = 'presales'
      groups.listMembersUserGroup.mockReturnValue(
        of(
          page(
            loaded.map((id) => member(id, role)),
            null
          )
        )
      )
      render()
    }

    function expectBlocked(text: string): void {
      fixture.detectChanges()
      expect(message()).toContain(text)
      expect(saveDisabled()).toBe(true)
      submit()
      expect(groups.updateUserGroup).not.toHaveBeenCalled()
      expect(groups.createUserGroup).not.toHaveBeenCalled()
    }

    it('lets exactly 200 changes of each kind through, in one request', () => {
      const loaded = ids('m', 200)
      renderEditing(loaded, 'ADMIN')
      loaded.forEach((id) => internals().removeMember(id))
      ids('n', 200).forEach((id) => internals().onMemberSelected({ id, name: id }))
      fixture.detectChanges()

      expect(message()).toBeNull()
      expect(saveDisabled()).toBe(false)
      submit()
      expect(groups.updateUserGroup).toHaveBeenCalledTimes(1)
    })

    it('blocks 201 members to add, at the moment the 201st is picked', () => {
      renderEditing([])
      ids('n', 200).forEach((id) => internals().onMemberSelected({ id, name: id }))
      fixture.detectChanges()
      expect(message()).toBeNull()

      internals().onMemberSelected({ id: 'n200', name: 'n200' })

      expectBlocked(
        'Too many members to add: 201, 1 over the limit of 200. Leave out 1, save, then reopen the group to add the rest.'
      )
    })

    it('blocks 201 members to remove', () => {
      const loaded = ids('m', 201)
      renderEditing(loaded)
      loaded.forEach((id) => internals().removeMember(id))

      expectBlocked(
        'Too many members to remove: 201, 1 over the limit of 200. Keep 1 of them in the group, save, then reopen the group to remove the rest.'
      )
    })

    it('blocks 201 admin promotions', () => {
      const loaded = ids('m', 201)
      renderEditing(loaded)
      loaded.forEach((id) => internals().setMemberRole(id, 'ADMIN'))

      expectBlocked(
        'Too many admin promotions: 201, 1 over the limit of 200. Leave out 1, save, then reopen the group to promote the rest.'
      )
    })

    it('blocks 201 admin demotions', () => {
      const loaded = ids('m', 201)
      renderEditing(loaded, 'ADMIN')
      loaded.forEach((id) => internals().setMemberRole(id, 'MEMBER'))

      expectBlocked(
        'Too many admin demotions: 201, 1 over the limit of 200. Keep 1 of them as admins, save, then reopen the group to demote the rest.'
      )
    })

    it('blocks 201 agents on update, asking to deselect since they cannot be saved in rounds', () => {
      groupId = 'presales'
      existingAgentIds = ids('agent', 201)
      render()

      expectBlocked('Too many agents: 201, 1 over the limit of 200. Deselect 1.')
    })

    it('blocks 201 new members and 201 new admins on create, pointing to editing afterwards', () => {
      render()
      ids('u', 201).forEach((id) => internals().onMemberSelected({ id, name: id }))
      ids('u', 201).forEach((id) => internals().setMemberRole(id, 'ADMIN'))

      expectBlocked(
        'Too many new members: 201, 1 over the limit of 200. Leave out 1, create the group, then add the rest by editing it.'
      )
      expect(message()).toContain(
        'Too many new admins: 201, 1 over the limit of 200. Leave out 1, create the group, then add the rest by editing it.'
      )
    })

    it('blocks 201 agents on create', () => {
      render()
      ids('agent', 201).forEach((id) => internals().toggleAgent({ id }))

      expectBlocked('Too many agents: 201, 1 over the limit of 200. Deselect 1.')
    })

    it('creates at exactly 200 members and 200 admins', () => {
      render()
      const name = el().querySelector<HTMLInputElement>('#user-group-name')!
      name.value = 'Presales'
      name.dispatchEvent(new Event('input'))
      ids('u', 200).forEach((id) => {
        internals().onMemberSelected({ id, name: id })
        internals().setMemberRole(id, 'ADMIN')
      })
      fixture.detectChanges()

      expect(message()).toBeNull()
      expect(saveDisabled()).toBe(false)
      submit()
      expect(groups.createUserGroup).toHaveBeenCalledTimes(1)
    })

    it('clears the message and re-enables Save once the selection drops back to 200', () => {
      renderEditing([])
      ids('n', 201).forEach((id) => internals().onMemberSelected({ id, name: id }))
      fixture.detectChanges()
      expect(saveDisabled()).toBe(true)

      internals().removeMember('n200')
      fixture.detectChanges()

      expect(message()).toBeNull()
      expect(saveDisabled()).toBe(false)
    })
  })
})
