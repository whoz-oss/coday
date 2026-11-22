import type { RequestHandler } from 'express'
import path from 'path'
import { createProxyMiddleware } from 'http-proxy-middleware'
import type { UpstreamProxyOptions } from './agentos-proxy'
import { propagateUpstreamAbort } from './proxy-abort'

export const DURABLE_API_PREFIX = '/api/durable'
export const DURABLE_APP_PREFIX = '/durable'

/**
 * Routes of coday-durable that only its callers by credential may use, and that a browser has no business reaching
 * through Coday: the agent tools (AgentOS calls the service directly, with the personal credential of the user) and
 * the sweep routes. They answer 404 here instead of being forwarded, so that the web server never carries them.
 */
const NOT_FOR_BROWSERS = [
  `${DURABLE_API_PREFIX}/steering`,
  `${DURABLE_API_PREFIX}/agent`,
  `${DURABLE_API_PREFIX}/openapi`,
]

export const isDurableApiPath = (p: string): boolean =>
  p === DURABLE_API_PREFIX || p.startsWith(`${DURABLE_API_PREFIX}/`)

/**
 * Decoded, normalised (dot segments, backslashes, case) form of a request path, or null when it cannot be decoded. The
 * service decodes and normalises paths itself, so `/api/durable/%73teering/...` or `/api/durable/x/%2e%2e/steering/...`
 * would reach its steering routes if only the raw text were compared.
 */
const canonicalPath = (p: string): string | null => {
  try {
    return path.posix.normalize(decodeURIComponent(p).replace(/\\/g, '/')).toLowerCase()
  } catch {
    return null
  }
}

const matchesAgentPrefix = (p: string): boolean =>
  NOT_FOR_BROWSERS.some((prefix) => p === prefix || p.startsWith(`${prefix}/`))

/** True for an agent route, however it is written; an undecodable path under /api/durable counts as one (fail closed, never forwarded). */
export const isDurableAgentPath = (p: string): boolean => {
  if (matchesAgentPrefix(p)) return true
  const canonical = canonicalPath(p)
  return canonical === null ? isDurableApiPath(p) : matchesAgentPrefix(canonical)
}

/** Cockpit pages and assets, served by durable-service itself under /durable/. */
export const isDurableAppPath = (p: string): boolean =>
  p === DURABLE_APP_PREFIX || p.startsWith(`${DURABLE_APP_PREFIX}/`)

/**
 * Proxy for the coday-durable cockpit API. Like the Factory, the service exposes its API with the /api/durable prefix
 * already, so the complete request path is forwarded unchanged (mounted at the root with a `pathFilter`, see
 * ./factory-proxy.ts for why). The agent routes are not forwarded ([isDurableAgentPath]).
 *
 * coday-durable stays a standalone service: nothing here starts it or packages it, and nothing reaches into AgentOS. The
 * target is `DURABLE_URL`, or the default address of the service (see web-server.ts).
 *
 * @param resolveTarget the service URL.
 * @param options optional hooks on the outgoing request (caller identity, logs).
 */
export function createDurableApiProxy(resolveTarget: () => string, options: UpstreamProxyOptions = {}): RequestHandler {
  return createProxyMiddleware({
    router: resolveTarget,
    changeOrigin: true,
    pathFilter: (p) => isDurableApiPath(p) && !isDurableAgentPath(p),
    on: {
      proxyReq: (proxyReq, req) => options.onProxyReq?.(proxyReq, req),
      proxyRes: propagateUpstreamAbort('DURABLE'),
    },
  })
}

/**
 * Proxy for the cockpit pages and assets under /durable/ when they are served by durable-service itself (it embeds the
 * built cockpit and falls back to its index.html for deep links). Full path forwarded unchanged. Not mounted by the web
 * server any more (Express serves the cockpit statically, like the Factory one); kept for a deployment that prefers it.
 */
export function createDurableAppProxy(resolveTarget: () => string): RequestHandler {
  return createProxyMiddleware({
    router: resolveTarget,
    changeOrigin: true,
    pathFilter: isDurableAppPath,
    on: { proxyRes: propagateUpstreamAbort('DURABLE') },
  })
}
