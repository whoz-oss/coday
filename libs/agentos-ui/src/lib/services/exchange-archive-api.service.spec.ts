import { provideHttpClient } from '@angular/common/http'
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing'
import { TestBed } from '@angular/core/testing'
import { Configuration } from '@whoz-oss/agentos-api-client'
import { ExchangeArchiveApiService } from './exchange-archive-api.service'

describe('ExchangeArchiveApiService', () => {
  let http: HttpTestingController
  let service: ExchangeArchiveApiService

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [
        provideHttpClient(),
        provideHttpClientTesting(),
        { provide: Configuration, useValue: new Configuration({ basePath: '/agentos-api' }) },
      ],
    })
    http = TestBed.inject(HttpTestingController)
    service = TestBed.inject(ExchangeArchiveApiService)
  })

  afterEach(() => {
    http.verify()
    TestBed.resetTestingModule()
  })

  it.each([
    ['cases', 'c 1'],
    ['namespaces', 'ns-1'],
  ] as const)('browses one page of an archive folder of the %s scope', (scope, id) => {
    service.browse(scope, id, 'docs/a&b.zip', 'sub dir', 2, 'MODIFIED').subscribe()

    const req = http.expectOne((r) => r.url === `/agentos-api/api/${scope}/${encodeURIComponent(id)}/files/directory`)
    expect(req.request.method).toBe('GET')
    expect(req.request.params.get('archive')).toBe('docs/a&b.zip')
    expect(req.request.params.get('path')).toBe('sub dir')
    expect(req.request.params.get('page')).toBe('2')
    expect(req.request.params.get('sort')).toBe('MODIFIED')
    expect(req.request.params.has('size')).toBe(false)
    // The parameters are URL-encoded (`&` is escaped; Angular's HttpParams keeps `/`), never concatenated into the path.
    expect(req.request.urlWithParams).toContain('archive=docs/a%26b.zip')
    req.flush({ entries: [] })
  })

  it('sends the archive root as an empty path', () => {
    service.browse('cases', 'c-1', 'a.zip', '', 0, 'NAME').subscribe()

    const req = http.expectOne((r) => r.url === '/agentos-api/api/cases/c-1/files/directory')
    expect(req.request.params.get('path')).toBe('')
    expect(req.request.urlWithParams).toContain('path=')
    req.flush({ entries: [] })
  })

  it.each(['cases', 'namespaces'] as const)('reads the text of an entry of the %s scope', (scope) => {
    let received: unknown
    service.content(scope, 'id-1', 'a.zip', 'sub/n.md').subscribe((content) => (received = content))

    const req = http.expectOne((r) => r.url === `/agentos-api/api/${scope}/id-1/files/content`)
    expect(req.request.method).toBe('GET')
    expect(req.request.params.get('archive')).toBe('a.zip')
    expect(req.request.params.get('path')).toBe('sub/n.md')
    req.flush({ content: 'hi', size: 2 })
    expect(received).toEqual({ content: 'hi', size: 2 })
  })

  it.each(['cases', 'namespaces'] as const)('downloads the bytes of an entry of the %s scope as a blob', (scope) => {
    let received: Blob | undefined
    service.download(scope, 'id-1', 'a.zip', 'img/p.png').subscribe((blob) => (received = blob))

    const req = http.expectOne((r) => r.url === `/agentos-api/api/${scope}/id-1/files/download`)
    expect(req.request.method).toBe('GET')
    expect(req.request.responseType).toBe('blob')
    expect(req.request.headers.get('Accept')).toBe('application/octet-stream')
    expect(req.request.params.get('archive')).toBe('a.zip')
    expect(req.request.params.get('path')).toBe('img/p.png')
    req.flush(new Blob(['png']))
    expect(received).toBeInstanceOf(Blob)
  })

  it.each(['cases', 'namespaces'] as const)('posts the extraction of an archive of the %s scope', (scope) => {
    let received: unknown
    service.extract(scope, 'id-1', 'docs/report.zip').subscribe((entry) => (received = entry))

    const req = http.expectOne(`/agentos-api/api/${scope}/id-1/files/extract`)
    expect(req.request.method).toBe('POST')
    expect(req.request.body).toEqual({ path: 'docs/report.zip' })
    req.flush({ path: 'docs/report', name: 'report', directory: true })
    expect(received).toEqual({ path: 'docs/report', name: 'report', directory: true })
  })
})
