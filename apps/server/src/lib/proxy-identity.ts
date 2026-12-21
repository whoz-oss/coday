/**
 * Identity propagation for the reverse proxies (/api/agentos, /api/factory).
 *
 * `http-proxy-middleware` already forwards every incoming header. What it cannot
 * do on its own is derive the *caller identity* that the upstream services expect
 * in `X-External-User-Id`, nor prove that the request comes from this gateway.
 *
 * Rules:
 *  - Every client-sent identity header (`x-external-user-id`, `x-forwarded-email`,
 *    `cf-access-jwt-assertion`) and any client-sent `x-gateway-token` are removed:
 *    upstream only ever sees what this gateway decided.
 *  - `--auth` enabled: the identity resolved by Express (a verified Cloudflare Access
 *    JWT, or `x-forwarded-email` of the authenticating proxy) is set as
 *    `x-external-user-id`. If no identity can be resolved, nothing is set (fail closed).
 *  - `--auth` disabled: the static `AGENTOS_EXTERNAL_USERID` env var (or the wizard
 *    identity) is set when known; otherwise no identity is sent.
 *  - When an identity is set and a gateway token is configured, it is sent in
 *    `x-gateway-token`: AgentOS and Factory in `auth` mode read identity headers only
 *    from a request carrying it.
 */

export const EXTERNAL_USER_ID_HEADER = 'x-external-user-id'
export const FORWARDED_EMAIL_HEADER = 'x-forwarded-email'
export const CF_ACCESS_JWT_ASSERTION_HEADER = 'cf-access-jwt-assertion'
export const GATEWAY_TOKEN_HEADER = 'x-gateway-token'

/** Headers a client must never be able to pass through to AgentOS or Factory. */
const CLIENT_IDENTITY_HEADERS = [
  EXTERNAL_USER_ID_HEADER,
  FORWARDED_EMAIL_HEADER,
  CF_ACCESS_JWT_ASSERTION_HEADER,
  GATEWAY_TOKEN_HEADER,
] as const

export type ProxyIdentityAction = { action: 'set'; value: string } | { action: 'remove' }

export interface ProxyIdentityOptions {
  /** Whether `--auth` mode is active. */
  authEnabled: boolean
  /** Static identity from `AGENTOS_EXTERNAL_USERID` (or the wizard), used when auth is disabled. */
  envUserId?: string
  /** Resolves the authenticated username for the current request; may throw. */
  resolveUser: () => string
}

export function decideProxyIdentity(options: ProxyIdentityOptions): ProxyIdentityAction {
  const { authEnabled, envUserId, resolveUser } = options

  if (authEnabled) {
    try {
      const user = resolveUser()
      return user ? { action: 'set', value: user } : { action: 'remove' }
    } catch {
      return { action: 'remove' }
    }
  }

  return envUserId ? { action: 'set', value: envUserId } : { action: 'remove' }
}

/** Minimal shape of the outgoing proxy request (Node `ClientRequest`). */
export interface HeaderSettable {
  setHeader(name: string, value: string): unknown
  removeHeader(name: string): unknown
}

/**
 * Apply a [ProxyIdentityAction] to the outgoing proxy request.
 *
 * @param gatewayToken the shared secret proving to AgentOS / Factory that the identity comes from this gateway.
 */
export function applyProxyIdentity(
  proxyReq: HeaderSettable,
  decision: ProxyIdentityAction,
  gatewayToken?: string
): void {
  // Node header names are case-insensitive: removeHeader drops any client-sent variant.
  for (const header of CLIENT_IDENTITY_HEADERS) proxyReq.removeHeader(header)
  if (decision.action === 'set') {
    proxyReq.setHeader(EXTERNAL_USER_ID_HEADER, decision.value)
    if (gatewayToken) proxyReq.setHeader(GATEWAY_TOKEN_HEADER, gatewayToken)
  }
}
