import { TestBed } from '@angular/core/testing'
import { DomSanitizer } from '@angular/platform-browser'
import { HTML_PREVIEW_SANDBOX, trustPdfBlobUrl, trustPreviewUrl } from './exchange-frame-trust'

const ORIGIN = 'http://localhost:3000'

describe('trustPreviewUrl', () => {
  const sanitizer = () => TestBed.inject(DomSanitizer)
  /** The URL Angular would put in the frame: the value a trusted resource URL wraps. */
  const valueOf = (trusted: unknown): string =>
    (trusted as { changingThisBreaksApplicationSecurity: string }).changingThisBreaksApplicationSecurity

  it('trusts a same-origin preview URL, relative or absolute, normalized to its path and query', () => {
    expect(valueOf(trustPreviewUrl(sanitizer(), '/preview/exchange/case/c-1/a.html?bridge=1&v=2', ORIGIN))).toBe(
      '/preview/exchange/case/c-1/a.html?bridge=1&v=2'
    )
    expect(
      valueOf(trustPreviewUrl(sanitizer(), `${ORIGIN}/preview/exchange/namespace/n-1/dir/a%20b.html`, ORIGIN))
    ).toBe('/preview/exchange/namespace/n-1/dir/a%20b.html')
  })

  it.each([
    ['nothing', null],
    ['an empty string', ''],
    ['another origin', 'https://other.example/preview/exchange/case/c-1/a.html'],
    ['a protocol-relative URL', '//other.example/preview/exchange/case/c-1/a.html'],
    ['another port of the same host', 'http://localhost:4000/preview/exchange/case/c-1/a.html'],
    ['another path of the app', '/api/agentos/api/cases/c-1/files/download?path=a.html'],
    ['the tab page, which is not a frame', '/preview/exchange-tab/case/c-1/a.html'],
    ['a path that leaves the route', '/preview/exchange/case/c-1/../../../api/x'],
    ['an encoded path that leaves the route', '/preview/exchange/%2e%2e/%2e%2e/api/x'],
    ['an unknown scope', '/preview/exchange/user/c-1/a.html'],
    ['an odd owner', '/preview/exchange/case/a%2Fb/a.html'],
    ['no file', '/preview/exchange/case/c-1'],
    ['a blob URL', 'blob:http://localhost:3000/7b2c'],
    ['a data URL', 'data:text/html,<script>1</script>'],
    ['a javascript URL', 'javascript:void(0)'],
  ])('trusts nothing for %s, so the frame stays empty', (_label, url) => {
    expect(trustPreviewUrl(sanitizer(), url, ORIGIN)).toBeNull()
  })

  it('has the sandbox of every preview, with no way out of it', () => {
    expect(HTML_PREVIEW_SANDBOX).toBe('allow-scripts allow-popups')
  })
})

describe('trustPdfBlobUrl', () => {
  it('trusts a blob URL only', () => {
    const sanitizer = TestBed.inject(DomSanitizer)
    expect(trustPdfBlobUrl(sanitizer, 'blob:http://localhost/7b2c')).not.toBeNull()
    for (const url of [
      null,
      '',
      '/preview/exchange/case/c-1/a.html',
      'https://other.example/a.pdf',
      'data:application/pdf;base64,AA',
    ]) {
      expect(trustPdfBlobUrl(sanitizer, url)).toBeNull()
    }
  })
})
