import { provideHttpClient } from '@angular/common/http'
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing'
import { TestBed } from '@angular/core/testing'
import { Configuration, ProjectApiService, ProjectExchangeApiService } from '@whoz-oss/agentos-api-client'

const BASE = 'https://agentos.example.test'

describe('ProjectApiService (hand-written client)', () => {
  let api: ProjectApiService
  let http: HttpTestingController

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        provideHttpClient(),
        provideHttpClientTesting(),
        { provide: Configuration, useValue: new Configuration({ basePath: BASE }) },
      ],
    })
    api = TestBed.inject(ProjectApiService)
    http = TestBed.inject(HttpTestingController)
  })

  afterEach(() => http.verify())

  it('lists the projects of a namespace', () => {
    api.listByNamespace('ns-1').subscribe()
    const req = http.expectOne((r) => r.url === `${BASE}/api/projects`)
    expect(req.request.method).toBe('GET')
    expect(req.request.params.get('namespaceId')).toBe('ns-1')
    req.flush([])
  })

  it('lists the projects of the caller', () => {
    api.listMine().subscribe()
    const req = http.expectOne(`${BASE}/api/projects/mine`)
    expect(req.request.method).toBe('GET')
    req.flush([])
  })

  it('reads, creates and updates a project', () => {
    api.getById('p-1').subscribe()
    expect(http.expectOne(`${BASE}/api/projects/p-1`).request.method).toBe('GET')

    api.create({ namespaceId: 'ns-1', name: 'Alpha' }).subscribe()
    const create = http.expectOne(`${BASE}/api/projects`)
    expect(create.request.method).toBe('POST')
    expect(create.request.body).toEqual({ namespaceId: 'ns-1', name: 'Alpha' })

    api.update('p-1', { name: 'Beta', description: 'd' }).subscribe()
    const update = http.expectOne(`${BASE}/api/projects/p-1`)
    expect(update.request.method).toBe('PUT')
    expect(update.request.body).toEqual({ name: 'Beta', description: 'd' })
  })

  it('stars and unstars a project, with no body', () => {
    api.star('p-1').subscribe()
    const star = http.expectOne(`${BASE}/api/projects/p-1/star`)
    expect(star.request.method).toBe('PUT')
    expect(star.request.body).toBeNull()
    star.flush(null)

    api.unstar('p-1').subscribe()
    const unstar = http.expectOne(`${BASE}/api/projects/p-1/star`)
    expect(unstar.request.method).toBe('DELETE')
    unstar.flush(null)
  })

  it('archives and unarchives a project and gets the project back', () => {
    api.archive('p-1').subscribe((project) => expect(project.archived).toBe(true))
    const archive = http.expectOne(`${BASE}/api/projects/p-1/archive`)
    expect(archive.request.method).toBe('POST')
    expect(archive.request.body).toBeNull()
    archive.flush({ id: 'p-1', archived: true })

    api.unarchive('p-1').subscribe((project) => expect(project.archived).toBe(false))
    const unarchive = http.expectOne(`${BASE}/api/projects/p-1/unarchive`)
    expect(unarchive.request.method).toBe('POST')
    unarchive.flush({ id: 'p-1', archived: false })
  })

  it('asks what deleting a project would remove, then deletes it', () => {
    api.deletionPreview('p-1').subscribe((preview) => expect(preview.caseCount).toBe(3))
    const preview = http.expectOne(`${BASE}/api/projects/p-1/deletion-preview`)
    expect(preview.request.method).toBe('GET')
    preview.flush({
      caseCount: 3,
      runningCaseCount: 0,
      runningCases: [],
      memberCount: 1,
      guestCount: 0,
      fileCount: 2,
      folderCount: 1,
    })

    api.delete('p-1').subscribe()
    const del = http.expectOne(`${BASE}/api/projects/p-1`)
    expect(del.request.method).toBe('DELETE')
    del.flush(null)
  })

  it('sends the visibility on create and update when there is one', () => {
    api.create({ namespaceId: 'ns-1', name: 'Secret', visibility: 'PRIVATE' }).subscribe()
    expect(http.expectOne(`${BASE}/api/projects`).request.body).toEqual({
      namespaceId: 'ns-1',
      name: 'Secret',
      visibility: 'PRIVATE',
    })

    api.update('p-1', { name: 'Beta', visibility: 'PUBLIC' }).subscribe()
    expect(http.expectOne(`${BASE}/api/projects/p-1`).request.body).toEqual({ name: 'Beta', visibility: 'PUBLIC' })
  })

  it('reads and patches the members, invites a guest and searches guest candidates', () => {
    api.getMembers('p-1').subscribe()
    expect(http.expectOne(`${BASE}/api/projects/p-1/members`).request.method).toBe('GET')

    api.updateMembers('p-1', [{ userId: 'u-1', role: undefined }]).subscribe()
    const patch = http.expectOne(`${BASE}/api/projects/p-1/members`)
    expect(patch.request.method).toBe('PATCH')

    api.inviteGuest('p-1', { externalId: 'g@x.io', acknowledgedRisk: true }).subscribe()
    const guest = http.expectOne(`${BASE}/api/projects/p-1/guests`)
    expect(guest.request.method).toBe('POST')
    expect(guest.request.body).toEqual({ externalId: 'g@x.io', acknowledgedRisk: true })

    api.searchGuestCandidates('p-1', 'jo').subscribe()
    const search = http.expectOne((r) => r.url === `${BASE}/api/projects/p-1/guest-candidates`)
    expect(search.request.method).toBe('GET')
    expect(search.request.params.get('query')).toBe('jo')
  })

  it('lists, creates, previews and moves cases of a project', () => {
    api.listCases('p-1').subscribe()
    expect(http.expectOne(`${BASE}/api/cases/by-project/p-1`).request.method).toBe('GET')

    api.createCaseInProject({ namespaceId: 'ns-1', projectId: 'p-1' } as never).subscribe()
    const create = http.expectOne(`${BASE}/api/cases`)
    expect(create.request.method).toBe('POST')
    expect(create.request.body.projectId).toBe('p-1')

    api.previewCaseMove('c-1', { targetProjectId: 'p-1' }).subscribe()
    const preview = http.expectOne(`${BASE}/api/cases/c-1/move/preview`)
    expect(preview.request.method).toBe('POST')
    expect(preview.request.body).toEqual({ targetProjectId: 'p-1' })

    api.moveCase('c-1', { targetProjectId: null }).subscribe()
    const move = http.expectOne(`${BASE}/api/cases/c-1/move`)
    expect(move.request.method).toBe('POST')
    expect(move.request.body).toEqual({ targetProjectId: null })
  })

  it('previews and moves a file between scopes', () => {
    const body = {
      source: { scope: 'NAMESPACE' as const, ownerId: 'ns-1', path: 'a.md' },
      target: { scope: 'PROJECT' as const, ownerId: 'p-1', path: '' },
    }
    api.previewFileMove(body).subscribe()
    expect(http.expectOne(`${BASE}/api/exchange/file-moves/preview`).request.method).toBe('POST')
    api.moveFile(body).subscribe()
    const move = http.expectOne(`${BASE}/api/exchange/file-moves`)
    expect(move.request.method).toBe('POST')
    expect(move.request.body).toEqual(body)
  })
})

