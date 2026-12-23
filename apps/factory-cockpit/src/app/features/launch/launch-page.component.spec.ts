import { signal } from '@angular/core'
import { ComponentFixture, TestBed, fakeAsync, tick } from '@angular/core/testing'
import { FormGroup } from '@angular/forms'
import { provideRouter, Router } from '@angular/router'
import { Subject, of, throwError } from 'rxjs'
import { FactoryApiError, FactoryApiService } from '../../core/factory-api.service'
import { FactoryStore } from '../../core/factory.store'
import { LaunchPageComponent } from './launch-page.component'

interface ApiStub {
  getWorkflowDefinitions: jest.Mock
  getNamespaces: jest.Mock
  createWorkflowRun: jest.Mock
}

const NS1 = '0d4bd471-df37-43d8-a8f7-c989f95e71d7'
const NS2 = '1e5ce582-ea48-49e9-b9f8-d0a0b6f82e28'
const HASH = 'a'.repeat(64)
const HASH_B = 'b'.repeat(64)

function api(overrides: Partial<ApiStub> = {}): ApiStub {
  return {
    getWorkflowDefinitions: jest
      .fn()
      .mockReturnValue(of({ items: [{ workflowType: 'delivery', version: '1.0.0', definitionHash: HASH }] })),
    getNamespaces: jest.fn().mockReturnValue(
      of([
        { namespaceId: NS1, name: 'Talent' },
        { id: NS2, name: 'Core' },
      ])
    ),
    createWorkflowRun: jest.fn().mockReturnValue(
      of({
        workflowId: 'generated-id',
        title: 'Run',
        created: true,
        queued: true,
        idempotent: false,
        submissionId: 'sub-1',
        submissionStatus: 'pending',
        status: 'pending',
        revision: 1,
      })
    ),
    ...overrides,
  }
}

function definitionsOf(...items: unknown[]): jest.Mock {
  return jest.fn().mockReturnValue(of({ items }))
}

