import type { IncomingMessage } from 'node:http'
import type { Request, RequestHandler, Response as ExpressResponse } from 'express'
import {
  EXCHANGE_PREVIEW_HEADERS,
  EXCHANGE_PREVIEW_SANDBOX,
  EXCHANGE_PREVIEW_TAB_PREFIX,
  exchangePreviewUrl,
  parseExchangePreviewRequest,
  withSelectionBridge,
  type ExchangePreviewScope,
} from '@whoz-oss/exchange-preview'
import { debugLog } from './log'
import type { HeaderSettable } from './proxy-identity'

/**
 * `GET /preview/exchange/<scope>/<path>?owner=<id>[&bridge=1]`: an HTML file of an exchange scope, served on its own
 * route so that the browser can apply to it a policy of its own (see `EXCHANGE_PREVIEW_CSP`): the page runs its scripts,
 * in an opaque origin, and cannot send anything out.
 *
 * The file is not read here: it is fetched through the download endpoint of AgentOS with the identity the proxies
 * forward, so AgentOS decides who may read it. Only `text/html` is served, and only as the content of a frame:
 * a request that asks for a page of its own (`Sec-Fetch-Dest: document`) is refused.
 *
 * EVERY response of the route, errors included, carries the headers of `EXCHANGE_PREVIEW_HEADERS`: they are set
 * before anything else can fail.
 */

/** Largest file served, as for the file preview of the client. */
const MAX_PREVIEW_BYTES = 20 * 1024 * 1024
const UPSTREAM_TIMEOUT_MS = 30_000

/** Request headers that describe the browser request, not the caller: they are not forwarded to AgentOS. */
const NOT_FORWARDED = new Set([
  'host',
  'connection',
  'keep-alive',
  'transfer-encoding',
  'upgrade',
  'content-length',
  'content-type',
  'accept',
  'accept-encoding',
  'range',
  'if-match',
  'if-none-match',
  'if-modified-since',
  'if-unmodified-since',
  'if-range',
  'origin',
  'referer',
])

const DOWNLOAD_PATH: Record<ExchangePreviewScope, (ownerId: string) => string> = {
  case: (id) => `/api/cases/${id}/files/download`,
  namespace: (id) => `/api/namespaces/${id}/files/download`,
  project: (id) => `/api/projects/${id}/files/download`,
}

export interface ExchangePreviewOptions {
  /** Base URL of AgentOS, read at request time (a managed AgentOS can move after startup). */
  resolveTarget: () => string
  /** Puts the identity of the caller on the request to AgentOS, as for the proxied requests. */
  applyIdentity: (headers: HeaderSettable, req: IncomingMessage) => void
  /** For tests. */
  fetchImpl?: typeof fetch
}

/** The headers of the request to AgentOS, with the identity rules of the proxies applied to them. */
class UpstreamHeaders implements HeaderSettable {
  private readonly values = new Map<string, string>()

  constructor(incoming: IncomingMessage['headers']) {
    for (const [name, value] of Object.entries(incoming)) {
      if (value === undefined || NOT_FORWARDED.has(name) || name.startsWith('sec-fetch-')) continue
      this.values.set(name, Array.isArray(value) ? value.join(', ') : value)
    }
  }

  setHeader(name: string, value: string): void {
    this.values.set(name.toLowerCase(), value)
  }

  removeHeader(name: string): void {
    this.values.delete(name.toLowerCase())
  }

  toRecord(): Record<string, string> {
    return { ...Object.fromEntries(this.values), accept: '*/*' }
  }
}

function refuse(res: ExpressResponse, status: number, message: string): void {
  res.status(status).type('text/plain; charset=utf-8').send(message)
}

const isHtml = (contentType: string | null): boolean =>
  (contentType ?? '').split(';')[0]?.trim().toLowerCase() === 'text/html'

/** What the browser is told when AgentOS does not give the file: never the body of AgentOS. */
function upstreamFailure(status: number): { status: number; message: string } {
  if (status === 401) return { status: 401, message: 'Authentication required' }
  if (status === 403) return { status: 403, message: 'Forbidden' }
  if (status === 400) return { status: 400, message: 'Invalid request' }
  if (status >= 500) return { status: 502, message: 'Preview unavailable' }
  return { status: 404, message: 'File not found' }
}

