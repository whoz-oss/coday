import { signal } from '@angular/core'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { provideNoopAnimations } from '@angular/platform-browser/animations'
import { provideRouter } from '@angular/router'
import { of, throwError } from 'rxjs'
import { FactoryApiError, FactoryApiService, WorkflowDefinition } from '../../core/factory-api.service'
import { FactoryStore } from '../../core/factory.store'
import { ShellState } from '../../core/shell-state'
import { extractWorkflowDefinitions } from '../../core/workflow-definitions-state.service'
import { WorkflowsPageComponent } from './workflows-page.component'

interface ApiStub {
  getWorkflowDefinitions: jest.Mock
}

function createApi(overrides: Partial<ApiStub> = {}): ApiStub {
  return {
    getWorkflowDefinitions: jest.fn().mockReturnValue(of([])),
    ...overrides,
  }
}

const definitions: WorkflowDefinition[] = [
  {
    workflowType: 'adw_simple_sdlc',
    version: 'v1',
    title: 'Simple SDLC',
    definitionHash: 'abcdef0123456789abcdef0123456789',
  },
  {
    workflowType: 'adw_full',
    version: 'v2',
    definitionHash: 'ffffffffffffffff',
  },
]

describe('WorkflowsPageComponent', () => {
  let selectedNamespaceId: ReturnType<typeof signal<string | null>>

  async function setup(
    api: ApiStub,
    selected: string | null = null,
    namespaceNames: Array<[string, string]> = []
  ): Promise<{ host: HTMLElement; fixture: ComponentFixture<WorkflowsPageComponent> }> {
    selectedNamespaceId = signal<string | null>(selected)
    await TestBed.configureTestingModule({
      imports: [WorkflowsPageComponent],
      providers: [
        provideNoopAnimations(),
        provideRouter([]),
        { provide: FactoryApiService, useValue: api },
        { provide: FactoryStore, useValue: { selectedNamespaceId, namespaces: signal(new Map(namespaceNames)) } },
      ],
    }).compileComponents()
    const fixture = TestBed.createComponent(WorkflowsPageComponent)
    fixture.detectChanges()
    return { host: fixture.nativeElement as HTMLElement, fixture }
  }

  function query<T extends HTMLElement>(host: HTMLElement, selector: string): T {
    const element = host.querySelector(selector)
    if (!element) throw new Error(`Expected element ${selector}`)
    return element as T
  }

  it('sets the "Workflows" breadcrumb and renders one card per definition', async () => {
    const api = createApi({ getWorkflowDefinitions: jest.fn().mockReturnValue(of({ items: definitions })) })
    const { host } = await setup(api)

    expect(TestBed.inject(ShellState).crumbs()).toEqual([{ label: 'Workflows' }])
    expect(api.getWorkflowDefinitions).toHaveBeenCalledTimes(1)

    const cards = host.querySelectorAll('[data-workflow-card]')
    expect(cards).toHaveLength(2)
    expect(host.textContent).toContain('Simple SDLC')
    expect(host.textContent).toContain('adw_simple_sdlc@v1')
    expect(host.textContent).toContain('adw_full@v2')
    // No title -> fall back to the workflowType.
    expect(query<HTMLElement>(host, '[data-workflow-card="adw_full@v2"]').textContent).toContain('adw_full')
    // Shortened hash is rendered.
    expect(host.querySelector('[data-workflow-hash]')?.textContent).toContain('abcdef012345…')
  })

  it('loads archived definitions on toggle and marks only archived cards', async () => {
    const api = createApi({
      getWorkflowDefinitions: jest
        .fn()
        .mockReturnValueOnce(of([definitions[0]]))
        .mockReturnValue(
          of([
            { ...definitions[0], status: 'ACTIVE' },
            { ...definitions[1], status: 'DEPRECATED' },
          ])
        ),
    })
    const { host, fixture } = await setup(api)
    expect(api.getWorkflowDefinitions).toHaveBeenCalledWith(undefined, false)
    expect(host.querySelector('[data-workflow-archived-badge]')).toBeNull()

    query<HTMLElement>(host, '[data-show-archived] button').click()
    fixture.detectChanges()
    expect(api.getWorkflowDefinitions).toHaveBeenLastCalledWith(undefined, true)
    expect(host.querySelectorAll('[data-workflow-archived-badge]')).toHaveLength(1)
    expect(host.querySelector('[data-workflow-card="adw_full@v2"] [data-workflow-archived-badge]')).not.toBeNull()
    expect(host.querySelector('[data-workflow-card="adw_simple_sdlc@v1"] [data-workflow-archived-badge]')).toBeNull()
  })

  it('renders a raw array payload as definition cards', async () => {
    const api = createApi({ getWorkflowDefinitions: jest.fn().mockReturnValue(of(definitions)) })
    const { host } = await setup(api)
    expect(host.querySelectorAll('[data-workflow-card]')).toHaveLength(2)
  })

  it('renders the empty state when the list is empty', async () => {
    const api = createApi()
    const { host } = await setup(api)
    expect(host.querySelector('[data-workflow-empty]')).not.toBeNull()
    expect(host.textContent).toContain('No workflow definitions registered.')
  })

  it('renders each card as a router link pointing to the detail route', async () => {
    const api = createApi({ getWorkflowDefinitions: jest.fn().mockReturnValue(of(definitions)) })
    const { host } = await setup(api)

    const link = query<HTMLAnchorElement>(host, '[data-workflow-card-link="adw_simple_sdlc@v1"]')
    // The element must be an anchor (navigable via keyboard and assistive tech).
    expect(link.tagName.toLowerCase()).toBe('a')
    // href must include the encoded type and version segments.
    expect(link.getAttribute('href')).toContain('adw_simple_sdlc')
    expect(link.getAttribute('href')).toContain('v1')
  })

  it('does not render any expansion panel or detail section in the list', async () => {
    const api = createApi({ getWorkflowDefinitions: jest.fn().mockReturnValue(of(definitions)) })
    const { host } = await setup(api)

    expect(host.querySelector('[data-workflow-detail]')).toBeNull()
    expect(host.querySelector('[data-workflow-steps]')).toBeNull()
    expect(host.querySelector('[data-workflow-card-toggle]')).toBeNull()
  })

  it('shows a friendly error banner when the definitions list fails', async () => {
    const error: FactoryApiError = {
      code: 'SERVICE_UNAVAILABLE',
      message: 'registre indisponible',
      status: 503,
      raw: null,
    }
    const api = createApi({ getWorkflowDefinitions: jest.fn().mockReturnValue(throwError(() => error)) })
    const { host } = await setup(api)

    const banner = query<HTMLElement>(host, '[data-workflow-error]')
    expect(banner.textContent).toContain('registre indisponible')
    expect(host.querySelector('[data-workflow-card]')).toBeNull()
  })

  describe('catalog of registry and repository files', () => {
    const NS = '0d4bd471-df37-43d8-a8f7-c989f95e71d7'
    const catalog = {
      items: [
        { workflowType: 'registry-only', version: '1.0.0', definitionHash: 'a'.repeat(64), sources: ['REGISTRY'] },
        {
          workflowType: 'coday-ticket-delivery',
          version: '1.0.0',
          definitionHash: 'b'.repeat(64),
          sources: ['REPO'],
          namespaceIds: [NS],
          repoPath: 'factory/workflows/coday-ticket-delivery/1.0.0.json',
        },
        {
          workflowType: 'both',
          version: '1.0.0',
          definitionHash: 'c'.repeat(64),
          sources: ['REGISTRY', 'REPO'],
          namespaceIds: [NS],
        },
        {
          workflowType: 'clash',
          version: '1.0.0',
          definitionHash: 'd'.repeat(64),
          repoDefinitionHash: 'e'.repeat(64),
          sources: ['REGISTRY', 'REPO'],
          conflict: true,
          launchable: false,
          blockedReason: 'WORKFLOW_DEFINITION_CONFLICT',
        },
        { workflowType: 'legacy', version: '1.0.0', definitionHash: 'f'.repeat(64) },
      ],
      diagnostics: [
        {
          namespaceId: NS,
          path: 'factory/workflows/broken/1.0.0.json',
          code: 'WORKFLOW_FILE_INVALID_JSON',
          message: 'Unexpected end of input',
        },
      ],
    }

    function chip(host: HTMLElement, key: string): string {
      return (
        query<HTMLElement>(host, `[data-workflow-card="${key}"] [data-workflow-provenance]`).textContent?.trim() ?? ''
      )
    }

    it('labels each card with its provenance, the registry when the backend sends none', async () => {
      const api = createApi({ getWorkflowDefinitions: jest.fn().mockReturnValue(of(catalog)) })
      const { host } = await setup(api)
      expect(chip(host, 'registry-only@1.0.0')).toBe('Registry')
      expect(chip(host, 'coday-ticket-delivery@1.0.0')).toBe('Repo')
      expect(chip(host, 'both@1.0.0')).toBe('Registry + Repo')
      expect(chip(host, 'legacy@1.0.0')).toBe('Registry')
    })

    it('marks only a conflicting card and quotes both hashes in its tooltip', async () => {
      const api = createApi({ getWorkflowDefinitions: jest.fn().mockReturnValue(of(catalog)) })
      const { host } = await setup(api)
      expect(host.querySelectorAll('[data-workflow-conflict]')).toHaveLength(1)
      const marker = query<HTMLElement>(host, '[data-workflow-card="clash@1.0.0"] [data-workflow-conflict]')
      expect(marker.textContent).toContain('Conflict')
      expect(marker.getAttribute('title')).toContain('dddddddddddd')
      expect(marker.getAttribute('title')).toContain('eeeeeeeeeeee')
    })

    it('shows both hashes and the reason on a conflicting card only', async () => {
      const api = createApi({ getWorkflowDefinitions: jest.fn().mockReturnValue(of(catalog)) })
      const { host } = await setup(api)
      expect(host.querySelectorAll('[data-workflow-conflict-hashes]')).toHaveLength(1)
      const card = query<HTMLElement>(host, '[data-workflow-card="clash@1.0.0"]')
      expect(query(card, '[data-workflow-conflict-hashes]').textContent).toContain(
        'Registry dddddddddddd · Repo eeeeeeeeeeee'
      )
      expect(query(card, '[data-workflow-blocked-reason]').textContent).toContain('different content')
      expect(
        host.querySelector('[data-workflow-card="registry-only@1.0.0"] [data-workflow-conflict-hashes]')
      ).toBeNull()
      expect(host.querySelectorAll('[data-workflow-blocked-reason]')).toHaveLength(1)
    })

    it('names the registry and file hashes of a repository row whose registry copy is archived', async () => {
      const api = createApi({
        getWorkflowDefinitions: jest.fn().mockReturnValue(
          of({
            items: [
              {
                workflowType: 'late',
                version: '1.0.0',
                definitionHash: 'e'.repeat(64),
                registryDefinitionHash: 'd'.repeat(64),
                sources: ['REPO'],
                namespaceIds: [NS],
                conflict: true,
                launchable: false,
                blockedReason: 'WORKFLOW_DEFINITION_VERSION_ARCHIVED',
              },
            ],
          })
        ),
      })
      const { host } = await setup(api)
      const card = query<HTMLElement>(host, '[data-workflow-card="late@1.0.0"]')
      expect(query(card, '[data-workflow-conflict-hashes]').textContent).toContain(
        'Registry dddddddddddd · Repo eeeeeeeeeeee'
      )
      const reason = query(card, '[data-workflow-blocked-reason]').textContent ?? ''
      expect(reason).toContain('archived')
      expect(reason).toContain('new version')
    })

    it('lists the diagnostics of unusable repository files in a warning panel', async () => {
      const api = createApi({ getWorkflowDefinitions: jest.fn().mockReturnValue(of(catalog)) })
      const { host } = await setup(api)
      const panel = query<HTMLElement>(host, '[data-workflow-diagnostics]')
      expect(panel.getAttribute('role')).toBe('status')
      const rows = panel.querySelectorAll('[data-workflow-diagnostic]')
      expect(rows).toHaveLength(1)
      expect(rows[0].textContent).toContain('factory/workflows/broken/1.0.0.json')
      expect(rows[0].textContent).toContain('WORKFLOW_FILE_INVALID_JSON')
      expect(rows[0].textContent).toContain('Unexpected end of input')
    })

    it('shows no diagnostics panel and no conflict marker without such data (older backend)', async () => {
      const api = createApi({ getWorkflowDefinitions: jest.fn().mockReturnValue(of(definitions)) })
      const { host } = await setup(api)
      expect(host.querySelector('[data-workflow-diagnostics]')).toBeNull()
      expect(host.querySelector('[data-workflow-conflict]')).toBeNull()
      expect(host.querySelector('[data-workflow-conflict-hashes]')).toBeNull()
      expect(host.querySelector('[data-workflow-blocked-reason]')).toBeNull()
    })

    describe('unavailable repository source', () => {
      const unavailable = (namespaceId: string | null): Record<string, unknown> => ({
        namespaceId,
        path: null,
        code: 'WORKFLOW_REPOSITORY_UNAVAILABLE',
        message: 'The repository configuration directory is not available on the Factory host.',
      })
      const withDiagnostics = (diagnostics: unknown[]): { items: unknown[]; diagnostics: unknown[] } => ({
        items: catalog.items,
        diagnostics,
      })
      const info = (host: HTMLElement): HTMLElement => query<HTMLElement>(host, '[data-workflow-repository-info]')

      it('is informational only: no warning panel, the loaded workflows stay listed', async () => {
        const api = createApi({
          getWorkflowDefinitions: jest.fn().mockReturnValue(of(withDiagnostics([unavailable(NS)]))),
        })
        const { host } = await setup(api, null, [[NS, 'Coday']])

        const section = info(host)
        expect(section.getAttribute('role')).toBe('status')
        expect(section.classList).toContain('ds-notice--info')
        expect(section.textContent).toContain(`Coday (${NS})`)
        expect(section.textContent).toContain('could not be loaded')
        expect(section.textContent).toContain('remain available')
        expect(section.textContent).toContain('launch validation')
        expect(host.querySelector('[data-workflow-diagnostics]')).toBeNull()
        expect(host.querySelector('[role="alert"]')).toBeNull()
        expect(host.textContent).not.toContain('never launched')
        expect(host.textContent).not.toContain('cannot be used')
        expect(host.querySelectorAll('[data-workflow-card]')).toHaveLength(catalog.items.length)
      })

      it('keeps the warning panel for file problems next to the informational note', async () => {
        const api = createApi({
          getWorkflowDefinitions: jest
            .fn()
            .mockReturnValue(of(withDiagnostics([catalog.diagnostics[0], unavailable(NS)]))),
        })
        const { host } = await setup(api, null, [[NS, 'Coday']])

        const panel = query<HTMLElement>(host, '[data-workflow-diagnostics]')
        expect(panel.getAttribute('role')).toBe('status')
        const rows = panel.querySelectorAll('[data-workflow-diagnostic]')
        expect(rows).toHaveLength(1)
        expect(rows[0].textContent).toContain('WORKFLOW_FILE_INVALID_JSON')
        expect(panel.textContent).not.toContain('WORKFLOW_REPOSITORY_UNAVAILABLE')
        expect(info(host).querySelectorAll('[data-workflow-repository-unavailable]')).toHaveLength(1)
      })

      it('falls back to the namespace id when its name is unknown', async () => {
        const api = createApi({
          getWorkflowDefinitions: jest.fn().mockReturnValue(of(withDiagnostics([unavailable(NS)]))),
        })
        const { host } = await setup(api, null, [['another-id', 'Other']])

        const label = query<HTMLElement>(host, '[data-workflow-repository-namespace]').textContent?.trim()
        expect(label).toBe(`Namespace ${NS}`)
        expect(info(host).textContent).not.toContain('Other')
      })

      it('finds the name when the ids differ only by case', async () => {
        const api = createApi({
          getWorkflowDefinitions: jest.fn().mockReturnValue(of(withDiagnostics([unavailable(NS.toLowerCase())]))),
        })
        const { host } = await setup(api, null, [[NS.toUpperCase(), 'Coday']])

        const label = query<HTMLElement>(host, '[data-workflow-repository-namespace]').textContent?.trim()
        expect(label).toBe(`Coday (${NS.toLowerCase()})`)
      })

      it('does not invent a namespace when the backend sends none', async () => {
        const api = createApi({
          getWorkflowDefinitions: jest.fn().mockReturnValue(of(withDiagnostics([unavailable(null)]))),
        })
        const { host } = await setup(api, null, [[NS, 'Coday']])

        const label = query<HTMLElement>(host, '[data-workflow-repository-namespace]').textContent?.trim()
        expect(label).toBe('Namespace not identified')
        expect(info(host).textContent).not.toContain('Coday')
        expect(info(host).textContent).not.toContain(NS)
      })
    })

    it('opens a repository-only definition through the destination that holds its file', async () => {
      const api = createApi({ getWorkflowDefinitions: jest.fn().mockReturnValue(of(catalog)) })
      const { host } = await setup(api)
      const href = (key: string): string =>
        query<HTMLAnchorElement>(host, `[data-workflow-card-link="${key}"]`).getAttribute('href') ?? ''
      expect(href('coday-ticket-delivery@1.0.0')).toContain(`namespaceId=${NS}`)
      expect(href('both@1.0.0')).not.toContain('namespaceId')
      expect(href('registry-only@1.0.0')).not.toContain('namespaceId')
    })

    it('loads the global view, then the catalog of the selected workstream', async () => {
      const api = createApi({ getWorkflowDefinitions: jest.fn().mockReturnValue(of(catalog)) })
      const { fixture } = await setup(api)
      expect(api.getWorkflowDefinitions).toHaveBeenLastCalledWith(undefined, false)
      selectedNamespaceId.set(NS)
      fixture.detectChanges()
      expect(api.getWorkflowDefinitions).toHaveBeenLastCalledWith(NS, false)
      expect(api.getWorkflowDefinitions).toHaveBeenCalledTimes(2)
    })

    it('loads the catalog of the selected workstream from the start', async () => {
      const api = createApi({ getWorkflowDefinitions: jest.fn().mockReturnValue(of(catalog)) })
      await setup(api, NS)
      expect(api.getWorkflowDefinitions).toHaveBeenCalledTimes(1)
      expect(api.getWorkflowDefinitions).toHaveBeenCalledWith(NS, false)
    })
  })
})

describe('extractWorkflowDefinitions', () => {
  it('handles a raw array', () => {
    const input = [{ workflowType: 'a', version: 'v1' }]
    expect(extractWorkflowDefinitions(input)).toEqual(input)
  })

  it('handles an { items } envelope', () => {
    const input = [{ workflowType: 'b', version: 'v2' }]
    expect(extractWorkflowDefinitions({ items: input })).toEqual(input)
  })

  it('handles a nested { data: { items } } envelope', () => {
    const input = [{ workflowType: 'c', version: 'v3' }]
    expect(extractWorkflowDefinitions({ data: { items: input } })).toEqual(input)
  })

  it('degrades to [] on unexpected input', () => {
    expect(extractWorkflowDefinitions(null)).toEqual([])
    expect(extractWorkflowDefinitions(undefined)).toEqual([])
    expect(extractWorkflowDefinitions('string')).toEqual([])
    expect(extractWorkflowDefinitions({})).toEqual([])
  })
})
