import * as fs from 'fs'
import * as os from 'os'
import * as path from 'path'
import express from 'express'
import { CodayOptions } from './coday-options-utils'
import { createWebApp } from './web-server'

/**
 * Inventory of what the Express server of Coday web mounts.
 *
 * This server is a thin gateway: the wizard API, two proxies, the static client and the SPA fallback. Capabilities live
 * in AgentOS (or the Factory), never here. The test builds the app in every mode, walks its router stack and compares
 * it with EXPECTED_ROUTES: a handler that is not in the list, or one that disappeared, fails the test.
 *
 * To change the list on purpose (for example when a guard or a public route is added), add ONE line to EXPECTED_ROUTES,
 * in mount order, with the scenarios it applies to in `when`. A handler of a kind the classifier does not know (see
 * `kindOf`) shows up as `unknown(...)`: give it a name and a kind there.
 */

type RouteKind = 'router' | 'proxy' | 'static' | 'guard' | 'body-parser' | 'fallback' | 'error-handler'

interface Scenario {
  label: string
  mode: 'production' | 'development'
  /** default: managed Factory; disabled: CODAY_NO_FACTORY; external: CODAY_NO_FACTORY and a FACTORY_URL. */
  factory: 'default' | 'disabled' | 'external'
  /** `--auth` with an OIDC identity token verifier configured. */
  auth: boolean
}

interface ExpectedRoute {
  /** Mount path of the handler (`/` when mounted without a path). */
  path: string
  kind: RouteKind
  /** The scenarios where the handler is mounted. Absent: all of them. */
  when?: (scenario: Scenario) => boolean
}

const production = (s: Scenario) => s.mode === 'production'
const development = (s: Scenario) => s.mode === 'development'

/** In mount order. One entry per handler of the Express application. */
const EXPECTED_ROUTES: ExpectedRoute[] = [
  { path: '/api/setup', kind: 'router' }, // first-run wizard API
  { path: '/', kind: 'guard', when: (s) => s.auth }, // identity token verification of the proxied API paths
  { path: '/api/agentos', kind: 'proxy' },
  { path: '/', kind: 'proxy', when: (s) => s.factory !== 'disabled' }, // Factory API, filtered on /api/factory
  { path: '/', kind: 'body-parser' }, // express.json(), after the proxies
  { path: '/', kind: 'proxy', when: development }, // Factory cockpit dev server
  { path: '/', kind: 'proxy', when: development }, // client dev server
  { path: '/factory', kind: 'static', when: production }, // Factory cockpit
  { path: '/', kind: 'static', when: production }, // client
  { path: '/', kind: 'fallback', when: production }, // index.html for the client-side routes
  { path: '/', kind: 'error-handler' },
]

const SCENARIOS: Scenario[] = [
  { label: 'production, managed Factory', mode: 'production', factory: 'default', auth: false },
  { label: 'production, CODAY_NO_FACTORY', mode: 'production', factory: 'disabled', auth: false },
  { label: 'production, CODAY_NO_FACTORY and FACTORY_URL', mode: 'production', factory: 'external', auth: false },
  { label: 'development, managed Factory', mode: 'development', factory: 'default', auth: false },
  { label: 'development, CODAY_NO_FACTORY', mode: 'development', factory: 'disabled', auth: false },
  { label: 'development, CODAY_NO_FACTORY and FACTORY_URL', mode: 'development', factory: 'external', auth: false },
  { label: 'production, --auth with an OIDC verifier', mode: 'production', factory: 'default', auth: true },
]

/** Names of the middleware functions of web-server.ts that are access guards. */
const GUARD_NAMES = ['verifyIdentityToken']

interface Layer {
  handle: ((...args: unknown[]) => unknown) & { stack?: unknown; upgrade?: unknown }
  route?: { path: string; methods: Record<string, boolean> }
}

function kindOf(handle: Layer['handle']): string {
  if (Array.isArray(handle.stack)) return 'router'
  if (typeof handle.upgrade === 'function') return 'proxy' // http-proxy-middleware
  if (handle.length === 4) return 'error-handler'
  if (handle.name === 'serveStatic') return 'static'
  if (handle.name === 'jsonParser') return 'body-parser'
  if (handle.name === 'spaFallback') return 'fallback'
  if (GUARD_NAMES.includes(handle.name)) return 'guard'
  return `unknown(${handle.name || 'anonymous'})`
}

