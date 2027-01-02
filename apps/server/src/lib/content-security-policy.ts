/**
 * The Content-Security-Policy of the web app (the client, the factory cockpit, the wizard), as a pure function: the
 * server sends it, and the tests build the same string.
 *
 * The policy is `'self'` only, plus what the app is known to need (each is an exception, and is written here):
 * - `style-src 'unsafe-inline'`: Angular and the CDK set element styles and component `<style>` blocks at runtime, and
 *   the build inlines the CSS of the fonts.
 * - Google Fonts (`fonts.googleapis.com` for the stylesheets, `fonts.gstatic.com` for the font files): the skins load
 *   their fonts from there, for now.
 * - `img-src data: blob:`: thumbnails and previews are object URLs.
 * - `img-src` Gravatar: the UI itself asks it for the avatar of a member (by hash of the email), and shows initials when
 *   it has none. `*.gravatar.com` covers the hosts it may answer from. It is not a markdown image: those only load from
 *   the trusted hosts below.
 * - `media-src blob:`: a voice message is played from an object URL.
 * - `frame-src blob:`: the PDF preview is an object URL in a frame, only ever fed a `blob:` URL of a PDF the client made
 *   itself. An HTML file is shown through the same-origin preview route, which `'self'` covers.
 * - development only: `'unsafe-eval'` and `ws:` for the hot reload of the Angular dev servers.
 *
 * `img-src` ends with the hosts the deployment trusts (`CODAY_TRUSTED_IMAGE_HOSTS`): the same list decides which remote
 * images of a rendered markdown load (see the client), so the two lines of defence agree.
 */

/** Where the UI loads member avatars from (see `gravatar.utils.ts` of the client). */
export const AVATAR_IMAGE_SOURCES: readonly string[] = ['https://gravatar.com', 'https://*.gravatar.com']

export interface ContentSecurityPolicyOptions {
  /** Hosts whose remote images are trusted (already validated): exact hosts, or `*.` suffixes. */
  trustedImageHosts: readonly string[]
  /** Development mode: the dev servers of the Angular apps sit behind this server. */
  development: boolean
}

export function contentSecurityPolicy({ trustedImageHosts, development }: ContentSecurityPolicyOptions): string {
  const imageSources = ["'self'", 'data:', 'blob:', ...new Set([...AVATAR_IMAGE_SOURCES, ...trustedImageHosts])]
  return [
    "default-src 'self'",
    `script-src 'self'${development ? " 'unsafe-eval'" : ''}`,
    "style-src 'self' 'unsafe-inline' https://fonts.googleapis.com",
    "font-src 'self' https://fonts.gstatic.com",
    `img-src ${imageSources.join(' ')}`,
    "media-src 'self' blob:",
    `connect-src 'self'${development ? ' ws:' : ''}`,
    "frame-src 'self' blob:",
    "frame-ancestors 'none'",
    "object-src 'none'",
    "base-uri 'self'",
    "form-action 'self'",
  ].join('; ')
}
