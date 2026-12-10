/**
 * Splits free text into plain and link segments so a template can render clickable links WITHOUT `innerHTML`.
 *
 * Recognized: markdown links `[label](https://...)` and bare `http(s)://` URLs. Only http and https are ever
 * linked (never `javascript:` or `data:`), and everything else stays plain text, which Angular escapes.
 */
export interface TextSegment {
  text: string
  /** Present only for a link segment; always an absolute http(s) URL. */
  href?: string
}

const LINK = /\[([^\]\n]+)\]\((https?:\/\/[^\s)]+)\)|(https?:\/\/[^\s<>()\[\]]+)/g
/** Punctuation that ends a sentence rather than a URL. */
const TRAILING = /[.,;:!?'"]+$/

export function linkify(input: string): TextSegment[] {
  const segments: TextSegment[] = []
  let cursor = 0
  for (const match of input.matchAll(LINK)) {
    const start = match.index ?? 0
    if (start > cursor) segments.push({ text: input.slice(cursor, start) })
    if (match[2]) {
      segments.push({ text: match[1] ?? match[2], href: match[2] })
      cursor = start + match[0].length
    } else {
      const raw = match[3] ?? ''
      const url = raw.replace(TRAILING, '')
      segments.push({ text: url, href: url })
      cursor = start + url.length
    }
  }
  if (cursor < input.length) segments.push({ text: input.slice(cursor) })
  return segments.filter((segment) => segment.text.length > 0)
}
