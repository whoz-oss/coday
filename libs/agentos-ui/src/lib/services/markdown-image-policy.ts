/**
 * Remote images of rendered markdown: which host may load one, and what replaces the ones that may not.
 *
 * Only the hosts the deployment trusts (`CODAY_TRUSTED_IMAGE_HOSTS`, served to the client as `trustedImageHosts`) load
 * a remote image; every other `http(s)` image, protocol-relative ones included, is replaced by an inert
 * `<span class="ds-md-image-blocked">` that shows the alt text and the host, so the reader still knows what was there.
 * Same-origin, `data:` and `blob:` images are the app's own and stay.
 *
 * Pure: no Angular, no DOM beyond the node it is given (DOMPurify hands it over, see `renderSanitizedMarkdown`).
 * The `img-src` of the Content-Security-Policy of the server is the second line for whatever this one does not look at.
 */

export const IMAGE_BLOCKED_CLASS = 'ds-md-image-blocked'

export interface ImagePolicy {
  /** Hosts whose remote images load: an exact host (`images.example.com`) or a `*.` suffix (`*.example.com`). */
  trustedImageHosts: readonly string[]
  /** The origin of the app (`location.origin`): its images are its own. */
  origin: string
}

/** Whether [host] is covered by one entry of the allowlist. `*.example.com` matches subdomains only, never the apex. */
export function isTrustedImageHost(host: string, trusted: readonly string[]): boolean {
  const name = host.toLowerCase()
  return trusted.some((entry) => {
    const allowed = entry.toLowerCase()
    if (!allowed.startsWith('*.')) return name === allowed
    const suffix = allowed.slice(1)
    return name.endsWith(suffix) && name.length > suffix.length
  })
}

/**
 * The host a source loads from when it is a remote one, null when it does not leave the app: relative, same-origin,
 * `data:` or `blob:`. A source that cannot be read is treated as remote, with an empty host: blocked, never allowed.
 */
export function remoteHostOf(source: string, origin: string): string | null {
  // A browser ignores tabs and newlines inside a URL and reads a backslash as a slash: so must this check.
  const cleaned = source.trim().replace(/[\t\n\r]/g, '')
  if (!cleaned) return null
  let url: URL
  try {
    url = new URL(cleaned, origin)
  } catch {
    return ''
  }
  if (url.protocol !== 'http:' && url.protocol !== 'https:') return null
  if (url.origin === new URL(origin).origin) return null
  return url.hostname
}

/** The URLs of a `srcset` value: candidates are separated by commas, each is a URL then an optional descriptor. */
export function srcsetSources(srcset: string): string[] {
  return srcset
    .split(',')
    .map((candidate) => candidate.trim().split(/\s+/)[0] ?? '')
    .filter((source) => source !== '')
}

/** The host of the first of [sources] that loads from a host the policy does not trust, else null. */
function firstBlockedHost(sources: readonly string[], policy: ImagePolicy): string | null {
  for (const source of sources) {
    const host = remoteHostOf(source, policy.origin)
    if (host !== null && !isTrustedImageHost(host, policy.trustedImageHosts)) return host
  }
  return null
}

function placeholder(doc: Document, alt: string, host: string): HTMLElement {
  const span = doc.createElement('span')
  span.className = IMAGE_BLOCKED_CLASS
  span.setAttribute('role', 'img')
  const label = `${alt.trim() || 'Image'}${host ? ` (blocked: ${host})` : ' (blocked)'}`
  span.setAttribute('aria-label', label)
  span.setAttribute('title', `Remote image not loaded${host ? `: ${host}` : ''}`)
  span.textContent = label
  return span
}

/**
 * Replaces [image] with the inert placeholder when it would load from a host the policy does not trust, and says so.
 *
 * The image is judged on all its sources: `src`, every candidate of `srcset` and, inside a `<picture>`, the `srcset` and
 * `src` of its `<source>`s. One blocked source blocks the image, since the browser may pick any of them; the whole
 * `<picture>` is then replaced, so no `<source>` is left behind.
 */
export function blockRemoteImage(image: Element, policy: ImagePolicy): boolean {
  const sources = [image.getAttribute('src') ?? '', ...srcsetSources(image.getAttribute('srcset') ?? '')]
  const picture = image.parentElement?.tagName === 'PICTURE' ? image.parentElement : null
  for (const source of Array.from(picture?.querySelectorAll('source') ?? [])) {
    sources.push(...srcsetSources(source.getAttribute('srcset') ?? ''), source.getAttribute('src') ?? '')
  }
  const host = firstBlockedHost(sources, policy)
  if (host === null) return false
  const replacement = placeholder(image.ownerDocument, image.getAttribute('alt') ?? '', host)
  if (picture) picture.replaceWith(replacement)
  else image.replaceWith(replacement)
  return true
}

/** Attributes, by lower-case tag name, through which an element other than an `<img>` loads a picture or a medium. */
const LOADING_ATTRIBUTES: Readonly<Record<string, readonly string[]>> = {
  input: ['src'],
  video: ['src', 'poster'],
  audio: ['src'],
  source: ['src'],
  track: ['src'],
  image: ['href', 'xlink:href'],
  feimage: ['href', 'xlink:href'],
}
/** Attributes that load a picture whatever the element. */
const ANY_ELEMENT_ATTRIBUTES: readonly string[] = ['background']
/** A `style` that loads something: `url(...)`, `image-set(...)`, `@import`. */
const STYLE_LOADS = /url\s*\(|image-set\s*\(|@import/i

/**
 * Removes, from [element], what would load a picture or a medium from a host the policy does not trust without being an
 * `<img>`: a remote `poster`, `background`, `src` of a medium or of an image input, `href` of an SVG image, and an
 * inline `style` that loads anything (`url(...)`, `image-set(...)`). Nothing is shown in their place: the element itself
 * stays, without the picture.
 */
export function stripRemotePictureAttributes(element: Element, policy: ImagePolicy): void {
  const names = [...(LOADING_ATTRIBUTES[element.nodeName.toLowerCase()] ?? []), ...ANY_ELEMENT_ATTRIBUTES]
  for (const name of names) {
    const value = element.getAttribute(name)
    if (value === null) continue
    const host = remoteHostOf(value, policy.origin)
    if (host !== null && !isTrustedImageHost(host, policy.trustedImageHosts)) element.removeAttribute(name)
  }
  if (STYLE_LOADS.test(element.getAttribute('style') ?? '')) element.removeAttribute('style')
}

/** What the DOMPurify hook does to every element: an `<img>` is replaced, every other way to load a picture is stripped. */
export function applyImagePolicy(element: Element, policy: ImagePolicy): void {
  if (element.nodeName === 'IMG') {
    blockRemoteImage(element, policy)
    return
  }
  stripRemotePictureAttributes(element, policy)
}
