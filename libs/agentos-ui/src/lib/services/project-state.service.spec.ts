import { TestBed } from '@angular/core/testing'
import { ProjectApiService } from '@whoz-oss/agentos-api-client'
import { Observable, of, throwError } from 'rxjs'
import { ProjectStateService } from './project-state.service'

describe('ProjectStateService', () => {
  let api: {
    listByNamespace: jest.Mock
    listMine: jest.Mock
    getById: jest.Mock
    getMembers: jest.Mock
    create: jest.Mock
  }

  const item = (id: string, accessible = true) => ({ id, namespaceId: 'ns-1', name: id, accessible })
  const project = (id: string, over: Record<string, unknown> = {}) => ({
    id,
    namespaceId: 'ns-1',
    name: id,
    guest: false,
    canContribute: true,
    canAdminister: false,
    ...over,
  })

  function makeService(): ProjectStateService {
    api = {
      listByNamespace: jest.fn().mockReturnValue(of([])),
      listMine: jest.fn().mockReturnValue(of([])),
      getById: jest.fn().mockReturnValue(of(project('p-1'))),
      getMembers: jest.fn().mockReturnValue(of([])),
      create: jest.fn().mockReturnValue(of(project('p-new'))),
    }
    TestBed.configureTestingModule({
      providers: [ProjectStateService, { provide: ProjectApiService, useValue: api }],
    })
    return TestBed.inject(ProjectStateService)
  }

  afterEach(() => {
    jest.restoreAllMocks()
    TestBed.resetTestingModule()
  })

  it('loads the projects of a namespace, those the caller cannot open included', () => {
    const svc = makeService()
    api.listByNamespace.mockReturnValue(of([item('a'), item('b', false)]))

    svc.loadProjects('ns-1')

    expect(svc.projects().map((p) => p.id)).toEqual(['a', 'b'])
    expect(svc.projects()[1].accessible).toBe(false)
    expect(svc.listedNamespaceId()).toBe('ns-1')
  })

  it('clears the list on a namespace switch so a failed load cannot show the previous namespace', () => {
    jest.spyOn(console, 'error').mockImplementation(() => undefined)
    const svc = makeService()
    api.listByNamespace.mockReturnValueOnce(of([item('a')]))
    svc.loadProjects('ns-1')
    expect(svc.projects()).toHaveLength(1)

    api.listByNamespace.mockReturnValueOnce(throwError(() => new Error('boom')))
    svc.loadProjects('ns-2')

    expect(svc.projects()).toEqual([])
    expect(svc.listedNamespaceId()).toBeNull()
  })

  it('keeps the list visible when the same namespace reload fails', () => {
    jest.spyOn(console, 'error').mockImplementation(() => undefined)
    const svc = makeService()
    api.listByNamespace.mockReturnValueOnce(of([item('a')]))
    svc.loadProjects('ns-1')
    api.listByNamespace.mockReturnValueOnce(throwError(() => new Error('boom')))
    svc.loadProjects('ns-1')

    expect(svc.projects()).toHaveLength(1)
  })

  it('loads my projects', () => {
    const svc = makeService()
    api.listMine.mockReturnValue(
      of([{ id: 'g', namespaceId: 'ns-9', namespaceName: 'N', name: 'G', role: 'MEMBER', guest: true }])
    )

    svc.loadMine()

    expect(svc.myProjects()).toHaveLength(1)
    expect(svc.myProjects()[0].guest).toBe(true)
  })

  it('selects a project and exposes the caller rights', () => {
    const svc = makeService()
    api.getById.mockReturnValue(of(project('p-1', { canContribute: false, guest: true, canAdminister: false })))

    svc.select('p-1')

    expect(svc.selectedProjectId()).toBe('p-1')
    expect(svc.selectedProject()?.id).toBe('p-1')
    expect(svc.canContribute()).toBe(false)
    expect(svc.canAdminister()).toBe(false)
  })

  it('does not reload when the project in view is selected again', () => {
    const svc = makeService()
    svc.select('p-1')
    svc.select('p-1')

    expect(api.getById).toHaveBeenCalledTimes(1)
  })

  it('drops the selection and the rights when none is selected', () => {
    const svc = makeService()
    svc.select('p-1')
    svc.select(null)

    expect(svc.selectedProject()).toBeNull()
    expect(svc.selectedProjectId()).toBeNull()
    expect(svc.canContribute()).toBe(false)
  })

  it('reports a project hidden from the caller as not found', () => {
    const svc = makeService()
    api.getById.mockReturnValue(throwError(() => ({ status: 404 })))

    svc.select('p-hidden')

    expect(svc.selectedProject()).toBeNull()
    expect(svc.selectionError()).toBe('not-found')
  })

  it('reports another failure as an error, not as hidden', () => {
    const svc = makeService()
    api.getById.mockReturnValue(throwError(() => ({ status: 500 })))

    svc.select('p-1')

    expect(svc.selectionError()).toBe('error')
  })

  it('ignores the answer of a project that is no longer selected', () => {
    const svc = makeService()
    const pending: Array<(p: unknown) => void> = []
    api.getById.mockImplementation(
      () =>
        new Observable((subscriber) => {
          pending.push((p) => subscriber.next(p))
        })
    )

    svc.select('p-1')
    svc.select('p-2')
    pending[0](project('p-1'))
    pending[1](project('p-2'))

    expect(svc.selectedProject()?.id).toBe('p-2')
  })

  describe('members of the selected project', () => {
    const member = (id: string, guest = false) => ({
      id,
      email: `${id}@acme.test`,
      externalId: id,
      role: 'MEMBER',
      guest,
    })

    it('loads them when the project is selected, guests included', () => {
      const svc = makeService()
      api.getMembers.mockReturnValue(of([member('a'), member('g', true)]))

      svc.select('p-1')

      expect(api.getMembers).toHaveBeenCalledWith('p-1')
      expect(svc.selectedMembers().map((m) => m.id)).toEqual(['a', 'g'])
    })

    it('clears them when the project is deselected or another one is selected', () => {
      const svc = makeService()
      api.getMembers.mockReturnValue(of([member('a')]))
      svc.select('p-1')

      api.getMembers.mockReturnValue(of([]))
      svc.select('p-2')
      expect(svc.selectedMembers()).toEqual([])

      api.getMembers.mockReturnValue(of([member('a')]))
      svc.select('p-3')
      svc.select(null)
      expect(svc.selectedMembers()).toEqual([])
    })

    it('reloads them with the project, after a member change', () => {
      const svc = makeService()
      svc.select('p-1')
      api.getMembers.mockReturnValue(of([member('a'), member('b')]))

      svc.refreshSelected()

      expect(svc.selectedMembers()).toHaveLength(2)
    })

    it('ignores the answer of a project that is no longer selected', () => {
      const svc = makeService()
      const pending: Array<(members: unknown) => void> = []
      api.getMembers.mockImplementation(
        () =>
          new Observable((subscriber) => {
            pending.push((members) => subscriber.next(members))
          })
      )

      svc.select('p-1')
      svc.select('p-2')
      pending[0]([member('stale')])
      pending[1]([member('fresh')])

      expect(svc.selectedMembers().map((m) => m.id)).toEqual(['fresh'])
    })

    it('shows none when they cannot be read', () => {
      jest.spyOn(console, 'error').mockImplementation(() => undefined)
      const svc = makeService()
      api.getMembers.mockReturnValue(throwError(() => ({ status: 404 })))

      svc.select('p-1')

      expect(svc.selectedMembers()).toEqual([])
    })
  })

  it('creates a project, then reloads the namespace list and mine', () => {
    const svc = makeService()
    svc.loadProjects('ns-1')
    api.listByNamespace.mockClear()

    svc.create('ns-1', 'Alpha', 'desc').subscribe()

    expect(api.create).toHaveBeenCalledWith({
      namespaceId: 'ns-1',
      name: 'Alpha',
      description: 'desc',
      visibility: 'PUBLIC',
    })
    expect(api.listByNamespace).toHaveBeenCalledWith('ns-1')
    expect(api.listMine).toHaveBeenCalled()
  })

  it('sends the chosen visibility with the create request', () => {
    const svc = makeService()
    svc.create('ns-1', 'Secret', '', 'PRIVATE').subscribe()

    expect(api.create).toHaveBeenCalledWith({ namespaceId: 'ns-1', name: 'Secret', visibility: 'PRIVATE' })
  })

  it('omits an empty description from the create request', () => {
    const svc = makeService()
    svc.create('ns-1', 'Alpha', '').subscribe()

    expect(api.create).toHaveBeenCalledWith({ namespaceId: 'ns-1', name: 'Alpha', visibility: 'PUBLIC' })
  })

  it('lets the dialog see a 409 on create', () => {
    const svc = makeService()
    api.create.mockReturnValue(throwError(() => ({ status: 409 })))
    let status: number | undefined

    svc.create('ns-1', 'Alpha').subscribe({ error: (e) => (status = e.status) })

    expect(status).toBe(409)
  })
})
