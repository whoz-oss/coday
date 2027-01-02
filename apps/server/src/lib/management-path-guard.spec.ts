import * as fs from 'fs'
import http from 'node:http'
import type { AddressInfo } from 'node:net'
import * as os from 'os'
import * as path from 'path'
import { CodayOptions } from './coday-options-utils'
import { isManagementPath } from './management-path-guard'
import { initialState, updateState } from './runtime/state'
import { createWebApp } from './web-server'

const listen = (server: http.Server): Promise<number> =>
  new Promise((resolve) => server.listen(0, '127.0.0.1', () => resolve((server.address() as AddressInfo).port)))

const close = (server: http.Server): Promise<void> =>
  new Promise((resolve) => {
    server.closeAllConnections()
    server.close(() => resolve())
  })

describe('isManagementPath', () => {
  it.each([
    '/api/agentos/management/health',
    '/api/agentos/management',
    '/api/agentos//management/x',
    '/api/agentos/./management/x',
    '/api/agentos/%6Danagement/x',
    '/api/agentos/%6danagement%2Fx',
    '/api/agentos/MANAGEMENT/x',
    '/api/AGENTOS/Management/x',
    '/api/agentos/management/x?a=b',
    '/api/agentos/api/../management/x',
    '/api/agentos/;a=b/management/x',
    '/api/agentos/\\management/x',
    '/api/agentos/actuator/x',
    '/api/factory/actuator/x',
    '/api/factory//Actuator/health',
    '/api/factory/management/x',
    '/api/agentos/%zz/management/x',
  ])('refuses %s', (url) => {
    expect(isManagementPath(url)).toBe(true)
  })

  it.each([
    '/api/agentos/api/namespaces',
    '/api/agentos/api/cases/c-1/events?path=/management',
    '/api/agentos/api/plugins',
    '/api/agentos/v3/api-docs',
    '/api/factory/workflows',
    '/api/factory/api/factory/workflows',
    '/api/setup/status',
    '/management/health',
    '/',
  ])('lets %s through', (url) => {
    expect(isManagementPath(url)).toBe(false)
  })
})

/** The guard mounted in the real web app, in front of both proxies, with stub upstreams that record what reaches them. */
describe('createWebApp management path guard', () => {
  const saved = {
    client: process.env['CODAY_CLIENT_PATH'],
    cockpit: process.env['CODAY_FACTORY_COCKPIT_PATH'],
    agentosUrl: process.env['AGENTOS_URL'],
    factoryUrl: process.env['FACTORY_URL'],
    noFactory: process.env['CODAY_NO_FACTORY'],
  }
  let dir: string
  let servers: http.Server[]
  let reached: string[]
  let port: number

  beforeEach(async () => {
    servers = []
    reached = []
    dir = fs.mkdtempSync(path.join(os.tmpdir(), 'management-guard-'))
    for (const d of ['client', 'cockpit']) {
      fs.mkdirSync(path.join(dir, d))
      fs.writeFileSync(path.join(dir, d, 'index.html'), '<!doctype html>')
    }
    process.env['CODAY_CLIENT_PATH'] = path.join(dir, 'client')
    process.env['CODAY_FACTORY_COCKPIT_PATH'] = path.join(dir, 'cockpit')
    delete process.env['CODAY_NO_FACTORY']

    const stub = async (): Promise<string> => {
      const server = http.createServer((req, res) => {
        reached.push(req.url ?? '')
        res.end('upstream')
      })
      servers.push(server)
      return `http://127.0.0.1:${await listen(server)}`
    }
    process.env['AGENTOS_URL'] = await stub()
    process.env['FACTORY_URL'] = await stub()

    updateState(
      dir,
      { profile: 'unmanaged', provisioned: true, ports: { express: 3000, agentos: 1, factory: 1 } },
      initialState('nx', 'unmanaged')
    )
    const options: CodayOptions = { configDir: dir, auth: false, host: '127.0.0.1', noOpen: false }
    const app = http.createServer(createWebApp({ codayOptions: options, setupEnabled: true }))
    servers.push(app)
    port = await listen(app)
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
    await Promise.all(servers.map(close))
    fs.rmSync(dir, { recursive: true, force: true })
  })

  const get = (urlPath: string) =>
    new Promise<{ status: number; body: string }>((resolve, reject) => {
      http
        .get({ host: '127.0.0.1', port, path: urlPath }, (res) => {
          let body = ''
          res.setEncoding('utf8')
          res.on('data', (chunk: string) => (body += chunk))
          res.on('end', () => resolve({ status: res.statusCode ?? 0, body }))
        })
        .on('error', reject)
    })

  it.each([
    '/api/agentos/management/health',
    '/api/agentos//management/x',
    '/api/agentos/./management/x',
    '/api/agentos/%6Danagement/x',
    '/api/agentos/MANAGEMENT/x',
    '/api/factory/actuator/x',
    '/api/factory/ACTUATOR/health',
  ])('answers 404 on %s and never reaches the upstream', async (urlPath) => {
    const res = await get(urlPath)

    expect(res.status).toBe(404)
    expect(res.body).not.toBe('upstream')
    expect(reached).toEqual([])
  })

  it('still forwards the normal API paths, the AgentOS one with its prefix rewritten', async () => {
    const agentos = await get('/api/agentos/api/namespaces')
    const factory = await get('/api/factory/workflows')

    expect(agentos).toEqual({ status: 200, body: 'upstream' })
    expect(factory).toEqual({ status: 200, body: 'upstream' })
    expect(reached).toEqual(['/api/namespaces', '/api/factory/workflows'])
  })
})
