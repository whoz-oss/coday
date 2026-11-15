import express from 'express'
import http from 'node:http'
import type { AddressInfo } from 'node:net'
import {
  createDurableApiProxy,
  createDurableAppProxy,
  isDurableAgentPath,
  isDurableApiPath,
  isDurableAppPath,
} from './durable-proxy'
import { applyProxyIdentity, decideProxyIdentity } from './proxy-identity'

function listen(server: http.Server): Promise<number> {
  return new Promise((resolve) => server.listen(0, () => resolve((server.address() as AddressInfo).port)))
}

describe('durable path predicates', () => {
  it('matches the API prefix and its sub-paths only', () => {
    expect(isDurableApiPath('/api/durable')).toBe(true)
    expect(isDurableApiPath('/api/durable/watches')).toBe(true)
    expect(isDurableApiPath('/api/durablex')).toBe(false)
    expect(isDurableApiPath('/api/factory/x')).toBe(false)
    expect(isDurableApiPath('/durable/main.js')).toBe(false)
  })

  it('matches the cockpit pages and assets under /durable only', () => {
    expect(isDurableAppPath('/durable')).toBe(true)
    expect(isDurableAppPath('/durable/')).toBe(true)
    expect(isDurableAppPath('/durable/watches/abc')).toBe(true)
    expect(isDurableAppPath('/durablex')).toBe(false)
    expect(isDurableAppPath('/api/durable/watches')).toBe(false)
    expect(isDurableAppPath('/factory/x')).toBe(false)
  })

  it('flags the agent routes: steering, sweeps and the contract', () => {
    expect(isDurableAgentPath('/api/durable/steering/watches')).toBe(true)
    expect(isDurableAgentPath('/api/durable/agent/sweeps')).toBe(true)
    expect(isDurableAgentPath('/api/durable/openapi/agent.yaml')).toBe(true)
    expect(isDurableAgentPath('/api/durable/watches')).toBe(false)
    expect(isDurableAgentPath('/api/durable/inspect')).toBe(false)
  })

  it('flags the agent routes however the path is written (encoded, dot segments, case, backslashes, undecodable)', () => {
    for (const p of [
      '/api/durable/%73teering/watches',
      '/api/durable/x/%2e%2e/steering/watches',
      '/api/durable/./steering/watches',
      '/api/durable/watches/../steering/watches',
      '/api/durable/STEERING/watches',
      '/api/durable/%41gent/sweeps',
      '/api/durable\\steering\\watches',
      '/api/durable/steering/%E0%A4%A',
    ]) {
      expect(isDurableAgentPath(p)).toBe(true)
    }
    expect(isDurableAgentPath('/api/durable/watches/a%20b')).toBe(false)
  })
})

describe('durable proxies', () => {
  let servers: http.Server[]

  beforeEach(() => {
    servers = []
  })

  afterEach(async () => {
    await Promise.all(
      servers.map(
        (server) =>
          new Promise<void>((resolve) => {
            server.closeAllConnections()
            server.close(() => resolve())
          })
      )
    )
  })

  async function startProxyTo(upstream: http.Server, build: (target: () => string) => express.RequestHandler) {
    servers.push(upstream)
    const upstreamPort = await listen(upstream)
    const app = express()
    app.use(build(() => `http://localhost:${upstreamPort}`))
    // What the proxy did not take: the same fallthrough the web server has.
    app.use((_req, res) => res.status(404).send('not proxied'))
    const proxy = http.createServer(app)
    servers.push(proxy)
    return listen(proxy)
  }

  const get = (port: number, path: string, headers: http.OutgoingHttpHeaders = {}) =>
    new Promise<{ status: number; body: string }>((resolve, reject) => {
      http
        .get({ port, path, headers }, (res) => {
          let body = ''
          res.on('data', (chunk: Buffer) => (body += chunk.toString()))
          res.on('end', () => resolve({ status: res.statusCode ?? 0, body }))
        })
        .on('error', reject)
    })

  const echoPath = () =>
    http.createServer((req, res) => {
      res.end(req.url ?? '')
    })

  it('forwards the complete /api/durable path unchanged', async () => {
    const port = await startProxyTo(echoPath(), (target) => createDurableApiProxy(target))

    const res = await get(port, '/api/durable/watches?x=1')

    expect(res).toEqual({ status: 200, body: '/api/durable/watches?x=1' })
  })

  it('never forwards the agent routes (steering, sweeps, contract) nor anything outside /api/durable', async () => {
    const reached: string[] = []
    const upstream = http.createServer((req, res) => {
      reached.push(req.url ?? '')
      res.end('ok')
    })
    const port = await startProxyTo(upstream, (target) => createDurableApiProxy(target))

    for (const path of [
      '/api/durable/steering/watches',
      '/api/durable/agent/sweeps',
      '/api/durable/openapi/agent.yaml',
      '/api/factory/workflows',
      '/durable/index.html',
    ]) {
      expect((await get(port, path)).body).toBe('not proxied')
    }
    expect(reached).toEqual([])
  })

  it('forwards the resolved caller identity as x-external-user-id, overwriting a client-sent value', async () => {
    let received: http.IncomingHttpHeaders = {}
    const upstream = http.createServer((req, res) => {
      received = req.headers
      res.end('ok')
    })
    const port = await startProxyTo(upstream, (target) =>
      createDurableApiProxy(target, {
        onProxyReq: (proxyReq) =>
          applyProxyIdentity(
            proxyReq,
            decideProxyIdentity({ authEnabled: true, resolveUser: () => 'alice@example.com' })
          ),
      })
    )

    await get(port, '/api/durable/watches', { 'X-External-User-Id': 'spoofed' })

    expect(received['x-external-user-id']).toBe('alice@example.com')
  })

  it('serves the cockpit pages and deep links of /durable/ from the service, full path unchanged', async () => {
    const port = await startProxyTo(echoPath(), (target) => createDurableAppProxy(target))

    expect((await get(port, '/durable/')).body).toBe('/durable/')
    expect((await get(port, '/durable/watches/abc')).body).toBe('/durable/watches/abc')
    expect((await get(port, '/durable/main-ABC123.js')).body).toBe('/durable/main-ABC123.js')
    expect((await get(port, '/api/durable/watches')).body).toBe('not proxied')
  })
})
