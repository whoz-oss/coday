/**
 * Verification of Cloudflare Access JWTs (`Cf-Access-Jwt-Assertion` header).
 *
 * Any client can write this header. A deployment that is not behind Cloudflare Access, or whose origin can be
 * reached without going through it, receives whatever the caller put there. Its `email` claim is therefore an
 * identity only once the token is proven to come from the configured Cloudflare Access team, for the configured
 * application:
 *  - RS256 signature checked against the public keys of the team (`<issuer>/cdn-cgi/access/certs`),
 *  - `iss` equal to the team issuer, `aud` containing one of the configured application audiences,
 *  - `exp` in the future and `nbf` (when present) in the past, with a small clock skew.
 *
 * Opt-in: without `CODAY_CF_ACCESS_TEAM_DOMAIN` and `CODAY_CF_ACCESS_AUD` the header is never read. Setting only
 * one of them is a configuration error (the server refuses to start rather than silently trusting nothing or
 * everything).
 */

import { createPublicKey, verify as verifySignature, type JsonWebKey, type KeyObject } from 'node:crypto'
import { debugLog } from './log'

export const CF_ACCESS_JWT_HEADER = 'cf-access-jwt-assertion'

/** Tolerated clock difference with Cloudflare, in seconds. */
const CLOCK_SKEW_SECONDS = 60

export interface CfAccessConfig {
  /** `https://<team>.cloudflareaccess.com`, the exact `iss` of the tokens. */
  issuer: string
  /** Application Audience (AUD) tags accepted in `aud`. */
  audiences: string[]
}

/**
 * Reads the Cloudflare Access configuration from the environment.
 *
 * @returns the configuration, or `undefined` when Cloudflare Access is not configured (the header is then ignored).
 * @throws Error when the configuration is incomplete or the team domain is not a valid host.
 */
export function parseCfAccessConfig(env: NodeJS.ProcessEnv = process.env): CfAccessConfig | undefined {
  const team = env.CODAY_CF_ACCESS_TEAM_DOMAIN?.trim() ?? ''
  const audiences = (env.CODAY_CF_ACCESS_AUD ?? '')
    .split(',')
    .map((aud) => aud.trim())
    .filter((aud) => aud.length > 0)
  if (!team && audiences.length === 0) return undefined
  if (!team || audiences.length === 0) {
    throw new Error(
      'Cloudflare Access verification needs both CODAY_CF_ACCESS_TEAM_DOMAIN (e.g. myteam.cloudflareaccess.com) ' +
        'and CODAY_CF_ACCESS_AUD (the Application Audience tag). Set both, or neither to ignore Cf-Access-Jwt-Assertion.'
    )
  }
  return { issuer: issuerOf(team), audiences }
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

/** Downloads the JSON Web Key Set at [certsUrl]. */
export type KeyFetcher = (certsUrl: string) => Promise<JsonWebKey[]>

const fetchJwks: KeyFetcher = async (certsUrl) => {
  const response = await fetch(certsUrl, { signal: AbortSignal.timeout(5000) })
  if (!response.ok) throw new Error(`HTTP ${response.status}`)
  const body = (await response.json()) as { keys?: unknown }
  return Array.isArray(body.keys) ? (body.keys as JsonWebKey[]) : []
}

export interface CfAccessVerifier {
  /** The `email` claim of [token] when it is a valid token of the configured team and application, else null. */
  verify(token: string): Promise<string | null>
}

export interface CfAccessVerifierOptions {
  fetchKeys?: KeyFetcher
  /** Current time in milliseconds. */
  now?: () => number
  /** How long downloaded keys are used before being downloaded again. */
  cacheTtlMs?: number
  /** Minimum delay between two downloads (unknown `kid`, failures): a forged `kid` cannot hammer Cloudflare. */
  minRefreshIntervalMs?: number
}

export function createCfAccessVerifier(
  config: CfAccessConfig,
  options: CfAccessVerifierOptions = {}
): CfAccessVerifier {
  const fetchKeys = options.fetchKeys ?? fetchJwks
  const now = options.now ?? Date.now
  const cacheTtlMs = options.cacheTtlMs ?? 60 * 60 * 1000
  const minRefreshIntervalMs = options.minRefreshIntervalMs ?? 30 * 1000
  const certsUrl = `${config.issuer}/cdn-cgi/access/certs`

  let keys = new Map<string, KeyObject>()
  let fetchedAt = Number.NEGATIVE_INFINITY
  let lastAttempt = Number.NEGATIVE_INFINITY
  let inFlight: Promise<void> | null = null

  const refresh = (): Promise<void> => {
    lastAttempt = now()
    const pending = fetchKeys(certsUrl)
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
        keys = next
        fetchedAt = now()
      })
      .catch((error: unknown) => {
        debugLog('AUTH', `Cloudflare Access keys could not be downloaded from ${certsUrl}: ${String(error)}`)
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
        // Only the algorithm Cloudflare Access signs with: never `none`, never an HMAC keyed by a public key.
        const kid = header['kid']
        if (header['alg'] !== 'RS256' || typeof kid !== 'string') return null

        const key = await keyFor(kid)
        if (!key) return null
        const signed = Buffer.from(`${encodedHeader}.${encodedClaims}`)
        if (!verifySignature('sha256', signed, key, Buffer.from(encodedSignature, 'base64url'))) return null

        if (claims['iss'] !== config.issuer) return null
        const audiences: unknown[] = Array.isArray(claims['aud']) ? claims['aud'] : [claims['aud']]
        if (!audiences.some((aud) => typeof aud === 'string' && config.audiences.includes(aud))) return null
        const nowSeconds = now() / 1000
        const exp = claims['exp']
        if (typeof exp !== 'number' || exp + CLOCK_SKEW_SECONDS < nowSeconds) return null
        const nbf = claims['nbf']
        if (nbf !== undefined && (typeof nbf !== 'number' || nbf - CLOCK_SKEW_SECONDS > nowSeconds)) return null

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
