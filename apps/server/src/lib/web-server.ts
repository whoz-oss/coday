/**
 * The Express application of Coday web, as a factory shared by:
 *   - the Nx `server` task (its own process, ports read from state.json),
 *   - the in-process `--managed` mode (desktop apps, no TTY, no Nx).
 *
 * Order matters and is kept from the original server.ts:
 *   0. security headers (CSP), on every response, before anything can answer
 *   1. /api/setup/*   answers before AgentOS exists (wizard API)
 *      /api/config/client  public, read-only configuration the client needs at startup
 *   2. /api/agentos and /api/factory proxies, BEFORE express.json() so the body is not consumed
 *      /preview/exchange  the sandboxed preview of an HTML file, fetched from AgentOS with the same identity
 *   3. express.json(), dev proxies or static client, SPA catch-all, error handler
 */

import express from 'express'
import fs from 'fs'
import http from 'http'
import path from 'path'
import { createProxyMiddleware } from 'http-proxy-middleware'

import { createAgentOsProxy } from './agentos-proxy'
import { createClientConfigHandler } from './client-config'
import { CodayOptions } from './coday-options-utils'
import { createExchangePreviewHandler, createExchangePreviewTabHandler } from './exchange-preview'
import { createFactoryProxy, isFactoryApiPath } from './factory-proxy'
import {
  createIdentityTokenVerifier,
  extractToken,
  isIssuedBy,
  parseCfAccessConfig,
  parseOidcConfig,
  type IdentityTokenConfig,
  type IdentityTokenVerifier,
  type IdentityTokenVerifierOptions,
} from './identity-token'
import { debugLog } from './log'
import { applyProxyIdentity, decideProxyIdentity, type HeaderSettable } from './proxy-identity'
import { resolveUsername } from './resolve-username'
import { createIdentityProvider } from './runtime/identity'
import { gatewayTokenFor } from './runtime/gateway-token'
import { isManagedFactoryDisabled } from './runtime/factory-option'
import { portsFor, profileBase } from './runtime/port-scheme'
import { readState } from './runtime/state'
import { createSecurityHeaders, securityConfigFromEnv } from './security-headers'
import { createSetupRouter } from './setup/routes'
import { validateAgentOsUrl } from './validate-agentos-url'

/**
 * System and service account usernames that are forbidden for security reasons.
 * These accounts are commonly used in containers, CI/CD, and system services
 * and should never be used for multi-user applications as they would create
 * a shared account for all users.
 */
const FORBIDDEN_USERNAMES = [
  'root', // Unix/Linux superuser
  'admin', // Common administrative account
  'administrator', // Windows administrator
  'system', // Windows system account
  'daemon', // Unix daemon account
  'nobody', // Unix unprivileged account
  'node', // Common Node.js container user
  'app', // Generic application user
  'service', // Generic service account
  'docker', // Docker-related accounts
  'www-data', // Web server user (nginx, apache)
  'nginx', // Nginx user
  'apache', // Apache user
  'ansible', // Ansible user
] as const

export interface WebAppOptions {
  codayOptions: CodayOptions
  /** Unmanaged profile without `--auth`: the first-run wizard API accepts mutations. */
  setupEnabled: boolean
  /**
   * Options of the identity token verifiers. For tests only: they inject the key fetcher and the clock so no real
   * JWKS endpoint is called. Production code leaves it unset.
   */
  identityTokenVerifierOptions?: IdentityTokenVerifierOptions
}

const isAgentOsApiPath = (p: string): boolean => p === '/api/agentos' || p.startsWith('/api/agentos/')
const isExchangePreviewRoute = (p: string): boolean => p === '/preview/exchange' || p.startsWith('/preview/exchange/')

