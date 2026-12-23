/**
 * Verification of signed identity tokens (JWT) that an upstream gateway puts on a request.
 *
 * Two sources are supported, both opt-in:
 *  - Cloudflare Access: the `Cf-Access-Jwt-Assertion` header (`CODAY_CF_ACCESS_TEAM_DOMAIN`, `CODAY_CF_ACCESS_AUD`),
 *  - an OIDC ID token in `Authorization: Bearer <id_token>`, as passed by oauth2-proxy with
 *    `OAUTH2_PROXY_PASS_AUTHORIZATION_HEADER=true` (`CODAY_OIDC_ISSUER`, `CODAY_OIDC_AUDIENCE`, `CODAY_OIDC_JWKS_URL`).
 *
 * Any client can write these headers, as well as `x-forwarded-email`. A deployment that can be reached without going
 * through the gateway receives whatever the caller put there. The `email` claim is therefore an identity only once
 * the token is proven to come from the configured issuer, for the configured application:
 *  - RS256 signature checked against the public keys published at the JWKS URL,
 *  - `iss` equal to one of the accepted issuers, `aud` containing one of the configured audiences,
 *  - `email_verified` equal to `true` when the source requires it (OIDC),
 *  - `exp` in the future and `nbf` (when present) in the past, with a small clock skew.
 *
 * Setting only part of the variables of a source is a configuration error (the server refuses to start rather than
 * silently trusting nothing or everything).
 */

import { createPublicKey, verify as verifySignature, type JsonWebKey, type KeyObject } from 'node:crypto'
import { debugLog } from './log'

/** Tolerated clock difference with the issuer, in seconds. */
const CLOCK_SKEW_SECONDS = 60

const GOOGLE_ISSUER = 'https://accounts.google.com'
/** Google signs ID tokens with `iss` either with or without the scheme. */
const GOOGLE_ISSUERS = [GOOGLE_ISSUER, 'accounts.google.com']
const GOOGLE_JWKS_URL = 'https://www.googleapis.com/oauth2/v3/certs'

export interface IdentityTokenConfig {
  /** Name for logs, e.g. 'Cloudflare Access' or 'OIDC'. */
  label: string
  /** Exact `iss` values accepted. */
  issuers: string[]
  /** `aud` must contain one of these. */
  audiences: string[]
  /** Where the public keys of the issuer are published. */
  jwksUrl: string
  /** Where the token is read: the raw header value, or the Bearer of Authorization. */
  source: 'cf-access-jwt-assertion' | 'authorization-bearer'
  /** When true, the claim `email_verified` must be exactly `true`. */
  requireVerifiedEmail: boolean
}

/**
 * Reads the Cloudflare Access configuration from the environment.
 *
 * @returns the configuration, or `undefined` when Cloudflare Access is not configured (the header is then ignored).
 * @throws Error when the configuration is incomplete or the team domain is not a valid host.
 */
export function parseCfAccessConfig(env: NodeJS.ProcessEnv = process.env): IdentityTokenConfig | undefined {
  const team = env.CODAY_CF_ACCESS_TEAM_DOMAIN?.trim() ?? ''
  const audiences = splitList(env.CODAY_CF_ACCESS_AUD)
  if (!team && audiences.length === 0) return undefined
  if (!team || audiences.length === 0) {
    throw new Error(
      'Cloudflare Access verification needs both CODAY_CF_ACCESS_TEAM_DOMAIN (e.g. myteam.cloudflareaccess.com) ' +
        'and CODAY_CF_ACCESS_AUD (the Application Audience tag). Set both, or neither to ignore Cf-Access-Jwt-Assertion.'
    )
  }
  const issuer = issuerOf(team)
  return {
    label: 'Cloudflare Access',
    issuers: [issuer],
    audiences,
    jwksUrl: `${issuer}/cdn-cgi/access/certs`,
    source: 'cf-access-jwt-assertion',
    requireVerifiedEmail: false,
  }
}

/**
 * Reads the OIDC ID token configuration from the environment.
 *
 * For Google (`https://accounts.google.com`) the JWKS URL defaults to Google's. For any other issuer
 * `CODAY_OIDC_JWKS_URL` is required: there is no OIDC discovery.
 *
 * @returns the configuration, or `undefined` when OIDC is not configured (the Authorization header is then not read).
 * @throws Error when the configuration is incomplete or a URL is not a valid https URL.
 */
