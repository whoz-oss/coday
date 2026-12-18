import { signal } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { ActivatedRoute, provideRouter } from '@angular/router'
import { MemberItemRoleEnum, Prompt } from '@whoz-oss/agentos-api-client'
import { of, throwError } from 'rxjs'
import { NamespaceRole, NamespaceRoleStateService } from '../../services/namespace-role-state.service'
import { PromptStateService } from '../../services/prompt-state.service'
import { UserStateService } from '../../services/user-state.service'
import { downloadTextFile } from '../../utils/download-text-file'
import { hasAtLeastRole } from '../namespace-settings-layout/namespace-settings-access'
import { PromptInspectComponent } from './prompt-inspect.component'

jest.mock('../../utils/download-text-file', () => ({ downloadTextFile: jest.fn() }))

const prompt = {
  id: 'prompt-1',
  name: 'summarise',
  description: 'Summarises notes',
  sourceLanguage: 'en',
  content: ['Summarise {{topic}}', '@writer polish it'],
  parameters: [{ name: 'topic', defaultValue: 'meetings', description: 'what to summarise' }],
} as Prompt

describe('PromptInspectComponent', () => {
  let promptState: { getById: jest.Mock; exportAsYaml: jest.Mock }

  // `null` namespaceId means the platform (/admin) page.
  function render(opts: { role?: NamespaceRole; superAdmin?: boolean; namespaceId?: string | null; load?: unknown }) {
    const namespaceId = opts.namespaceId === undefined ? 'ns-1' : opts.namespaceId
    promptState = {
      getById: jest
        .fn()
        .mockReturnValue(opts.load ?? of(namespaceId ? { ...prompt, namespaceId } : { ...prompt, namespaceId: null })),
      exportAsYaml: jest.fn().mockReturnValue(of('name: summarise\n')),
    }
    TestBed.configureTestingModule({
      imports: [PromptInspectComponent],
      providers: [
        provideRouter([]),
        {
          provide: ActivatedRoute,
          useValue: {
            snapshot: { params: namespaceId ? { namespaceId, promptId: 'prompt-1' } : { promptId: 'prompt-1' } },
          },
        },
        { provide: PromptStateService, useValue: promptState },
        {
          provide: NamespaceRoleStateService,
          useValue: {
            canMaintainNamespace$: () => of(hasAtLeastRole(opts.role ?? null, MemberItemRoleEnum.MAINTAINER)),
          },
        },
        {
          provide: UserStateService,
          useValue: { currentUser: signal({ id: 'me', isAdmin: opts.superAdmin === true }) },
        },
      ],
    })
    const fixture = TestBed.createComponent(PromptInspectComponent)
    fixture.detectChanges()
    return { fixture, root: fixture.nativeElement as HTMLElement }
  }

  const exportButton = (root: HTMLElement) =>
    Array.from(root.querySelectorAll('button')).find((b) => b.textContent?.trim() === 'Export as YAML')
  const editLink = (root: HTMLElement) =>
    Array.from(root.querySelectorAll('a')).find((a) => a.textContent?.includes('Edit prompt'))

  beforeEach(() => jest.mocked(downloadTextFile).mockClear())

  describe('namespace prompt', () => {
    it.each([
      ['a Member', MemberItemRoleEnum.MEMBER, false],
      ['a Maintainer', MemberItemRoleEnum.MAINTAINER, true],
      ['an Admin', MemberItemRoleEnum.ADMIN, true],
    ])('renders the content for %s; Edit and Export only at MAINTAIN level', (_who, role, maintain) => {
      const { root } = render({ role })

      expect(root.textContent).toContain('summarise')
      expect(root.textContent).toContain('Summarise {{topic}}')
      expect(root.textContent).toContain('meetings')
      expect(root.textContent).toContain('ScopeNamespace')
      expect(!!editLink(root)).toBe(maintain)
      expect(!!exportButton(root)).toBe(maintain)
    })

    it('treats a Super Admin as an Admin of the namespace', () => {
      const { root } = render({ role: MemberItemRoleEnum.ADMIN, superAdmin: true })

      expect(editLink(root)).toBeDefined()
      expect(exportButton(root)).toBeDefined()
    })

    it('offers nothing while the role is unknown', () => {
      const { root } = render({ role: null })

      expect(editLink(root)).toBeUndefined()
      expect(exportButton(root)).toBeUndefined()
    })

    it('links Edit to the namespace form', () => {
      const { root } = render({ role: MemberItemRoleEnum.MAINTAINER })

      expect(editLink(root)!.getAttribute('href')).toBe('/agentos/ns-1/prompts/prompt-1/edit')
    })
  })

  describe('platform prompt (no namespace), open to every user', () => {
    // The namespace role the caller holds elsewhere must not leak onto the platform page.
    it.each([
      ['a Member', MemberItemRoleEnum.MEMBER],
      ['a Maintainer', MemberItemRoleEnum.MAINTAINER],
      ['an Admin', MemberItemRoleEnum.ADMIN],
    ])('renders the content for %s, without Edit or Export', (_who, role) => {
      const { root } = render({ namespaceId: null, role, superAdmin: false })

      expect(root.textContent).toContain('Summarise {{topic}}')
      expect(root.textContent).toContain('Platform level')
      expect(root.textContent).toContain('ScopePlatform')
      expect(editLink(root)).toBeUndefined()
      expect(exportButton(root)).toBeUndefined()
    })

    it('offers Edit and Export to a Super Admin', () => {
      const { root } = render({ namespaceId: null, superAdmin: true })

      expect(editLink(root)!.getAttribute('href')).toBe('/agentos/admin/prompts/prompt-1/edit')
      expect(exportButton(root)).toBeDefined()
    })
  })

  describe('export', () => {
    it('exports by id and downloads <name>.yaml', () => {
      const { fixture, root } = render({ role: MemberItemRoleEnum.MAINTAINER })

      exportButton(root)!.click()
      fixture.detectChanges()

      expect(promptState.exportAsYaml).toHaveBeenCalledWith('prompt-1')
      expect(downloadTextFile).toHaveBeenCalledWith('name: summarise\n', 'summarise.yaml')
    })

    it('reports a failed export inline and lets the user retry', () => {
      const { fixture, root } = render({ role: MemberItemRoleEnum.MAINTAINER })
      promptState.exportAsYaml.mockReturnValue(throwError(() => ({ status: 403 })))

      exportButton(root)!.click()
      fixture.detectChanges()

      expect(root.querySelector('ds-notice')?.textContent).toContain('Exporting this prompt as YAML failed')
      expect(downloadTextFile).not.toHaveBeenCalled()
      expect(exportButton(root)!.disabled).toBe(false)
    })
  })

  it('shows the error state when the prompt cannot be loaded, with no Edit or Export', () => {
    const { root } = render({ role: MemberItemRoleEnum.ADMIN, load: throwError(() => ({ status: 404 })) })

    expect(root.querySelector('ds-notice')?.textContent).toContain('Failed to load prompt.')
    expect(editLink(root)).toBeUndefined()
    expect(exportButton(root)).toBeUndefined()
  })
})
