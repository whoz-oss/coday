import { ComponentFixture, TestBed } from '@angular/core/testing'
import { ActivatedRoute, provideRouter } from '@angular/router'
import {
  AgentConfigControllerService,
  AgentConfigExportService,
  AgentDefinition,
  MemberItemRoleEnum,
} from '@whoz-oss/agentos-api-client'
import { signal } from '@angular/core'
import { of, throwError } from 'rxjs'
import { hasAtLeastRole } from '../namespace-settings-layout/namespace-settings-access'
import { NamespaceRole, NamespaceRoleStateService } from '../../services/namespace-role-state.service'
import { UserStateService } from '../../services/user-state.service'
import { downloadTextFile } from '../../utils/download-text-file'
import { AgentConfigInspectComponent } from './agent-config-inspect.component'

const canMaintain = (role: NamespaceRole) => ({
  canMaintainNamespace$: () => of(hasAtLeastRole(role, MemberItemRoleEnum.MAINTAINER)),
})

jest.mock('../../utils/download-text-file', () => ({ downloadTextFile: jest.fn() }))

/**
 * The read-only agent view offers the same YAML export as the edit form. The "Edit config" link is always shown
 * there, so the button follows it (D1); a refusal that still happens is shown inline.
 */
describe('AgentConfigInspectComponent (YAML export)', () => {
  let controller: { getDefinitionAgentConfig: jest.Mock }
  let exportService: { exportAsYaml: jest.Mock }
  let fixture: ComponentFixture<AgentConfigInspectComponent>

  const definition = {
    name: 'Reviewer',
    resolvedModelApiName: 'gpt-4o',
    resolvedProviderName: 'OpenAI',
    executionMode: 'SIMPLE',
    tools: [],
    skills: [],
  } as unknown as AgentDefinition

  function configure(getDefinition: jest.Mock, namespaceId: string | null = 'ns-1'): void {
    controller = { getDefinitionAgentConfig: getDefinition }
    exportService = { exportAsYaml: jest.fn().mockReturnValue(of('name: Reviewer\n')) }
    TestBed.configureTestingModule({
      imports: [AgentConfigInspectComponent],
      providers: [
        provideRouter([]),
        {
          provide: ActivatedRoute,
          useValue: {
            snapshot: {
              params: namespaceId ? { namespaceId, agentConfigId: 'agent-1' } : { agentConfigId: 'agent-1' },
            },
          },
        },
        { provide: AgentConfigControllerService, useValue: controller },
        { provide: AgentConfigExportService, useValue: exportService },
        { provide: NamespaceRoleStateService, useValue: canMaintain(MemberItemRoleEnum.MAINTAINER) },
        { provide: UserStateService, useValue: { currentUser: signal(null) } },
      ],
    })
    fixture = TestBed.createComponent(AgentConfigInspectComponent)
    fixture.detectChanges()
  }

  function render(): HTMLElement {
    configure(jest.fn().mockReturnValue(of(definition)))
    return fixture.nativeElement as HTMLElement
  }

  const exportButton = (root: HTMLElement) =>
    Array.from(root.querySelectorAll('button')).find((button) => /Export/.test(button.textContent ?? ''))
  const notices = (root: HTMLElement) =>
    Array.from(root.querySelectorAll('ds-notice')).map((notice) => notice.textContent?.trim())

  beforeEach(() => jest.mocked(downloadTextFile).mockClear())

  it('loads the resolved definition by id and offers the export once it is there', () => {
    const root = render()

    expect(controller.getDefinitionAgentConfig).toHaveBeenCalledWith('agent-1')
    expect(exportButton(root)?.textContent?.trim()).toBe('Export as YAML')
    expect(exportButton(root)?.getAttribute('type')).toBe('button')
  })

  it('offers no export while the definition is not loaded', () => {
    configure(jest.fn().mockReturnValue(throwError(() => ({ status: 500 }))))

    expect(exportButton(fixture.nativeElement)).toBeUndefined()
    expect(fixture.nativeElement.textContent).toContain('Failed to load agent definition.')
  })

  it('exports the config by id and downloads it as <name>.yaml', () => {
    const root = render()

    exportButton(root)!.click()
    fixture.detectChanges()

    expect(exportService.exportAsYaml).toHaveBeenCalledWith('agent-1')
    expect(downloadTextFile).toHaveBeenCalledWith('name: Reviewer\n', 'Reviewer.yaml')
    expect(notices(root)).toEqual([])
  })

  it.each([403, 404])('explains that edit rights are needed when the export is refused with %s', (status) => {
    const root = render()
    exportService.exportAsYaml.mockReturnValue(throwError(() => ({ status })))

    exportButton(root)!.click()
    fixture.detectChanges()

    expect(notices(root)).toEqual(['Exporting this agent config as YAML requires edit rights on it.'])
    expect(downloadTextFile).not.toHaveBeenCalled()
    expect(exportButton(root)!.disabled).toBe(false)
  })

  it('asks to try again when the export fails for another reason', () => {
    const root = render()
    exportService.exportAsYaml.mockReturnValue(throwError(() => ({ status: 500 })))

    exportButton(root)!.click()
    fixture.detectChanges()

    expect(notices(root)).toEqual(['Exporting this agent config as YAML failed. Try again.'])
    expect(downloadTextFile).not.toHaveBeenCalled()
  })

  it('clears the previous failure when the export is retried', () => {
    const root = render()
    exportService.exportAsYaml.mockReturnValueOnce(throwError(() => ({ status: 500 })))
    exportButton(root)!.click()
    fixture.detectChanges()
    expect(notices(root)).toHaveLength(1)

    exportButton(root)!.click()
    fixture.detectChanges()

    expect(notices(root)).toEqual([])
    expect(downloadTextFile).toHaveBeenCalledWith('name: Reviewer\n', 'Reviewer.yaml')
  })

  describe('by role', () => {
    const editLink = (root: HTMLElement) =>
      Array.from(root.querySelectorAll('a')).find((link) => link.textContent?.includes('Edit config'))

    it.each([MemberItemRoleEnum.ADMIN, MemberItemRoleEnum.MAINTAINER])(
      'offers Edit config and the export to a %s',
      (role) => {
        TestBed.overrideProvider(NamespaceRoleStateService, { useValue: canMaintain(role) })
        const root = render()

        expect(editLink(root)).toBeDefined()
        expect(exportButton(root)).toBeDefined()
      }
    )

    it('hides Edit config and the export from a Member, who still reads the definition', () => {
      TestBed.overrideProvider(NamespaceRoleStateService, { useValue: canMaintain(MemberItemRoleEnum.MEMBER) })
      const root = render()

      expect(editLink(root)).toBeUndefined()
      expect(exportButton(root)).toBeUndefined()
      expect(root.textContent).toContain('Reviewer')
    })

    function platform(): HTMLElement {
      configure(jest.fn().mockReturnValue(of(definition)), null)
      return fixture.nativeElement as HTMLElement
    }

    describe('on a platform config (no namespace), open to every user', () => {
      // The platform has no Maintainer or Admin: the namespace roles do not reach it, only a super-admin does.
      const asUser = (isAdmin: boolean) =>
        TestBed.overrideProvider(UserStateService, { useValue: { currentUser: signal({ id: 'me', isAdmin }) } })

      // The namespace role of the caller (held elsewhere) must not leak into the platform page.
      it.each([
        ['a Member', MemberItemRoleEnum.MEMBER],
        ['a Maintainer', MemberItemRoleEnum.MAINTAINER],
        ['an Admin', MemberItemRoleEnum.ADMIN],
      ])('hides Edit config and the export from %s', (_who, role) => {
        TestBed.overrideProvider(NamespaceRoleStateService, { useValue: canMaintain(role) })
        asUser(false)
        const root = platform()

        expect(editLink(root)).toBeUndefined()
        expect(exportButton(root)).toBeUndefined()
        expect(root.textContent).toContain('Reviewer')
      })

      it('offers Edit and the export to a Super Admin', () => {
        asUser(true)
        const root = platform()

        expect(editLink(root)).toBeDefined()
        expect(exportButton(root)).toBeDefined()
      })

      it('offers nothing before the user is known', () => {
        TestBed.overrideProvider(UserStateService, { useValue: { currentUser: signal(null) } })
        const root = platform()

        expect(editLink(root)).toBeUndefined()
        expect(exportButton(root)).toBeUndefined()
      })
    })
  })
})