export function createWebApp({
  codayOptions,
  setupEnabled,
  identityTokenVerifierOptions,
}: WebAppOptions): express.Express {
  const app = express()
  const { configDir } = codayOptions

  // 0. The Content-Security-Policy of the app, on every response (the preview route sets its own, stricter one).
  // A trusted image host that is not acceptable is dropped, and said so: never a silent widening of the policy.
  const security = securityConfigFromEnv()
  if (security.rejectedImageHosts.length > 0) {
    debugLog(
      'INIT',
      `CODAY_TRUSTED_IMAGE_HOSTS: ignored ${security.rejectedImageHosts.length} entr${security.rejectedImageHosts.length === 1 ? 'y' : 'ies'} ` +
        'that is neither a host name nor a `*.` suffix of at least two labels'
    )
  }
  debugLog(
    'INIT',
    `Content-Security-Policy: ${security.reportOnly ? 'report-only' : 'enforced'}, ` +
      `${security.trustedImageHosts.length} trusted image host(s)${security.development ? ', development sources' : ''}`
  )
  app.use(createSecurityHeaders(security))

  // ---------------------------------------------------------------------------
  // Proxy targets — two mutually exclusive modes per service, discriminated by AGENTOS_URL / FACTORY_URL
  //
  // EXTERNAL (URL defined): Coday proxies to that URL unchanged (own bootRun, server deployments).
  // MANAGED  (URL absent): the runtime started the service; its port is read from state.json AT
  //          REQUEST TIME (provisioning finishes after the server is already listening).
  // ---------------------------------------------------------------------------
  const AGENTOS_URL_ENV = process.env.AGENTOS_URL
  const FACTORY_URL_ENV = process.env.FACTORY_URL
  if (AGENTOS_URL_ENV) validateAgentOsUrl(AGENTOS_URL_ENV)
  if (FACTORY_URL_ENV) validateAgentOsUrl(FACTORY_URL_ENV)

  const managedUrl = (key: 'agentos' | 'factory', fallbackPort: number): string =>
    `http://127.0.0.1:${readState(configDir)?.ports[key] ?? fallbackPort}`
  // Before provisioning wrote state.json, aim at the ports of the profile block (see runtime/port-scheme.ts).
  const profilePorts = portsFor(profileBase())
  const agentosTarget = (): string => AGENTOS_URL_ENV ?? managedUrl('agentos', profilePorts.agentos)
  const factoryTarget = (): string => FACTORY_URL_ENV ?? managedUrl('factory', profilePorts.factory)

  // Identity of proxied requests when `--auth` is off: env var, else the first-run identity (read per request).
  const currentIdentity = createIdentityProvider(configDir)
  // Proves to AgentOS / Factory (auth mode) that an identity header comes from this server. Read per request: the
  // managed runtime generates it at provisioning, after the server started.
  const gatewayToken = (): string | undefined => gatewayTokenFor(configDir)

  // Signed identity tokens (Cloudflare Access, OIDC ID token of oauth2-proxy) are trusted only when configured, and
  // only once they pass verification (see ./identity-token.ts). Their headers are client-writable, and so is
  // x-forwarded-email: as soon as one verifier is configured, x-forwarded-email is never read.
  const verifiers: { config: IdentityTokenConfig; verifier: IdentityTokenVerifier }[] = []
  if (codayOptions.auth) {
    for (const config of [parseCfAccessConfig(), parseOidcConfig()]) {
      if (config)
        verifiers.push({ config, verifier: createIdentityTokenVerifier(config, identityTokenVerifierOptions) })
    }
  }
  const trustForwardedEmail = verifiers.length === 0
  debugLog(
    'INIT',
    verifiers.length > 0
      ? `Identity token verification: ${verifiers
          .map(({ config }) => `${config.label} (${config.source}, issuer ${config.issuers[0]})`)
          .join(', ')}; x-forwarded-email is ignored`
      : 'Identity token verification: not configured, x-forwarded-email is trusted (the server must only be reachable through the authenticating proxy)'
  )
  /**
   * What the middleware below established about each proxied request. `email` is the verified identity, if any.
   * `dropAuthorization` is true when the `Authorization` bearer is an ID token of the configured OIDC issuer: it must
   * then not reach AgentOS or Factory, whether it verified or not, and whichever verifier supplied the identity.
   */
  const verifiedIdentities = new WeakMap<http.IncomingMessage, { email?: string; dropAuthorization: boolean }>()

  /**
   * All incoming headers are already forwarded by http-proxy-middleware. This hook adds the caller
   * identity expected by the upstream services in X-External-User-Id (see ./proxy-identity.ts).
   * Shared by the proxies and by the preview route, which both speak to AgentOS on behalf of the caller.
   */
  const forwardIdentity = (proxyReq: HeaderSettable, req: http.IncomingMessage): void => {
    applyProxyIdentity(
      proxyReq,
      decideProxyIdentity({
        authEnabled: !!codayOptions.auth,
        envUserId: currentIdentity(),
        resolveUser: () => getUsername(req as express.Request),
      }),
      gatewayToken(),
      verifiedIdentities.get(req)?.dropAuthorization ?? false
    )
  }

  function getUsername(req: express.Request): string {
    const username = resolveUsername(
      req.headers as Record<string, string | string[] | undefined>,
      !!codayOptions.auth,
      {
        verifiedEmail: verifiedIdentities.get(req)?.email,
        trustForwardedEmail,
      }
    )
    // Security check: prevent running as system/service accounts
    if (FORBIDDEN_USERNAMES.includes(username.toLowerCase() as (typeof FORBIDDEN_USERNAMES)[number])) {
      throw new Error(
        `Security error: Cannot run with username "${username}". ` +
          'This appears to be a system or service account. ' +
          'When running locally, ensure you are running as a regular user account. ' +
          'When running in production, ensure authentication is properly configured with --auth flag.'
      )
    }
    return username
  }

  /**
   * The first verifier whose token is present and valid gives the email; a rejected token is logged, never its
   * content. Independently, `dropAuthorization` is set for any Bearer issued by a configured OIDC issuer: dropping a
   * credential needs no trust, so it does not depend on the verification outcome nor on which verifier won.
   */
  async function verifyRequestIdentity(
    req: express.Request
  ): Promise<{ email?: string; dropAuthorization: boolean } | undefined> {
    let email: string | undefined
    let dropAuthorization = false
    for (const { config, verifier } of verifiers) {
      const token = extractToken(config, req.headers)
      if (!token) continue
      if (config.source === 'authorization-bearer' && isIssuedBy(config, token)) dropAuthorization = true
      if (email) continue
      const verified = await verifier.verify(token)
      if (verified) email = verified
      else debugLog('AUTH', `Rejected an invalid ${config.label} token (${config.source}) on ${req.method} ${req.path}`)
    }
    return email || dropAuthorization ? { email, dropAuthorization } : undefined
  }

  // 1. Wizard API (own JSON parser inside).
  app.use(
    '/api/setup',
    createSetupRouter({
      configDir,
      setupEnabled,
      externalAgentosUrl: AGENTOS_URL_ENV,
      externalFactoryUrl: FACTORY_URL_ENV,
      gatewayToken,
      // Behind --auth the caller is whoever the proxy says: no single identity to create platform models as.
      catchUpIdentity: codayOptions.auth ? undefined : currentIdentity,
    })
  )

  // Public and read-only: what the client needs to know before it renders (see ./client-config.ts).
  app.get('/api/config/client', createClientConfigHandler({ trustedImageHosts: security.trustedImageHosts }))

  // 2. Proxies (before express.json()), preceded by the identity token verification they read. Only the proxied API
  // paths (and the preview route, which asks AgentOS for the caller) pay for it: static assets and the SPA need no
  // identity.
  if (verifiers.length > 0) {
    app.use((req, _res, next) => {
      if (!isAgentOsApiPath(req.path) && !isFactoryApiPath(req.path) && !isExchangePreviewRoute(req.path)) return next()
      void verifyRequestIdentity(req)
        .then((identity) => {
          if (identity) verifiedIdentities.set(req, identity)
          next()
        })
        .catch(next)
    })
  }
  // No line per proxied request: AgentOS and the Factory log the requests that matter themselves, and the UI polls
  // (workspaces, case streams) made this the largest log of the stack. An upstream cut mid-response is still logged
  // (proxy-abort.ts).
  app.use(
    '/api/agentos',
    createAgentOsProxy(agentosTarget, {
      onProxyReq: (proxyReq, req) => forwardIdentity(proxyReq, req),
    })
  )
  // Factory exposes its API with the /api/factory prefix already, so the complete request path is
  // forwarded unchanged (mounted at the root with a pathFilter, see ./factory-proxy.ts).
  // CODAY_NO_FACTORY leaves the managed Factory out: with no FACTORY_URL either, there is nothing to proxy to.
  const factoryDisabled = isManagedFactoryDisabled() && !FACTORY_URL_ENV
  if (!factoryDisabled) {
    app.use(
      createFactoryProxy(factoryTarget, {
        onProxyReq: (proxyReq, req) => forwardIdentity(proxyReq, req),
      })
    )
  }
  // The sandboxed preview of an HTML file: AgentOS serves the bytes (and decides who may read them), this route only
  // adds the policy and the bridge. Before the SPA and the dev proxy, which would otherwise answer it.
  app.use(
    '/preview/exchange',
    createExchangePreviewHandler({
      resolveTarget: agentosTarget,
      applyIdentity: (headers, req) => forwardIdentity(headers, req),
    })
  )
  // The page that shows that preview in a tab of its own (the preview route refuses to be a page).
  app.use('/preview/exchange-tab', createExchangePreviewTabHandler())
  debugLog(
    'INIT',
    `Proxies: /api/agentos -> ${AGENTOS_URL_ENV ?? 'managed AgentOS (state.json)'}, ` +
      `/api/factory -> ${FACTORY_URL_ENV ?? (factoryDisabled ? 'none (CODAY_NO_FACTORY)' : 'managed Factory (state.json)')}`
  )

  // 3. Body parsing for everything that follows.
  app.use(express.json({ limit: '20mb' }))

  if (process.env.BUILD_ENV === 'development') {
    // Development mode: proxy to the Angular dev servers, mirroring the production split between
    // the main client (/) and the factory cockpit (/factory).
    //
    // Both proxies are mounted at the root with a `pathFilter` rather than via `app.use('/factory', …)`:
    //  - Express strips the mount prefix, but the factory dev server serves its bundles under /factory/
    //    (baseHref), so the full path must be preserved.
    //  - With `ws: true` each proxy also subscribes to the server's WebSocket `upgrade` events, where
    //    only `pathFilter` applies. Disjoint filters keep each app's HMR socket routed to its dev server.
    // Dev ports: client base+offsets.client, cockpit base+offsets.factoryCockpit (port-scheme.json): INTERNAL dev servers,
    // reached only through this Express.
    const ANGULAR_DEV_SERVER = `http://localhost:${process.env.ANGULAR_CLIENT_PORT ?? profilePorts.client}`
    const FACTORY_COCKPIT_DEV_SERVER = `http://localhost:${process.env.FACTORY_COCKPIT_PORT ?? profilePorts.factoryCockpit}`
    const isFactoryPath = (p: string) => p === '/factory' || p.startsWith('/factory/')
    const isBackendPath = (p: string) => p.startsWith('/api') || p.startsWith('/events')

    app.use(
      createProxyMiddleware({
        target: FACTORY_COCKPIT_DEV_SERVER,
        changeOrigin: true,
        ws: true,
        pathFilter: (p) => isFactoryPath(p),
      })
    )
    app.use(
      createProxyMiddleware({
        target: ANGULAR_DEV_SERVER,
        changeOrigin: true,
        ws: true,
        pathFilter: (p) => !isBackendPath(p) && !isFactoryPath(p),
      })
    )
    debugLog(
      'INIT',
      `Development mode: /factory → ${FACTORY_COCKPIT_DEV_SERVER}, other non-API routes → ${ANGULAR_DEV_SERVER}`
    )
  } else {
    // Production mode: serve static Angular apps. CODAY_CLIENT_PATH is set by the web launcher;
    // otherwise fall back to the relative path (standalone server usage).
    const clientPath = process.env.CODAY_CLIENT_PATH
      ? path.resolve(process.env.CODAY_CLIENT_PATH)
      : path.resolve(__dirname, '../coday-client/browser')
    const factoryCockpitPath = process.env.CODAY_FACTORY_COCKPIT_PATH
      ? path.resolve(process.env.CODAY_FACTORY_COCKPIT_PATH)
      : path.resolve(__dirname, '../coday-factory-cockpit/browser')

    debugLog('INIT', `Production mode: serving static files from ${clientPath}`)
    debugLog('INIT', `Production mode: serving factory cockpit static files from ${factoryCockpitPath}`)
    warnIfMissing(clientPath, 'client', 'pnpm nx run client:build')
    warnIfMissing(factoryCockpitPath, 'factory cockpit', 'pnpm nx run factory-cockpit:build')

    // The factory cockpit goes before the main client so /factory assets are not intercepted by the root app.
    app.use('/factory', express.static(factoryCockpitPath))
    app.use(express.static(clientPath))

    const indexPath = path.resolve(clientPath, 'index.html')
    const factoryIndexPath = path.resolve(factoryCockpitPath, 'index.html')

    // Catch-all for Angular client-side routing (MUST be after all API routes): serve index.html for any
    // non-API route so the Angular router handles routes on page refresh.
    app.use((req, res, next) => {
      // API routes should have been handled above, but double-check to avoid masking real 404s.
      if (req.path.startsWith('/api') || req.path.startsWith('/events')) {
        res.status(404).send('Not found')
        return
      }
      const requested = req.path === '/factory' || req.path.startsWith('/factory/') ? factoryIndexPath : indexPath
      // Read and send the file manually to avoid Express sendFile issues in bundled code
      fs.readFile(requested, 'utf8', (err, data) => {
        if (err) {
          debugLog('ERROR', `Failed to read index.html from ${requested}:`, err)
          next(err)
        } else {
          res.type('html').send(data)
        }
      })
    })
  }

  // Error handling middleware
  app.use((err: Error, req: express.Request, res: express.Response, _: express.NextFunction) => {
    debugLog('ERROR', `Request error on ${req.method} ${req.path}:`, err.message)
    console.error(err.stack)
    if (process.env.BUILD_ENV === 'development') {
      res.status(500).json({ error: 'Internal Server Error', message: err.message, stack: err.stack })
    } else {
      res.status(500).send('Something went wrong!')
    }
  })

  return app
}

function warnIfMissing(dir: string, label: string, buildHint: string): void {
  if (!fs.existsSync(dir) || !fs.existsSync(path.join(dir, 'index.html'))) {
    console.error(`ERROR: ${label} build not found at ${dir}`)
    console.error(`Please build it first with: ${buildHint}`)
  }
}
