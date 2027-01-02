import path from 'node:path'
import type { RequestHandler } from 'express'

/**
 * Keeps the management endpoints of the upstream services off the public port.
 *
 * The proxies forward `/api/agentos/<path>` (as `/<path>`) and `/api/factory/<path>` to their services. The services
 * serve their management endpoints under `/management` (AgentOS) and `/actuator` (Factory) for the launcher and the
 * orchestrator, which probe them directly on loopback: none of that is meant to be reachable through this server.
 *
 * A request is refused with a 404 when, after the proxy prefix, its path starts with `/management` or `/actuator`. The
 * path is first brought to the form the upstream will read: percent-decoded once, with backslashes read as slashes,
 * path parameters (`;x=1`) removed, `//`, `/./` and `/../` resolved, and compared case-insensitively. An undecodable
 * path below a proxy prefix is refused as well.
 *
 * Mount it before the proxies: `app.use(createManagementPathGuard())`.
 */

const PROXY_PREFIXES = ['/api/agentos', '/api/factory'] as const
const BLOCKED_SEGMENT_PREFIXES = ['/management', '/actuator'] as const

/** The path of a request URL, decoded once, or undefined when it cannot be decoded. */
function decodedPath(url: string): string | undefined {
  const rawPath = url.split(/[?#]/, 1)[0] ?? ''
  try {
    return decodeURIComponent(rawPath)
      .replace(/\\/g, '/')
      .replace(/;[^/]*/g, '')
  } catch {
    return undefined
  }
}

/** True when `url` (a request URL, query included) would reach a management endpoint of AgentOS or Factory. */
export function isManagementPath(url: string): boolean {
  const decoded = decodedPath(url)
  // Undecodable: the upstream could read it differently from us. Refuse it when it is aimed at a proxy.
  if (decoded === undefined) return /^\/api\/(agentos|factory)(\/|%2f|$)/i.test(url)
  const lowered = decoded.toLowerCase()
  const normalized = path.posix.normalize(lowered)
  return PROXY_PREFIXES.some((prefix) => {
    if (!lowered.startsWith(`${prefix}/`) && lowered !== prefix) return false
    // A `..` that climbs out of the proxy prefix: no client needs it, and the upstream could read it differently.
    if (normalized !== prefix && !normalized.startsWith(`${prefix}/`)) return true
    return (
      normalized.startsWith(`${prefix}/`) &&
      BLOCKED_SEGMENT_PREFIXES.some((blocked) => normalized.slice(prefix.length).startsWith(blocked))
    )
  })
}

export function createManagementPathGuard(): RequestHandler {
  return (req, res, next) => {
    if (isManagementPath(req.originalUrl ?? req.url)) {
      res.status(404).send('Not found')
      return
    }
    next()
  }
}
