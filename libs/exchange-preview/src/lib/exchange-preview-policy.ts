/**
 * The policy of the page that shows an exchange file, shared by the server (which sends it) and the tests that check
 * what a browser does under it. Framework-free.
 *
 * The file is authored by users and agents and is shown with its own scripts, so it is served on a dedicated route, in
 * an opaque origin (`sandbox` without `allow-same-origin`), and it may not send anything out: no `connect-src` (so
 * `default-src 'none'` applies to `fetch`, `XMLHttpRequest`, `WebSocket` and `EventSource`), no external stylesheet, image
 * or font, no form submission, no `<base>`. Only inline script and style, and `data:` / `blob:` media, are allowed: a
 * report carries what it shows.
 */

/** The `sandbox` attribute of every frame that shows a preview. Never `allow-same-origin` nor `allow-top-navigation`. */
export const EXCHANGE_PREVIEW_SANDBOX = 'allow-scripts allow-popups'

export const EXCHANGE_PREVIEW_CSP = [
  `sandbox ${EXCHANGE_PREVIEW_SANDBOX}`,
  "default-src 'none'",
  "script-src 'unsafe-inline'",
  "style-src 'unsafe-inline'",
  'img-src data: blob:',
  'font-src data:',
  'media-src data: blob:',
  "form-action 'none'",
  "base-uri 'none'",
  "frame-ancestors 'self'",
].join('; ')

/** Headers of every response of the preview route, errors included. */
export const EXCHANGE_PREVIEW_HEADERS: Readonly<Record<string, string>> = {
  'Content-Security-Policy': EXCHANGE_PREVIEW_CSP,
  'X-Content-Type-Options': 'nosniff',
  'Cache-Control': 'no-store',
  'Cross-Origin-Resource-Policy': 'same-origin',
  'Referrer-Policy': 'no-referrer',
}