describe('LaunchPageComponent', () => {
  let fixture: ComponentFixture<LaunchPageComponent>
  let selectedNamespaceId: ReturnType<typeof signal<string | null>>

  async function setup(service: ApiStub, selected: string | null = null): Promise<HTMLElement> {
    selectedNamespaceId = signal<string | null>(selected)
    await TestBed.configureTestingModule({
      imports: [LaunchPageComponent],
      providers: [
        provideRouter([]),
        { provide: FactoryApiService, useValue: service },
        { provide: FactoryStore, useValue: { refresh: jest.fn(), selectNamespace: jest.fn(), selectedNamespaceId } },
      ],
    }).compileComponents()
    fixture = TestBed.createComponent(LaunchPageComponent)
    fixture.detectChanges()
    return fixture.nativeElement as HTMLElement
  }

  function form(): FormGroup {
    return (fixture.componentInstance as unknown as { form: FormGroup }).form
  }

  function inputs(): FormGroup {
    return (fixture.componentInstance as unknown as { inputsGroup: () => FormGroup }).inputsGroup()
  }

  function submit(): void {
    const page = fixture.componentInstance as unknown as { onSubmit(): void }
    page.onSubmit()
    fixture.detectChanges()
  }

  function selectWorkflow(workflowType: string): void {
    form().controls['workflowType'].setValue(workflowType)
    fixture.detectChanges()
  }

  /** Effects chain (destination -> catalog -> selection): one more pass lets them settle. */
  function settle(): void {
    fixture.detectChanges()
    fixture.detectChanges()
  }

  function inputField(host: HTMLElement, name: string): HTMLInputElement | null {
    return host.querySelector(`[data-launch-input="${name}"]`)
  }

  /** The options of a mat-select only exist while its panel is open. */
  function openWorkflowSelect(): void {
    const trigger = (fixture.nativeElement as HTMLElement).querySelector<HTMLElement>(
      '[data-launch-workflow-type] .mat-mdc-select-trigger'
    )
    trigger?.click()
    fixture.detectChanges()
  }

  it('exposes the short form: workflow, optional version, workstream and objective, with no title or ticket', async () => {
    await setup(api())
    expect(Object.keys(form().controls)).toEqual(['workflowType', 'version', 'namespaceId', 'initialRequest'])
    expect(form().controls['title']).toBeUndefined()
  })

  it('preselects a single workflow and shows its latest version without any hash', async () => {
    const host = await setup(api(), NS1)
    expect(form().controls['workflowType'].value).toBe('delivery')
    const summary = host.querySelector('[data-launch-version-summary]')?.textContent ?? ''
    expect(summary).toContain('Latest version 1.0.0')
    expect(host.textContent).not.toContain(HASH.slice(0, 12))
  })

  it('preselects the latest semantic version among several and submits its version and hash', async () => {
    const service = api({
      getWorkflowDefinitions: definitionsOf(
        { workflowType: 'delivery', version: '1.9.0', definitionHash: HASH },
        { workflowType: 'delivery', version: '1.10.0', definitionHash: HASH_B }
      ),
    })
    const host = await setup(service, NS1)
    expect(host.querySelector('[data-launch-version-summary]')?.textContent).toContain('Latest version 1.10.0')
    jest.spyOn(TestBed.inject(Router), 'navigate').mockResolvedValue(true)
    submit()
    expect(service.createWorkflowRun.mock.calls[0][0]).toEqual({
      namespaceId: NS1,
      workflowType: 'delivery',
      definitionVersion: '1.10.0',
      definitionHash: HASH_B,
    })
  })

  it('keeps the version control hidden until asked, then submits the chosen older version', async () => {
    const service = api({
      getWorkflowDefinitions: definitionsOf(
        { workflowType: 'delivery', version: '1.0.0', definitionHash: HASH },
        { workflowType: 'delivery', version: '2.0.0', definitionHash: HASH_B }
      ),
    })
    const host = await setup(service, NS1)
    expect(host.querySelector('[data-launch-version]')).toBeNull()
    const change = host.querySelector('[data-launch-change-version]') as HTMLButtonElement
    change.click()
    fixture.detectChanges()
    expect(host.querySelector('[data-launch-version]')).not.toBeNull()

    form().controls['version'].setValue('1.0.0')
    fixture.detectChanges()
    expect(host.querySelector('[data-launch-version-summary]')?.textContent).toContain('Version 1.0.0')
    jest.spyOn(TestBed.inject(Router), 'navigate').mockResolvedValue(true)
    submit()
    expect(service.createWorkflowRun.mock.calls[0][0]).toMatchObject({
      definitionVersion: '1.0.0',
      definitionHash: HASH,
    })
  })

  it('does not offer a version control for a workflow with a single version', async () => {
    const host = await setup(api(), NS1)
    expect(host.querySelector('[data-launch-change-version]')).toBeNull()
  })

  it('does not offer archived definitions even if the server returns them', async () => {
    const service = api({
      getWorkflowDefinitions: definitionsOf(
        { workflowType: 'delivery', version: '1.0.0', definitionHash: HASH, status: 'ACTIVE' },
        { workflowType: 'delivery', version: '2.0.0', definitionHash: HASH_B, status: 'DEPRECATED' }
      ),
    })
    await setup(service, NS1)
    const definitions = (
      fixture.componentInstance as unknown as { definitions: () => Array<{ version: string }> }
    ).definitions()
    expect(definitions.map((definition) => definition.version)).toEqual(['1.0.0'])
  })

  it('takes the workstream from the Workstreams selector and hides the field', async () => {
    const host = await setup(api(), NS2)
    expect(form().controls['namespaceId'].value).toBe(NS2)
    expect(host.querySelector('[data-launch-namespace]')).toBeNull()
    expect(host.textContent).not.toContain('Namespace id')
  })

  it('shows an editable workstream field, without its id, only when there is no usable context', async () => {
    const host = await setup(api(), null)
    expect(form().controls['namespaceId'].value).toBe('')
    expect(host.querySelector('[data-launch-namespace]')).not.toBeNull()
    expect(host.textContent).not.toContain(NS1)
    expect((host.querySelector('[data-launch-submit]') as HTMLButtonElement).disabled).toBe(true)
    form().controls['namespaceId'].setValue(NS1)
    settle()
    expect(form().valid).toBe(true)
  })

  it('uses the only workstream without asking', async () => {
    const host = await setup(
      api({ getNamespaces: jest.fn().mockReturnValue(of([{ namespaceId: NS1, name: 'Never launched' }])) })
    )
    expect(form().controls['namespaceId'].value).toBe(NS1)
    expect(host.querySelector('[data-launch-namespace]')).toBeNull()
  })

  it('ignores a remembered workstream the user can no longer access', async () => {
    const host = await setup(api(), '00000000-0000-4000-8000-000000000000')
    expect(form().controls['namespaceId'].value).toBe('')
    expect(host.querySelector('[data-launch-namespace]')).not.toBeNull()
  })

  it('shows loading, error and empty workstream states', fakeAsync(async () => {
    const namespaces = new Subject<unknown[]>()
    const host = await setup(api({ getNamespaces: jest.fn().mockReturnValue(namespaces.asObservable()) }))
    expect(host.querySelector('[data-launch-targets-loading]')).not.toBeNull()
    namespaces.error({ code: 'UNAVAILABLE', message: 'Namespaces unavailable', status: 503, raw: null })
    tick()
    fixture.detectChanges()
    expect(host.querySelector('[data-launch-targets-error]')?.textContent).toContain('Namespaces unavailable')
  }))

  it('shows an explicit empty state', async () => {
    const host = await setup(api({ getNamespaces: jest.fn().mockReturnValue(of([])) }))
    expect(host.querySelector('[data-launch-targets-empty]')).not.toBeNull()
    expect((host.querySelector('[data-launch-submit]') as HTMLButtonElement).disabled).toBe(true)
  })

  it('refuses a workstream not present in the loaded list', async () => {
    const service = api()
    const host = await setup(service, NS1)
    form().controls['namespaceId'].setValue('00000000-0000-4000-8000-000000000000')
    submit()
    expect(service.createWorkflowRun).not.toHaveBeenCalled()
    expect(host.querySelector('[data-launch-error]')?.textContent).toContain('Select an available namespace')
  })

  describe('workflow catalog per destination', () => {
    const CODAY = { workflowType: 'coday-ticket-delivery', version: '1.0.0', definitionHash: HASH, sources: ['REPO'] }
    const WHOZ = { workflowType: 'whoz-ticket-delivery', version: '1.0.0', definitionHash: HASH_B, sources: ['REPO'] }

    function perDestination(): jest.Mock {
      return jest
        .fn()
        .mockImplementation((namespaceId?: string) => of({ items: namespaceId === NS1 ? [CODAY] : [WHOZ] }))
    }

    it('loads nothing and locks the workflow select until a workstream is chosen', async () => {
      const service = api({ getWorkflowDefinitions: perDestination() })
      const host = await setup(service, null)
      expect(service.getWorkflowDefinitions).not.toHaveBeenCalled()
      expect(form().controls['workflowType'].disabled).toBe(true)
      expect(host.querySelector('[data-launch-version-summary]')?.textContent).toContain('Select a workstream first')
    })

    it('loads the catalog of the chosen workstream, then reloads it when the workstream changes', async () => {
      const service = api({ getWorkflowDefinitions: perDestination() })
      const host = await setup(service, null)

      form().controls['namespaceId'].setValue(NS1)
      settle()
      expect(service.getWorkflowDefinitions).toHaveBeenLastCalledWith(NS1)
      expect(form().controls['workflowType'].enabled).toBe(true)
      expect(form().controls['workflowType'].value).toBe('coday-ticket-delivery')

      form().controls['namespaceId'].setValue(NS2)
      settle()
      expect(service.getWorkflowDefinitions).toHaveBeenLastCalledWith(NS2)
      expect(service.getWorkflowDefinitions).toHaveBeenCalledTimes(2)
      const offered = (fixture.componentInstance as unknown as { workflows: () => Array<{ workflowType: string }> })
        .workflows()
        .map((workflow) => workflow.workflowType)
      expect(offered).toEqual(['whoz-ticket-delivery'])
      expect(host.querySelector('[data-launch-version-summary]')?.textContent).toContain('Latest version 1.0.0 · Repo')
    })

    it('clears a selection the new destination does not offer', async () => {
      const service = api({
        getWorkflowDefinitions: jest
          .fn()
          .mockImplementation((namespaceId?: string) =>
            of({ items: namespaceId === NS1 ? [CODAY, { ...WHOZ, workflowType: 'shared' }] : [WHOZ] })
          ),
      })
      await setup(service, null)
      form().controls['namespaceId'].setValue(NS1)
      settle()
      selectWorkflow('coday-ticket-delivery')
      expect(form().controls['workflowType'].value).toBe('coday-ticket-delivery')

      form().controls['namespaceId'].setValue(NS2)
      settle()
      // Only one workflow is left: it is preselected, the Coday one is gone.
      expect(form().controls['workflowType'].value).toBe('whoz-ticket-delivery')
      expect(form().controls['version'].value).toBe('')
    })

    it('shows where the selected definition comes from', async () => {
      const service = api({
        getWorkflowDefinitions: definitionsOf(
          { ...CODAY, sources: ['REPO'] },
          { workflowType: 'both', version: '1.0.0', definitionHash: HASH_B, sources: ['REGISTRY', 'REPO'] },
          { workflowType: 'legacy', version: '1.0.0', definitionHash: HASH }
        ),
      })
      const host = await setup(service, NS1)
      const summary = (): string => host.querySelector('[data-launch-version-summary]')?.textContent ?? ''
      selectWorkflow('coday-ticket-delivery')
      expect(summary()).toContain('Latest version 1.0.0 · Repo')
      selectWorkflow('both')
      expect(summary()).toContain('Registry + Repo')
      selectWorkflow('legacy')
      expect(summary()).toContain('· Registry')
    })

    it('does not offer a conflicting definition and launches the repository one with its hash', async () => {
      const service = api({
        getWorkflowDefinitions: definitionsOf(CODAY, {
          workflowType: 'clash',
          version: '1.0.0',
          definitionHash: HASH,
          conflict: true,
          launchable: false,
          blockedReason: 'WORKFLOW_DEFINITION_CONFLICT',
        }),
      })
      await setup(service, NS1)
      selectWorkflow('coday-ticket-delivery')
      jest.spyOn(TestBed.inject(Router), 'navigate').mockResolvedValue(true)
      submit()
      expect(service.createWorkflowRun.mock.calls[0][0]).toEqual({
        namespaceId: NS1,
        workflowType: 'coday-ticket-delivery',
        definitionVersion: '1.0.0',
        definitionHash: HASH,
      })
      const offered = (fixture.componentInstance as unknown as { workflows: () => Array<{ workflowType: string }> })
        .workflows()
        .map((workflow) => workflow.workflowType)
      expect(offered).toEqual(['coday-ticket-delivery'])

      // The conflicting version is still shown, disabled, with the reason.
      openWorkflowSelect()
      const blocked = document.querySelectorAll('[data-launch-blocked-option]')
      expect(blocked).toHaveLength(1)
      expect(blocked[0].getAttribute('aria-disabled')).toBe('true')
      expect(blocked[0].textContent).toContain('clash@1.0.0')
      expect(blocked[0].querySelector('[data-launch-blocked-reason]')?.textContent).toContain(
        'Registry and repository hold different content'
      )
    })

    it('tells the user to publish under a new version when the registry copy is archived', async () => {
      const service = api({
        getWorkflowDefinitions: definitionsOf(CODAY, {
          workflowType: 'clash',
          version: '1.0.0',
          definitionHash: HASH,
          sources: ['REPO'],
          conflict: true,
          launchable: false,
          blockedReason: 'WORKFLOW_DEFINITION_VERSION_ARCHIVED',
        }),
      })
      await setup(service, NS1)
      openWorkflowSelect()
      const reason = document.querySelector('[data-launch-blocked-option] [data-launch-blocked-reason]')
      expect(reason?.textContent).toContain('archived')
      expect(reason?.textContent).toContain('new version')
      // Not selectable: the submit still targets the launchable workflow only.
      jest.spyOn(TestBed.inject(Router), 'navigate').mockResolvedValue(true)
      selectWorkflow('coday-ticket-delivery')
      submit()
      expect(service.createWorkflowRun.mock.calls[0][0]).toEqual({
        namespaceId: NS1,
        workflowType: 'coday-ticket-delivery',
        definitionVersion: '1.0.0',
        definitionHash: HASH,
      })
    })
  })

  describe('declared inputs', () => {
    const declared = (inputsList: unknown[]): unknown => ({
      workflowType: 'delivery',
      version: '1.0.0',
      definitionHash: HASH,
      definition: { inputs: inputsList },
    })

    it('renders exactly the declared inputs, with label, optional marker and help', async () => {
      const service = api({
        getWorkflowDefinitions: definitionsOf(
          declared([
            { name: 'ticket', label: 'GitHub issue', type: 'integer', required: true, help: 'Issue number.' },
            { name: 'area', label: 'Area', type: 'text' },
          ])
        ),
      })
      const host = await setup(service, NS1)
      expect(inputField(host, 'ticket')).not.toBeNull()
      expect(inputField(host, 'area')).not.toBeNull()
      expect(inputField(host, 'ticket')?.getAttribute('inputmode')).toBe('numeric')
      const labels = Array.from(host.querySelectorAll('mat-label')).map((label) => label.textContent?.trim())
      expect(labels).toContain('Area (optional)')
      expect(labels.some((label) => label?.startsWith('GitHub issue') && !label.includes('optional'))).toBe(true)
      expect(host.textContent).toContain('Issue number.')
    })

    it('blocks the launch until a required input is filled', async () => {
      const service = api({
        getWorkflowDefinitions: definitionsOf(
          declared([{ name: 'ticket', label: 'GitHub issue', type: 'integer', required: true }])
        ),
      })
      const host = await setup(service, NS1)
      expect((host.querySelector('[data-launch-submit]') as HTMLButtonElement).disabled).toBe(true)
      submit()
      expect(service.createWorkflowRun).not.toHaveBeenCalled()
      inputs().controls['ticket'].setValue('   ')
      expect(inputs().invalid).toBe(true)
      inputs().controls['ticket'].setValue('1912')
      fixture.detectChanges()
      expect((host.querySelector('[data-launch-submit]') as HTMLButtonElement).disabled).toBe(false)
    })

    it('sends an integer input as a number and no title', async () => {
      const service = api({
        getWorkflowDefinitions: definitionsOf(
          declared([{ name: 'ticket', label: 'GitHub issue', type: 'integer', required: true }])
        ),
      })
      await setup(service, NS1)
      inputs().controls['ticket'].setValue(' 1912 ')
      form().patchValue({ initialRequest: ' Build ' })
      const navigate = jest.spyOn(TestBed.inject(Router), 'navigate').mockResolvedValue(true)
      submit()
      expect(service.createWorkflowRun.mock.calls[0][0]).toEqual({
        namespaceId: NS1,
        workflowType: 'delivery',
        definitionVersion: '1.0.0',
        definitionHash: HASH,
        initialRequest: 'Build',
        parameters: { ticket: 1912 },
      })
      expect('title' in service.createWorkflowRun.mock.calls[0][0]).toBe(false)
      expect(navigate).toHaveBeenCalledWith(['/sessions', 'generated-id'], { queryParams: { namespaceId: NS1 } })
    })

    it('prevents formatting mistakes on integer and ticket inputs', async () => {
      const service = api({
        getWorkflowDefinitions: definitionsOf(
          declared([
            { name: 'issue', label: 'Issue', type: 'integer' },
            { name: 'ref', label: 'Reference', type: 'ticket' },
          ])
        ),
      })
      await setup(service, NS1)
      inputs().controls['issue'].setValue('12a')
      inputs().controls['ref'].setValue('free text')
      expect(inputs().controls['issue'].hasError('pattern')).toBe(true)
      expect(inputs().controls['ref'].hasError('pattern')).toBe(true)
      submit()
      expect(service.createWorkflowRun).not.toHaveBeenCalled()
      inputs().controls['issue'].setValue('12')
      inputs().controls['ref'].setValue('owner/repo#12')
      expect(inputs().valid).toBe(true)
    })

    it('sends text and ticket inputs as trimmed strings and leaves blank optional ones out', async () => {
      const service = api({
        getWorkflowDefinitions: definitionsOf(
          declared([
            { name: 'ref', label: 'Reference', type: 'ticket' },
            { name: 'area', label: 'Area', type: 'text' },
            { name: 'note', label: 'Note', type: 'text' },
          ])
        ),
      })
      await setup(service, NS1)
      inputs().controls['ref'].setValue(' ABC-1 ')
      inputs().controls['area'].setValue(' billing ')
      jest.spyOn(TestBed.inject(Router), 'navigate').mockResolvedValue(true)
      submit()
      expect(service.createWorkflowRun.mock.calls[0][0].parameters).toEqual({ ref: 'ABC-1', area: 'billing' })
    })

    it('shows an optional free-text ticket for a definition without declared inputs', async () => {
      const service = api()
      const host = await setup(service, NS1)
      expect(inputField(host, 'ticket')).not.toBeNull()
      expect(inputs().controls['ticket'].hasError('required')).toBe(false)
      // The legacy contract has no format check, only a 64 character cap.
      inputs().controls['ticket'].setValue('legacy slug')
      expect(inputs().valid).toBe(true)
      inputs().controls['ticket'].setValue('x'.repeat(65))
      expect(inputs().invalid).toBe(true)
      inputs().controls['ticket'].setValue(' #12 ')
      jest.spyOn(TestBed.inject(Router), 'navigate').mockResolvedValue(true)
      submit()
      expect(service.createWorkflowRun.mock.calls[0][0].parameters).toEqual({ ticket: '#12' })
    })

    it('launches without any parameter when the optional legacy ticket is left empty', async () => {
      const service = api()
      await setup(service, NS1)
      jest.spyOn(TestBed.inject(Router), 'navigate').mockResolvedValue(true)
      submit()
      expect('parameters' in service.createWorkflowRun.mock.calls[0][0]).toBe(false)
    })

    it('shows no input for a definition that explicitly declares none', async () => {
      const service = api({ getWorkflowDefinitions: definitionsOf(declared([])) })
      const host = await setup(service, NS1)
      expect(host.querySelector('[data-launch-input]')).toBeNull()
      jest.spyOn(TestBed.inject(Router), 'navigate').mockResolvedValue(true)
      submit()
      expect('parameters' in service.createWorkflowRun.mock.calls[0][0]).toBe(false)
    })

    it('rebuilds the inputs when another workflow is selected', async () => {
      const service = api({
        getWorkflowDefinitions: definitionsOf(
          {
            ...(declared([{ name: 'issue', label: 'Issue', type: 'integer', required: true }]) as object),
            workflowType: 'alpha',
          },
          { ...(declared([{ name: 'area', label: 'Area', type: 'text' }]) as object), workflowType: 'beta' }
        ),
      })
      const host = await setup(service, NS1)
      expect(form().controls['workflowType'].value).toBe('')
      selectWorkflow('alpha')
      expect(inputField(host, 'issue')).not.toBeNull()
      expect(inputField(host, 'area')).toBeNull()
      selectWorkflow('beta')
      expect(inputField(host, 'issue')).toBeNull()
      expect(inputField(host, 'area')).not.toBeNull()
    })
  })

  it('refuses to launch while no workflow is selected', async () => {
    const service = api({
      getWorkflowDefinitions: definitionsOf(
        { workflowType: 'alpha', version: '1.0.0', definitionHash: HASH },
        { workflowType: 'beta', version: '1.0.0', definitionHash: HASH_B }
      ),
    })
    await setup(service, NS1)
    expect(form().invalid).toBe(true)
    submit()
    expect(service.createWorkflowRun).not.toHaveBeenCalled()
  })

  it('surfaces Factory rejection and does not navigate', async () => {
    const error: FactoryApiError = {
      code: 'INVALID_START_REQUEST',
      message: "Input 'ticket' is required.",
      status: 400,
      raw: null,
    }
    const service = api({ createWorkflowRun: jest.fn().mockReturnValue(throwError(() => error)) })
    const host = await setup(service, NS1)
    const navigate = jest.spyOn(TestBed.inject(Router), 'navigate').mockResolvedValue(true)
    submit()
    expect(navigate).not.toHaveBeenCalled()
    expect(host.querySelector('[data-launch-error]')?.textContent).toContain("Input 'ticket' is required.")
  })
})
