import { ComponentFixture, TestBed } from '@angular/core/testing'
import { ActivatedRoute, provideRouter, Router } from '@angular/router'
import { AgentConfig, MemberItemRoleEnum, Skill } from '@whoz-oss/agentos-api-client'
import { signal } from '@angular/core'
import { of, throwError } from 'rxjs'
import { AgentStateService } from '../../services/agent-state.service'
import { hasAtLeastRole } from '../namespace-settings-layout/namespace-settings-access'
import { NamespaceRole, NamespaceRoleStateService } from '../../services/namespace-role-state.service'
import { SkillStateService } from '../../services/skill-state.service'
import { UserStateService } from '../../services/user-state.service'
import { downloadTextFile } from '../../utils/download-text-file'
import { SkillInspectComponent } from './skill-inspect.component'

const canMaintain = (role: NamespaceRole) => ({
  canMaintainNamespace$: () => of(hasAtLeastRole(role, MemberItemRoleEnum.MAINTAINER)),
})

jest.mock('../../utils/download-text-file', () => ({ downloadTextFile: jest.fn() }))

/**
 * Focused on the "Used by" list: no endpoint queries agents by selector, so the component
 * derives it from the namespace's agent configs. What matters is that a named grant and a
 * `*` grant are told apart, and that a failure reads as unknown rather than as none.
 */
describe('SkillInspectComponent (used by)', () => {
  let skillState: { getById: jest.Mock }
  let agentState: { listByNamespace: jest.Mock; listPlatform: jest.Mock }
  let fixture: ComponentFixture<SkillInspectComponent>

  const skill = { id: 'skill-1', name: 'deploy', description: 'd', body: '# deploy', readOnly: false } as Skill

  const agent = (name: string, skillSelectors?: string[]): AgentConfig => ({ name, skillSelectors }) as AgentConfig

  type Internals = {
    ngOnInit: () => void
    consumers: () => Array<{ name: string; grant: string; platform: boolean }>
    consumersUnavailable: () => boolean
    consumersLoading: () => boolean
  }

  // `null` means platform scope: a default parameter would swallow an explicit `undefined`.
  function setUp(namespaceId: string | null = 'ns-1'): Internals {
    skillState = { getById: jest.fn().mockReturnValue(of(skill)) }
    agentState = {
      listByNamespace: jest.fn().mockReturnValue(of([])),
      listPlatform: jest.fn().mockReturnValue(of([])),
    }
    TestBed.configureTestingModule({
      imports: [SkillInspectComponent],
      providers: [
        {
          provide: ActivatedRoute,
          useValue: {
            snapshot: { params: namespaceId ? { namespaceId, skillId: 'skill-1' } : { skillId: 'skill-1' } },
          },
        },
        { provide: Router, useValue: { navigate: jest.fn() } },
        { provide: SkillStateService, useValue: skillState },
        { provide: AgentStateService, useValue: agentState },
        { provide: NamespaceRoleStateService, useValue: canMaintain(MemberItemRoleEnum.MAINTAINER) },
        { provide: UserStateService, useValue: { currentUser: signal(null) } },
      ],
    })
    fixture = TestBed.createComponent(SkillInspectComponent)
    return fixture.componentInstance as unknown as Internals
  }

  it('lists the agents that name the skill, and those granted every skill, named ones first', () => {
    const component = setUp()
    agentState.listByNamespace.mockReturnValue(of([agent('wildcard', ['*']), agent('namer', ['deploy'])]))

    component.ngOnInit()

    expect(component.consumers()).toEqual([
      { name: 'namer', grant: 'named', platform: false },
      { name: 'wildcard', grant: 'all', platform: false },
    ])
  })

  it('marks a platform agent as such', () => {
    const component = setUp()
    agentState.listPlatform.mockReturnValue(of([agent('shared-agent', ['deploy'])]))

    component.ngOnInit()

    expect(component.consumers()).toEqual([{ name: 'shared-agent', grant: 'named', platform: true }])
  })

  it('leaves out an agent whose selectors do not reach the skill', () => {
    const component = setUp()
    agentState.listByNamespace.mockReturnValue(of([agent('other', ['migrate']), agent('none')]))

    component.ngOnInit()

    expect(component.consumers()).toEqual([])
    expect(component.consumersUnavailable()).toBe(false)
  })

  it('reports usage as unknown when the agent configs cannot be read', () => {
    // An empty list would read as "safe to delete"; a failure must not look like that.
    const component = setUp()
    agentState.listByNamespace.mockReturnValue(throwError(() => new Error('boom')))

    component.ngOnInit()

    expect(component.consumersUnavailable()).toBe(true)
    expect(component.consumersLoading()).toBe(false)
  })

  it('still lists the namespace agents when only the platform call fails', () => {
    const component = setUp()
    agentState.listByNamespace.mockReturnValue(of([agent('namer', ['deploy'])]))
    agentState.listPlatform.mockReturnValue(throwError(() => new Error('boom')))

    component.ngOnInit()

    expect(component.consumers()).toEqual([{ name: 'namer', grant: 'named', platform: false }])
    expect(component.consumersUnavailable()).toBe(false)
  })

  it('asks for no agent at platform scope, where consumers span every namespace', () => {
    const component = setUp(null)

    component.ngOnInit()

    expect(agentState.listByNamespace).not.toHaveBeenCalled()
    expect(component.consumers()).toEqual([])
  })
})

