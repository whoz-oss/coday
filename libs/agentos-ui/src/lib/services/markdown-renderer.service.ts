import { inject, Injectable } from '@angular/core'
import { DomSanitizer, SafeHtml } from '@angular/platform-browser'
import DOMPurify from 'dompurify'
import { marked, Renderer } from 'marked'
import { ExchangeFileEntryScopeEnum } from '@whoz-oss/agentos-api-client'
import { COPY_FEEDBACK_MS, copyText } from './clipboard.utils'
import { parseExchangeFileLink } from './exchange-file-link'

const CODE_CLASS = 'ds-md-code'
const COPY_BUTTON_CLASS = 'ds-md-code__copy'

export interface MarkdownRenderOptions {
  /** Offer a copy button on fenced code blocks (default true). */
  copyButton?: boolean
  /**
   * Render the links to exchange files (`case:<path>`, `namespace:<path>`, a bare relative path) as in-app links that
   * the host opens, instead of plain hrefs the browser would resolve against the app (default false, chat only).
   */
  exchangeLinks?: boolean
}

/** Class of the in-app links to exchange files: the host listens to their clicks (see `data-exchange-*`). */
export const EXCHANGE_LINK_CLASS = 'agentos-exchange-link'

function escapeAttribute(value: string): string {
  return value
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;')
}

function isExternal(href: string): boolean {
  if (!href || href.startsWith('/') || href.startsWith('#') || href.startsWith('?')) return false
  try {
    return new URL(href, window.location.href).hostname !== window.location.hostname
  } catch {
    return href.startsWith('//')
  }
}

function buildRenderer(copyButton: boolean, exchangeLinks: boolean): Renderer {
  const renderer = new Renderer()
  const link = renderer.link.bind(renderer)
  const code = renderer.code.bind(renderer)
  const table = renderer.table.bind(renderer)
  renderer.code = (token): string =>
    `<div class="${CODE_CLASS}">` +
    code(token).replace('<pre>', '<pre class="agentos-chat-code-block">') +
    (copyButton
      ? `<button type="button" aria-label="Copy code" class="${COPY_BUTTON_CLASS}">` +
        '<span class="material-icons" aria-hidden="true">content_copy</span></button>'
      : '') +
    '</div>'
  // The wrapper scrolls a wide table sideways instead of squeezing its columns or clipping it (styled by .ds-md-table).
  renderer.table = (token): string => `<div class="ds-md-table">${table(token)}</div>`
  renderer.link = (token): string => {
    const exchange = exchangeLinks ? parseExchangeFileLink(token.href) : null
    if (exchange) {
      const label = renderer.parser.parseInline(token.tokens)
      // An exchange link that cannot be opened (empty, `..`) is shown as text: never an anchor, never sent anywhere.
      if (!exchange.ref) return label
      const scope = exchange.ref.scope === ExchangeFileEntryScopeEnum.CASE ? 'case' : 'namespace'
      const path = escapeAttribute(exchange.ref.path)
      // href="#" keeps the anchor focusable; the host prevents the default and opens the file.
      return (
        `<a href="#" class="${EXCHANGE_LINK_CLASS}" data-exchange-scope="${scope}" data-exchange-path="${path}" ` +
        `title="Open ${scope}:${path} in the files panel">${label}</a>`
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

// A fixed renderer per combination of options keeps rendering stateless.
const renderers = new Map<string, Renderer>()

function rendererFor(copyButton: boolean, exchangeLinks: boolean): Renderer {
  const key = `${copyButton}:${exchangeLinks}`
  let renderer = renderers.get(key)
  if (!renderer) {
    renderer = buildRenderer(copyButton, exchangeLinks)
    renderers.set(key, renderer)
  }
  return renderer
}

function onCopyClick(event: Event): void {
  const button = (event.target as Element | null)?.closest?.<HTMLElement>(`.${COPY_BUTTON_CLASS}`)
  if (!button) return
  const code = button.closest(`.${CODE_CLASS}`)?.querySelector('pre')?.textContent
  if (code == null) return
  // marked appends a newline that is not part of the code.
  void copyText(code.replace(/\n$/, '')).then((ok) => {
    const icon = button.querySelector('.material-icons')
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
 * delegation outcomes and the editor of the exchange viewer (which needs the markup itself, not a trusted value).
 */
export function renderSanitizedMarkdown(
  text: string,
  { copyButton = true, exchangeLinks = false }: MarkdownRenderOptions = {}
): string {
  if (!text) return ''
  if (copyButton) ensureCopyListener()
  const renderer = rendererFor(copyButton, exchangeLinks)
  const html = marked.parse(text, { renderer, breaks: true, gfm: true, async: false }) as string
  return DOMPurify.sanitize(html, {
    ADD_TAGS: ['span'],
    ADD_ATTR: ['aria-hidden', 'aria-label', 'target', 'rel'],
    ALLOWED_URI_REGEXP: /^(?:(?:(?:f|ht)tps?|mailto|tel|callto|sms|cid|xmpp):|[^a-z]|[a-z+.-]+(?:[^a-z+.-:]|$))/i,
  })
}

/** Single sanitized Markdown pipeline shared by chat messages and delegation outcomes. */
@Injectable({ providedIn: 'root' })
export class MarkdownRendererService {
  private readonly sanitizer = inject(DomSanitizer)

  render(text: string, options: MarkdownRenderOptions = {}): SafeHtml {
    if (!text) return ''
    return this.sanitizer.bypassSecurityTrustHtml(renderSanitizedMarkdown(text, options))
  }
}
