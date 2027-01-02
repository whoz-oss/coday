import * as fs from 'fs'
import http from 'node:http'
import type { AddressInfo } from 'node:net'
import * as os from 'os'
import * as path from 'path'
import { EXCHANGE_PREVIEW_CSP } from '@whoz-oss/exchange-preview'
import { CodayOptions } from './coday-options-utils'
import { initialState, updateState } from './runtime/state'
import { createWebApp } from './web-server'

/**
 * The security headers of the whole app, through the real Express application: the Content-Security-Policy on the
 * pages and the API, the policy of a preview on the preview route (and only there), the public client configuration,
 * and the preview route reading the file from a fake AgentOS with the identity of the caller.
 */
describe('createWebApp security headers', () => {
  const ENV_KEYS = [
    'CODAY_CLIENT_PATH',
    'CODAY_FACTORY_COCKPIT_PATH',
    'AGENTOS_URL',
    'FACTORY_URL',
    'CODAY_NO_FACTORY',
    'AGENTOS_EXTERNAL_USERID',
    'BUILD_ENV',
    'CODAY_TRUSTED_IMAGE_HOSTS',
    'CODAY_CSP_REPORT_ONLY',
  ] as const
  const saved = Object.fromEntries(ENV_KEYS.map((key) => [key, process.env[key]]))
  const html = '<!doctype html><title>fake client</title><app-root></app-root>'

  let dir: string
  let agentos: http.Server
  let asked: { url: string; headers: http.IncomingHttpHeaders }[]
  let server: http.Server | undefined
  let port: number

  beforeEach(async () => {
    dir = fs.mkdtempSync(path.join(os.tmpdir(), 'web-app-security-'))
    for (const name of ['client', 'cockpit']) {
      fs.mkdirSync(path.join(dir, name))
      fs.writeFileSync(path.join(dir, name, 'index.html'), html)
    }
    asked = []
    agentos = http.createServer((req, res) => {
      // The app also polls its AgentOS (health, providers) on its own: only what the preview asked for is recorded.
      if ((req.url ?? '').includes('/files/download')) asked.push({ url: req.url ?? '', headers: req.headers })
      if ((req.url ?? '').includes('notes.txt')) {
        res.writeHead(200, { 'content-type': 'text/plain' }).end('plain')
      } else if ((req.url ?? '').includes('missing.html')) {
        res.writeHead(404, { 'content-type': 'application/json' }).end('{"message":"/srv/x"}')
      } else {
        res.writeHead(200, { 'content-type': 'text/html' }).end('<html><body><p>hello</p></body></html>')
      }
    })
    const agentosPort = await new Promise<number>((resolve) =>
      agentos.listen(0, '127.0.0.1', () => resolve((agentos.address() as AddressInfo).port))
    )
    for (const key of ENV_KEYS) delete process.env[key]
    process.env['CODAY_CLIENT_PATH'] = path.join(dir, 'client')
    process.env['CODAY_FACTORY_COCKPIT_PATH'] = path.join(dir, 'cockpit')
    process.env['AGENTOS_URL'] = `http://127.0.0.1:${agentosPort}`
    process.env['FACTORY_URL'] = `http://127.0.0.1:${agentosPort}`
    process.env['AGENTOS_EXTERNAL_USERID'] = 'alice@example.com'
    updateState(
      dir,
      { profile: 'unmanaged', provisioned: true, ports: { express: 3000, agentos: 1, factory: 1 } },
      initialState('nx', 'unmanaged')
    )
  })

  afterEach(async () => {
    for (const key of ENV_KEYS) {
      const value = saved[key]
      if (value === undefined) delete process.env[key]
      else process.env[key] = value
    }
    await new Promise<void>((resolve) => server?.close(() => resolve()) ?? resolve())
    server = undefined
    await new Promise<void>((resolve) => agentos.close(() => resolve()))
    fs.rmSync(dir, { recursive: true, force: true })
  })

  /** Starts the app with the environment as set by the test (read when the app is created). */
  async function start(): Promise<void> {
    const options: CodayOptions = { configDir: dir, auth: false, host: '127.0.0.1', noOpen: true }
    server = http.createServer(createWebApp({ codayOptions: options, setupEnabled: false }))
    port = await new Promise<number>((resolve) =>
      server!.listen(0, '127.0.0.1', () => resolve((server!.address() as AddressInfo).port))
    )
  }

  const get = (urlPath: string, headers: Record<string, string> = {}) =>
    new Promise<{ status: number; headers: http.IncomingHttpHeaders; body: string }>((resolve, reject) => {
      http
        .get({ host: '127.0.0.1', port, path: urlPath, headers }, (res) => {
          let body = ''
          res.setEncoding('utf8')
          res.on('data', (chunk: string) => (body += chunk))
          res.on('end', () => resolve({ status: res.statusCode ?? 0, headers: res.headers, body }))
        })
        .on('error', reject)
    })

  const policyOf = (headers: http.IncomingHttpHeaders): Record<string, string> =>
    Object.fromEntries(
      String(headers['content-security-policy'])
        .split('; ')
        .map((d) => [d.split(' ')[0]!, d.split(' ').slice(1).join(' ')])
    )

  describe('the Content-Security-Policy of the app', () => {
    it.each(['/', '/welcome', '/home', '/some/deep/route', '/factory/', '/factory/sessions'])(
      'is on the page served at %s',
      async (urlPath) => {
        await start()
        const res = await get(urlPath)
        expect(res.status).toBe(200)
        const policy = policyOf(res.headers)
        expect(policy['default-src']).toBe("'self'")
        expect(policy['script-src']).toBe("'self'")
        expect(policy['frame-ancestors']).toBe("'none'")
        expect(policy['object-src']).toBe("'none'")
        expect(res.headers['content-security-policy-report-only']).toBeUndefined()
      }
    )

    it('is on the public client configuration, and on an API that does not exist', async () => {
      await start()
      expect((await get('/api/config/client')).headers['content-security-policy']).toContain("default-src 'self'")
      const unknown = await get('/api/nothing-here')
      expect(unknown.status).toBe(404)
      expect(unknown.headers['content-security-policy']).toContain("default-src 'self'")
    })

    it('is on the proxied API as well', async () => {
      await start()
      const res = await get('/api/agentos/api/namespaces')
      expect(res.headers['content-security-policy']).toContain("default-src 'self'")
    })

    it('carries the trusted image hosts in img-src, and nowhere else', async () => {
      process.env['CODAY_TRUSTED_IMAGE_HOSTS'] = 'img.example.com, *.cdn.example.com'
      await start()
      const policy = policyOf((await get('/')).headers)
      expect(policy['img-src']).toBe(
        "'self' data: blob: https://gravatar.com https://*.gravatar.com img.example.com *.cdn.example.com"
      )
      expect(policy['default-src']).toBe("'self'")
      expect(policy['connect-src']).toBe("'self'")
    })

    it('drops a trusted host that is not a host, instead of letting it widen the policy', async () => {
      process.env['CODAY_TRUSTED_IMAGE_HOSTS'] =
        'ok.example.com,b.example.com; script-src *,https://x.example.com,*.com'
      await start()
      const res = await get('/')
      const policy = policyOf(res.headers)
      expect(policy['img-src']).toBe("'self' data: blob: https://gravatar.com https://*.gravatar.com ok.example.com")
      expect(policy['script-src']).toBe("'self'")
      expect(JSON.parse((await get('/api/config/client')).body)).toEqual({ trustedImageHosts: ['ok.example.com'] })
    })

    it('is sent as report-only, and only as report-only, with CODAY_CSP_REPORT_ONLY=true', async () => {
      process.env['CODAY_CSP_REPORT_ONLY'] = 'true'
      await start()
      for (const urlPath of ['/', '/welcome', '/api/config/client']) {
        const res = await get(urlPath)
        expect(res.headers['content-security-policy']).toBeUndefined()
        expect(res.headers['content-security-policy-report-only']).toContain("default-src 'self'")
      }
    })

    it('adds only what the hot reload needs in development', async () => {
      process.env['BUILD_ENV'] = 'development'
      await start()
      // The route of the app is answered by the dev proxy (nothing listens there): only the headers matter.
      const policy = policyOf((await get('/api/config/client')).headers)
      expect(policy['script-src']).toBe("'self' 'unsafe-eval'")
      expect(policy['connect-src']).toBe("'self' ws:")
      expect(policy['default-src']).toBe("'self'")
    })
  })

  describe('GET /api/config/client', () => {
    it('is public, read-only JSON: no trusted host by default', async () => {
      await start()
      const res = await get('/api/config/client')
      expect(res.status).toBe(200)
      expect(res.headers['content-type']).toContain('application/json')
      expect(JSON.parse(res.body)).toEqual({ trustedImageHosts: [] })
    })

    it('lists the trusted image hosts of the environment', async () => {
      process.env['CODAY_TRUSTED_IMAGE_HOSTS'] = 'img.example.com,*.cdn.example.com'
      await start()
      expect(JSON.parse((await get('/api/config/client')).body)).toEqual({
        trustedImageHosts: ['img.example.com', '*.cdn.example.com'],
      })
    })

    it('refuses to be written', async () => {
      await start()
      const status = await new Promise<number>((resolve, reject) => {
        http
          .request({ host: '127.0.0.1', port, path: '/api/config/client', method: 'POST' }, (res) => {
            res.resume()
            resolve(res.statusCode ?? 0)
          })
          .on('error', reject)
          .end()
      })
      expect(status).not.toBe(200)
    })
  })

  describe('the preview route', () => {
    const FRAME = { 'sec-fetch-dest': 'iframe' }

    it('serves the saved file under the policy of a preview, not the one of the app', async () => {
      process.env['CODAY_CSP_REPORT_ONLY'] = 'true'
      await start()
      const res = await get('/preview/exchange/case/c-1/reports/a.html?bridge=1', FRAME)
      expect(res.status).toBe(200)
      expect(res.headers['content-security-policy']).toBe(EXCHANGE_PREVIEW_CSP)
      // Report-only mode is about the app: a preview is always enforced, and never carries the policy of the app.
      expect(res.headers['content-security-policy-report-only']).toBeUndefined()
      expect(res.headers['x-content-type-options']).toBe('nosniff')
      expect(res.headers['cache-control']).toBe('no-store')
      expect(res.body).toContain('<p>hello</p>')
      expect(res.body).toContain('id="agentos-exchange-bridge"')
    })

    it('asks AgentOS for that file, as the caller', async () => {
      await start()
      await get('/preview/exchange/namespace/n-1/dir/a%20b.html', FRAME)
      expect(asked).toHaveLength(1)
      expect(asked[0]!.url).toBe('/api/namespaces/n-1/files/download?path=dir%2Fa+b.html')
      expect(asked[0]!.headers['x-external-user-id']).toBe('alice@example.com')
    })

    it('takes the identity from the gateway, never from the request', async () => {
      await start()
      await get('/preview/exchange/case/c-1/a.html', { ...FRAME, 'x-external-user-id': 'someone@example.com' })
      expect(asked[0]!.headers['x-external-user-id']).toBe('alice@example.com')
    })

    it('is answered before the single page app, whatever the path looks like', async () => {
      await start()
      const res = await get('/preview/exchange/case/c-1/missing.html', FRAME)
      expect(res.status).toBe(404)
      expect(res.body).not.toContain('fake client')
      expect(res.headers['content-security-policy']).toBe(EXCHANGE_PREVIEW_CSP)
    })

    it('refuses a navigation, a file that is not HTML and a path that is not one, all under its policy', async () => {
      await start()
      for (const [urlPath, headers, status] of [
        ['/preview/exchange/case/c-1/a.html', { 'sec-fetch-dest': 'document' }, 403],
        ['/preview/exchange/case/c-1/notes.txt', FRAME, 415],
        ['/preview/exchange/case/c-1/../../../api/x', FRAME, 404],
        ['/preview/exchange/', FRAME, 404],
      ] as const) {
        const res = await get(urlPath, { ...headers })
        expect(res.status).toBe(status)
        expect(res.headers['content-security-policy']).toBe(EXCHANGE_PREVIEW_CSP)
        expect(res.headers['x-content-type-options']).toBe('nosniff')
        expect(res.headers['cache-control']).toBe('no-store')
      }
    })

    it('has a tab page that holds no file, under the policy of the app', async () => {
      await start()
      const res = await get('/preview/exchange-tab/case/c-1/a.html', { 'sec-fetch-dest': 'document' })
      expect(res.status).toBe(200)
      expect(res.body).toContain('sandbox="allow-scripts allow-popups"')
      expect(res.body).not.toContain('hello')
      expect(res.headers['content-security-policy']).toContain("frame-src 'self'")
      expect(res.headers['content-security-policy']).toContain("frame-ancestors 'none'")
      expect(asked).toHaveLength(0)
    })
  })
})
