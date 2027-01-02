import type { NextFunction, Request, RequestHandler, Response } from 'express'
import { EXCHANGE_PREVIEW_HEADERS, isExchangePreviewPath } from '@whoz-oss/exchange-preview'
import { contentSecurityPolicy } from './content-security-policy'
import { parseTrustedImageHosts } from './trusted-image-hosts'

/**
 * Security headers of every response of the server, mounted first so that nothing answers without them.
 *
 * The web app gets its Content-Security-Policy (see ./content-security-policy.ts). The responses of the exchange preview
 * route get the policy of a preview instead (see `exchange-preview.ts`), set here as well so that an error raised by any
 * later middleware still carries it: the preview page and the app page must never share a policy, since two policies
 * on one response would both apply.
 */

export interface SecurityConfig {
  /** Hosts whose remote images are trusted (already validated), also served to the client. */
  trustedImageHosts: readonly string[]
  /** Development mode: the dev servers of the Angular apps sit behind this server. */
  development: boolean
  /** Send the policy as `Content-Security-Policy-Report-Only`: violations show in the console, nothing is blocked. */
  reportOnly: boolean
  /** The entries of `CODAY_TRUSTED_IMAGE_HOSTS` that were dropped, to be reported. */
  rejectedImageHosts: readonly string[]
}

/** Reads `CODAY_TRUSTED_IMAGE_HOSTS`, `CODAY_CSP_REPORT_ONLY` and `BUILD_ENV`. */
export function securityConfigFromEnv(env: NodeJS.ProcessEnv = process.env): SecurityConfig {
  const { hosts, rejected } = parseTrustedImageHosts(env['CODAY_TRUSTED_IMAGE_HOSTS'])
  const reportOnly = ['true', '1'].includes((env['CODAY_CSP_REPORT_ONLY'] ?? '').trim().toLowerCase())
  return {
    trustedImageHosts: hosts,
    development: env['BUILD_ENV'] === 'development',
    reportOnly,
    rejectedImageHosts: rejected,
  }
}

export function createSecurityHeaders(config: SecurityConfig): RequestHandler {
  const appHeader = config.reportOnly ? 'Content-Security-Policy-Report-Only' : 'Content-Security-Policy'
  const appPolicy = contentSecurityPolicy(config)
  return (req: Request, res: Response, next: NextFunction): void => {
    // The preview is always enforced: report-only mode is about the policy of the app.
    if (isExchangePreviewPath(req.path)) res.set(EXCHANGE_PREVIEW_HEADERS)
    else res.setHeader(appHeader, appPolicy)
    next()
  }
}
