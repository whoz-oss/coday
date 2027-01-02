import express from 'express'
import http from 'node:http'
import type { AddressInfo } from 'node:net'
import { BRIDGE_SOURCE, EXCHANGE_BRIDGE_SCRIPT_ID, EXCHANGE_PREVIEW_HEADERS } from '@whoz-oss/exchange-preview'
import { createExchangePreviewHandler, createExchangePreviewTabHandler } from './exchange-preview'

interface Reply {
  status: number
  headers: http.IncomingHttpHeaders
  body: string
}

const HTML = '<html><body><h1>Report</h1><script>window.ran = true</script></body></html>'

/** A fake AgentOS download endpoint: what it answers, and what it was asked. */
function upstreamAnswer(status: number, body: string, contentType: string | null, extra: Record<string, string> = {}) {
  return new Response(status === 204 ? null : body, {
    status,
    headers: { ...(contentType ? { 'content-type': contentType } : {}), ...extra },
  })
}

describe('exchange preview route', () => {
  let server: http.Server
  let port: number
  let fetchImpl: jest.Mock
  let applyIdentity: jest.Mock

  beforeEach(async () => {
    fetchImpl = jest.fn(async () => upstreamAnswer(200, HTML, 'text/html'))
    applyIdentity = jest.fn((headers: { setHeader(name: string, value: string): unknown }) =>
      headers.setHeader('x-external-user-id', 'alice@example.com')
    )
    const app = express()
    app.use(
      '/preview/exchange',
      createExchangePreviewHandler({
        resolveTarget: () => 'http://agentos.test',
        applyIdentity,
        fetchImpl: fetchImpl as unknown as typeof fetch,
      })
    )
    app.use('/preview/exchange-tab', createExchangePreviewTabHandler())
    server = http.createServer(app)
    port = await new Promise<number>((resolve) =>
      server.listen(0, '127.0.0.1', () => resolve((server.address() as AddressInfo).port))
    )
  })

  afterEach(async () => {
    await new Promise<void>((resolve) => server.close(() => resolve()))
  })

  const request = (path: string, headers: Record<string, string> = {}, method = 'GET') =>
    new Promise<Reply>((resolve, reject) => {
      http
        .request({ host: '127.0.0.1', port, path, method, headers }, (res) => {
          let body = ''
          res.setEncoding('utf8')
          res.on('data', (chunk: string) => (body += chunk))
          res.on('end', () => resolve({ status: res.statusCode ?? 0, headers: res.headers, body }))
        })
        .on('error', reject)
        .end()
    })

  /** What every response of the route carries, errors included. */
  const expectPreviewHeaders = (reply: Reply): void => {
    for (const [name, value] of Object.entries(EXCHANGE_PREVIEW_HEADERS)) {
      expect(reply.headers[name.toLowerCase()]).toBe(value)
    }
    expect(reply.headers['content-security-policy']).toContain('sandbox allow-scripts allow-popups;')
    expect(reply.headers['content-security-policy']).not.toContain('allow-same-origin')
    expect(reply.headers['content-security-policy']).not.toContain('connect-src')
    expect(reply.headers['x-content-type-options']).toBe('nosniff')
    expect(reply.headers['cache-control']).toBe('no-store')
  }

  const FILE = '/preview/exchange/case/c-1/reports/q1.html'
  const FRAME = { 'sec-fetch-dest': 'iframe' }

  describe('serves the saved file', () => {
    it('as HTML, under the policy of a preview, asking AgentOS for the download of that file', async () => {
      const reply = await request(FILE, FRAME)
      expect(reply.status).toBe(200)
      expect(reply.headers['content-type']).toContain('text/html')
      expect(reply.body).toBe(HTML)
      expectPreviewHeaders(reply)
      const [url] = fetchImpl.mock.calls[0] as [URL]
      expect(url.origin).toBe('http://agentos.test')
      expect(url.pathname).toBe('/api/cases/c-1/files/download')
      expect(url.searchParams.get('path')).toBe('reports/q1.html')
    })

    it.each([
      ['case', '/api/cases/x-1/files/download'],
      ['namespace', '/api/namespaces/x-1/files/download'],
      ['project', '/api/projects/x-1/files/download'],
    ])('reads the %s scope through its own download endpoint', async (scope, endpoint) => {
      await request(`/preview/exchange/${scope}/x-1/a%20b/%C3%A9.html`, FRAME)
      const [url] = fetchImpl.mock.calls[0] as [URL]
      expect(url.pathname).toBe(endpoint)
      expect(url.searchParams.get('path')).toBe('a b/é.html')
    })

    it('is served to a frame whatever the browser calls it, but never as a page', async () => {
      expect((await request(FILE, { 'sec-fetch-dest': 'iframe' })).status).toBe(200)
      // A client that sends no fetch metadata (a script, an older browser) is not a navigation: nothing to refuse.
      expect((await request(FILE)).status).toBe(200)
    })

    it('accepts HTML with a charset, in any case', async () => {
      fetchImpl.mockResolvedValueOnce(upstreamAnswer(200, HTML, 'Text/HTML; charset=UTF-8'))
      expect((await request(FILE, FRAME)).status).toBe(200)
    })

    it('carries the identity the proxies forward, and not the headers that describe the browser request', async () => {
      await request(FILE, {
        ...FRAME,
        cookie: 'session=abc',
        authorization: 'Bearer t',
        accept: 'text/html',
        referer: 'http://localhost/x',
        'x-forwarded-email': 'someone@example.com',
      })
      const [, init] = fetchImpl.mock.calls[0] as [URL, { headers: Record<string, string> }]
      expect(applyIdentity).toHaveBeenCalledTimes(1)
      expect(init.headers['x-external-user-id']).toBe('alice@example.com')
      expect(init.headers['cookie']).toBe('session=abc')
      expect(init.headers['authorization']).toBe('Bearer t')
      expect(init.headers['accept']).toBe('*/*')
      expect(init.headers).not.toHaveProperty('referer')
      expect(init.headers).not.toHaveProperty('sec-fetch-dest')
      expect(init.headers).not.toHaveProperty('host')
    })

    it('does not follow a redirect of AgentOS', async () => {
      await request(FILE, FRAME)
      expect((fetchImpl.mock.calls[0] as [URL, RequestInit])[1].redirect).toBe('manual')
    })
  })

  describe('the bridge', () => {
    const scriptsOf = (body: string) => body.split(`id="${EXCHANGE_BRIDGE_SCRIPT_ID}"`).length - 1

    it('is injected exactly once, before the last closing body tag, when asked for', async () => {
      const reply = await request(`${FILE}?bridge=1`, FRAME)
      expect(reply.status).toBe(200)
      expect(scriptsOf(reply.body)).toBe(1)
      expect(reply.body).toContain(BRIDGE_SOURCE.slice(0, 40))
      expect(reply.body.indexOf(`id="${EXCHANGE_BRIDGE_SCRIPT_ID}"`)).toBeLessThan(reply.body.lastIndexOf('</body>'))
      expect(reply.body.endsWith('</body></html>')).toBe(true)
      expectPreviewHeaders(reply)
    })

    it('keeps the page, whatever is in it, and adds the bridge once even to a page that mentions it', async () => {
      const page = `<body><p>id="${EXCHANGE_BRIDGE_SCRIPT_ID}"</p></body><pre>&lt;/body&gt;</pre></body>`
      fetchImpl.mockResolvedValueOnce(upstreamAnswer(200, page, 'text/html'))
      const reply = await request(`${FILE}?bridge=1`, FRAME)
      expect(reply.body.startsWith('<body><p>id=')).toBe(true)
      expect(reply.body.split('<script id=').length - 1).toBe(1)
    })

    it.each(['', '?bridge=0', '?bridge=true', '?bridge='])('is not injected without bridge=1 (%j)', async (query) => {
      const reply = await request(`${FILE}${query}`, FRAME)
      expect(reply.body).toBe(HTML)
    })

    it('reaches AgentOS with nothing of the query but the path of the file', async () => {
      await request(`${FILE}?bridge=1&v=3&owner=other`, FRAME)
      const [url] = fetchImpl.mock.calls[0] as [URL]
      expect([...url.searchParams.keys()]).toEqual(['path'])
    })
  })

  describe('refuses, and still carries the policy of a preview', () => {
    it('a request for a page of its own (Sec-Fetch-Dest: document), without asking AgentOS', async () => {
      const reply = await request(FILE, { 'sec-fetch-dest': 'document' })
      expect(reply.status).toBe(403)
      expect(reply.body).not.toContain('<h1>Report</h1>')
      expectPreviewHeaders(reply)
      expect(fetchImpl).not.toHaveBeenCalled()
    })

    it.each([
      [401, 401],
      [403, 403],
      [404, 404],
      [400, 400],
      [409, 404],
      [500, 502],
      [503, 502],
    ])('the answer %i of AgentOS, as %i, without its body', async (upstream, expected) => {
      fetchImpl.mockResolvedValueOnce(upstreamAnswer(upstream, '{"path":"/srv/data/q1.html"}', 'application/json'))
      const reply = await request(FILE, FRAME)
      expect(reply.status).toBe(expected)
      expect(reply.body).not.toContain('/srv')
      expectPreviewHeaders(reply)
    })

    it.each([
      ['plain text', 'text/plain'],
      ['an SVG image', 'image/svg+xml'],
      ['JSON', 'application/json'],
      ['a binary', 'application/octet-stream'],
      ['something that only starts like HTML', 'text/htmlx'],
      ['no type at all', null],
    ])('a file that is %s', async (_label, contentType) => {
      fetchImpl.mockResolvedValueOnce(upstreamAnswer(200, '<script>alert(1)</script>', contentType))
      const reply = await request(FILE, FRAME)
      expect(reply.status).toBe(415)
      expect(reply.body).not.toContain('<script>')
      expectPreviewHeaders(reply)
    })

    it('AgentOS being unreachable', async () => {
      fetchImpl.mockRejectedValueOnce(new TypeError('fetch failed'))
      const reply = await request(FILE, FRAME)
      expect(reply.status).toBe(502)
      expectPreviewHeaders(reply)
    })

    it('a file that is too large, declared or not', async () => {
      fetchImpl.mockResolvedValueOnce(
        upstreamAnswer(200, HTML, 'text/html', { 'content-length': String(21 * 1024 * 1024) })
      )
      const reply = await request(FILE, FRAME)
      expect(reply.status).toBe(413)
      expectPreviewHeaders(reply)
    })

    it.each([
      ['an unknown scope', '/preview/exchange/user/c-1/a.html'],
      ['no file', '/preview/exchange/case/c-1'],
      ['a relative path', '/preview/exchange/case/c-1/a/../../b.html'],
      ['an encoded slash', '/preview/exchange/case/c-1/a%2F..%2Fb.html'],
      ['an odd owner', '/preview/exchange/case/..%2F..%2Fapi/a.html'],
      ['the bare route', '/preview/exchange'],
      ['the bare route with a slash', '/preview/exchange/'],
    ])('%s', async (_label, path) => {
      const reply = await request(path, FRAME)
      expect(reply.status).toBe(404)
      expectPreviewHeaders(reply)
      expect(fetchImpl).not.toHaveBeenCalled()
    })

    it.each(['POST', 'PUT', 'DELETE', 'PATCH'])('a %s', async (method) => {
      const reply = await request(FILE, FRAME, method)
      expect(reply.status).toBe(405)
      expect(reply.headers['allow']).toBe('GET, HEAD')
      expectPreviewHeaders(reply)
      expect(fetchImpl).not.toHaveBeenCalled()
    })

    it('an identity that cannot be applied, with the policy and not a stack', async () => {
      applyIdentity.mockImplementationOnce(() => {
        throw new Error('failure: /srv/data')
      })
      const reply = await request(FILE, FRAME)
      expect(reply.status).toBe(500)
      expect(reply.body).not.toContain('failure')
      expect(reply.body).not.toContain('/srv')
      expectPreviewHeaders(reply)
    })
  })

  describe('the tab page', () => {
    const TAB = '/preview/exchange-tab/namespace/n-1/docs/r%C3%A9sum%C3%A9.html'

    it('holds no file and no script, only a frame of the preview with the sandbox of every preview', async () => {
      const reply = await request(TAB, { 'sec-fetch-dest': 'document' })
      expect(reply.status).toBe(200)
      expect(reply.headers['content-type']).toContain('text/html')
      expect(reply.body).not.toContain('<script')
      expect(reply.body).toContain('sandbox="allow-scripts allow-popups"')
      expect(reply.body).not.toContain('allow-same-origin')
      expect(reply.body).toContain('src="/preview/exchange/namespace/n-1/docs/r%C3%A9sum%C3%A9.html"')
      expect(reply.body).toContain('<title>résumé.html</title>')
      expect(fetchImpl).not.toHaveBeenCalled()
    })

    it('escapes what it prints', async () => {
      const reply = await request('/preview/exchange-tab/case/c-1/%22%3E%3Cb%3Ex%3C%3Cimg%3E.html', FRAME)
      expect(reply.status).toBe(200)
      expect(reply.body).not.toContain('<b>')
      expect(reply.body).not.toContain('<img>')
      expect(reply.body).toContain('&lt;b&gt;')
    })

    it('refuses a path that is not a preview path', async () => {
      const reply = await request('/preview/exchange-tab/case/c-1/a/../b.html', FRAME)
      expect(reply.status).toBe(404)
    })
  })
})