/**
 * The YAML export only needs READ on the skill, which loading the view already required: the button is offered for
 * every skill, filesystem-backed ones included, while the "Edit skill" link stays hidden for those. A failure is
 * shown inline.
 */
describe('SkillInspectComponent (YAML export)', () => {
  let skillState: { getById: jest.Mock; exportAsYaml: jest.Mock }
  let fixture: ComponentFixture<SkillInspectComponent>

  const databaseSkill = { id: 'skill-1', name: 'deploy', description: 'd', body: '# deploy', readOnly: false } as Skill
  const filesystemSkill = { ...databaseSkill, readOnly: true } as Skill

  function render(skill: Skill, namespaceId: string | null = 'ns-1'): HTMLElement {
    skillState = {
      getById: jest.fn().mockReturnValue(of(skill)),
      exportAsYaml: jest.fn().mockReturnValue(of('name: deploy\n')),
    }
    TestBed.configureTestingModule({
      imports: [SkillInspectComponent],
      providers: [
        provideRouter([]),
        {
          provide: ActivatedRoute,
          useValue: {
            snapshot: { params: namespaceId ? { namespaceId, skillId: 'skill-1' } : { skillId: 'skill-1' } },
          },
        },
        { provide: SkillStateService, useValue: skillState },
        {
          provide: AgentStateService,
          useValue: {
            listByNamespace: jest.fn().mockReturnValue(of([])),
            listPlatform: jest.fn().mockReturnValue(of([])),
          },
        },
        { provide: NamespaceRoleStateService, useValue: canMaintain(MemberItemRoleEnum.MAINTAINER) },
        { provide: UserStateService, useValue: { currentUser: signal(null) } },
      ],
    })
    fixture = TestBed.createComponent(SkillInspectComponent)
    fixture.detectChanges()
    return fixture.nativeElement as HTMLElement
  }

  const exportButton = (root: HTMLElement) =>
    Array.from(root.querySelectorAll('button')).find((button) => button.textContent?.trim() === 'Export as YAML')
  const editLink = (root: HTMLElement) =>
    Array.from(root.querySelectorAll('a')).find((link) => link.textContent?.includes('Edit skill'))
  const notices = (root: HTMLElement) =>
    Array.from(root.querySelectorAll('ds-notice')).map((notice) => notice.textContent?.trim())

  beforeEach(() => jest.mocked(downloadTextFile).mockClear())

  it('offers the export of a database skill, next to the Edit skill link', () => {
    const root = render(databaseSkill)

    expect(exportButton(root)).toBeDefined()
    expect(editLink(root)).toBeDefined()
  })

  it('exports the skill by id and downloads it as <name>.yaml', () => {
    const root = render(databaseSkill)

    exportButton(root)!.click()
    fixture.detectChanges()

    expect(skillState.exportAsYaml).toHaveBeenCalledWith('skill-1')
    expect(downloadTextFile).toHaveBeenCalledWith('name: deploy\n', 'deploy.yaml')
    expect(notices(root)).toEqual([])
  })

  it('offers the export of a filesystem-backed skill, without the Edit skill link', () => {
    const root = render(filesystemSkill)

    expect(exportButton(root)).toBeDefined()
    expect(editLink(root)).toBeUndefined()

    exportButton(root)!.click()
    fixture.detectChanges()

    expect(skillState.exportAsYaml).toHaveBeenCalledWith('skill-1')
    expect(downloadTextFile).toHaveBeenCalledWith('name: deploy\n', 'deploy.yaml')
  })

  it.each([403, 404, 500])('asks to try again when the export fails with %s', (status) => {
    const root = render(databaseSkill)
    skillState.exportAsYaml.mockReturnValue(throwError(() => ({ status })))

    exportButton(root)!.click()
    fixture.detectChanges()

    expect(notices(root)).toEqual(['Exporting this skill as YAML failed. Try again.'])
    expect(downloadTextFile).not.toHaveBeenCalled()
    expect(exportButton(root)!.disabled).toBe(false)
  })

  it('clears the previous failure when the export is retried', () => {
    const root = render(databaseSkill)
    skillState.exportAsYaml.mockReturnValueOnce(throwError(() => ({ status: 500 })))
    exportButton(root)!.click()
    fixture.detectChanges()
    expect(notices(root)).toHaveLength(1)

    exportButton(root)!.click()
    fixture.detectChanges()

    expect(notices(root)).toEqual([])
    expect(downloadTextFile).toHaveBeenCalledWith('name: deploy\n', 'deploy.yaml')
  })

  describe('by role', () => {
    it.each([MemberItemRoleEnum.ADMIN, MemberItemRoleEnum.MAINTAINER])('offers Edit skill to a %s', (role) => {
      TestBed.overrideProvider(NamespaceRoleStateService, { useValue: canMaintain(role) })

      expect(editLink(render(databaseSkill))).toBeDefined()
    })

    it('hides Edit skill from a Member but keeps the export, which only needs READ', () => {
      TestBed.overrideProvider(NamespaceRoleStateService, { useValue: canMaintain(MemberItemRoleEnum.MEMBER) })
      const root = render(databaseSkill)

      expect(editLink(root)).toBeUndefined()
      expect(exportButton(root)).toBeDefined()
    })

    describe('on a platform config (no namespace), open to every user', () => {
      // The platform has no Maintainer or Admin: the namespace roles do not reach it, only a super-admin does.
      const asUser = (isAdmin: boolean) =>
        TestBed.overrideProvider(UserStateService, { useValue: { currentUser: signal({ id: 'me', isAdmin }) } })

      // The namespace role of the caller (held elsewhere) must not leak into the platform page.
      it.each([
        ['a Member', MemberItemRoleEnum.MEMBER],
        ['a Maintainer', MemberItemRoleEnum.MAINTAINER],
        ['an Admin', MemberItemRoleEnum.ADMIN],
      ])('hides Edit skill from %s but keeps the export, which only needs READ', (_who, role) => {
        TestBed.overrideProvider(NamespaceRoleStateService, { useValue: canMaintain(role) })
        asUser(false)
        const root = render(databaseSkill, null)

        expect(editLink(root)).toBeUndefined()
        expect(exportButton(root)).toBeDefined()
        expect(root.textContent).toContain('deploy')
      })

      it('offers Edit skill and the export to a Super Admin', () => {
        asUser(true)
        const root = render(databaseSkill, null)

        expect(editLink(root)).toBeDefined()
        expect(exportButton(root)).toBeDefined()
      })

      it('offers nothing before the user is known', () => {
        TestBed.overrideProvider(UserStateService, { useValue: { currentUser: signal(null) } })
        const root = render(databaseSkill, null)

        expect(editLink(root)).toBeUndefined()
      })
    })
  })
})
