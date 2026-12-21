/**
 * Resolves the authenticated username from an incoming HTTP request.
 *
 * Resolution order when `--auth` is enabled:
 *  1. The `email` of a `Cf-Access-Jwt-Assertion` JWT, only when Cloudflare Access verification is configured and
 *     the token passed it (see ./cloudflare-access.ts). The caller passes the verified email: the raw header is
 *     never decoded here, since any client can write it.
 *  2. `x-forwarded-email` header — set by the upstream authenticating proxy (e.g. oauth2-proxy).
 *  3. Throws an error if neither source yields a valid email.
 *
 * When `--auth` is NOT enabled (local / development mode), the OS username is
 * returned directly.
 */

import * as os from 'node:os'

const EMAIL_HEADER = 'x-forwarded-email'

/**
 * Resolve the username for an incoming Express request.
 *
 * @param headers         - HTTP request headers (lowercased by Express).
 * @param authEnabled     - Whether `--auth` mode is active.
 * @param verifiedCfEmail - Email of a Cloudflare Access JWT whose signature, issuer, audience and expiry were
 *                          verified, if any.
 * @returns The resolved username.
 * @throws Error if `authEnabled` is true and no valid identity can be found.
 */
export function resolveUsername(
  headers: Record<string, string | string[] | undefined>,
  authEnabled: boolean,
  verifiedCfEmail?: string | null
): string {
  if (!authEnabled) {
    return os.userInfo().username
  }

  // 1. Verified Cloudflare Access JWT
  if (verifiedCfEmail) return verifiedCfEmail

  // 2. Upstream authenticating proxy header
  const fwdEmail = headers[EMAIL_HEADER]
  if (typeof fwdEmail === 'string' && fwdEmail.length > 0) return fwdEmail

  // 3. No valid identity found
  throw new Error(
    'Authentication required but no valid identity header found. ' +
      'Expected an x-forwarded-email header from the upstream auth proxy, or a verified ' +
      'Cf-Access-Jwt-Assertion JWT (Cloudflare Access, see CODAY_CF_ACCESS_TEAM_DOMAIN / CODAY_CF_ACCESS_AUD).'
  )
}
