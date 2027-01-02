import { DomSanitizer, SafeResourceUrl } from '@angular/platform-browser'
import { EXCHANGE_PREVIEW_SANDBOX, parseExchangePreviewRequest, sameOriginPreviewUrl } from '@whoz-oss/exchange-preview'

/**
 * The frames that show an exchange file, and what Angular is told to trust for them.
 *
 * An HTML file is shown in an iframe whose `src` is the preview route of the server (`/preview/exchange/...`), which
 * serves it under its own policy (see `@whoz-oss/exchange-preview`): the frame is sandboxed without `allow-same-origin`,
 * so the page runs in an opaque origin with no access to the cookies, storage or DOM of the app, and the policy keeps
 * it from sending anything out. Angular treats `iframe[src]` as a resource URL and refuses a plain string, so the URL
 * is trusted explicitly, after the guard below.
 */

/** The `sandbox` of every frame of an HTML preview (the templates write it as a static attribute: Angular forbids binding it). */
export const HTML_PREVIEW_SANDBOX = EXCHANGE_PREVIEW_SANDBOX

/**
 * Lets the URL of a preview be the `src` of an iframe. Only a same-origin, well-formed `/preview/exchange/<scope>/<id>/
 * <file>` URL gets trusted, the way only a `blob:` URL does for a PDF (see `trustPdfBlobUrl`): any other URL (another
 * origin, another path of this origin, an odd owner id or path, `blob:`, `data:`, `javascript:`, a URL that only looks
 * like one until it is normalised) gets none, and the frame stays empty. HTML never goes to a frame through any other
 * door.
 *
 * SECURITY INVARIANT: this is acceptable ONLY for a frame that carries the static `sandbox="allow-scripts allow-popups"`
 * WITHOUT `allow-same-origin`. Never use the result anywhere else, and never add `allow-same-origin` or
 * `allow-top-navigation` to the sandbox of a frame fed by it.
 *
 * @param origin the origin of the app (`location.origin`).
 * @returns the trusted URL, normalised, or null.
 */
export function trustPreviewUrl(sanitizer: DomSanitizer, url: string | null, origin: string): SafeResourceUrl | null {
  if (!url) return null
  const normalized = sameOriginPreviewUrl(url, origin)
  if (!normalized) return null
  const { pathname, searchParams } = new URL(normalized, origin)
  if (!parseExchangePreviewRequest(pathname, searchParams)) return null
  return sanitizer.bypassSecurityTrustResourceUrl(normalized)
}

/**
 * Lets the object URL of a PDF be the `src` of an iframe, which Angular otherwise refuses (resource URL context).
 *
 * This iframe carries NO `sandbox` attribute: browsers do not run their built-in PDF viewer inside a sandboxed frame
 * (it stays blank). That is acceptable because what loads is a `blob:` URL created by this app from the bytes of the
 * download endpoint, typed `application/pdf` (see `ensurePdfBlob`), and rendered by the browser's PDF viewer, never
 * parsed as HTML. Hence the guard: anything that is not a `blob:` URL gets no trusted URL (null, so the frame stays
 * empty), and this must never be used for HTML (HTML goes through `trustPreviewUrl` only).
 */
export function trustPdfBlobUrl(sanitizer: DomSanitizer, url: string | null): SafeResourceUrl | null {
  if (!url?.startsWith('blob:')) return null
  return sanitizer.bypassSecurityTrustResourceUrl(url)
}
