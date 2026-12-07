import { ExchangeFileEntryScopeEnum } from '@whoz-oss/agentos-api-client'
import { ExchangeFileRef } from './exchange-state.service'

const CASE_PREFIX = 'case:'
const NAMESPACE_PREFIX = 'namespace:'

/** Any URL scheme (`https:`, `mailto:`, ...). */
const SCHEME = /^[a-z][a-z0-9+.-]*:/i

/**
 * The exchange file a Markdown link target names, or null when the target is not an exchange file link.
 *
 * `case:<path>` / `namespace:<path>` name their scope; a bare relative path names the case (the default working
 * surface). Anything with another scheme, or starting with `/` (so `//` too), `#` or `?`, is not an exchange link.
 *
 * Returns `{ ref: null }` for a target that looks like an exchange link but is unusable (empty path, a `..` segment,
 * undecodable): it must be shown as text, never opened nor sent to the server.
 *
 * No Angular here, so that the Markdown renderer can use it.
 */
export function parseExchangeFileLink(href: string): { ref: ExchangeFileRef | null } | null {
  const target = href.trim()
  if (!target) return null

  let scope: ExchangeFileEntryScopeEnum = ExchangeFileEntryScopeEnum.CASE
  let rest = target
  if (target.startsWith(CASE_PREFIX)) {
    rest = target.slice(CASE_PREFIX.length)
  } else if (target.startsWith(NAMESPACE_PREFIX)) {
    scope = ExchangeFileEntryScopeEnum.NAMESPACE
    rest = target.slice(NAMESPACE_PREFIX.length)
  } else if (SCHEME.test(target) || /^[/#?]/.test(target)) {
    return null
  }

  // The fragment and the query are not part of the file path.
  const encoded = rest.split(/[#?]/, 1)[0] ?? ''
  let decoded: string
  try {
    decoded = decodeURIComponent(encoded)
  } catch {
    return { ref: null }
  }
  // Same normalisation as `exchange-written-files.ts`: path relative to the scope root.
  const path = decoded.replace(/^(\.?\/)+/, '')
  if (!path || path.split('/').includes('..')) return { ref: null }
  return { ref: { scope, path } }
}
