/**
 * Where the sandboxed preview of an exchange file is served, shared by the client (which builds the URL of the frame)
 * and the server (which answers it). Framework-free.
 *
 * `/preview/exchange/<scope>/<ownerId>/<path>[?bridge=1][&v=<n>]`: the scope is `case`, `namespace` or `project`, the
 * owner id is the id of that case, namespace or project (the scope alone does not say which one), the path is the path
 * of the file in the scope (one encoded segment after the other), `bridge=1` asks for the selection / edit bridge to be
 * added to the page, and `v` only makes a reload of the same file a new URL (the server ignores it).
 *
 * `/preview/exchange-tab/<scope>/<ownerId>/<path>`: the same file in a tab of its own. The preview answers a page of
 * its own (`Sec-Fetch-Dest: document`) with a refusal, so a tab shows a page that only frames the preview.
 */

export const EXCHANGE_PREVIEW_PREFIX = '/preview/exchange'
export const EXCHANGE_PREVIEW_TAB_PREFIX = '/preview/exchange-tab'

export type ExchangePreviewScope = 'case' | 'namespace' | 'project'

const SCOPES: readonly string[] = ['case', 'namespace', 'project']
const OWNER_ID = /^[A-Za-z0-9_-]{1,64}$/

export interface ExchangePreviewTarget {
  scope: ExchangePreviewScope
  ownerId: string
  /** Path of the file in the scope, decoded, without a leading slash. */
  path: string
  /** The selection / edit bridge is to be injected in the page. */
  bridge: boolean
}

function previewUrl(
  prefix: string,
  scope: ExchangePreviewScope,
  ownerId: string,
  path: string,
  query: string[]
): string {
  const segments = path.split('/').filter((segment) => segment !== '')
  const location = [prefix, scope, encodeURIComponent(ownerId), ...segments.map(encodeURIComponent)].join('/')
  return query.length > 0 ? `${location}?${query.join('&')}` : location
}

/** The URL of a file's preview: every segment of the file path is encoded on its own. */
export function exchangePreviewUrl(
  scope: ExchangePreviewScope,
  ownerId: string,
  path: string,
  options: { bridge?: boolean; version?: number } = {}
): string {
  const query: string[] = []
  if (options.bridge) query.push('bridge=1')
  if (options.version !== undefined) query.push(`v=${options.version}`)
  return previewUrl(EXCHANGE_PREVIEW_PREFIX, scope, ownerId, path, query)
}

/** The URL that shows a file's preview in a tab of its own. */
export function exchangePreviewTabUrl(scope: ExchangePreviewScope, ownerId: string, path: string): string {
  return previewUrl(EXCHANGE_PREVIEW_TAB_PREFIX, scope, ownerId, path, [])
}

/** Whether a URL path belongs to the preview route (and so gets the policy of a preview, not the one of the app). */
export function isExchangePreviewPath(pathname: string): boolean {
  return pathname === EXCHANGE_PREVIEW_PREFIX || pathname.startsWith(`${EXCHANGE_PREVIEW_PREFIX}/`)
}

/**
 * The path and query of [url] when it designates a route of [origin] under [prefix] (a relative URL, or an absolute
 * one of that origin), normalized the way a browser resolves it (dot segments, backslashes, tabs); null for anything
 * else. The one guard behind every frame and tab that is allowed to show a preview.
 */
export function sameOriginPreviewUrl(
  url: string,
  origin: string,
  prefix: string = EXCHANGE_PREVIEW_PREFIX
): string | null {
  let resolved: URL
  try {
    resolved = new URL(url, origin)
  } catch {
    return null
  }
  if (resolved.origin !== new URL(origin).origin || !resolved.pathname.startsWith(`${prefix}/`)) return null
  return `${resolved.pathname}${resolved.search}`
}

/**
 * The file a preview request designates, or null when it is not a well-formed one: another route, an unknown scope, an
 * odd owner id, no file, an empty, relative (`.`, `..`) or otherwise unusable segment.
 */
export function parseExchangePreviewRequest(
  pathname: string,
  query: URLSearchParams,
  prefix: string = EXCHANGE_PREVIEW_PREFIX
): ExchangePreviewTarget | null {
  if (!pathname.startsWith(`${prefix}/`)) return null
  const raw = pathname.slice(prefix.length + 1).split('/')
  if (raw.length < 3) return null
  const decoded: string[] = []
  for (const segment of raw) {
    try {
      decoded.push(decodeURIComponent(segment))
    } catch {
      return null
    }
  }
  const [scope, ownerId, ...path] = decoded
  if (scope === undefined || ownerId === undefined) return null
  if (!SCOPES.includes(scope) || !OWNER_ID.test(ownerId)) return null
  // A segment is one name: an encoded separator inside it would turn one segment into several.
  const unusable = (segment: string): boolean =>
    segment === '' ||
    segment === '.' ||
    segment === '..' ||
    segment.includes('/') ||
    segment.includes('\\') ||
    segment.includes('\u0000')
  if (path.length === 0 || path.some(unusable)) return null
  return { scope: scope as ExchangePreviewScope, ownerId, path: path.join('/'), bridge: query.get('bridge') === '1' }
}
