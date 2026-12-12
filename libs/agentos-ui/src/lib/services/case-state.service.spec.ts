import { TestBed } from '@angular/core/testing'
import { Case, CaseControllerService, ProjectApiService, ReasoningEffort } from '@whoz-oss/agentos-api-client'
import { of, Subject, throwError } from 'rxjs'
import { CaseContinuationApiService } from './case-continuation-api.service'
import { CaseStateService } from './case-state.service'

describe('CaseStateService', () => {
  const caseWith = (id: string, favorite = false): Case => ({ id, namespaceId: 'ns', favorite }) as unknown as Case
  let controllerMock: {
    getByIdCase: jest.Mock
    listMineByParentCase: jest.Mock
    listByParentCase: jest.Mock
    deleteCase: jest.Mock
    starCase: jest.Mock
    unstarCase: jest.Mock
    updateCase: jest.Mock
    setReasoningEffortCase: jest.Mock
    setModelCase: jest.Mock
  }
  let continuationMock: { continueCase: jest.Mock }

  function makeService(listMineMock?: jest.Mock): CaseStateService {
    continuationMock = { continueCase: jest.fn() }
    controllerMock = {
      getByIdCase: jest.fn().mockReturnValue(of({ id: 'a', namespaceId: 'ns-found', removed: false })),
      listMineByParentCase: listMineMock ?? jest.fn().mockReturnValue(of([])),
      listByParentCase: jest.fn().mockReturnValue(of([])),
      deleteCase: jest.fn().mockReturnValue(of(undefined)),
      starCase: jest.fn().mockReturnValue(of(undefined)),
      unstarCase: jest.fn().mockReturnValue(of(undefined)),
      updateCase: jest.fn().mockImplementation((_id: string, body: Case) => of(body)),
      setReasoningEffortCase: jest
        .fn()
        .mockImplementation((id: string, body: { reasoningEffort?: string }) =>
          of({ id, namespaceId: 'ns', favorite: false, reasoningEffort: body.reasoningEffort } as unknown as Case)
        ),
      setModelCase: jest
        .fn()
        .mockImplementation((id: string, body: { modelName?: string }) =>
          of({ id, namespaceId: 'ns', favorite: false, modelName: body.modelName } as unknown as Case)
        ),
    }
    TestBed.configureTestingModule({
      providers: [
        CaseStateService,
        { provide: CaseControllerService, useValue: controllerMock },
        { provide: CaseContinuationApiService, useValue: continuationMock },
      ],
    })
    return TestBed.inject(CaseStateService)
  }

  afterEach(() => {
    jest.restoreAllMocks()
    TestBed.resetTestingModule()
  })

  it('loads the namespace cases into the signal', () => {
    const svc = makeService(jest.fn().mockReturnValue(of([caseWith('a')])))

    svc.loadCases('ns-1')

    expect(svc.cases()).toEqual([caseWith('a')])
  })

  it('clears the list on a namespace switch so a failed load cannot show the previous namespace', () => {
    jest.spyOn(console, 'error').mockImplementation(() => undefined)
    const listMine = jest
      .fn()
      .mockReturnValueOnce(of([caseWith('a')])) // ns-1 loads fine
      .mockReturnValueOnce(throwError(() => new Error('boom'))) // ns-2 load fails
    const svc = makeService(listMine)

    svc.loadCases('ns-1')
    expect(svc.cases()).toEqual([caseWith('a')])

    svc.loadCases('ns-2') // switch → list cleared first, then the load errors
    expect(svc.cases()).toEqual([]) // NOT ns-1's cases
  })

  it('coalesces refresh bursts into one trailing request without losing the last update', () => {
    const first = new Subject<Case[]>()
    const second = new Subject<Case[]>()
    const listMine = jest.fn().mockReturnValueOnce(first).mockReturnValueOnce(second)
    const svc = makeService(listMine)

    svc.loadCases('ns-1')
    svc.refreshCases('ns-1')
    svc.refreshCases('ns-1')
    expect(listMine).toHaveBeenCalledTimes(1)

    first.next([caseWith('old')])
    first.complete()
    expect(listMine).toHaveBeenCalledTimes(2)
    second.next([caseWith('fresh')])
    second.complete()
    expect(svc.cases()).toEqual([caseWith('fresh')])
  })

  it('cancels stale namespace responses and ignores updates from the old namespace', () => {
    const oldLoad = new Subject<Case[]>()
    const newLoad = new Subject<Case[]>()
    const listMine = jest.fn().mockReturnValueOnce(oldLoad).mockReturnValueOnce(newLoad)
    const svc = makeService(listMine)

    svc.loadCases('ns-1')
    svc.loadCases('ns-2')
    svc.refreshCases('ns-1')
    oldLoad.next([caseWith('stale')])
    newLoad.next([caseWith('current')])
    newLoad.complete()

    expect(listMine).toHaveBeenCalledTimes(2)
    expect(svc.cases()).toEqual([caseWith('current')])
  })

  it('keeps the previous list on a same-namespace reload until the new data arrives', () => {
    jest.spyOn(console, 'error').mockImplementation(() => undefined)
    const listMine = jest
      .fn()
      .mockReturnValueOnce(of([caseWith('a')]))
      .mockReturnValueOnce(throwError(() => new Error('boom')))
    const svc = makeService(listMine)

    svc.loadCases('ns-1')
    expect(svc.cases()).toEqual([caseWith('a')])

    svc.loadCases('ns-1') // same namespace, reload fails → keep what we had
    expect(svc.cases()).toEqual([caseWith('a')])
  })

  describe('resolveCaseNamespace', () => {
    const resolve = (svc: CaseStateService): string | null | undefined => {
      let result: string | null | undefined
      svc.resolveCaseNamespace('a').subscribe((value) => (result = value))
      return result
    }

    it('gives the namespace of the case', () => {
      const svc = makeService()

      expect(resolve(svc)).toBe('ns-found')
      expect(controllerMock.getByIdCase).toHaveBeenCalledWith('a')
    })

    it('gives null for a case the reader cannot get (404), for any other failure, and for a removed case', () => {
      const svc = makeService()

      controllerMock.getByIdCase.mockReturnValue(throwError(() => ({ status: 404 })))
      expect(resolve(svc)).toBeNull()
      controllerMock.getByIdCase.mockReturnValue(throwError(() => new Error('boom')))
      expect(resolve(svc)).toBeNull()
      controllerMock.getByIdCase.mockReturnValue(of({ id: 'a', namespaceId: 'ns-found', removed: true }))
      expect(resolve(svc)).toBeNull()
    })

    it('does not touch the list held', () => {
      const svc = makeService(jest.fn().mockReturnValue(of([caseWith('x')])))
      svc.loadCases('ns-1')

      resolve(svc)

      expect(svc.cases()).toEqual([caseWith('x')])
    })
  })

  describe('listedNamespaceId', () => {
    it('is null before any load, and until the first answer of a namespace, then names the namespace', () => {
      const answer = new Subject<Case[]>()
      const svc = makeService(jest.fn().mockReturnValue(answer))
      expect(svc.listedNamespaceId()).toBeNull()

      svc.loadCases('ns-a')
      expect(svc.listedNamespaceId()).toBeNull()

      answer.next([caseWith('a')])
      expect(svc.listedNamespaceId()).toBe('ns-a')
    })

    it('goes back to null on a switch to another namespace, and is set again by the next answer', () => {
      const answerB = new Subject<Case[]>()
      const svc = makeService(
        jest
          .fn()
          .mockReturnValueOnce(of([caseWith('a')]))
          .mockReturnValueOnce(answerB)
      )
      svc.loadCases('ns-a')
      expect(svc.listedNamespaceId()).toBe('ns-a')

      svc.loadCases('ns-b')
      expect(svc.listedNamespaceId()).toBeNull()
      expect(svc.cases()).toEqual([])

      answerB.next([caseWith('b')])
      expect(svc.listedNamespaceId()).toBe('ns-b')
    })

    it('goes back to null when the list mode changes, until the list of the new mode arrives', () => {
      const allAnswer = new Subject<Case[]>()
      const svc = makeService(jest.fn().mockReturnValue(of([caseWith('mine')])))
      controllerMock.listByParentCase.mockReturnValue(allAnswer)
      svc.loadCases('ns-a')
      expect(svc.listedNamespaceId()).toBe('ns-a')

      svc.setListMode('all')
      expect(svc.listedNamespaceId()).toBeNull()

      allAnswer.next([caseWith('all')])
      expect(svc.listedNamespaceId()).toBe('ns-a')
    })

    it('stays on the namespace across a same-namespace refresh, while the list is kept', () => {
      const refresh = new Subject<Case[]>()
      const svc = makeService(
        jest
          .fn()
          .mockReturnValueOnce(of([caseWith('a')]))
          .mockReturnValueOnce(refresh)
      )
      svc.loadCases('ns-a')

      svc.refreshCases('ns-a')

      expect(svc.listedNamespaceId()).toBe('ns-a')
      expect(svc.cases()).toEqual([caseWith('a')])
    })

    it('stays null when the first load of a namespace fails', () => {
      jest.spyOn(console, 'error').mockImplementation(() => undefined)
      const svc = makeService(
        jest
          .fn()
          .mockReturnValueOnce(of([caseWith('a')]))
          .mockReturnValueOnce(throwError(() => new Error('boom')))
      )
      svc.loadCases('ns-a')

      svc.loadCases('ns-b')

      expect(svc.listedNamespaceId()).toBeNull()
    })

    it('ignores the late answer of the namespace that was left', () => {
      const oldLoad = new Subject<Case[]>()
      const svc = makeService(jest.fn().mockReturnValueOnce(oldLoad).mockReturnValueOnce(new Subject<Case[]>()))
      svc.loadCases('ns-a')
      svc.loadCases('ns-b')

      oldLoad.next([caseWith('stale')])

      expect(svc.listedNamespaceId()).toBeNull()
    })
  })

  describe('list mode', () => {
    it('starts in mine mode and loads through the /mine listing', () => {
      const svc = makeService(jest.fn().mockReturnValue(of([caseWith('a')])))

      svc.loadCases('ns-1')

      expect(svc.listMode()).toBe('mine')
      expect(controllerMock.listMineByParentCase).toHaveBeenCalledWith('ns-1')
      expect(controllerMock.listByParentCase).not.toHaveBeenCalled()
    })

    it('switching to all reloads through the unfiltered listing', () => {
      const svc = makeService(jest.fn().mockReturnValue(of([caseWith('mine')])))
      controllerMock.listByParentCase.mockReturnValue(of([caseWith('mine'), caseWith('other')]))
      svc.loadCases('ns-1')

      svc.setListMode('all')

      expect(svc.listMode()).toBe('all')
      expect(controllerMock.listByParentCase).toHaveBeenCalledWith('ns-1')
      expect(svc.cases().map((c) => c.id)).toEqual(['mine', 'other'])
    })

    it('switching back to mine reloads through /mine', () => {
      const listMine = jest.fn().mockReturnValue(of([caseWith('mine')]))
      const svc = makeService(listMine)
      svc.loadCases('ns-1')
      svc.setListMode('all')

      svc.setListMode('mine')

      expect(listMine).toHaveBeenCalledTimes(2)
      expect(svc.cases().map((c) => c.id)).toEqual(['mine'])
    })

    it('does nothing when the mode is already in force', () => {
      const svc = makeService()
      svc.loadCases('ns-1')

      svc.setListMode('mine')

      expect(controllerMock.listMineByParentCase).toHaveBeenCalledTimes(1)
    })

    it('changes the mode without loading when no namespace is held yet', () => {
      const svc = makeService()

      svc.setListMode('all')

      expect(svc.listMode()).toBe('all')
      expect(controllerMock.listByParentCase).not.toHaveBeenCalled()
    })

    it('falls back to mine on a namespace switch', () => {
      const svc = makeService()
      svc.loadCases('ns-1')
      svc.setListMode('all')

      svc.loadCases('ns-2')

      expect(svc.listMode()).toBe('mine')
      expect(controllerMock.listMineByParentCase).toHaveBeenLastCalledWith('ns-2')
    })

    it('keeps the mode on a same-namespace reload', () => {
      const svc = makeService()
      svc.loadCases('ns-1')
      svc.setListMode('all')
      controllerMock.listByParentCase.mockClear()

      svc.loadCases('ns-1')

      expect(svc.listMode()).toBe('all')
      expect(controllerMock.listByParentCase).toHaveBeenCalledTimes(1)
    })

    it('live refreshes follow the current mode', () => {
      const svc = makeService()
      svc.loadCases('ns-1')
      svc.setListMode('all')
      controllerMock.listByParentCase.mockClear()
      controllerMock.listMineByParentCase.mockClear()

      svc.refreshCases('ns-1')

      expect(controllerMock.listByParentCase).toHaveBeenCalledWith('ns-1')
      expect(controllerMock.listMineByParentCase).not.toHaveBeenCalled()
    })

    it('the trailing refresh of a burst uses the mode in force when it starts', () => {
      const first = new Subject<Case[]>()
      const svc = makeService(jest.fn().mockReturnValueOnce(first))
      controllerMock.listByParentCase.mockReturnValue(of([caseWith('all')]))
      svc.loadCases('ns-1')
      svc.refreshCases('ns-1') // coalesced behind the in-flight mine request

      svc.setListMode('all') // cancels it and starts the all request
      first.next([caseWith('stale-mine')])

      expect(controllerMock.listByParentCase).toHaveBeenCalledTimes(1)
      expect(svc.cases().map((c) => c.id)).toEqual(['all'])
    })

    it('ignores the late response of the previous mode and clears the list while the new one loads', () => {
      const mineLoad = new Subject<Case[]>()
      const allLoad = new Subject<Case[]>()
      const svc = makeService(jest.fn().mockReturnValueOnce(mineLoad))
      controllerMock.listByParentCase.mockReturnValue(allLoad)
      svc.loadCases('ns-1')

      svc.setListMode('all')
      mineLoad.next([caseWith('stale-mine')])
      expect(svc.cases()).toEqual([])
      allLoad.next([caseWith('fresh-all')])
      allLoad.complete()

      expect(svc.cases().map((c) => c.id)).toEqual(['fresh-all'])
    })

    it('coalesces refresh bursts in all mode into one trailing request', () => {
      const first = new Subject<Case[]>()
      const second = new Subject<Case[]>()
      const svc = makeService()
      svc.loadCases('ns-1')
      controllerMock.listByParentCase.mockReset()
      controllerMock.listByParentCase.mockReturnValueOnce(first).mockReturnValueOnce(second)
      svc.setListMode('all')

      svc.refreshCases('ns-1')
      svc.refreshCases('ns-1')
      expect(controllerMock.listByParentCase).toHaveBeenCalledTimes(1)

      first.next([caseWith('old')])
      first.complete()
      expect(controllerMock.listByParentCase).toHaveBeenCalledTimes(2)
      second.next([caseWith('fresh')])
      second.complete()
      expect(svc.cases().map((c) => c.id)).toEqual(['fresh'])
    })

    it('deleteCase reloads in the current mode', () => {
      const svc = makeService()
      svc.loadCases('ns-1')
      svc.setListMode('all')
      controllerMock.listByParentCase.mockClear()

      svc.deleteCase('a').subscribe()

      expect(controllerMock.listByParentCase).toHaveBeenCalledTimes(1)
    })
  })

  describe('continueIn', () => {
    it('asks the server to continue the case in the target namespace, with the id of the case to create', () => {
      const created = { id: 'new-1', namespaceId: 'other' } as unknown as Case
      const svc = makeService(jest.fn().mockReturnValue(of([caseWith('a')])))
      continuationMock.continueCase.mockReturnValue(of(created))
      svc.loadCases('ns-1')
      let result: Case | undefined

      svc.continueIn('a', 'other', 'new-1', true).subscribe((c) => (result = c))

      expect(continuationMock.continueCase).toHaveBeenCalledWith('a', {
        targetNamespaceId: 'other',
        caseId: 'new-1',
        includeFiles: true,
      })
      expect(result).toBe(created)
      // The new case belongs to another namespace: the list held here is left as it is.
      expect(svc.cases()).toEqual([caseWith('a')])
    })

    it('passes the failure of the server on', () => {
      const svc = makeService()
      continuationMock.continueCase.mockReturnValue(throwError(() => new Error('boom')))
      let failed = false

      svc.continueIn('a', 'other', 'new-1', false).subscribe({ error: () => (failed = true) })

      expect(failed).toBe(true)
    })
  })

  it('deleteCase calls the controller and reloads the current namespace on success', () => {
    const listMine = jest.fn().mockReturnValue(of([caseWith('a')]))
    const svc = makeService(listMine)
    svc.loadCases('ns-1')
    expect(listMine).toHaveBeenCalledTimes(1)

    svc.deleteCase('a').subscribe()

    expect(controllerMock.deleteCase).toHaveBeenCalledWith('a')
    expect(listMine).toHaveBeenCalledTimes(2) // reloaded after the delete
  })

  it('setStarred flips favorite optimistically and keeps it on success', () => {
    const svc = makeService(jest.fn().mockReturnValue(of([caseWith('a', false)])))
    svc.loadCases('ns-1')

    svc.setStarred('a', true).subscribe()

    expect(controllerMock.starCase).toHaveBeenCalledWith('a')
    expect(svc.cases()[0].favorite).toBe(true)
  })

  it('setStarred reverts the optimistic favorite when the request fails', () => {
    const svc = makeService(jest.fn().mockReturnValue(of([caseWith('a', false)])))
    svc.loadCases('ns-1')
    controllerMock.starCase.mockReturnValue(throwError(() => new Error('boom')))

    svc.setStarred('a', true).subscribe({ error: () => undefined })

    expect(svc.cases()[0].favorite).toBe(false) // reverted locally, no reload needed
  })

  it('setStarred uses unstarCase and clears favorite when starred=false', () => {
    const svc = makeService(jest.fn().mockReturnValue(of([caseWith('a', true)])))
    svc.loadCases('ns-1')

    svc.setStarred('a', false).subscribe()

    expect(controllerMock.unstarCase).toHaveBeenCalledWith('a')
    expect(svc.cases()[0].favorite).toBe(false)
  })

  describe('renameCase', () => {
    const titledCase = (id: string, title?: string, extra: Partial<Case> = {}): Case =>
      ({ id, namespaceId: 'ns', favorite: false, title, ...extra }) as unknown as Case

    it('patches the title optimistically and sends the whole resource', () => {
      const svc = makeService(jest.fn().mockReturnValue(of([titledCase('a', 'Old')])))
      svc.loadCases('ns-1')

      svc.renameCase('a', 'New').subscribe()

      // namespaceId is @NotNull on the DTO, so a title-only body would be rejected with a 400.
      expect(controllerMock.updateCase).toHaveBeenCalledWith('a', expect.objectContaining({ namespaceId: 'ns' }))
      expect(controllerMock.updateCase).toHaveBeenCalledWith('a', expect.objectContaining({ title: 'New' }))
      expect(svc.cases()[0].title).toBe('New')
    })

    it('reverts the optimistic title when the request fails', () => {
      const svc = makeService(jest.fn().mockReturnValue(of([titledCase('a', 'Old')])))
      svc.loadCases('ns-1')
      controllerMock.updateCase.mockReturnValue(throwError(() => new Error('boom')))

      svc.renameCase('a', 'New').subscribe({ error: () => undefined })

      expect(svc.cases()[0].title).toBe('Old')
    })

    it('reverts to undefined when the case had no title (the drawer falls back to the id)', () => {
      const svc = makeService(jest.fn().mockReturnValue(of([titledCase('a')])))
      svc.loadCases('ns-1')
      controllerMock.updateCase.mockReturnValue(throwError(() => new Error('boom')))

      svc.renameCase('a', 'New').subscribe({ error: () => undefined })

      expect(svc.cases()[0].title).toBeUndefined()
    })

    it('does not reload the namespace on success (unlike deleteCase)', () => {
      const listMine = jest.fn().mockReturnValue(of([titledCase('a', 'Old')]))
      const svc = makeService(listMine)
      svc.loadCases('ns-1')

      svc.renameCase('a', 'New').subscribe()

      expect(listMine).toHaveBeenCalledTimes(1)
    })

    it('preserves favorite and role while syncing the rename response', () => {
      // Single-case endpoints map a DTO that carries neither favorite nor role: merging the
      // response back would silently un-star the case and drop its ADMIN-gated actions.
      const stored = titledCase('a', 'Old', { favorite: true, role: 'ADMIN' } as Partial<Case>)
      const svc = makeService(jest.fn().mockReturnValue(of([stored])))
      svc.loadCases('ns-1')
      controllerMock.updateCase.mockReturnValue(of(titledCase('a', 'New')))

      svc.renameCase('a', 'New').subscribe()

      expect(svc.cases()[0].favorite).toBe(true)
      expect(svc.cases()[0].role).toBe('ADMIN')
    })

    it('does nothing until subscribed', () => {
      const svc = makeService(jest.fn().mockReturnValue(of([titledCase('a', 'Old')])))
      svc.loadCases('ns-1')

      svc.renameCase('a', 'New')

      expect(controllerMock.updateCase).not.toHaveBeenCalled()
      expect(svc.cases()[0].title).toBe('Old')
    })

    it('errors without calling the controller when the case is not in the list', () => {
      const svc = makeService(jest.fn().mockReturnValue(of([titledCase('a', 'Old')])))
      svc.loadCases('ns-1')
      let failed = false

      svc.renameCase('gone', 'New').subscribe({ error: () => (failed = true) })

      expect(failed).toBe(true)
      expect(controllerMock.updateCase).not.toHaveBeenCalled()
    })
  })

  describe('updateCaseFields', () => {
    const fieldCase = (id: string, extra: Partial<Case> = {}): Case =>
      ({ id, namespaceId: 'ns', favorite: false, runCostThreshold: 10, ...extra }) as unknown as Case

    it('applies the patch optimistically and syncs back the server value on success', () => {
      const svc = makeService(jest.fn().mockReturnValue(of([fieldCase('a', { runCostThreshold: 10 })])))
      svc.loadCases('ns-1')
      controllerMock.updateCase.mockReturnValue(of(fieldCase('a', { runCostThreshold: 20 })))

      svc.updateCaseFields('a', { runCostThreshold: 20 }).subscribe()

      expect(svc.cases()[0].runCostThreshold).toBe(20)
    })

    it('reverts the optimistic patch when the request fails', () => {
      const svc = makeService(jest.fn().mockReturnValue(of([fieldCase('a', { runCostThreshold: 10 })])))
      svc.loadCases('ns-1')
      controllerMock.updateCase.mockReturnValue(throwError(() => new Error('boom')))

      svc.updateCaseFields('a', { runCostThreshold: 20 }).subscribe({ error: () => undefined })

      expect(svc.cases()[0].runCostThreshold).toBe(10)
    })

    it('waits for the first save to complete before sending the next one', () => {
      const first = new Subject<Case>()
      const second = new Subject<Case>()
      const svc = makeService(jest.fn().mockReturnValue(of([fieldCase('a')])))
      svc.loadCases('ns')
      controllerMock.updateCase.mockReturnValueOnce(first).mockReturnValueOnce(second)

      svc.updateCaseFields('a', { runCostThreshold: 20 }).subscribe()
      svc.updateCaseFields('a', { runCostThreshold: 30 }).subscribe()
      expect(controllerMock.updateCase).toHaveBeenCalledTimes(1)
      expect(svc.cases()[0].runCostThreshold).toBe(20)

      first.next(fieldCase('a', { runCostThreshold: 20 }))
      expect(controllerMock.updateCase).toHaveBeenCalledTimes(1)
      first.complete()
      expect(controllerMock.updateCase).toHaveBeenCalledTimes(2)
      expect(svc.cases()[0].runCostThreshold).toBe(30)
      second.next(fieldCase('a', { runCostThreshold: 30 }))
      second.complete()
      expect(svc.cases()[0].runCostThreshold).toBe(30)
    })

    it('restores the confirmed value when both queued saves fail and allows retry', () => {
      const first = new Subject<Case>()
      const second = new Subject<Case>()
      const svc = makeService(jest.fn().mockReturnValue(of([fieldCase('a')])))
      svc.loadCases('ns')
      controllerMock.updateCase.mockReturnValueOnce(first).mockReturnValueOnce(second)

      svc.updateCaseFields('a', { runCostThreshold: 20 }).subscribe({ error: () => undefined })
      svc.updateCaseFields('a', { runCostThreshold: 30 }).subscribe({ error: () => undefined })
      first.error(new Error('first rejected'))
      expect(controllerMock.updateCase).toHaveBeenCalledTimes(2)
      expect(svc.cases()[0].runCostThreshold).toBe(30)
      second.error(new Error('second rejected'))
      expect(svc.cases()[0].runCostThreshold).toBe(10)

      svc.updateCaseFields('a', { runCostThreshold: 40 }).subscribe()
      expect(controllerMock.updateCase).toHaveBeenCalledTimes(3)
      expect(svc.cases()[0].runCostThreshold).toBe(40)
    })

    it('preserves a successful save when the following save fails', () => {
      const first = new Subject<Case>()
      const second = new Subject<Case>()
      const svc = makeService(jest.fn().mockReturnValue(of([fieldCase('a')])))
      svc.loadCases('ns')
      controllerMock.updateCase.mockReturnValueOnce(first).mockReturnValueOnce(second)

      svc.updateCaseFields('a', { runCostThreshold: 20 }).subscribe()
      svc.updateCaseFields('a', { runCostThreshold: 30 }).subscribe({ error: () => undefined })
      first.next(fieldCase('a', { runCostThreshold: 20 }))
      first.complete()
      second.error(new Error('second rejected'))
      expect(svc.cases()[0].runCostThreshold).toBe(20)
    })

    it('queues renames without resending a stale threshold, independently of other cases', () => {
      const first = new Subject<Case>()
      const svc = makeService(jest.fn().mockReturnValue(of([fieldCase('a'), fieldCase('b')])))
      svc.loadCases('ns')
      controllerMock.updateCase.mockReturnValueOnce(first)

      svc.updateCaseFields('a', { runCostThreshold: 20 }).subscribe({ error: () => undefined })
      svc.renameCase('a', 'Renamed').subscribe()
      svc.updateCaseFields('b', { runCostThreshold: 50 }).subscribe()
      expect(controllerMock.updateCase).toHaveBeenCalledTimes(2)
      expect(svc.cases()[1].runCostThreshold).toBe(50)

      controllerMock.updateCase.mockReturnValueOnce(of(fieldCase('a', { title: 'Renamed' })))
      first.error(new Error('threshold rejected'))
      expect(controllerMock.updateCase).toHaveBeenLastCalledWith(
        'a',
        expect.objectContaining({ title: 'Renamed', runCostThreshold: undefined })
      )
      expect(svc.cases()[0]).toEqual(expect.objectContaining({ title: 'Renamed', runCostThreshold: 10 }))
    })

    it('finishes subscribed saves in order when the first caller unsubscribes', () => {
      const first = new Subject<Case>()
      const svc = makeService(jest.fn().mockReturnValue(of([fieldCase('a')])))
      svc.loadCases('ns')
      controllerMock.updateCase.mockReturnValueOnce(first)

      const subscription = svc.updateCaseFields('a', { runCostThreshold: 20 }).subscribe()
      svc.updateCaseFields('a', { runCostThreshold: 30 }).subscribe()
      subscription.unsubscribe()
      expect(controllerMock.updateCase).toHaveBeenCalledTimes(1)
      first.next(fieldCase('a', { runCostThreshold: 20 }))
      first.complete()
      expect(controllerMock.updateCase).toHaveBeenCalledTimes(2)
      expect(svc.cases()[0].runCostThreshold).toBe(30)
    })

    it('keeps queued saves after navigation replaces the visible case list', () => {
      const first = new Subject<Case>()
      const svc = makeService(jest.fn().mockReturnValue(of([fieldCase('a')])))
      svc.loadCases('ns')
      controllerMock.updateCase.mockReturnValueOnce(first)

      const subscription = svc.updateCaseFields('a', { runCostThreshold: 20 }).subscribe({ error: () => undefined })
      svc.renameCase('a', 'Renamed').subscribe()
      subscription.unsubscribe()
      controllerMock.listMineByParentCase.mockReturnValue(of([fieldCase('b')]))
      svc.loadCases('other-ns')
      first.error(new Error('threshold rejected'))

      expect(controllerMock.updateCase).toHaveBeenLastCalledWith(
        'a',
        expect.objectContaining({ title: 'Renamed', runCostThreshold: undefined })
      )
      expect(svc.cases()).toEqual([fieldCase('b')])
    })

    it('errors without calling the controller when the case is not in the list', () => {
      const svc = makeService(jest.fn().mockReturnValue(of([fieldCase('a')])))
      svc.loadCases('ns-1')
      let failed = false

      svc.updateCaseFields('gone', { runCostThreshold: 20 }).subscribe({ error: () => (failed = true) })

      expect(failed).toBe(true)
      expect(controllerMock.updateCase).not.toHaveBeenCalled()
    })
  })
  describe('setModel', () => {
    const modelCase = (id: string, extra: Partial<Case> = {}): Case =>
      ({ id, namespaceId: 'ns', favorite: false, title: 't', ...extra }) as unknown as Case

    it('patches the model optimistically and sends the name to the dedicated endpoint', () => {
      const svc = makeService(jest.fn().mockReturnValue(of([modelCase('a')])))
      svc.loadCases('ns')

      svc.setModel('a', 'BIG').subscribe()

      expect(controllerMock.setModelCase).toHaveBeenCalledWith('a', { modelName: 'BIG' })
      expect(controllerMock.updateCase).not.toHaveBeenCalled()
      expect(svc.cases()[0].modelName).toBe('BIG')
    })

    it('removes the override with null by omitting the name', () => {
      const svc = makeService(jest.fn().mockReturnValue(of([modelCase('a', { modelName: 'SMALL' })])))
      svc.loadCases('ns')

      svc.setModel('a', null).subscribe()

      expect(controllerMock.setModelCase).toHaveBeenCalledWith('a', { modelName: undefined })
      expect(svc.cases()[0].modelName).toBeUndefined()
    })

    it('reverts the optimistic model when the request fails, an unknown model included', () => {
      const svc = makeService(jest.fn().mockReturnValue(of([modelCase('a', { modelName: 'SMALL' })])))
      svc.loadCases('ns')
      controllerMock.setModelCase.mockReturnValue(throwError(() => ({ status: 400 })))

      svc.setModel('a', 'nope').subscribe({ error: () => undefined })

      expect(svc.cases()[0].modelName).toBe('SMALL')
    })

    it('keeps the model when a rename follows, and the new title when the model follows a rename', () => {
      const rename = new Subject<Case>()
      const svc = makeService(jest.fn().mockReturnValue(of([modelCase('a')])))
      svc.loadCases('ns')
      controllerMock.updateCase.mockReturnValueOnce(rename)

      svc.renameCase('a', 'renamed').subscribe()
      svc.setModel('a', 'BIG').subscribe()
      expect(controllerMock.setModelCase).not.toHaveBeenCalled()

      rename.next(modelCase('a', { title: 'renamed' }))
      rename.complete()

      expect(controllerMock.setModelCase).toHaveBeenCalledTimes(1)
      expect(svc.cases()[0].title).toBe('renamed')
      expect(svc.cases()[0].modelName).toBe('BIG')
    })

    it('errors without calling the controller when the case is not in the list', () => {
      const svc = makeService(jest.fn().mockReturnValue(of([modelCase('a')])))
      svc.loadCases('ns')
      let failed = false

      svc.setModel('gone', 'BIG').subscribe({ error: () => (failed = true) })

      expect(failed).toBe(true)
      expect(controllerMock.setModelCase).not.toHaveBeenCalled()
    })
  })

  describe('setReasoningEffort', () => {
    const effortCase = (id: string, extra: Partial<Case> = {}): Case =>
      ({ id, namespaceId: 'ns', favorite: false, title: 't', ...extra }) as unknown as Case

    it('patches the effort optimistically and sends the level to the dedicated endpoint', () => {
      const svc = makeService(jest.fn().mockReturnValue(of([effortCase('a')])))
      svc.loadCases('ns')

      svc.setReasoningEffort('a', ReasoningEffort.HIGH).subscribe()

      expect(controllerMock.setReasoningEffortCase).toHaveBeenCalledWith('a', { reasoningEffort: 'HIGH' })
      expect(controllerMock.updateCase).not.toHaveBeenCalled()
      expect(svc.cases()[0].reasoningEffort).toBe(ReasoningEffort.HIGH)
    })

    it('removes the override with null by omitting the level', () => {
      const svc = makeService(
        jest.fn().mockReturnValue(of([effortCase('a', { reasoningEffort: ReasoningEffort.LOW })]))
      )
      svc.loadCases('ns')

      svc.setReasoningEffort('a', null).subscribe()

      expect(controllerMock.setReasoningEffortCase).toHaveBeenCalledWith('a', { reasoningEffort: undefined })
      expect(svc.cases()[0].reasoningEffort).toBeUndefined()
    })

    it('reverts the optimistic effort when the request fails', () => {
      const svc = makeService(
        jest.fn().mockReturnValue(of([effortCase('a', { reasoningEffort: ReasoningEffort.LOW })]))
      )
      svc.loadCases('ns')
      controllerMock.setReasoningEffortCase.mockReturnValue(throwError(() => new Error('boom')))

      svc.setReasoningEffort('a', ReasoningEffort.MAX).subscribe({ error: () => undefined })

      expect(svc.cases()[0].reasoningEffort).toBe(ReasoningEffort.LOW)
    })

    it('waits for a pending rename and keeps the new effort after the rename settles', () => {
      const rename = new Subject<Case>()
      const svc = makeService(jest.fn().mockReturnValue(of([effortCase('a')])))
      svc.loadCases('ns')
      controllerMock.updateCase.mockReturnValueOnce(rename)

      svc.renameCase('a', 'renamed').subscribe()
      svc.setReasoningEffort('a', ReasoningEffort.XHIGH).subscribe()
      expect(controllerMock.setReasoningEffortCase).not.toHaveBeenCalled()

      rename.next(effortCase('a', { title: 'renamed' }))
      rename.complete()

      expect(controllerMock.setReasoningEffortCase).toHaveBeenCalledTimes(1)
      expect(svc.cases()[0].title).toBe('renamed')
      expect(svc.cases()[0].reasoningEffort).toBe(ReasoningEffort.XHIGH)
    })
  })

  describe('project listing (#2121)', () => {
    let projectApi: { listCases: jest.Mock }
    let listMine: jest.Mock
    let listAll: jest.Mock

    function makeProjectService(): CaseStateService {
      projectApi = { listCases: jest.fn().mockReturnValue(of([caseWith('pc')])) }
      listMine = jest.fn().mockReturnValue(of([caseWith('ns-case')]))
      listAll = jest.fn().mockReturnValue(of([caseWith('ns-case-all')]))
      TestBed.configureTestingModule({
        providers: [
          CaseStateService,
          { provide: CaseControllerService, useValue: { listMineByParentCase: listMine, listByParentCase: listAll } },
          { provide: CaseContinuationApiService, useValue: { continueCase: jest.fn() } },
          { provide: ProjectApiService, useValue: projectApi },
        ],
      })
      return TestBed.inject(CaseStateService)
    }

    it('lists the cases of the project, not the namespace-level ones', () => {
      const svc = makeProjectService()

      svc.loadCases('ns-1', 'p-1')

      expect(projectApi.listCases).toHaveBeenCalledWith('p-1')
      expect(listMine).not.toHaveBeenCalled()
      expect(svc.cases().map((c) => c.id)).toEqual(['pc'])
      expect(svc.listedNamespaceId()).toBe('ns-1')
      expect(svc.listedProjectId()).toBe('p-1')
    })

    it('keeps the namespace-level list when no project is given', () => {
      const svc = makeProjectService()

      svc.loadCases('ns-1')

      expect(projectApi.listCases).not.toHaveBeenCalled()
      expect(svc.listedProjectId()).toBeNull()
      expect(svc.cases().map((c) => c.id)).toEqual(['ns-case'])
    })

    it('clears the list on a project switch so a failed load cannot show the previous project', () => {
      jest.spyOn(console, 'error').mockImplementation(() => undefined)
      const svc = makeProjectService()
      svc.loadCases('ns-1', 'p-1')
      expect(svc.cases()).toHaveLength(1)

      projectApi.listCases.mockReturnValue(throwError(() => new Error('boom')))
      svc.loadCases('ns-1', 'p-2')

      expect(svc.cases()).toEqual([])
      expect(svc.listedNamespaceId()).toBeNull()
      expect(svc.listedProjectId()).toBeNull()
    })

    it('clears the list when going from a project back to the namespace level', () => {
      const svc = makeProjectService()
      svc.loadCases('ns-1', 'p-1')

      svc.loadCases('ns-1')

      expect(svc.cases().map((c) => c.id)).toEqual(['ns-case'])
      expect(svc.listedProjectId()).toBeNull()
    })

    it('refreshes the project list in place on a same-project reload', () => {
      const svc = makeProjectService()
      svc.loadCases('ns-1', 'p-1')
      projectApi.listCases.mockReturnValue(of([caseWith('pc'), caseWith('pc2')]))

      svc.loadCases('ns-1', 'p-1')

      expect(svc.cases()).toHaveLength(2)
      expect(projectApi.listCases).toHaveBeenCalledTimes(2)
    })

    it('follows the project on a live refresh of the namespace', () => {
      const svc = makeProjectService()
      svc.loadCases('ns-1', 'p-1')
      projectApi.listCases.mockClear()

      svc.refreshCases('ns-1')

      expect(projectApi.listCases).toHaveBeenCalledWith('p-1')
      expect(listMine).not.toHaveBeenCalled()
    })

    it('keeps the mine/all choice when the project changes inside the same namespace', () => {
      const svc = makeProjectService()
      svc.loadCases('ns-1')
      svc.setListMode('all')

      svc.loadCases('ns-1', 'p-1')
      svc.loadCases('ns-1')

      expect(svc.listMode()).toBe('all')
      expect(listAll).toHaveBeenCalled()
    })

    it('ignores the mine/all mode inside a project', () => {
      const svc = makeProjectService()
      svc.loadCases('ns-1', 'p-1')
      projectApi.listCases.mockClear()

      svc.setListMode('all')

      expect(projectApi.listCases).not.toHaveBeenCalled()
      expect(listAll).not.toHaveBeenCalled()
      expect(svc.cases().map((c) => c.id)).toEqual(['pc'])
    })
  })
})
