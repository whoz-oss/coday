/**
 * What the client reads from the server once, before it starts (`GET /api/config/client`, served by the Coday server
 * itself, public and read-only): nothing secret, only what the client needs to render safely.
 */
export interface ClientConfig {
  /** Hosts whose remote images the markdown of the app may show: exact hosts, or `*.` suffixes. */
  trustedImageHosts: readonly string[]
}

export const CLIENT_CONFIG_PATH = '/api/config/client'

/** What is used when the server cannot be asked or answers something else: no remote image is trusted. */
export const DEFAULT_CLIENT_CONFIG: ClientConfig = { trustedImageHosts: [] }

/** How long the start of the app waits for the configuration: it must never block it. */
export const CLIENT_CONFIG_TIMEOUT_MS = 3_000

/**
 * Reads the client configuration from the server, once. Never rejects and never waits longer than [timeoutMs]: any
 * failure, and any answer that is not the expected shape, gives the default (nothing trusted). Entries that are not
 * strings are dropped.
 */
export async function loadClientConfig(
  fetchImpl: typeof fetch = fetch,
  timeoutMs: number = CLIENT_CONFIG_TIMEOUT_MS
): Promise<ClientConfig> {
  const abort = new AbortController()
  const timer = setTimeout(() => abort.abort(), timeoutMs)
  try {
    const response = await fetchImpl(CLIENT_CONFIG_PATH, {
      headers: { Accept: 'application/json' },
      signal: abort.signal,
    })
    if (!response.ok) return DEFAULT_CLIENT_CONFIG
    const body = (await response.json()) as { trustedImageHosts?: unknown } | null
    const hosts = Array.isArray(body?.trustedImageHosts) ? body.trustedImageHosts : []
    return { trustedImageHosts: hosts.filter((host): host is string => typeof host === 'string') }
  } catch {
    return DEFAULT_CLIENT_CONFIG
  } finally {
    clearTimeout(timer)
  }
}
