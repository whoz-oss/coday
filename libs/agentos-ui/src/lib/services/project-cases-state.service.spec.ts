import { TestBed } from '@angular/core/testing'
import { Case, CaseControllerService, CaseStatusEnum, ProjectApiService } from '@whoz-oss/agentos-api-client'
import { of, Subject, throwError } from 'rxjs'
import { GlobalStreamService } from './global-stream.service'
import { placeKey, ProjectCasesStateService } from './project-cases-state.service'

describe('ProjectCasesStateService', () => {
  const caseWith = (id: string, extra: Partial<Case> = {}): Case =>
    ({ id, namespaceId: 'ns', favorite: false, title: `title ${id}`, ...extra }) as unknown as Case

  const P1 = { namespaceId: 'ns', projectId: 'p-1' }
  const P2 = { namespaceId: 'ns', projectId: 'p-2' }
  const RECENT = { namespaceId: 'ns', projectId: null, mode: 'mine' as const }

  let controllerMock: {
    listMineByParentCase: jest.Mock
    listByParentCase: jest.Mock
    starCase: jest.Mock
    unstarCase: jest.Mock
    updateCase: jest.Mock
    deleteCase: jest.Mock
    killCase: jest.Mock
  }
  let projectApiMock: { listCases: jest.Mock }
  let invalidations$: Subject<string>
  let connected$: Subject<void>

  function makeService(listCases?: jest.Mock): ProjectCasesStateService {
    controllerMock = {
      listMineByParentCase: jest.fn().mockReturnValue(of([])),
      listByParentCase: jest.fn().mockReturnValue(of([])),
      starCase: jest.fn().mockReturnValue(of(undefined)),
      unstarCase: jest.fn().mockReturnValue(of(undefined)),
      updateCase: jest.fn().mockImplementation((_id: string, body: Case) => of(body)),
      deleteCase: jest.fn().mockReturnValue(of(undefined)),
      killCase: jest.fn().mockReturnValue(of(undefined)),
    }
    projectApiMock = { listCases: listCases ?? jest.fn().mockReturnValue(of([])) }
    invalidations$ = new Subject<string>()
    connected$ = new Subject<void>()
    TestBed.configureTestingModule({
      providers: [
        ProjectCasesStateService,
        { provide: CaseControllerService, useValue: controllerMock },
        { provide: ProjectApiService, useValue: projectApiMock },
        { provide: GlobalStreamService, useValue: { caseListInvalidations$: invalidations$, connected$ } },
      ],
    })
    return TestBed.inject(ProjectCasesStateService)
  }

  afterEach(() => {
    jest.restoreAllMocks()
    TestBed.resetTestingModule()
  })

  describe('keys', () => {
    it('has one key per project and one per namespace level', () => {
      expect(placeKey(P1)).toBe('project:p-1')
      expect(placeKey(RECENT)).toBe('namespace:ns')
      expect(placeKey(P1)).not.toBe(placeKey(P2))
    })
  })

  describe('loading', () => {
    it('has no list before a place is held', () => {
      const service = makeService()

      expect(service.casesOf(placeKey(P1))).toBeNull()
      expect(projectApiMock.listCases).not.toHaveBeenCalled()
    })

    it('loads a held project through the project listing', () => {
      const service = makeService(jest.fn().mockReturnValue(of([caseWith('c-1')])))

      service.hold(P1)

      expect(projectApiMock.listCases).toHaveBeenCalledWith('p-1')
      expect(controllerMock.listMineByParentCase).not.toHaveBeenCalled()
      expect(service.casesOf(placeKey(P1))?.map((c) => c.id)).toEqual(['c-1'])
    })

    it('loads the namespace level through /mine, or the unfiltered listing in all mode', () => {
      const service = makeService()

      service.hold(RECENT)

      expect(controllerMock.listMineByParentCase).toHaveBeenCalledWith('ns')
      expect(controllerMock.listByParentCase).not.toHaveBeenCalled()
    })

    it('loads the namespace level through the unfiltered listing in all mode', () => {
      const service = makeService()

      service.hold({ ...RECENT, mode: 'all' })

      expect(controllerMock.listByParentCase).toHaveBeenCalledWith('ns')
      expect(controllerMock.listMineByParentCase).not.toHaveBeenCalled()
    })

    it('loads a place once however many times it is held', () => {
      const service = makeService()

      service.hold(P1)
      service.hold(P1)

      expect(projectApiMock.listCases).toHaveBeenCalledTimes(1)
    })

    it('keeps the lists of the places apart', () => {
      const listCases = jest.fn().mockImplementation((id: string) => of([caseWith(`c-${id}`)]))
      const service = makeService(listCases)

      service.hold(P1)
      service.hold(P2)

      expect(service.casesOf(placeKey(P1))?.map((c) => c.id)).toEqual(['c-p-1'])
      expect(service.casesOf(placeKey(P2))?.map((c) => c.id)).toEqual(['c-p-2'])
    })

    it('keeps what it had when a reload fails', () => {
      jest.spyOn(console, 'error').mockImplementation(() => undefined)
      const listCases = jest.fn().mockReturnValueOnce(of([caseWith('c-1')]))
      const service = makeService(listCases)
      service.hold(P1)
      listCases.mockReturnValueOnce(throwError(() => new Error('boom')))

      invalidations$.next('ns')

      expect(service.casesOf(placeKey(P1))?.map((c) => c.id)).toEqual(['c-1'])
    })

    it('reloads the namespace level, in place, when its list mode changes', () => {
      const service = makeService()
      controllerMock.listMineByParentCase.mockReturnValue(of([caseWith('mine')]))
      service.hold(RECENT)
      controllerMock.listByParentCase.mockReturnValue(of([caseWith('mine'), caseWith('other')]))

      service.hold({ ...RECENT, mode: 'all' })

      expect(controllerMock.listByParentCase).toHaveBeenCalledWith('ns')
      expect(service.casesOf(placeKey(RECENT))?.map((c) => c.id)).toEqual(['mine', 'other'])
    })
  })

  describe('locate', () => {
    it('finds the held list that shows a case, and nothing for an unknown one', () => {
      const listCases = jest.fn().mockImplementation((id: string) => of([caseWith(`c-${id}`)]))
      const service = makeService(listCases)
      service.hold(P1)
      service.hold(P2)

      expect(service.locate('c-p-2')?.key).toBe(placeKey(P2))
      expect(service.locate('c-p-2')?.case.id).toBe('c-p-2')
      expect(service.locate('ghost')).toBeNull()
    })
  })

  describe('seed', () => {
    it('shows the seeded list at once, without loading anything', () => {
      const service = makeService()

      service.seed(placeKey(P1), [caseWith('kept')])

      expect(service.casesOf(placeKey(P1))?.map((c) => c.id)).toEqual(['kept'])
      expect(projectApiMock.listCases).not.toHaveBeenCalled()
    })

    it('keeps the seeded list visible while the hold refreshes it', () => {
      const pending = new Subject<Case[]>()
      const service = makeService(jest.fn().mockReturnValue(pending))
      service.seed(placeKey(P1), [caseWith('kept')])

      service.hold(P1)

      expect(service.casesOf(placeKey(P1))?.map((c) => c.id)).toEqual(['kept'])
      pending.next([caseWith('fresh')])
      expect(service.casesOf(placeKey(P1))?.map((c) => c.id)).toEqual(['fresh'])
    })
  })

  describe('freshness', () => {
    it('reloads a held place on the invalidations of its namespace, and ignores the others', () => {
      const service = makeService()
      service.hold(P1)
      projectApiMock.listCases.mockClear()

      invalidations$.next('ns-other')
      expect(projectApiMock.listCases).not.toHaveBeenCalled()

      invalidations$.next('ns')
      expect(projectApiMock.listCases).toHaveBeenCalledTimes(1)
    })

    it('reloads every held place on every (re)connection of the stream', () => {
      const service = makeService()
      service.hold(P1)
      service.hold(RECENT)
      projectApiMock.listCases.mockClear()
      controllerMock.listMineByParentCase.mockClear()

      connected$.next()

      expect(projectApiMock.listCases).toHaveBeenCalledTimes(1)
      expect(controllerMock.listMineByParentCase).toHaveBeenCalledTimes(1)
    })

    it('stops reloading a place once it is released, and keeps its last list', () => {
      const service = makeService(jest.fn().mockReturnValue(of([caseWith('c-1')])))
      service.hold(P1)
      service.release(placeKey(P1))
      projectApiMock.listCases.mockClear()

      invalidations$.next('ns')

      expect(projectApiMock.listCases).not.toHaveBeenCalled()
      expect(service.casesOf(placeKey(P1))?.map((c) => c.id)).toEqual(['c-1'])
    })

    it('coalesces the invalidations that arrive during a request into one trailing reload', () => {
      const answers: Array<Subject<Case[]>> = []
      const listCases = jest.fn().mockImplementation(() => {
        const subject = new Subject<Case[]>()
        answers.push(subject)
        return subject
      })
      const service = makeService(listCases)
      service.hold(P1)

      invalidations$.next('ns')
      invalidations$.next('ns')
      invalidations$.next('ns')
      expect(listCases).toHaveBeenCalledTimes(1)

      answers[0].next([caseWith('old')])
      answers[0].complete()

      expect(listCases).toHaveBeenCalledTimes(2)
      answers[1].next([caseWith('new')])
      expect(service.casesOf(placeKey(P1))?.map((c) => c.id)).toEqual(['new'])
    })

    it('does not let the answer of a released request land', () => {
      const answer = new Subject<Case[]>()
      const service = makeService(jest.fn().mockReturnValue(answer))
      service.hold(P1)

      service.release(placeKey(P1))
      answer.next([caseWith('late')])

      expect(service.casesOf(placeKey(P1))).toBeNull()
    })
  })

  describe('mutations on a held list', () => {
    const key = placeKey(P1)

    it('flips a star at once and puts it back when the request fails', () => {
      const service = makeService(jest.fn().mockReturnValue(of([caseWith('c-1')])))
      service.hold(P1)
      controllerMock.starCase.mockReturnValue(throwError(() => new Error('refused')))
      let failed = false

      service.setStarred(key, 'c-1', true).subscribe({ error: () => (failed = true) })

      expect(failed).toBe(true)
      expect(service.casesOf(key)?.[0].favorite).toBe(false)
    })

    it('keeps a star the server accepted', () => {
      const service = makeService(jest.fn().mockReturnValue(of([caseWith('c-1')])))
      service.hold(P1)

      service.setStarred(key, 'c-1', true).subscribe()

      expect(controllerMock.starCase).toHaveBeenCalledWith('c-1')
      expect(service.casesOf(key)?.[0].favorite).toBe(true)
    })

    it('renames at once and puts the title back when the request fails', () => {
      const service = makeService(jest.fn().mockReturnValue(of([caseWith('c-1', { title: 'old' })])))
      service.hold(P1)
      controllerMock.updateCase.mockReturnValue(throwError(() => new Error('refused')))

      service.rename(key, 'c-1', 'new').subscribe({ error: () => undefined })

      expect(service.casesOf(key)?.[0].title).toBe('old')
    })

    it('renames a case', () => {
      const service = makeService(jest.fn().mockReturnValue(of([caseWith('c-1', { title: 'old' })])))
      service.hold(P1)

      service.rename(key, 'c-1', 'new').subscribe()

      expect(service.casesOf(key)?.[0].title).toBe('new')
    })

    it('refuses to rename a case that is not in the list', () => {
      const service = makeService()
      let failed = false

      service.rename(key, 'ghost', 'x').subscribe({ error: () => (failed = true) })

      expect(failed).toBe(true)
      expect(controllerMock.updateCase).not.toHaveBeenCalled()
    })

    it('reloads the place after a delete', () => {
      const listCases = jest.fn().mockReturnValue(of([caseWith('c-1')]))
      const service = makeService(listCases)
      service.hold(P1)
      listCases.mockClear()

      service.delete(key, 'c-1').subscribe()

      expect(controllerMock.deleteCase).toHaveBeenCalledWith('c-1')
      expect(listCases).toHaveBeenCalledTimes(1)
    })

    it('marks a stopped case as killed', () => {
      const service = makeService(jest.fn().mockReturnValue(of([caseWith('c-1')])))
      service.hold(P1)

      service.kill(key, 'c-1').subscribe()

      expect(service.casesOf(key)?.[0].status).toBe(CaseStatusEnum.KILLED)
    })
  })
})
