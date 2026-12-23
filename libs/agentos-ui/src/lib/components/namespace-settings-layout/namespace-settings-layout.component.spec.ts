import { Component } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { provideRouter } from '@angular/router'
import { RouterTestingHarness } from '@angular/router/testing'
import {
  IntegrationTypeControllerService,
  MemberItemRoleEnum,
  NamespaceControllerService,
} from '@whoz-oss/agentos-api-client'
import { NamespaceStateService } from '@whoz-oss/agentos-dataflow'
import { of } from 'rxjs'
import { NamespaceRole, NamespaceRoleStateService } from '../../services/namespace-role-state.service'
import { ShellContextService } from '../../services/shell-context.service'
import { NamespaceSettingsLayoutComponent } from './namespace-settings-layout.component'

@Component({ selector: 'agentos-test-page', template: '<p class="page">page</p>' })
class PageStubComponent {}

const { MEMBER, MAINTAINER, ADMIN } = MemberItemRoleEnum

describe('NamespaceSettingsLayoutComponent', () => {
  const nav = () => document.body.querySelector('nav.settings-nav') as HTMLElement
  const items = () => Array.from(nav().querySelectorAll('a.settings-nav__item')).map((a) => a.textContent?.trim())
  const groups = () => Array.from(nav().querySelectorAll('h2')).map((h) => h.textContent?.trim())

  async function open(role: NamespaceRole, gitTypes: Array<{ type: string }> = []): Promise<RouterTestingHarness> {
    TestBed.configureTestingModule({
      providers: [
        provideRouter([
          {
            path: ':namespaceId',
            component: NamespaceSettingsLayoutComponent,
            children: [{ path: 'edit', component: PageStubComponent }],
          },
        ]),
        { provide: NamespaceRoleStateService, useValue: { role$: () => of(role) } },
        {
          provide: NamespaceControllerService,
          useValue: { getByIdNamespace: () => of({ id: 'ns-1', name: 'Alpha' }) },
        },
        { provide: IntegrationTypeControllerService, useValue: { listTypesIntegrationType: () => of(gitTypes) } },
        { provide: NamespaceStateService, useValue: { selectNamespace: jest.fn() } },
        { provide: ShellContextService, useValue: { rememberNamespaceNames: jest.fn() } },
      ],
    })
    const harness = await RouterTestingHarness.create()
    await harness.navigateByUrl('/ns-1/edit')
    return harness
  }

  afterEach(() => TestBed.resetTestingModule())

  it('renders the page at once, with no Loading gate', async () => {
    const harness = await open(MEMBER)
    harness.detectChanges()

    expect(document.body.querySelector('agentos-test-page')).not.toBeNull()
    expect(document.body.querySelector('p[role="status"]')).toBeNull()
  })

  it('shows a Member the pages every role may open, from the first render', async () => {
    const harness = await open(MEMBER)
    harness.detectChanges()

    expect(items()).toEqual(['Auth settings', 'Integrations', 'Agent configs', 'Prompts', 'Skills'])
    expect(groups()).toEqual(['Access', 'Connections', 'AI'])
  })

  it('adds the Maintainer pages for a Maintainer, from the first render', async () => {
    const harness = await open(MAINTAINER)
    harness.detectChanges()

    expect(items()).toEqual([
      'Files',
      'Auth settings',
      'Integrations',
      'Agent configs',
      'Prompts',
      'Skills',
      'Schedulers',
      'Tool invoke',
    ])
    expect(groups()).toEqual(['General', 'Access', 'Connections', 'AI', 'Automation'])
  })

  it('shows an Admin every page, Git aside, from the first render', async () => {
    const harness = await open(ADMIN)
    harness.detectChanges()

    expect(items()).toEqual([
      'Edit namespace',
      'Files',
      'Members',
      'User groups',
      'Auth settings',
      'Integrations',
      'AI providers',
      'AI models',
      'Agent configs',
      'Prompts',
      'Skills',
      'Schedulers',
      'Tool invoke',
      'Usage',
      'Cost',
    ])
    expect(groups()).toEqual(['General', 'Access', 'Connections', 'AI', 'Automation', 'Monitoring'])
  })

  it('shows Git to an Admin when the GIT integration type exists', async () => {
    const harness = await open(ADMIN, [{ type: 'GIT' }])
    harness.detectChanges()

    expect(items()).toContain('Git')
  })

  it('never shows Git to a Maintainer, even when the integration type exists', async () => {
    const harness = await open(MAINTAINER, [{ type: 'GIT' }])
    harness.detectChanges()

    expect(items()).not.toContain('Git')
  })

  it('treats an unknown role as a Member', async () => {
    const harness = await open(null)
    harness.detectChanges()

    expect(items()).toEqual(['Auth settings', 'Integrations', 'Agent configs', 'Prompts', 'Skills'])
  })
})