describe('ProjectExchangeApiService (hand-written client)', () => {
  let api: ProjectExchangeApiService
  let http: HttpTestingController

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        provideHttpClient(),
        provideHttpClientTesting(),
        { provide: Configuration, useValue: new Configuration({ basePath: BASE }) },
      ],
    })
    api = TestBed.inject(ProjectExchangeApiService)
    http = TestBed.inject(HttpTestingController)
  })

  afterEach(() => http.verify())

  it('browses a folder with its paging and sort', () => {
    api.browse('p-1', 'docs', 1, 50, 'MODIFIED').subscribe()
    const req = http.expectOne((r) => r.url === `${BASE}/api/projects/p-1/files/directory`)
    expect(req.request.method).toBe('GET')
    expect(req.request.params.get('path')).toBe('docs')
    expect(req.request.params.get('page')).toBe('1')
    expect(req.request.params.get('size')).toBe('50')
    expect(req.request.params.get('sort')).toBe('MODIFIED')
  })

  it('omits the optional browse parameters', () => {
    api.browse('p-1').subscribe()
    const req = http.expectOne((r) => r.url === `${BASE}/api/projects/p-1/files/directory`)
    expect(req.request.params.keys()).toEqual([])
  })

  it('reads the manifest, a content and downloads a file as a blob', () => {
    api.manifest('p-1').subscribe()
    expect(http.expectOne(`${BASE}/api/projects/p-1/files/manifest`).request.method).toBe('GET')

    api.content('p-1', 'MEMORY.md').subscribe()
    const content = http.expectOne((r) => r.url === `${BASE}/api/projects/p-1/files/content`)
    expect(content.request.params.get('path')).toBe('MEMORY.md')

    api.download('p-1', 'a.png').subscribe()
    const download = http.expectOne((r) => r.url === `${BASE}/api/projects/p-1/files/download`)
    expect(download.request.responseType).toBe('blob')
    expect(download.request.params.get('path')).toBe('a.png')
  })

  it('uploads a file as multipart into a folder', () => {
    api.upload('p-1', new Blob(['x']), 'docs').subscribe()
    const req = http.expectOne((r) => r.url === `${BASE}/api/projects/p-1/files`)
    expect(req.request.method).toBe('POST')
    expect(req.request.params.get('path')).toBe('docs')
    expect(req.request.body).toBeInstanceOf(FormData)
  })

  it('uploads at the scope root without a path parameter', () => {
    api.upload('p-1', new Blob(['x'])).subscribe()
    const req = http.expectOne((r) => r.url === `${BASE}/api/projects/p-1/files`)
    expect(req.request.params.has('path')).toBe(false)
  })

  it('creates, moves, summarises and deletes folders and files', () => {
    api.createFolder('p-1', { path: 'new' }).subscribe()
    const folder = http.expectOne(`${BASE}/api/projects/p-1/folders`)
    expect(folder.request.method).toBe('POST')

    api.move('p-1', { from: 'a.md', to: 'b.md' }).subscribe()
    const move = http.expectOne(`${BASE}/api/projects/p-1/files/move`)
    expect(move.request.method).toBe('POST')
    expect(move.request.body).toEqual({ from: 'a.md', to: 'b.md' })

    api.folderSummary('p-1', 'docs').subscribe()
    const summary = http.expectOne((r) => r.url === `${BASE}/api/projects/p-1/folders/summary`)
    expect(summary.request.params.get('path')).toBe('docs')

    api.deleteFolder('p-1', 'docs').subscribe()
    const delFolder = http.expectOne((r) => r.url === `${BASE}/api/projects/p-1/folders`)
    expect(delFolder.request.method).toBe('DELETE')

    api.deleteFile('p-1', 'a.md').subscribe()
    const delFile = http.expectOne((r) => r.url === `${BASE}/api/projects/p-1/files`)
    expect(delFile.request.method).toBe('DELETE')
    expect(delFile.request.params.get('path')).toBe('a.md')
  })

  it('updates a file content with PUT', () => {
    api.updateContent('p-1', { path: 'MEMORY.md', content: 'x' } as never).subscribe()
    const req = http.expectOne(`${BASE}/api/projects/p-1/files/content`)
    expect(req.request.method).toBe('PUT')
  })
})
