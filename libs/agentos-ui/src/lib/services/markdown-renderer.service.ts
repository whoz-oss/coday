import { inject, Injectable } from '@angular/core'
import { DomSanitizer, SafeHtml } from '@angular/platform-browser'
import { TRUSTED_IMAGE_HOSTS } from '@whoz-oss/agentos-api-client'
import DOMPurify from 'dompurify'
import { Marked, Renderer, TokenizerExtension } from 'marked'
import { COPY_FEEDBACK_MS, copyText } from './clipboard.utils'
import { CASE_REFERENCE_SOURCE, caseLink, caseReference, parseCaseReference } from './case-reference.utils'
import { applyImagePolicy } from './markdown-image-policy'

const CODE_CLASS = 'ds-md-code'
const COPY_BUTTON_CLASS = 'ds-md-code__copy'

/** Class of the anchor of a case reference, and the attributes the labelling directive reads. */
export const CASE_REF_CLASS = 'agentos-case-ref'
export const CASE_REF_ATTRIBUTE = 'data-case-ref'
export const CASE_REF_LABEL_ATTRIBUTE = 'data-case-label'

/** The placeholder label of a case whose title is not (or not yet) known: `Case <first 8 characters>`. */
export function caseRefPlaceholder(caseId: string): string {
  return `Case ${caseId.slice(0, 8)}`
}

/**
 * Inline extension: a bare `agentos://case/<uuid>` in a text is a link token, which `renderer.link` then renders as the
 * anchor of a case reference. Going through marked leaves code spans and fenced blocks alone by construction, and a
 * reference that is not exactly a UUID (an extra path, a non-UUID) is not tokenized, so it stays text.
 */
