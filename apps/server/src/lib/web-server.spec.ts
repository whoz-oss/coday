import * as fs from 'fs'
import http from 'node:http'
import type { AddressInfo } from 'node:net'
import * as os from 'os'
import * as path from 'path'
import { CodayOptions } from './coday-options-utils'
import { initialState, updateState } from './runtime/state'
import { createWebApp } from './web-server'

/**
 * Rules out a server-side cause of the "white page" seen when the browser is opened on `/`: Express itself serves the
 * Angular index.html on `/` and `/welcome`, and answers the wizard API, with no AgentOS anywhere.
 */
describe('createWebApp without AgentOS', () => {
  const html = '<!doctype html><title>fake client</title><app-root></app-root>'
  const saved = {
    client: process.env['CODAY_CLIENT_PATH'],
    cockpit: process.env['CODAY_FACTORY_COCKPIT_PATH'],
    agentosUrl: process.env['AGENTOS_URL'],
    factoryUrl: process.env['FACTORY_URL'],
    noFactory: process.env['CODAY_NO_FACTORY'],
  }
  let dir: string
  let server: http.Server
  let port: number

  beforeEach(async () => {
    dir = fs.mkdtempSync(path.join(os.tmpdir(), 'web-app-'))
    const client = path.join(dir, 'client')
    const cockpit = path.join(dir, 'cockpit')
    for (const d of [client, cockpit]) {
      fs.mkdirSync(d)
      fs.writeFileSync(path.join(d, 'index.html'), html)
    }
    for (const file of ['version.json', 'sw.js', 'manifest.json', 'main-ABC123.js']) {
      fs.writeFileSync(path.join(client, file), file.endsWith('.json') ? '{}' : '// fake')
    }
    process.env['CODAY_CLIENT_PATH'] = client
    process.env['CODAY_FACTORY_COCKPIT_PATH'] = cockpit
    // Hermetic: an AGENTOS_URL / FACTORY_URL of the developer's shell (e.g. a running dev stack) would make the
    // proxies reach a real service instead of the dead ports provisioned below.
    delete process.env['AGENTOS_URL']
    delete process.env['FACTORY_URL']
    delete process.env['CODAY_NO_FACTORY']
    // Provisioned, but nothing listens on the AgentOS / Factory ports (1 is refused at once).
    updateState(
      dir,
      { profile: 'unmanaged', provisioned: true, ports: { express: 3000, agentos: 1, factory: 1 } },
      initialState('nx', 'unmanaged')
    )
    const options: CodayOptions = { configDir: dir, auth: false, host: '127.0.0.1', noOpen: false }
    server = http.createServer(createWebApp({ codayOptions: options, setupEnabled: true }))
    port = await new Promise<number>((resolve) =>
      server.listen(0, '127.0.0.1', () => resolve((server.address() as AddressInfo).port))
    )
  })

  afterEach(async () => {
    for (const [key, value] of [
      ['CODAY_CLIENT_PATH', saved.client],
      ['CODAY_FACTORY_COCKPIT_PATH', saved.cockpit],
      ['AGENTOS_URL', saved.agentosUrl],
      ['FACTORY_URL', saved.factoryUrl],
      ['CODAY_NO_FACTORY', saved.noFactory],
    ] as const) {
      if (value === undefined) delete process.env[key]
      else process.env[key] = value
    }
    await new Promise<void>((resolve) => server.close(() => resolve()))
    fs.rmSync(dir, { recursive: true, force: true })
  })

  const get = (urlPath: string) =>
    new Promise<{ status: number; type: string; body: string; cacheControl: string | undefined }>((resolve, reject) => {
      http
        .get({ host: '127.0.0.1', port, path: urlPath }, (res) => {
          let body = ''
          res.setEncoding('utf8')
          res.on('data', (chunk: string) => (body += chunk))
          res.on('end', () =>
            resolve({
              status: res.statusCode ?? 0,
              type: String(res.headers['content-type']),
              body,
              cacheControl: res.headers['cache-control'],
            })
          )
        })
        .on('error', reject)
    })

  it.each(['/', '/welcome', '/home'])('serves the client index.html on %s', async (urlPath) => {
    const res = await get(urlPath)
    expect(res.status).toBe(200)
    expect(res.type).toContain('text/html')
    expect(res.body).toBe(html)
  })

  it.each(['/', '/home', '/index.html', '/version.json', '/sw.js', '/manifest.json'])(
    'asks the browser to revalidate %s',
    async (urlPath) => {
      const res = await get(urlPath)
      expect(res.status).toBe(200)
      expect(res.cacheControl).toBe('no-cache')
    }
  )

  it('keeps the default caching of the hashed bundles', async () => {
    const res = await get('/main-ABC123.js')
    expect(res.status).toBe(200)
    expect(res.cacheControl).not.toContain('no-cache')
  })

  it('answers the wizard status as JSON although AgentOS is down', async () => {
    const res = await get('/api/setup/status')
    expect(res.status).toBe(200)
    expect(res.type).toContain('application/json')
    const status = JSON.parse(res.body)
    expect(status).toMatchObject({ mode: 'unmanaged', setupEnabled: true, setupDone: false })
    expect(status.steps.agentos.state).not.toBe('done')
  })

  it('has a Factory step by default, and none once CODAY_NO_FACTORY is set (the loading page then never waits for it)', async () => {
    const withFactory = JSON.parse((await get('/api/setup/status')).body)
    expect(withFactory.steps.factory).toBeDefined()

    process.env['CODAY_NO_FACTORY'] = '1'
    const without = JSON.parse((await get('/api/setup/status')).body)
    expect(without.steps).not.toHaveProperty('factory')
  })

  const postIdentity = (headers: Record<string, string>) =>
    new Promise<number>((resolve, reject) => {
      const body = JSON.stringify({ email: 'me@acme.com' })
      http
        .request(
          {
            host: '127.0.0.1',
            port,
            path: '/api/setup/identity',
            method: 'POST',
            headers: { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(body), ...headers },
          },
          (res) => {
            res.resume()
            res.on('end', () => resolve(res.statusCode ?? 0))
          }
        )
        .on('error', reject)
        .end(body)
    })

  it('accepts the wizard calls of a page served from this machine', async () => {
    expect(await postIdentity({ Host: `localhost:${port}`, Origin: `http://localhost:${port}` })).toBe(200)
    expect(await postIdentity({ Host: `127.0.0.1:${port}` })).toBe(200)
  })

  it('refuses the wizard calls of a page of another site rebound to 127.0.0.1 (DNS rebinding)', async () => {
    expect(await postIdentity({ Host: `evil.example:${port}`, Origin: `http://evil.example:${port}` })).toBe(403)
    expect(await postIdentity({ Host: `localhost:${port}`, Origin: 'http://evil.example' })).toBe(403)
    expect(fs.existsSync(path.join(dir, 'web-setup.json'))).toBe(false)
  })

  it('answers the AgentOS API with an error, not a hang, while AgentOS is down', async () => {
    const res = await get('/api/agentos/api/namespaces')
    expect(res.status).toBeGreaterThanOrEqual(500)
  })
})