export function createExchangePreviewHandler(options: ExchangePreviewOptions): RequestHandler {
  const doFetch = options.fetchImpl ?? fetch

  return async (req: Request, res: ExpressResponse): Promise<void> => {
    res.set(EXCHANGE_PREVIEW_HEADERS)
    try {
      if (req.method !== 'GET' && req.method !== 'HEAD') {
        res.set('Allow', 'GET, HEAD')
        return refuse(res, 405, 'Method not allowed')
      }
      if (req.get('sec-fetch-dest') === 'document') return refuse(res, 403, 'Only available inside the application')

      const { pathname, query } = rawLocation(req)
      const target = parseExchangePreviewRequest(pathname, query)
      if (!target) return refuse(res, 404, 'File not found')

      const headers = new UpstreamHeaders(req.headers)
      options.applyIdentity(headers, req)
      const upstreamUrl = new URL(
        DOWNLOAD_PATH[target.scope](encodeURIComponent(target.ownerId)),
        options.resolveTarget()
      )
      upstreamUrl.searchParams.set('path', target.path)

      let upstream: Response
      try {
        upstream = await doFetch(upstreamUrl, {
          headers: headers.toRecord(),
          redirect: 'manual',
          signal: AbortSignal.timeout(UPSTREAM_TIMEOUT_MS),
        })
      } catch (error) {
        debugLog('PREVIEW', `AgentOS unreachable for a ${target.scope} preview: ${(error as Error).name}`)
        return refuse(res, 502, 'Preview unavailable')
      }

      if (!upstream.ok) {
        await upstream.body?.cancel().catch(() => undefined)
        const failure = upstreamFailure(upstream.status)
        return refuse(res, failure.status, failure.message)
      }
      if (!isHtml(upstream.headers.get('content-type'))) {
        await upstream.body?.cancel().catch(() => undefined)
        return refuse(res, 415, 'Only HTML files can be previewed')
      }
      const declared = Number(upstream.headers.get('content-length'))
      if (Number.isFinite(declared) && declared > MAX_PREVIEW_BYTES) {
        await upstream.body?.cancel().catch(() => undefined)
        return refuse(res, 413, 'File too large to preview')
      }
      const bytes = Buffer.from(await upstream.arrayBuffer())
      if (bytes.byteLength > MAX_PREVIEW_BYTES) return refuse(res, 413, 'File too large to preview')

      const body = target.bridge ? Buffer.from(withSelectionBridge(new TextDecoder('utf-8').decode(bytes))) : bytes
      res.status(200).type('text/html; charset=utf-8').send(body)
    } catch (error) {
      debugLog('PREVIEW', `Preview failed: ${(error as Error).name}`)
      if (!res.headersSent) refuse(res, 500, 'Preview unavailable')
    }
  }
}

/**
 * The path and query of the request as the client sent them. Not `new URL(...)`: it resolves `..` and `.` segments before
 * anything can look at them, and the parser of the route refuses those segments itself.
 */
function rawLocation(req: Request): { pathname: string; query: URLSearchParams } {
  const url = req.originalUrl
  const at = url.indexOf('?')
  return at < 0
    ? { pathname: url, query: new URLSearchParams() }
    : { pathname: url.slice(0, at), query: new URLSearchParams(url.slice(at + 1)) }
}

function escapeHtml(value: string): string {
  return value
    .replace(/&/g, '&amp;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
}

/**
 * `GET /preview/exchange-tab/<scope>/<path>?owner=<id>`: the page that shows a preview in a tab of its own.
 *
 * The preview route refuses to be a page (`Sec-Fetch-Dest: document`), so a tab needs a page that frames it. This one
 * holds no file and no script: only a frame, with the sandbox of every preview, that points at the preview route. The
 * file is still fetched by that frame, with the identity of the caller. It is served under the policy of the app.
 */
export function createExchangePreviewTabHandler(): RequestHandler {
  return (req: Request, res: ExpressResponse): void => {
    res.set({ 'Cache-Control': 'no-store', 'X-Content-Type-Options': 'nosniff', 'Referrer-Policy': 'no-referrer' })
    const { pathname, query } = rawLocation(req)
    const target = parseExchangePreviewRequest(pathname, query, EXCHANGE_PREVIEW_TAB_PREFIX)
    if (!target) return refuse(res, 404, 'File not found')
    const filename = escapeHtml(target.path.split('/').pop() ?? target.path)
    const src = escapeHtml(exchangePreviewUrl(target.scope, target.ownerId, target.path))
    res
      .status(200)
      .type('text/html; charset=utf-8')
      .send(
        '<!doctype html><html><head><meta charset="utf-8">' +
          `<title>${filename}</title>` +
          '<style>html,body{margin:0;height:100%}iframe{border:0;width:100%;height:100%;display:block}</style>' +
          `</head><body><iframe sandbox="${EXCHANGE_PREVIEW_SANDBOX}" src="${src}" title="Preview of ${filename}"></iframe></body></html>`
      )
  }
}
