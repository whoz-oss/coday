import { TestBed } from '@angular/core/testing'
import { Subject, of, throwError } from 'rxjs'
import { FactoryApiError, FactoryApiService } from './factory-api.service'
import { LaunchStateService } from './launch-state.service'

const HASH = 'a'.repeat(64)
const HASH_B = 'b'.repeat(64)
const NS1 = '0d4bd471-df37-43d8-a8f7-c989f95e71d7'
const NS2 = '1e5ce582-ea48-49e9-b9f8-d0a0b6f82e28'

interface ApiStub {
  getWorkflowDefinitions: jest.Mock
  getNamespaces: jest.Mock
  createWorkflowRun: jest.Mock
}

describe('LaunchStateService', () => {
  function setup(overrides: Partial<ApiStub> = {}): { state: LaunchStateService; api: ApiStub } {
    const api: ApiStub = {
      getWorkflowDefinitions: jest.fn().mockReturnValue(of({ items: [] })),
      getNamespaces: jest.fn().mockReturnValue(of([{ id: NS1, name: 'Core' }])),
      createWorkflowRun: jest.fn(),
      ...overrides,
    }
    TestBed.configureTestingModule({
      providers: [LaunchStateService, { provide: FactoryApiService, useValue: api }],
    })
    return { state: TestBed.inject(LaunchStateService), api }
  }

  it('loads the workstreams without loading any workflow', () => {
    const { state, api } = setup()
    state.loadOptions()
    expect(state.namespaces()).toEqual([{ id: NS1, name: 'Core' }])
    expect(state.loading()).toBe(false)
    expect(api.getWorkflowDefinitions).not.toHaveBeenCalled()
  })

  it('loads the catalog of the given destination', () => {
    const { state, api } = setup({
      getWorkflowDefinitions: jest
        .fn()
        .mockReturnValue(
          of({ items: [{ workflowType: 'coday-ticket-delivery', version: '1.0.0', definitionHash: HASH }] })
        ),
    })
    state.loadDefinitions(NS1)
    expect(api.getWorkflowDefinitions).toHaveBeenCalledWith(NS1)
    expect(state.workflows().map((workflow) => workflow.workflowType)).toEqual(['coday-ticket-delivery'])
    expect(state.definitionsLoading()).toBe(false)
  })

  it('asks for the global view when no destination is given', () => {
    const { state, api } = setup()
    state.loadDefinitions(null)
    expect(api.getWorkflowDefinitions).toHaveBeenCalledWith(undefined)
  })

  it('does not offer a definition the backend marks as not launchable, archived or without a valid hash', () => {
    const { state } = setup({
      getWorkflowDefinitions: jest.fn().mockReturnValue(
        of({
          items: [
            { workflowType: 'ok', version: '1.0.0', definitionHash: HASH },
            { workflowType: 'ok-explicit', version: '1.0.0', definitionHash: HASH, launchable: true },
            { workflowType: 'conflict', version: '1.0.0', definitionHash: HASH, conflict: true, launchable: false },
            { workflowType: 'archived', version: '1.0.0', definitionHash: HASH, status: 'DEPRECATED' },
            { workflowType: 'no-hash', version: '1.0.0', definitionHash: 'nope' },
          ],
        })
      ),
    })
    state.loadDefinitions(NS1)
    expect(state.definitions().map((definition) => definition.workflowType)).toEqual(['ok', 'ok-explicit'])
  })

  it('keeps the launchable list and offers a not launchable version as blocked, with its reason', () => {
    const { state } = setup({
      getWorkflowDefinitions: jest.fn().mockReturnValue(
        of({
          items: [
            { workflowType: 'ok', version: '1.0.0', definitionHash: HASH },
            {
              workflowType: 'clash',
              version: '1.10.0',
              definitionHash: HASH,
              conflict: true,
              launchable: false,
              blockedReason: 'WORKFLOW_DEFINITION_CONFLICT',
            },
            { workflowType: 'clash', version: '1.9.0', definitionHash: HASH, launchable: false },
            {
              workflowType: 'archived',
              version: '1.0.0',
              definitionHash: HASH,
              status: 'DEPRECATED',
              launchable: false,
            },
          ],
        })
      ),
    })
    state.loadDefinitions(NS1)
    expect(state.definitions().map((definition) => definition.workflowType)).toEqual(['ok'])
    expect(state.blocked().map((definition) => `${definition.workflowType}@${definition.version}`)).toEqual([
      'clash@1.9.0',
      'clash@1.10.0',
    ])
    expect(state.blocked()[1]?.blockedReason).toBe('WORKFLOW_DEFINITION_CONFLICT')
  })

  it('clears the blocked versions when the destination is cleared', () => {
    const { state } = setup({
      getWorkflowDefinitions: jest
        .fn()
        .mockReturnValue(of({ items: [{ workflowType: 'clash', version: '1.0.0', launchable: false }] })),
    })
    state.loadDefinitions(NS1)
    expect(state.blocked()).toHaveLength(1)
    state.clearDefinitions()
    expect(state.blocked()).toEqual([])
  })

  it('ignores a stale catalog response: the latest call wins', () => {
    const first = new Subject<unknown>()
    const second = new Subject<unknown>()
    const getWorkflowDefinitions = jest
      .fn()
      .mockReturnValueOnce(first.asObservable())
      .mockReturnValueOnce(second.asObservable())
    const { state } = setup({ getWorkflowDefinitions })

    state.loadDefinitions(NS1)
    state.loadDefinitions(NS2)
    second.next({ items: [{ workflowType: 'core-flow', version: '1.0.0', definitionHash: HASH_B }] })
    first.next({ items: [{ workflowType: 'talent-flow', version: '1.0.0', definitionHash: HASH }] })

    expect(state.definitions().map((definition) => definition.workflowType)).toEqual(['core-flow'])
    expect(state.definitionsLoading()).toBe(false)
  })

  it('ignores a stale catalog failure', () => {
    const first = new Subject<unknown>()
    const second = new Subject<unknown>()
    const getWorkflowDefinitions = jest
      .fn()
      .mockReturnValueOnce(first.asObservable())
      .mockReturnValueOnce(second.asObservable())
    const { state } = setup({ getWorkflowDefinitions })

    state.loadDefinitions(NS1)
    state.loadDefinitions(NS2)
    second.next({ items: [{ workflowType: 'core-flow', version: '1.0.0', definitionHash: HASH_B }] })
    first.error({ code: 'UNAVAILABLE', message: 'late', status: 503, raw: null })

    expect(state.definitionsError()).toBeNull()
    expect(state.definitions()).toHaveLength(1)
  })

  it('reports a catalog failure and offers nothing', () => {
    const error: FactoryApiError = { code: 'UNAVAILABLE', message: 'Catalog down', status: 503, raw: null }
    const { state } = setup({ getWorkflowDefinitions: jest.fn().mockReturnValue(throwError(() => error)) })
    state.loadDefinitions(NS1)
    expect(state.definitionsError()).toBe(error)
    expect(state.definitions()).toEqual([])
    expect(state.definitionsLoading()).toBe(false)
  })

  it('clears the catalog and ignores a request still in flight when no destination is chosen', () => {
    const pending = new Subject<unknown>()
    const { state } = setup({ getWorkflowDefinitions: jest.fn().mockReturnValue(pending.asObservable()) })
    state.loadDefinitions(NS1)
    state.clearDefinitions()
    pending.next({ items: [{ workflowType: 'late', version: '1.0.0', definitionHash: HASH }] })
    expect(state.definitions()).toEqual([])
    expect(state.definitionsLoading()).toBe(false)
  })
})
