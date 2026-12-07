import type { RequestHandler } from 'express'

/**
 * Content Security Policy of every response of Coday web: the safety net behind the Markdown renderer.
 *
 * An agent that read a prompt injection can try to leak what it read through a resource the browser fetches on its
 * own: an image in an answer, a CSS background, a `fetch` in an HTML file of the case exchange (its preview runs
 * scripts in a sandbox, which isolates it from Coday but not from the Internet). The renderer strips those it sees;
 * this policy blocks the rest, in every view, whatever renders it.
 *
 * Targeted on purpose: no `default-src` nor `script-src`, which would break Angular, its inline styles and the fonts.
 * Only the directives an exfiltration goes through are set.
 */
export const CSP_DIRECTIVES: readonly string[] = [
  // Gravatar: the avatar of the user (gravatar.utils.ts), the one external image the app shows by itself.
  "img-src 'self' data: blob: https://gravatar.com",
  "media-src 'self' blob:",
  "connect-src 'self'",
  // The PDF preview is a blob: iframe; a srcdoc iframe (HTML preview) inherits this policy.
  "frame-src 'self' blob:",
  "object-src 'none'",
  "base-uri 'self'",
  "form-action 'self'",
]

export interface CspOptions {
  /** `true` sends `Content-Security-Policy` (blocking), otherwise `Content-Security-Policy-Report-Only`. */
  enforce: boolean
  /** Development: the HMR WebSocket of the Angular dev servers must stay reachable. */
  development: boolean
}

export function cspOptionsFromEnv(env: NodeJS.ProcessEnv = process.env): CspOptions {
  return { enforce: env['CODAY_CSP_ENFORCE'] === 'true', development: env['BUILD_ENV'] === 'development' }
}

export function buildCsp({ development }: Pick<CspOptions, 'development'>): string {
  return CSP_DIRECTIVES.map((directive) =>
    development && directive.startsWith('connect-src') ? `${directive} ws: wss:` : directive
  ).join('; ')
}

export function cspHeaderName({ enforce }: Pick<CspOptions, 'enforce'>): string {
  return enforce ? 'Content-Security-Policy' : 'Content-Security-Policy-Report-Only'
}

/**
 * Sets the policy on every response, the proxied ones and index.html included: mount it FIRST. Report-Only by
 * default: the violations show in the browser console without breaking anything, until `CODAY_CSP_ENFORCE=true`.
 */
export function contentSecurityPolicy(options: CspOptions = cspOptionsFromEnv()): RequestHandler {
  const name = cspHeaderName(options)
  const value = buildCsp(options)
  return (_req, res, next) => {
    res.setHeader(name, value)
    next()
  }
}
