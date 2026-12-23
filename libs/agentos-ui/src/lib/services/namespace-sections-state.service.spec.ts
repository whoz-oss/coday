import { TestBed } from '@angular/core/testing'
import { Case, CaseControllerService, CaseStatusEnum, ProjectApiService } from '@whoz-oss/agentos-api-client'
import { of, Subject, throwError } from 'rxjs'
import { GlobalStreamService } from './global-stream.service'
import { NAMESPACE_SECTIONS_STORAGE_KEY, NamespaceSectionsStateService } from './namespace-sections-state.service'

describe('NamespaceSectionsStateService', () => {
  const caseWith = (id: string, extra: Partial<Case> = {}): Case =>
    ({ id, namespaceId: 'ns', favorite: false, title: `title ${id}`, ...extra }) as unknown as Case

  let controllerMock: {
    listMineByParentCase: jest.Mock
    listByParentCase: jest.Mock
    starCase: jest.Mock
    unstarCase: jest.Mock
    updateCase: jest.Mock
    deleteCase: jest.Mock
    killCase: jest.Mock
  }
  let invalidations$: Subject<string>
  let connected$: Subject<void>
  let projectApiMock: { listByNamespace: jest.Mock }

  const projectWith = (id: string, extra: Record<string, unknown> = {}) => ({
    id,
    namespaceId: 'a',
    name: `project ${id}`,
    accessible: true,
    ...extra,
  })

  function makeService(listMine?: jest.Mock): NamespaceSectionsStateService {
    controllerMock = {
      listMineByParentCase: listMine ?? jest.fn().mockReturnValue(of([])),
      listByParentCase: jest.fn().mockReturnValue(of([])),
      starCase: jest.fn().mockReturnValue(of(undefined)),
      unstarCase: jest.fn().mockReturnValue(of(undefined)),
      updateCase: jest.fn().mockImplementation((_id: string, body: Case) => of(body)),
      deleteCase: jest.fn().mockReturnValue(of(undefined)),
      killCase: jest.fn().mockReturnValue(of(undefined)),
    }
    invalidations$ = new Subject<string>()
    connected$ = new Subject<void>()
    projectApiMock = { listByNamespace: jest.fn().mockReturnValue(of([])) }
    TestBed.configureTestingModule({
      providers: [
        NamespaceSectionsStateService,
        { provide: CaseControllerService, useValue: controllerMock },
        { provide: ProjectApiService, useValue: projectApiMock },
        { provide: GlobalStreamService, useValue: { caseListInvalidations$: invalidations$, connected$ } },
      ],
    })
    return TestBed.inject(NamespaceSectionsStateService)
  }

  beforeEach(() => localStorage.clear())

  afterEach(() => {
    jest.restoreAllMocks()
    TestBed.resetTestingModule()
  })

  describe('expansion', () => {
    it('has no explicit choice when nothing is stored', () => {
      expect(makeService().overrides()).toEqual({})
    })

    it('persists the choices and reads them back in a new instance', () => {
      const service = makeService()

      service.setExpanded('a', true)
      service.setExpanded('b', false)

      expect(service.overrides()).toEqual({ a: true, b: false })
      expect(JSON.parse(localStorage.getItem(NAMESPACE_SECTIONS_STORAGE_KEY)!)).toEqual({ a: true, b: false })
      TestBed.resetTestingModule()
      expect(makeService().overrides()).toEqual({ a: true, b: false })
    })

    it.each(['not json', '[1,2]', '"text"', 'null'])('ignores an unreadable stored value (%s)', (stored) => {
      localStorage.setItem(NAMESPACE_SECTIONS_STORAGE_KEY, stored)

      expect(makeService().overrides()).toEqual({})
    })

    it('keeps only the boolean choices of a stored object', () => {
      localStorage.setItem(NAMESPACE_SECTIONS_STORAGE_KEY, JSON.stringify({ a: true, b: 'yes', c: false }))

      expect(makeService().overrides()).toEqual({ a: true, c: false })
    })
  })

  describe('loading', () => {
    it('has no list before a namespace is held', () => {
      const service = makeService()

      expect(service.casesOf('a')).toBeNull()
      expect(controllerMock.listMineByParentCase).not.toHaveBeenCalled()
    })

    it('loads a held namespace through the /mine listing', () => {
      const service = makeService(jest.fn().mockReturnValue(of([caseWith('c-1')])))

      service.hold('a', null)

      expect(controllerMock.listMineByParentCase).toHaveBeenCalledWith('a')
      expect(controllerMock.listByParentCase).not.toHaveBeenCalled()
      expect(service.casesOf('a')?.map((c) => c.id)).toEqual(['c-1'])
      expect(service.listModeOf('a')).toBe('mine')
    })

    it('loads a namespace once however many times it is held', () => {
      const service = makeService()

      service.hold('a', null)
      service.hold('a', null)

      expect(controllerMock.listMineByParentCase).toHaveBeenCalledTimes(1)
    })

    it('keeps the lists of the namespaces apart', () => {
      const listMine = jest
        .fn()
        .mockImplementation((id: string) => of(id === 'a' ? [caseWith('c-a')] : [caseWith('c-b')]))
      const service = makeService(listMine)

      service.hold('a', null)
      service.hold('b', null)

      expect(service.casesOf('a')?.map((c) => c.id)).toEqual(['c-a'])
      expect(service.casesOf('b')?.map((c) => c.id)).toEqual(['c-b'])
    })

    it('logs a failed load and keeps the previous list', () => {
      const errorSpy = jest.spyOn(console, 'error').mockImplementation(() => undefined)
      const listMine = jest
        .fn()
        .mockReturnValueOnce(of([caseWith('c-1')]))
        .mockReturnValueOnce(throwError(() => new Error('boom')))
      const service = makeService(listMine)
      service.hold('a', null)

      invalidations$.next('a')

      expect(errorSpy).toHaveBeenCalled()
      expect(service.casesOf('a')?.map((c) => c.id)).toEqual(['c-1'])
    })
  })

  describe('projects of the held namespaces (#2158)', () => {
    it('has no projects before a namespace is held', () => {
      const service = makeService()

      expect(service.projectsOf('a')).toBeNull()
      expect(projectApiMock.listByNamespace).not.toHaveBeenCalled()
    })

    it('loads the projects of a namespace once when it is held, however many times', () => {
      const service = makeService()
      projectApiMock.listByNamespace.mockReturnValue(of([projectWith('p-1')]))

      service.hold('a', null)
      service.hold('a', null)

      expect(projectApiMock.listByNamespace).toHaveBeenCalledTimes(1)
      expect(projectApiMock.listByNamespace).toHaveBeenCalledWith('a')
      expect(service.projectsOf('a')?.map((p) => p.id)).toEqual(['p-1'])
    })

    it('loads them also when the hold changes the list mode of the namespace', () => {
      const service = makeService()

      service.hold('a', 'all')

      expect(projectApiMock.listByNamespace).toHaveBeenCalledTimes(1)
    })

    it('keeps the projects of the namespaces apart', () => {
      const service = makeService()
      projectApiMock.listByNamespace.mockImplementation((id: string) => of([projectWith(`p-${id}`)]))

      service.hold('a', null)
      service.hold('b', null)

      expect(service.projectsOf('a')?.map((p) => p.id)).toEqual(['p-a'])
      expect(service.projectsOf('b')?.map((p) => p.id)).toEqual(['p-b'])
    })

    it('reloads them on the invalidation of the namespace, not on another one', () => {
      const service = makeService()
      service.hold('a', null)
      projectApiMock.listByNamespace.mockReturnValue(of([projectWith('p-new')]))

      invalidations$.next('other')
      expect(projectApiMock.listByNamespace).toHaveBeenCalledTimes(1)
      invalidations$.next('a')

      expect(projectApiMock.listByNamespace).toHaveBeenCalledTimes(2)
      expect(service.projectsOf('a')?.map((p) => p.id)).toEqual(['p-new'])
    })

    it('reloads them for every held namespace when the stream reconnects', () => {
      const service = makeService()
      service.hold('a', null)
      service.hold('b', null)
      projectApiMock.listByNamespace.mockClear()

      connected$.next()

      expect(projectApiMock.listByNamespace.mock.calls.map(([id]) => id).sort()).toEqual(['a', 'b'])
    })

    it('coalesces the signals that come while a request is in flight into one trailing reload', () => {
      const first = new Subject<unknown[]>()
      const service = makeService()
      projectApiMock.listByNamespace.mockReturnValueOnce(first).mockReturnValue(of([projectWith('p-2')]))
      service.hold('a', null)

      invalidations$.next('a')
      invalidations$.next('a')
      expect(projectApiMock.listByNamespace).toHaveBeenCalledTimes(1)
      first.next([projectWith('p-1')])
      first.complete()

      expect(projectApiMock.listByNamespace).toHaveBeenCalledTimes(2)
      expect(service.projectsOf('a')?.map((p) => p.id)).toEqual(['p-2'])
    })

    it('drops an answer that arrives after the release, and keeps what was cached', () => {
      const late = new Subject<unknown[]>()
      const service = makeService()
      projectApiMock.listByNamespace.mockReturnValue(late)
      service.hold('a', null)

      service.release('a')
      late.next([projectWith('p-late')])

      expect(service.projectsOf('a')).toBeNull()
    })

    it('keeps the cached projects after the release', () => {
      const service = makeService()
      projectApiMock.listByNamespace.mockReturnValue(of([projectWith('p-1')]))
      service.hold('a', null)

      service.release('a')

      expect(service.projectsOf('a')?.map((p) => p.id)).toEqual(['p-1'])
    })

    it('does not reload the projects of a namespace that is no longer held', () => {
      const service = makeService()
      service.hold('a', null)
      service.release('a')
      projectApiMock.listByNamespace.mockClear()

      invalidations$.next('a')
      connected$.next()

      expect(projectApiMock.listByNamespace).not.toHaveBeenCalled()
    })

    it('gives an empty list when the first request fails, so that the section is not left waiting', () => {
      const errorSpy = jest.spyOn(console, 'error').mockImplementation(() => undefined)
      const service = makeService()
      projectApiMock.listByNamespace.mockReturnValue(throwError(() => new Error('404')))

      service.hold('a', null)

      expect(errorSpy).toHaveBeenCalled()
      expect(service.projectsOf('a')).toEqual([])
    })

    it('keeps the cached list when a later request fails', () => {
      const errorSpy = jest.spyOn(console, 'error').mockImplementation(() => undefined)
      const service = makeService()
      projectApiMock.listByNamespace
        .mockReturnValueOnce(of([projectWith('p-1')]))
        .mockReturnValueOnce(throwError(() => new Error('boom')))
      service.hold('a', null)

      invalidations$.next('a')

      expect(errorSpy).toHaveBeenCalled()
      expect(service.projectsOf('a')?.map((p) => p.id)).toEqual(['p-1'])
    })

    it('does not let a failed projects request touch the cases', () => {
      jest.spyOn(console, 'error').mockImplementation(() => undefined)
      const service = makeService(jest.fn().mockReturnValue(of([caseWith('c-1')])))
      projectApiMock.listByNamespace.mockReturnValue(throwError(() => new Error('boom')))

      service.hold('a', null)

      expect(service.casesOf('a')?.map((c) => c.id)).toEqual(['c-1'])
    })
  })

  describe('seed', () => {
    it('makes the list known without sending any request', () => {
      const service = makeService()

      service.seed('a', [caseWith('c-seed')], 'mine')

      expect(service.casesOf('a')?.map((c) => c.id)).toEqual(['c-seed'])
      expect(controllerMock.listMineByParentCase).not.toHaveBeenCalled()
      expect(controllerMock.listByParentCase).not.toHaveBeenCalled()
    })

    it('replaces an older cached list, and leaves the other namespaces alone', () => {
      const service = makeService()
      service.seed('a', [caseWith('old')], 'mine')
      service.seed('b', [caseWith('other')], 'mine')

      service.seed('a', [caseWith('new')], 'mine')

      expect(service.casesOf('a')?.map((c) => c.id)).toEqual(['new'])
      expect(service.casesOf('b')?.map((c) => c.id)).toEqual(['other'])
    })

    it('stays visible while a hold refreshes the namespace, then gives way to the answer', () => {
      const answer = new Subject<Case[]>()
      const service = makeService(jest.fn().mockReturnValue(answer))
      service.seed('a', [caseWith('c-seed')], 'mine')

      service.hold('a', null)
      expect(service.casesOf('a')?.map((c) => c.id)).toEqual(['c-seed'])
      expect(controllerMock.listMineByParentCase).toHaveBeenCalledTimes(1)

      answer.next([caseWith('c-fresh')])
      expect(service.casesOf('a')?.map((c) => c.id)).toEqual(['c-fresh'])
    })

    it('stores the list mode with the list', () => {
      const service = makeService()

      service.seed('a', [caseWith('c-seed')], 'all')

      expect(service.listModeOf('a')).toBe('all')
    })

    it('is not wiped by the hold of a namespace that imposes the mode it was seeded with (all)', () => {
      const answer = new Subject<Case[]>()
      const service = makeService()
      controllerMock.listByParentCase.mockReturnValue(answer)
      service.seed('a', [caseWith('c-seed')], 'all')

      service.hold('a', 'all')

      expect(service.casesOf('a')?.map((c) => c.id)).toEqual(['c-seed'])
      expect(controllerMock.listByParentCase).toHaveBeenCalledTimes(1)
      expect(controllerMock.listMineByParentCase).not.toHaveBeenCalled()
      answer.next([caseWith('c-fresh')])
      expect(service.casesOf('a')?.map((c) => c.id)).toEqual(['c-fresh'])
    })

    it('is not wiped by the hold of a namespace that imposes the mode it was seeded with (mine)', () => {
      const answer = new Subject<Case[]>()
      const service = makeService(jest.fn().mockReturnValue(answer))
      service.seed('a', [caseWith('c-seed')], 'mine')

      service.hold('a', 'mine')

      expect(service.casesOf('a')?.map((c) => c.id)).toEqual(['c-seed'])
      expect(controllerMock.listMineByParentCase).toHaveBeenCalledTimes(1)
      expect(controllerMock.listByParentCase).not.toHaveBeenCalled()
    })
  })

  describe('keeping fresh', () => {
    it('reloads a held namespace on its invalidations, and ignores the others', () => {
      const service = makeService()
      service.hold('a', null)
      controllerMock.listMineByParentCase.mockClear()

      invalidations$.next('a')
      invalidations$.next('other')

      expect(controllerMock.listMineByParentCase).toHaveBeenCalledTimes(1)
      expect(controllerMock.listMineByParentCase).toHaveBeenCalledWith('a')
    })

    it('reloads every held namespace on a (re)connection of the stream', () => {
      const service = makeService()
      service.hold('a', null)
      service.hold('b', null)
      controllerMock.listMineByParentCase.mockClear()

      connected$.next()

      expect(controllerMock.listMineByParentCase).toHaveBeenCalledTimes(2)
    })

    it('stops reloading a released namespace but keeps its list', () => {
      const service = makeService(jest.fn().mockReturnValue(of([caseWith('c-1')])))
      service.hold('a', null)
      service.release('a')
      controllerMock.listMineByParentCase.mockClear()

      invalidations$.next('a')
      connected$.next()

      expect(controllerMock.listMineByParentCase).not.toHaveBeenCalled()
      expect(service.casesOf('a')?.map((c) => c.id)).toEqual(['c-1'])
    })

    it('reloads again when a released namespace is held again', () => {
      const service = makeService()
      service.hold('a', null)
      service.release('a')
      controllerMock.listMineByParentCase.mockClear()

      service.hold('a', null)

      expect(controllerMock.listMineByParentCase).toHaveBeenCalledTimes(1)
    })

    it('coalesces a burst of invalidations into one trailing request, per namespace', () => {
      const first = new Subject<Case[]>()
      const second = new Subject<Case[]>()
      const service = makeService(jest.fn().mockReturnValueOnce(first).mockReturnValueOnce(second))

      service.hold('a', null)
      invalidations$.next('a')
      invalidations$.next('a')
      expect(controllerMock.listMineByParentCase).toHaveBeenCalledTimes(1)

      first.next([caseWith('old')])
      first.complete()
      expect(controllerMock.listMineByParentCase).toHaveBeenCalledTimes(2)
      second.next([caseWith('fresh')])
      second.complete()

      expect(service.casesOf('a')?.map((c) => c.id)).toEqual(['fresh'])
    })

    it('does not make one namespace wait for the request of another', () => {
      const slow = new Subject<Case[]>()
      const listMine = jest.fn().mockImplementation((id: string) => (id === 'a' ? slow : of([caseWith('c-b')])))
      const service = makeService(listMine)

      service.hold('a', null)
      service.hold('b', null)

      expect(service.casesOf('b')?.map((c) => c.id)).toEqual(['c-b'])
      expect(service.casesOf('a')).toBeNull()
    })

    it('drops the answer of a request in flight when the namespace is released', () => {
      const inFlight = new Subject<Case[]>()
      const service = makeService(jest.fn().mockReturnValue(inFlight))
      service.hold('a', null)

      service.release('a')
      inFlight.next([caseWith('late')])

      expect(service.casesOf('a')).toBeNull()
    })
  })

  describe('list mode', () => {
    it('loads the unfiltered listing when the namespace imposes all', () => {
      const service = makeService()
      controllerMock.listByParentCase.mockReturnValue(of([caseWith('c-all')]))

      service.hold('a', 'all')

      expect(service.listModeOf('a')).toBe('all')
      expect(controllerMock.listByParentCase).toHaveBeenCalledWith('a')
      expect(controllerMock.listMineByParentCase).not.toHaveBeenCalled()
      expect(service.casesOf('a')?.map((c) => c.id)).toEqual(['c-all'])
    })

    it('reloads when the imposed list changes, and not when it is the one in force', () => {
      const service = makeService()
      service.hold('a', 'mine')
      expect(controllerMock.listMineByParentCase).toHaveBeenCalledTimes(1)

      service.hold('a', 'mine')
      expect(controllerMock.listMineByParentCase).toHaveBeenCalledTimes(1)

      service.hold('a', 'all')
      expect(controllerMock.listByParentCase).toHaveBeenCalledTimes(1)
    })

    it('leaves the choice to the caller when nothing is imposed', () => {
      const service = makeService()
      service.hold('a', null)
      service.setListMode('a', 'all')

      service.hold('a', null)

      expect(service.listModeOf('a')).toBe('all')
    })

    it('switches the list: clears it, drops the previous request, loads the other listing', () => {
      const mineLoad = new Subject<Case[]>()
      const allLoad = new Subject<Case[]>()
      const service = makeService(jest.fn().mockReturnValueOnce(mineLoad))
      controllerMock.listByParentCase.mockReturnValue(allLoad)
      service.hold('a', null)

      service.setListMode('a', 'all')
      mineLoad.next([caseWith('stale-mine')])
      expect(service.casesOf('a')).toBeNull()
      allLoad.next([caseWith('fresh-all')])
      allLoad.complete()

      expect(service.casesOf('a')?.map((c) => c.id)).toEqual(['fresh-all'])
    })

    it('does nothing when the mode is already in force', () => {
      const service = makeService()
      service.hold('a', null)

      service.setListMode('a', 'mine')

      expect(controllerMock.listMineByParentCase).toHaveBeenCalledTimes(1)
    })

    it('live refreshes follow the mode in force', () => {
      const service = makeService()
      service.hold('a', null)
      service.setListMode('a', 'all')
      controllerMock.listByParentCase.mockClear()

      invalidations$.next('a')

      expect(controllerMock.listByParentCase).toHaveBeenCalledTimes(1)
    })
  })

  describe('mutations', () => {
    it('stars at once, and keeps it on success', () => {
      const service = makeService(jest.fn().mockReturnValue(of([caseWith('c-1')])))
      service.hold('a', null)

      service.setStarred('a', 'c-1', true).subscribe()

      expect(controllerMock.starCase).toHaveBeenCalledWith('c-1')
      expect(service.casesOf('a')![0].favorite).toBe(true)
    })

    it('unstars through unstarCase', () => {
      const service = makeService(jest.fn().mockReturnValue(of([caseWith('c-1', { favorite: true })])))
      service.hold('a', null)

      service.setStarred('a', 'c-1', false).subscribe()

      expect(controllerMock.unstarCase).toHaveBeenCalledWith('c-1')
      expect(service.casesOf('a')![0].favorite).toBe(false)
    })

    it('puts the star back when the request fails', () => {
      const service = makeService(jest.fn().mockReturnValue(of([caseWith('c-1')])))
      service.hold('a', null)
      controllerMock.starCase.mockReturnValue(throwError(() => new Error('boom')))

      service.setStarred('a', 'c-1', true).subscribe({ error: () => undefined })

      expect(service.casesOf('a')![0].favorite).toBe(false)
    })

    it('does nothing until the star is subscribed', () => {
      const service = makeService(jest.fn().mockReturnValue(of([caseWith('c-1')])))
      service.hold('a', null)

      service.setStarred('a', 'c-1', true)

      expect(controllerMock.starCase).not.toHaveBeenCalled()
      expect(service.casesOf('a')![0].favorite).toBe(false)
    })

    it('renames at once and sends the whole resource, namespaceId included', () => {
      const service = makeService(jest.fn().mockReturnValue(of([caseWith('c-1', { title: 'Old' })])))
      service.hold('a', null)

      service.rename('a', 'c-1', 'New').subscribe()

      expect(controllerMock.updateCase).toHaveBeenCalledWith(
        'c-1',
        expect.objectContaining({ namespaceId: 'ns', title: 'New', runCostThreshold: undefined })
      )
      expect(service.casesOf('a')![0].title).toBe('New')
    })

    it('keeps favorite and role when the single-case answer carries neither', () => {
      const stored = caseWith('c-1', { title: 'Old', favorite: true, role: 'ADMIN' } as Partial<Case>)
      const service = makeService(jest.fn().mockReturnValue(of([stored])))
      service.hold('a', null)
      controllerMock.updateCase.mockReturnValue(of({ id: 'c-1', namespaceId: 'ns', title: 'New' } as Case))

      service.rename('a', 'c-1', 'New').subscribe()

      expect(service.casesOf('a')![0]).toEqual(expect.objectContaining({ title: 'New', favorite: true, role: 'ADMIN' }))
    })

    it('puts the title back when the rename fails', () => {
      const service = makeService(jest.fn().mockReturnValue(of([caseWith('c-1', { title: 'Old' })])))
      service.hold('a', null)
      controllerMock.updateCase.mockReturnValue(throwError(() => new Error('boom')))

      service.rename('a', 'c-1', 'New').subscribe({ error: () => undefined })

      expect(service.casesOf('a')![0].title).toBe('Old')
    })

    it('errors without calling the server when the case is not in the list', () => {
      const service = makeService(jest.fn().mockReturnValue(of([caseWith('c-1')])))
      service.hold('a', null)
      let failed = false

      service.rename('a', 'gone', 'New').subscribe({ error: () => (failed = true) })

      expect(failed).toBe(true)
      expect(controllerMock.updateCase).not.toHaveBeenCalled()
    })

    it('deletes, then reloads the namespace', () => {
      const listMine = jest.fn().mockReturnValue(of([caseWith('c-1')]))
      const service = makeService(listMine)
      service.hold('a', null)
      listMine.mockClear()

      service.delete('a', 'c-1').subscribe()

      expect(controllerMock.deleteCase).toHaveBeenCalledWith('c-1')
      expect(listMine).toHaveBeenCalledTimes(1)
    })

    it('does not reload when the delete fails', () => {
      const listMine = jest.fn().mockReturnValue(of([caseWith('c-1')]))
      const service = makeService(listMine)
      service.hold('a', null)
      listMine.mockClear()
      controllerMock.deleteCase.mockReturnValue(throwError(() => new Error('boom')))

      service.delete('a', 'c-1').subscribe({ error: () => undefined })

      expect(listMine).not.toHaveBeenCalled()
    })

    it('stops a case: its status becomes KILLED in the list', () => {
      const service = makeService(
        jest.fn().mockReturnValue(of([caseWith('c-1', { status: CaseStatusEnum.RUNNING } as Partial<Case>)]))
      )
      service.hold('a', null)

      service.kill('a', 'c-1').subscribe()

      expect(controllerMock.killCase).toHaveBeenCalledWith('c-1')
      expect(service.casesOf('a')![0].status).toBe(CaseStatusEnum.KILLED)
    })
  })
})
