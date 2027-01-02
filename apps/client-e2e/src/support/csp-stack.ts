/**
 * A small, real stack for the browser tests that need the headers of the server: the Express app of Coday
 * (`createWebApp`) in front of the BUILT client, and a fake AgentOS behind it that only answers the download endpoint of
 * the case files. Everything else of the AgentOS API is mocked by the browser test itself (`page.route`), as in the
 * other specs of this project.
 *
 * Run by the spec with `pnpm exec tsx`; it prints `LISTENING <port>` once the server is up, and stops with its parent.
 *
 * Environment: CSP_E2E_CLIENT (folder of the built client), CSP_E2E_HTML (the file served for any `*.html` path),
 * CSP_E2E_REPORT_ONLY (`true` for the report-only mode), CSP_E2E_TRUSTED_IMAGE_HOSTS.
 */

import * as fs from 'node:fs'
import http from 'node:http'
import type { AddressInfo } from 'node:net'
import * as os from 'node:os'
import * as path from 'node:path'
// The stack under test is the server itself: this support file is the one place that reaches into it.
// eslint-disable-next-line @nx/enforce-module-boundaries
import { createWebApp } from '../../../server/src/lib/web-server'

const client = process.env['CSP_E2E_CLIENT'] ?? ''
const page = process.env['CSP_E2E_HTML'] ?? '<p>report</p>'

const agentos = http.createServer((req, res) => {
  const url = new URL(req.url ?? '/', 'http://agentos.test')
  if (/^\/api\/cases\/[^/]+\/files\/download$/.test(url.pathname) && url.searchParams.get('path')?.endsWith('.html')) {
    res.writeHead(200, { 'content-type': 'text/html' }).end(page)
    return
  }
  res.writeHead(404, { 'content-type': 'application/json' }).end('{}')
})

agentos.listen(0, '127.0.0.1', () => {
  const agentosPort = (agentos.address() as AddressInfo).port
  process.env['AGENTOS_URL'] = `http://127.0.0.1:${agentosPort}`
  process.env['FACTORY_URL'] = `http://127.0.0.1:${agentosPort}`
  process.env['AGENTOS_EXTERNAL_USERID'] = 'e2e@example.test'
  process.env['CODAY_CLIENT_PATH'] = client
  process.env['CODAY_FACTORY_COCKPIT_PATH'] = client
  if (process.env['CSP_E2E_REPORT_ONLY']) process.env['CODAY_CSP_REPORT_ONLY'] = process.env['CSP_E2E_REPORT_ONLY']
  if (process.env['CSP_E2E_TRUSTED_IMAGE_HOSTS']) {
    process.env['CODAY_TRUSTED_IMAGE_HOSTS'] = process.env['CSP_E2E_TRUSTED_IMAGE_HOSTS']
  }
  const configDir = fs.mkdtempSync(path.join(os.tmpdir(), 'coday-csp-e2e-'))
  const app = createWebApp({
    codayOptions: { configDir, auth: false, host: '127.0.0.1', noOpen: true },
    setupEnabled: false,
  })
  const server = http.createServer(app)
  server.listen(0, '127.0.0.1', () => {
    console.log(`LISTENING ${(server.address() as AddressInfo).port}`)
  })
  // The parent stops this process by closing its stdin (or killing it): never leave a server behind.
  process.stdin.on('end', () => process.exit(0))
  process.stdin.resume()
})
