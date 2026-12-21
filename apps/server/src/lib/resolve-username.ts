/**
 * Resolves the authenticated username from an incoming HTTP request.
 *
 * Resolution order when `--auth` is enabled:
 *  1. The `email` of a signed identity token (Cloudflare Access `Cf-Access-Jwt-Assertion`, or the OIDC ID token that
 *     oauth2-proxy passes in `Authorization: Bearer`), only when a verifier is configured and the token passed it
 *     (see ./identity-token.ts). The caller passes the verified email: the raw headers are never decoded here, since
 *     any client can write them.
 *  2. `x-forwarded-email` header — set by the upstream authenticating proxy (e.g. oauth2-proxy). It is read ONLY when
 *     no identity token verifier is configured: any client that can reach the server can write this header, so as
 *     soon as a verifier is configured it is never read.
 *  3. Throws an error if neither source yields a valid email.
 *
 * When `--auth` is NOT enabled (local / development mode), the OS username is
 * returned directly.
 */

import * as os from 'node:os'

const EMAIL_HEADER = 'x-forwarded-email'

export interface ResolvedIdentity {
  /** Email of an identity token whose signature, issuer, audience and expiry were verified, if any. */
  verifiedEmail?: string | null
  /** Whether `x-forwarded-email` may be read: true only when no identity token verifier is configured. */
  trustForwardedEmail: boolean
}

/**
 * Resolve the username for an incoming Express request.
 *
 * @param headers     - HTTP request headers (lowercased by Express).
 * @param authEnabled - Whether `--auth` mode is active.
 * @param identity    - What the server established about the request's caller.
 * @returns The resolved username.
 * @throws Error if `authEnabled` is true and no valid identity can be found.
 */
export function resolveUsername(
  headers: Record<string, string | string[] | undefined>,
  authEnabled: boolean,
  identity: ResolvedIdentity
): string {
  if (!authEnabled) {
    return os.userInfo().username
  }

  // 1. Verified signed identity token
  if (identity.verifiedEmail) return identity.verifiedEmail

  // 2. Upstream authenticating proxy header, only when nothing can verify the caller
  if (identity.trustForwardedEmail) {
    const fwdEmail = headers[EMAIL_HEADER]
    if (typeof fwdEmail === 'string' && fwdEmail.length > 0) return fwdEmail
  }

  // 3. No valid identity found
  throw new Error(
    identity.trustForwardedEmail
      ? 'Authentication required but no valid identity header found. ' +
        'Expected an x-forwarded-email header from the upstream auth proxy.'
      : 'Authentication required but no valid identity header found. ' +
        'An identity token verifier is configured (Cloudflare Access and/or OIDC), so x-forwarded-email is ignored: ' +
        'expected a valid Cf-Access-Jwt-Assertion JWT or an OIDC ID token in Authorization: Bearer.'
  )
}