export function parseOidcConfig(env: NodeJS.ProcessEnv = process.env): IdentityTokenConfig | undefined {
  const rawIssuer = env.CODAY_OIDC_ISSUER?.trim() ?? ''
  const audiences = splitList(env.CODAY_OIDC_AUDIENCE)
  const rawJwksUrl = env.CODAY_OIDC_JWKS_URL?.trim() ?? ''
  if (!rawIssuer && audiences.length === 0 && !rawJwksUrl) return undefined
  if (!rawIssuer) throw new Error(missingOidcVariable('CODAY_OIDC_ISSUER'))
  if (audiences.length === 0) throw new Error(missingOidcVariable('CODAY_OIDC_AUDIENCE'))

  const issuer = httpsUrl('CODAY_OIDC_ISSUER', rawIssuer)
  const isGoogle = issuer === GOOGLE_ISSUER
  const jwksUrl = rawJwksUrl ? httpsUrl('CODAY_OIDC_JWKS_URL', rawJwksUrl) : isGoogle ? GOOGLE_JWKS_URL : undefined
  if (!jwksUrl) {
    throw new Error(
      `CODAY_OIDC_JWKS_URL is required for the issuer ${issuer}: Coday does not use OIDC discovery. ` +
        'Set it to the https URL of the issuer key set (jwks_uri).'
    )
  }
  return {
    label: 'OIDC',
    issuers: isGoogle ? GOOGLE_ISSUERS : [issuer],
    audiences,
    jwksUrl,
    source: 'authorization-bearer',
    requireVerifiedEmail: true,
  }
}

function missingOidcVariable(name: string): string {
  return (
    `${name} is missing: OIDC verification needs both CODAY_OIDC_ISSUER (e.g. https://accounts.google.com) and ` +
    'CODAY_OIDC_AUDIENCE (the OAuth client id). Set both, or neither to ignore the Authorization header.'
  )
}

function splitList(value: string | undefined): string[] {
  return (value ?? '')
    .split(',')
    .map((item) => item.trim())
    .filter((item) => item.length > 0)
}

/** Validates an https URL without credentials, query or fragment, and drops any trailing slash. */
function httpsUrl(variable: string, value: string): string {
  const invalid = new Error(
    `Invalid ${variable}: "${value}". Expected an https URL such as https://accounts.google.com.`
  )
  let url: URL
  try {
    url = new URL(value)
  } catch {
    throw invalid
  }
  if (url.protocol !== 'https:' || !url.hostname || url.username || url.search || url.hash) throw invalid
  return `${url.origin}${url.pathname}`.replace(/\/+$/, '')
}