/**
 * Builds the app and lists its handlers, in mount order, as `<kind> <path>`. The router stack does not keep the mount
 * path, so `app.use` is observed while the app is built and matched to the stack by handler identity.
 */
function mountedHandlers(build: () => express.Express): string[] {
  const mountPaths = new Map<unknown, string>()
  const original = express.application.use as unknown as (this: unknown, ...args: unknown[]) => unknown
  const spy = jest.spyOn(express.application, 'use').mockImplementation(function (this: unknown, ...args: unknown[]) {
    const [first, ...rest] = args
    const mountPath = typeof first === 'string' ? first : '/'
    const handlers = (typeof first === 'string' ? rest : args) as unknown[]
    for (const handler of handlers.flat(Infinity) as unknown[]) mountPaths.set(handler, mountPath)
    return original.apply(this, args)
  } as never)
  try {
    const app = build()
    const { stack } = (app as unknown as { router: { stack: Layer[] } }).router
    return stack.map((layer) =>
      layer.route
        ? `route ${Object.keys(layer.route.methods).join(',').toUpperCase()} ${layer.route.path}`
        : `${kindOf(layer.handle)} ${mountPaths.get(layer.handle) ?? '?'}`
    )
  } finally {
    spy.mockRestore()
  }
}

describe('the routes of the web server', () => {
  const ENV_KEYS = [
    'CODAY_CLIENT_PATH',
    'CODAY_FACTORY_COCKPIT_PATH',
    'AGENTOS_URL',
    'FACTORY_URL',
    'CODAY_NO_FACTORY',
    'BUILD_ENV',
    'CODAY_OIDC_ISSUER',
    'CODAY_OIDC_AUDIENCE',
    'CODAY_OIDC_JWKS_URL',
    'CODAY_CF_ACCESS_TEAM_DOMAIN',
    'CODAY_CF_ACCESS_AUD',
  ] as const
  const savedEnv = Object.fromEntries(ENV_KEYS.map((key) => [key, process.env[key]]))
  let dir: string

  beforeEach(() => {
    dir = fs.mkdtempSync(path.join(os.tmpdir(), 'web-routes-'))
    for (const name of ['client', 'cockpit']) {
      fs.mkdirSync(path.join(dir, name))
      fs.writeFileSync(path.join(dir, name, 'index.html'), '<!doctype html>')
    }
    for (const key of ENV_KEYS) delete process.env[key]
    process.env['CODAY_CLIENT_PATH'] = path.join(dir, 'client')
    process.env['CODAY_FACTORY_COCKPIT_PATH'] = path.join(dir, 'cockpit')
  })

  afterEach(() => {
    for (const key of ENV_KEYS) {
      const value = savedEnv[key]
      if (value === undefined) delete process.env[key]
      else process.env[key] = value
    }
    fs.rmSync(dir, { recursive: true, force: true })
  })

  it.each(SCENARIOS)('mounts exactly the expected handlers: $label', (scenario) => {
    if (scenario.mode === 'development') process.env['BUILD_ENV'] = 'development'
    if (scenario.factory !== 'default') process.env['CODAY_NO_FACTORY'] = '1'
    if (scenario.factory === 'external') process.env['FACTORY_URL'] = 'http://127.0.0.1:1'
    if (scenario.auth) {
      process.env['CODAY_OIDC_ISSUER'] = 'https://accounts.google.com'
      process.env['CODAY_OIDC_AUDIENCE'] = 'client-id.apps.googleusercontent.com'
    }
    const options: CodayOptions = { configDir: dir, auth: scenario.auth, host: '127.0.0.1', noOpen: true }

    const actual = mountedHandlers(() =>
      createWebApp({
        codayOptions: options,
        setupEnabled: !scenario.auth,
        identityTokenVerifierOptions: { fetchKeys: async () => [] },
      })
    )
    const expected = EXPECTED_ROUTES.filter((route) => route.when?.(scenario) ?? true).map(
      (route) => `${route.kind} ${route.path}`
    )

    if (JSON.stringify(actual) !== JSON.stringify(expected)) {
      throw new Error(
        [
          'The Express server of Coday web mounts handlers that differ from the expected list.',
          'This server is a gateway (wizard API, proxies, static client): a new API belongs in AgentOS, not in Express.',
          'If the change is intended, update EXPECTED_ROUTES in web-server.routes.spec.ts on purpose.',
          `Expected:\n  ${expected.join('\n  ')}`,
          `Actual:\n  ${actual.join('\n  ')}`,
        ].join('\n')
      )
    }
  })
})