const caseReferenceExtension: TokenizerExtension = {
  name: 'agentosCaseReference',
  level: 'inline',
  start: (src: string) => src.search(/agentos:\/\//i),
  tokenizer(src: string) {
    if (this.lexer.state.inLink) return undefined
    const match = new RegExp(`^${CASE_REFERENCE_SOURCE}(?![\\w/-])`, 'i').exec(src)
    if (!match) return undefined
    const raw = match[0]
    return {
      type: 'link',
      raw,
      href: raw,
      title: null,
      text: raw,
      tokens: [{ type: 'text', raw, text: raw, escaped: true }],
    }
  },
}

// A dedicated instance: the extension must not leak into the global `marked` that other code may use.
const markdown = new Marked({ extensions: [caseReferenceExtension] })

export interface MarkdownRenderOptions {
  /** Offer a copy button on fenced code blocks (default true). */
  copyButton?: boolean
  /**
   * Hosts whose remote images load, exact or `*.` suffix (default: none). Every other `http(s)` image is replaced by an
   * inert placeholder: see `blockRemoteImage`.
   */
  trustedImageHosts?: readonly string[]
  /** Origin of the app, whose own images stay (default: `location.origin`). For tests. */
  origin?: string
}

function isExternal(href: string): boolean {
  if (!href || href.startsWith('/') || href.startsWith('#') || href.startsWith('?')) return false
  try {
    return new URL(href, window.location.href).hostname !== window.location.hostname
  } catch {
    return href.startsWith('//')
  }
}

function buildRenderer(copyButton: boolean): Renderer {
  const renderer = new Renderer()
  const link = renderer.link.bind(renderer)
  const code = renderer.code.bind(renderer)
  const table = renderer.table.bind(renderer)
  renderer.code = (token): string =>
    `<div class="${CODE_CLASS}">` +
    code(token).replace('<pre>', '<pre class="agentos-chat-code-block">') +
    (copyButton
      ? `<button type="button" aria-label="Copy code" class="${COPY_BUTTON_CLASS}">` +
        '<span class="material-symbols-outlined" aria-hidden="true">content_copy</span></button>'
      : '') +
    '</div>'
  // The wrapper scrolls a wide table sideways instead of squeezing its columns or clipping it (styled by .ds-md-table).
  renderer.table = (token): string => `<div class="ds-md-table">${table(token)}</div>`
  renderer.link = (token): string => {
    const caseId = parseCaseReference(token.href)
    if (caseId) {
      // A bare reference (its label is the reference itself) is labelled by the directive with the title the reader may
      // see; a markdown link keeps the label its author wrote, and only gets the title as a tooltip.
      const auto = parseCaseReference(token.text) === caseId || !token.text.trim()
      const label = auto ? caseRefPlaceholder(caseId) : renderer.parser.parseInline(token.tokens ?? [])
      return (
        `<a href="${caseLink(caseId)}" class="${CASE_REF_CLASS}" ${CASE_REF_ATTRIBUTE}="${caseId}" ` +
        `${CASE_REF_LABEL_ATTRIBUTE}="${auto ? 'auto' : 'own'}" title="${caseReference(caseId)}">${label}</a>`
      )
    }
    let html = link(token)
    if (isExternal(token.href))
      html = html
        .replace('<a ', '<a target="_blank" rel="noopener noreferrer" ')
        .replace('</a>', '<span class="external-link-icon" aria-hidden="true">↗</span></a>')
    return html
  }
  return renderer
}

// Two fixed renderers keep rendering stateless.
const renderers = { withCopy: buildRenderer(true), withoutCopy: buildRenderer(false) }

function onCopyClick(event: Event): void {
  const button = (event.target as Element | null)?.closest?.<HTMLElement>(`.${COPY_BUTTON_CLASS}`)
  if (!button) return
  const code = button.closest(`.${CODE_CLASS}`)?.querySelector('pre')?.textContent
  if (code == null) return
  // marked appends a newline that is not part of the code.
  void copyText(code.replace(/\n$/, '')).then((ok) => {
    const icon = button.querySelector('.material-symbols-outlined')
    if (!ok || !icon) return
    icon.textContent = 'check'
    setTimeout(() => (icon.textContent = 'content_copy'), COPY_FEEDBACK_MS)
  })
}

let copyListenerInstalled = false

/**
 * Delegated listener: streaming replaces the innerHTML, so the button cannot hold its own listener.
 * Installed once, lazily, so it also works for callers of `renderSanitizedMarkdown` that never inject the service.
 */
function ensureCopyListener(): void {
  if (copyListenerInstalled || typeof document === 'undefined') return
  copyListenerInstalled = true
  document.addEventListener('click', onCopyClick)
}

/**
 * THE sanitized Markdown pipeline (marked, then DOMPurify) as an HTML string, shared by the chat messages, the
 * delegation outcomes, the inspect pages and the editor of the exchange viewer (which needs the markup itself, not a
 * trusted value).
 *
 * A DOMPurify hook runs on every element once its attributes are cleaned: an `<img>` (with its `srcset` and
 * `<picture>`) that would load from a host outside `trustedImageHosts` is replaced by an inert placeholder, and the
 * other ways to load a picture (`poster`, `background`, a `style` with `url(...)`) are stripped. The hook lives for one
 * call only, so two renderings with different hosts can never see each other's.
 */
export function renderSanitizedMarkdown(
  text: string,
  { copyButton = true, trustedImageHosts = [], origin }: MarkdownRenderOptions = {}
): string {
  if (!text) return ''
  if (copyButton) ensureCopyListener()
  const renderer = copyButton ? renderers.withCopy : renderers.withoutCopy
  const html = markdown.parse(text, { renderer, breaks: true, gfm: true, async: false }) as string
  const policy = { trustedImageHosts, origin: origin ?? window.location.origin }
  const imageHook = (node: Element): void => applyImagePolicy(node, policy)
  DOMPurify.addHook('afterSanitizeAttributes', imageHook)
  try {
    return DOMPurify.sanitize(html, {
      ADD_TAGS: ['span'],
      ADD_ATTR: ['aria-hidden', 'aria-label', 'target', 'rel', CASE_REF_ATTRIBUTE, CASE_REF_LABEL_ATTRIBUTE],
      ALLOWED_URI_REGEXP: /^(?:(?:(?:f|ht)tps?|mailto|tel|callto|sms|cid|xmpp):|[^a-z]|[a-z+.-]+(?:[^a-z+.-:]|$))/i,
    })
  } finally {
    DOMPurify.removeHook('afterSanitizeAttributes', imageHook)
  }
}

/** Single sanitized Markdown pipeline shared by chat messages, delegation outcomes and the inspect pages. */
@Injectable({ providedIn: 'root' })
export class MarkdownRendererService {
  private readonly sanitizer = inject(DomSanitizer)
  private readonly trustedImageHosts = inject(TRUSTED_IMAGE_HOSTS)

  render(text: string, options: MarkdownRenderOptions = {}): SafeHtml {
    if (!text) return ''
    return this.sanitizer.bypassSecurityTrustHtml(
      renderSanitizedMarkdown(text, { trustedImageHosts: this.trustedImageHosts, ...options })
    )
  }
}
