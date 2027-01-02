import {
  exchangePreviewTabUrl,
  exchangePreviewUrl,
  isExchangePreviewPath,
  parseExchangePreviewRequest,
  sameOriginPreviewUrl,
} from './exchange-preview-path'
import { EXCHANGE_PREVIEW_CSP, EXCHANGE_PREVIEW_HEADERS, EXCHANGE_PREVIEW_SANDBOX } from './exchange-preview-policy'

const ORIGIN = 'http://localhost:3000'

/** Parses the raw path and query, as the server reads them (`new URL` would already normalize a `..` away). */
const parse = (url: string, prefix?: string) => {
  const [pathname = '', query = ''] = url.split('?')
  return parseExchangePreviewRequest(pathname, new URLSearchParams(query), prefix)
}

describe('exchange preview URL', () => {
  it('builds the route with the owner in the path, then the bridge and the version', () => {
    expect(exchangePreviewUrl('case', 'c-1', 'reports/q1 report.html', { bridge: true, version: 2 })).toBe(
      '/preview/exchange/case/c-1/reports/q1%20report.html?bridge=1&v=2'
    )
    expect(exchangePreviewUrl('namespace', 'n_1', 'a.html')).toBe('/preview/exchange/namespace/n_1/a.html')
  })

  it('gives back what it was built from', () => {
    expect(parse(exchangePreviewUrl('project', 'p-9', 'dir/é & ü/page #1.html', { bridge: true }))).toEqual({
      scope: 'project',
      ownerId: 'p-9',
      path: 'dir/é & ü/page #1.html',
      bridge: true,
    })
  })

  it.each([
    ['an unknown scope', '/preview/exchange/user/c-1/a.html'],
    ['no owner', '/preview/exchange/case'],
    ['an odd owner', '/preview/exchange/case/..%2Fx/a.html'],
    ['an owner that is too long', `/preview/exchange/case/${'a'.repeat(65)}/a.html`],
    ['no file', '/preview/exchange/case/c-1'],
    ['an empty file', '/preview/exchange/case/c-1/'],
    ['a relative segment', '/preview/exchange/case/c-1/a/../b.html'],
    ['a dot segment', '/preview/exchange/case/c-1/./b.html'],
    ['an encoded separator', '/preview/exchange/case/c-1/a%5Cb.html'],
    ['an encoded slash', '/preview/exchange/case/c-1/a%2F..%2Fb.html'],
    ['a NUL', '/preview/exchange/case/c-1/a%00.html'],
    ['an empty segment', '/preview/exchange/case/c-1/a//b.html'],
    ['a broken encoding', '/preview/exchange/case/c-1/%E0%A4%A.html'],
    ['another prefix', '/preview/other/case/c-1/a.html'],
  ])('refuses %s', (_label, url) => {
    expect(parse(url)).toBeNull()
  })

  it('does not ask for the bridge unless it is bridge=1', () => {
    expect(parse('/preview/exchange/case/c-1/a.html?bridge=1')?.bridge).toBe(true)
    expect(parse('/preview/exchange/case/c-1/a.html?bridge=true')?.bridge).toBe(false)
    expect(parse('/preview/exchange/case/c-1/a.html')?.bridge).toBe(false)
  })

  it('knows the paths of the route, and only those', () => {
    expect(isExchangePreviewPath('/preview/exchange')).toBe(true)
    expect(isExchangePreviewPath('/preview/exchange/case/c-1/a.html')).toBe(true)
    expect(isExchangePreviewPath('/preview/exchanges')).toBe(false)
    expect(isExchangePreviewPath('/preview/exchange-tab/case/c-1/a.html')).toBe(false)
    expect(isExchangePreviewPath('/api/agentos/preview/exchange/x')).toBe(false)
  })

  it('builds the URL of the tab page, and reads it back with its own prefix only', () => {
    const url = exchangePreviewTabUrl('namespace', 'n-1', 'docs/résumé.html')
    expect(url).toBe('/preview/exchange-tab/namespace/n-1/docs/r%C3%A9sum%C3%A9.html')
    expect(parse(url)).toBeNull()
    expect(parse(url, '/preview/exchange-tab')).toEqual({
      scope: 'namespace',
      ownerId: 'n-1',
      path: 'docs/résumé.html',
      bridge: false,
    })
  })
})