function issuerOf(team: string): string {
  const invalid = new Error(
    `Invalid CODAY_CF_ACCESS_TEAM_DOMAIN: "${team}". Expected a host such as myteam.cloudflareaccess.com.`
  )
  let url: URL
  try {
    url = new URL(/^[a-z][a-z0-9+.-]*:\/\//i.test(team) ? team : `https://${team}`)
  } catch {
    throw invalid
  }
  if (url.protocol !== 'https:' || !url.hostname || url.pathname !== '/' || url.search || url.username) throw invalid
  return `https://${url.host}`
}

/**
 * The token of a request according to [config].source, or undefined when the request carries none.
 * A header given several times (array) is ignored, like a missing one.
 */
export function extractToken(
  config: Pick<IdentityTokenConfig, 'source'>,
  headers: Record<string, string | string[] | undefined>
): string | undefined {
  const value = headers[config.source === 'authorization-bearer' ? 'authorization' : config.source]
  if (typeof value !== 'string') return undefined
  const token =
    config.source === 'authorization-bearer' ? /^bearer\s+(\S.*)$/i.exec(value.trim())?.[1]?.trim() : value.trim()
  return token ? token : undefined
}

/**
 * Whether [token] is a JWT whose `iss` claim is one of the issuers of [config]. Only the payload is decoded, the
 * signature is NOT checked: this is for deciding to drop a credential (an ID token of our issuer must never be
 * forwarded upstream, valid or not), never to trust one. Never throws: anything that is not a JWT with a string
 * `iss` is false.
 */
export function isIssuedBy(config: Pick<IdentityTokenConfig, 'issuers'>, token: string): boolean {
  const parts = token.trim().split('.')
  if (parts.length !== 3) return false
  const iss = decodeSegment(parts[1] as string)?.['iss']
  return typeof iss === 'string' && config.issuers.includes(iss)
}

/** Downloads the JSON Web Key Set at [jwksUrl]. */
export type KeyFetcher = (jwksUrl: string) => Promise<JsonWebKey[]>

const fetchJwks: KeyFetcher = async (jwksUrl) => {
  const response = await fetch(jwksUrl, { signal: AbortSignal.timeout(5000) })
  if (!response.ok) throw new Error(`HTTP ${response.status}`)
  const body = (await response.json()) as { keys?: unknown }
  return Array.isArray(body.keys) ? (body.keys as JsonWebKey[]) : []
}

export interface IdentityTokenVerifier {
  /** The `email` claim of [token] when it is a valid token of the configured issuer and application, else null. */
  verify(token: string): Promise<string | null>
}

export interface IdentityTokenVerifierOptions {
  fetchKeys?: KeyFetcher
  /** Current time in milliseconds. */
  now?: () => number
  /** How long downloaded keys are used before being downloaded again. */
  cacheTtlMs?: number
  /** Minimum delay between two downloads (unknown `kid`, failures): a forged `kid` cannot hammer the issuer. */
  minRefreshIntervalMs?: number
}

export function createIdentityTokenVerifier(
  config: IdentityTokenConfig,
  options: IdentityTokenVerifierOptions = {}
): IdentityTokenVerifier {
  const fetchKeys = options.fetchKeys ?? fetchJwks
  const now = options.now ?? Date.now
  const cacheTtlMs = options.cacheTtlMs ?? 60 * 60 * 1000
  const minRefreshIntervalMs = options.minRefreshIntervalMs ?? 30 * 1000
  const { jwksUrl } = config

  let keys = new Map<string, KeyObject>()
  let fetchedAt = Number.NEGATIVE_INFINITY
  let lastAttempt = Number.NEGATIVE_INFINITY
  let inFlight: Promise<void> | null = null

  const refresh = (): Promise<void> => {
    lastAttempt = now()
    const pending = fetchKeys(jwksUrl)
      .then((jwks) => {
        const next = new Map<string, KeyObject>()
        for (const jwk of jwks) {
          if (typeof jwk.kid !== 'string' || jwk.kty !== 'RSA') continue
          try {
            next.set(jwk.kid, createPublicKey({ key: jwk, format: 'jwk' }))
          } catch {
            // An unusable key is skipped; the others stay valid.
          }
        }
        // An empty or unusable key set (outage, misconfigured endpoint) must not wipe keys that work: keep them and
        // do not mark them fresh, so the next allowed attempt tries again.
        if (next.size === 0) {
          debugLog('AUTH', `${config.label} keys from ${jwksUrl} are empty or unusable, keeping the previous keys`)
          return
        }
        keys = next
        fetchedAt = now()
      })
      .catch((error: unknown) => {
        debugLog('AUTH', `${config.label} keys could not be downloaded from ${jwksUrl}: ${String(error)}`)
      })
      .finally(() => {
        inFlight = null
      })
    inFlight = pending
    return pending
  }

  const keyFor = async (kid: string): Promise<KeyObject | undefined> => {
    if (inFlight) {
      await inFlight
    } else if ((now() - fetchedAt > cacheTtlMs || !keys.has(kid)) && now() - lastAttempt >= minRefreshIntervalMs) {
      await refresh()
    }
    return keys.get(kid)
  }

  return {
    async verify(token: string): Promise<string | null> {
      try {
        const parts = token.trim().split('.')
        if (parts.length !== 3) return null
        const [encodedHeader, encodedClaims, encodedSignature] = parts as [string, string, string]
        const header = decodeSegment(encodedHeader)
        const claims = decodeSegment(encodedClaims)
        if (!header || !claims) return null
        // Only the algorithm these issuers sign with: never `none`, never an HMAC keyed by a public key.
        const kid = header['kid']
        if (header['alg'] !== 'RS256' || typeof kid !== 'string') return null

        const key = await keyFor(kid)
        if (!key) return null
        const signed = Buffer.from(`${encodedHeader}.${encodedClaims}`)
        if (!verifySignature('sha256', signed, key, Buffer.from(encodedSignature, 'base64url'))) return null

        const iss = claims['iss']
        if (typeof iss !== 'string' || !config.issuers.includes(iss)) return null
        const audiences: unknown[] = Array.isArray(claims['aud']) ? claims['aud'] : [claims['aud']]
        if (!audiences.some((aud) => typeof aud === 'string' && config.audiences.includes(aud))) return null
        const nowSeconds = now() / 1000
        const exp = claims['exp']
        if (typeof exp !== 'number' || exp + CLOCK_SKEW_SECONDS < nowSeconds) return null
        const nbf = claims['nbf']
        if (nbf !== undefined && (typeof nbf !== 'number' || nbf - CLOCK_SKEW_SECONDS > nowSeconds)) return null
        if (config.requireVerifiedEmail && claims['email_verified'] !== true) return null

        const email = claims['email']
        return typeof email === 'string' && email.length > 0 ? email : null
      } catch {
        return null
      }
    },
  }
}

function decodeSegment(segment: string): Record<string, unknown> | null {
  try {
    const value: unknown = JSON.parse(Buffer.from(segment, 'base64url').toString('utf8'))
    return value !== null && typeof value === 'object' && !Array.isArray(value)
      ? (value as Record<string, unknown>)
      : null
  } catch {
    return null
  }
}
