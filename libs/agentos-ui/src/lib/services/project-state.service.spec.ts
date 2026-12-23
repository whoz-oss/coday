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
    star: jest.Mock
    unstar: jest.Mock
    archive: jest.Mock
    unarchive: jest.Mock
    deletionPreview: jest.Mock
    delete: jest.Mock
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
      star: jest.fn().mockReturnValue(of(undefined)),
      unstar: jest.fn().mockReturnValue(of(undefined)),
      archive: jest.fn().mockImplementation((id: string) => of(project(id, { archived: true }))),
      unarchive: jest.fn().mockImplementation((id: string) => of(project(id, { archived: false }))),
      deletionPreview: jest.fn(),
      delete: jest.fn().mockReturnValue(of(undefined)),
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

  describe('favorite', () => {
    function loaded() {
      const svc = makeService()
      api.listByNamespace.mockReturnValue(of([item('a'), item('b')]))
      api.listMine.mockReturnValue(
        of([{ id: 'a', namespaceId: 'ns-1', namespaceName: 'N', name: 'a', role: 'MEMBER', guest: false }])
      )
      svc.loadProjects('ns-1')
      svc.loadMine()
      return svc
    }

    it('stars the project at once in the namespace list, my projects and the project in view', () => {
      const svc = loaded()
      api.getById.mockReturnValue(of(project('a')))
      svc.select('a')
      // The request has not answered yet: the star is already shown.
      const pending = new Observable<undefined>(() => undefined)
      api.star.mockReturnValue(pending)

      svc.setFavorite('a', true).subscribe()

      expect(svc.projects().find((p) => p.id === 'a')?.favorite).toBe(true)
      expect(svc.projects().find((p) => p.id === 'b')?.favorite).toBeUndefined()
      expect(svc.myProjects()[0].favorite).toBe(true)
      expect(svc.selectedProject()?.favorite).toBe(true)
      expect(api.star).toHaveBeenCalledWith('a')
    })

    it('unstars through the unstar call', () => {
      const svc = loaded()
      svc.setFavorite('a', true).subscribe()

      svc.setFavorite('a', false).subscribe()

      expect(api.unstar).toHaveBeenCalledWith('a')
      expect(svc.projects().find((p) => p.id === 'a')?.favorite).toBe(false)
    })

    it('puts the star back, everywhere, when the server refuses', () => {
      jest.spyOn(console, 'error').mockImplementation(() => undefined)
      const svc = loaded()
      api.getById.mockReturnValue(of(project('a', { favorite: false })))
      svc.select('a')
      api.star.mockReturnValue(throwError(() => ({ status: 404 })))
      let failed = false

      svc.setFavorite('a', true).subscribe({ error: () => (failed = true) })

      expect(failed).toBe(true)
      expect(svc.projects().find((p) => p.id === 'a')?.favorite).toBe(false)
      expect(svc.myProjects()[0].favorite).toBe(false)
      expect(svc.selectedProject()?.favorite).toBe(false)
    })

    it('puts back the star a refused unstar removed', () => {
      jest.spyOn(console, 'error').mockImplementation(() => undefined)
      const svc = loaded()
      svc.setFavorite('a', true).subscribe()
      api.unstar.mockReturnValue(throwError(() => ({ status: 500 })))

      svc.setFavorite('a', false).subscribe({ error: () => undefined })

      expect(svc.projects().find((p) => p.id === 'a')?.favorite).toBe(true)
    })

    it('touches no other project', () => {
      const svc = loaded()

      svc.setFavorite('a', true).subscribe()

      expect(svc.projects().find((p) => p.id === 'b')).toEqual(item('b'))
    })
  })

  describe('archive', () => {
    function loaded() {
      const svc = makeService()
      api.listByNamespace.mockReturnValue(of([item('a'), item('b')]))
      svc.loadProjects('ns-1')
      return svc
    }

    it('moves the project to the archives at once, before the server answers', () => {
      const svc = loaded()
      api.archive.mockReturnValue(new Observable<never>(() => undefined))

      svc.setArchived('a', true).subscribe()

      expect(svc.projects().find((p) => p.id === 'a')?.archived).toBe(true)
      expect(svc.projects().find((p) => p.id === 'b')?.archived).toBeUndefined()
    })

    it('brings it back with unarchive', () => {
      const svc = loaded()
      svc.setArchived('a', true).subscribe()

      svc.setArchived('a', false).subscribe()

      expect(api.unarchive).toHaveBeenCalledWith('a')
      expect(svc.projects().find((p) => p.id === 'a')?.archived).toBe(false)
    })

    it("keeps the project the server sent back as the one in view, so the rights stay the server's", () => {
      const svc = loaded()
      api.getById.mockReturnValue(of(project('a')))
      svc.select('a')
      api.archive.mockReturnValue(of(project('a', { archived: true, canAdminister: true, canDelete: true })))

      svc.setArchived('a', true).subscribe()

      expect(svc.selectedProject()).toMatchObject({ archived: true, canAdminister: true, canDelete: true })
    })

    it('puts the project back where it was when the server refuses', () => {
      jest.spyOn(console, 'error').mockImplementation(() => undefined)
      const svc = loaded()
      api.archive.mockReturnValue(throwError(() => ({ status: 403 })))

      svc.setArchived('a', true).subscribe({ error: () => undefined })

      expect(svc.projects().find((p) => p.id === 'a')?.archived).toBe(false)
    })

    it('puts back an archived project a refused unarchive brought out', () => {
      jest.spyOn(console, 'error').mockImplementation(() => undefined)
      const svc = loaded()
      svc.setArchived('a', true).subscribe()
      api.unarchive.mockReturnValue(throwError(() => ({ status: 403 })))

      svc.setArchived('a', false).subscribe({ error: () => undefined })

      expect(svc.projects().find((p) => p.id === 'a')?.archived).toBe(true)
    })
  })

  describe('delete', () => {
    it('asks what deleting would remove', () => {
      const svc = makeService()
      const preview = {
        caseCount: 2,
        runningCaseCount: 0,
        runningCases: [],
        memberCount: 1,
        guestCount: 0,
        fileCount: 3,
        folderCount: 1,
      }
      api.deletionPreview.mockReturnValue(of(preview))
      let seen: unknown

      svc.deletionPreview('a').subscribe((p) => (seen = p))

      expect(seen).toEqual(preview)
      expect(api.deletionPreview).toHaveBeenCalledWith('a')
    })

    it('removes the project from both lists and reloads them', () => {
      const svc = makeService()
      api.listByNamespace.mockReturnValue(of([item('a'), item('b')]))
      svc.loadProjects('ns-1')
      svc.loadMine()
      api.listByNamespace.mockClear()
      api.listMine.mockClear()
      api.listByNamespace.mockReturnValue(of([item('b')]))

      svc.delete('a').subscribe()

      expect(api.delete).toHaveBeenCalledWith('a')
      expect(svc.projects().map((p) => p.id)).toEqual(['b'])
      expect(api.listByNamespace).toHaveBeenCalledWith('ns-1')
      expect(api.listMine).toHaveBeenCalledTimes(1)
    })

    it('clears the selection when the project in view was the one deleted', () => {
      const svc = makeService()
      api.getById.mockReturnValue(of(project('a')))
      api.getMembers.mockReturnValue(of([{ id: 'u-1', email: 'u@x.io', externalId: 'u', role: 'ADMIN' }]))
      svc.select('a')
      expect(svc.selectedMembers()).toHaveLength(1)

      svc.delete('a').subscribe()

      expect(svc.selectedProjectId()).toBeNull()
      expect(svc.selectedProject()).toBeNull()
      expect(svc.selectedMembers()).toEqual([])
    })

    it('keeps the selection when another project was deleted', () => {
      const svc = makeService()
      api.getById.mockReturnValue(of(project('a')))
      svc.select('a')

      svc.delete('b').subscribe()

      expect(svc.selectedProjectId()).toBe('a')
      expect(svc.selectedProject()?.id).toBe('a')
    })

    it('changes nothing locally when the server refuses, and lets the caller see the 409', () => {
      const svc = makeService()
      api.listByNamespace.mockReturnValue(of([item('a')]))
      svc.loadProjects('ns-1')
      api.delete.mockReturnValue(throwError(() => ({ status: 409 })))
      let status: number | undefined

      svc.delete('a').subscribe({ error: (e) => (status = e.status) })

      expect(status).toBe(409)
      expect(svc.projects().map((p) => p.id)).toEqual(['a'])
    })
  })
})