describe('sameOriginPreviewUrl', () => {
  it('keeps the preview URLs of the origin, relative or absolute, normalized', () => {
    expect(sameOriginPreviewUrl('/preview/exchange/case/c-1/a.html?bridge=1', ORIGIN)).toBe(
      '/preview/exchange/case/c-1/a.html?bridge=1'
    )
    expect(sameOriginPreviewUrl(`${ORIGIN}/preview/exchange/case/c-1/a.html?v=3`, ORIGIN)).toBe(
      '/preview/exchange/case/c-1/a.html?v=3'
    )
  })

  it('keeps the tab URLs under the prefix it is asked for, and nothing else', () => {
    const tab = '/preview/exchange-tab/case/c-1/a.html'
    expect(sameOriginPreviewUrl(tab, ORIGIN, '/preview/exchange-tab')).toBe(tab)
    expect(sameOriginPreviewUrl('/preview/exchange/case/c-1/a.html', ORIGIN, '/preview/exchange-tab')).toBeNull()
    expect(sameOriginPreviewUrl(tab, ORIGIN)).toBeNull()
  })

  it.each([
    ['another origin', 'https://other.example/preview/exchange/case/c-1/a.html'],
    ['a protocol-relative URL', '//other.example/preview/exchange/case/c-1/a.html'],
    ['a backslash host', '/\\other.example/preview/exchange/case/c-1/a.html'],
    ['a path that leaves the route', '/preview/exchange/../../api/agentos/x'],
    ['an encoded dot segment', '/preview/exchange/%2e%2e/%2e%2e/api/x'],
    ['the route itself', '/preview/exchange'],
    ['another path', '/api/agentos/api/cases'],
    ['a blob URL', 'blob:http://localhost:3000/7b2c'],
    ['a data URL', 'data:text/html,<p>x</p>'],
    ['a javascript URL', 'javascript:void(0)'],
    ['an empty string', ''],
  ])('refuses %s', (_label, url) => {
    expect(sameOriginPreviewUrl(url, ORIGIN)).toBeNull()
  })
})

describe('exchange preview policy', () => {
  const directives = Object.fromEntries(
    EXCHANGE_PREVIEW_CSP.split('; ').map((directive) => {
      const [name, ...values] = directive.split(' ')
      return [name, values.join(' ')]
    })
  )

  it('sandboxes the page without the origin of the app, and never lets it leave the sandbox', () => {
    expect(EXCHANGE_PREVIEW_SANDBOX).toBe('allow-scripts allow-popups')
    expect(directives['sandbox']).toBe('allow-scripts allow-popups')
    expect(EXCHANGE_PREVIEW_CSP).not.toContain('allow-same-origin')
    expect(EXCHANGE_PREVIEW_CSP).not.toContain('allow-popups-to-escape-sandbox')
    expect(EXCHANGE_PREVIEW_CSP).not.toContain('allow-top-navigation')
  })

  it('lets the page run its own inline script and style, and nothing reach out', () => {
    expect(directives['default-src']).toBe("'none'")
    expect(directives['script-src']).toBe("'unsafe-inline'")
    expect(directives['style-src']).toBe("'unsafe-inline'")
    expect(directives['img-src']).toBe('data: blob:')
    expect(directives['font-src']).toBe('data:')
    expect(directives['media-src']).toBe('data: blob:')
    expect(directives['form-action']).toBe("'none'")
    expect(directives['base-uri']).toBe("'none'")
    expect(directives['frame-ancestors']).toBe("'self'")
    // No connect-src: default-src 'none' applies to fetch, XHR, WebSocket and EventSource.
    expect(directives).not.toHaveProperty('connect-src')
  })

  it('carries the headers that keep the response what it is and out of every cache', () => {
    expect(EXCHANGE_PREVIEW_HEADERS).toEqual({
      'Content-Security-Policy': EXCHANGE_PREVIEW_CSP,
      'X-Content-Type-Options': 'nosniff',
      'Cache-Control': 'no-store',
      'Cross-Origin-Resource-Policy': 'same-origin',
      'Referrer-Policy': 'no-referrer',
    })
  })
})
