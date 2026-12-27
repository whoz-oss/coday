import { inject, Injectable } from '@angular/core'
import { DomSanitizer, SafeHtml } from '@angular/platform-browser'
import DOMPurify from 'dompurify'
import { Marked, Renderer, TokenizerExtension } from 'marked'
import { COPY_FEEDBACK_MS, copyText } from './clipboard.utils'
import { CASE_REFERENCE_SOURCE, caseLink, caseReference, parseCaseReference } from './case-reference.utils'

const CODE_CLASS = 'ds-md-code'
const COPY_BUTTON_CLASS = 'ds-md-code__copy'
const COLLAPSIBLE_CLASS = 'ds-md-code--collapsible'
const EXPANDED_CLASS = 'ds-md-code--expanded'
const TOGGLE_CLASS = 'ds-md-code__toggle'
const CODE_LINES_ATTRIBUTE = 'data-code-lines'

/**
 * A fenced block collapses when it has strictly more source lines than this (the preview height is the CSS variable
 * `--ds-md-code-preview-lines`, in `_layout.scss`).
 */
export const COLLAPSE_CODE_MIN_LINES = 20

/** Number of source lines of a fenced block's code; the trailing newline that marked may leave is not a line. */
export function codeLineCount(text: string): number {
  if (!text) return 0
  return text.replace(/\n$/, '').split('\n').length
}

function showAllLabel(lines: string | number): string {
  return `Show all ${lines} lines`
}

/** Expand or collapse a collapsible code block (the `.ds-md-code` wrapper). No-op for any other element. */
export function setCodeBlockExpanded(block: Element, expanded: boolean): void {
  if (!block.classList.contains(COLLAPSIBLE_CLASS)) return
  block.classList.toggle(EXPANDED_CLASS, expanded)
  const toggle = block.querySelector<HTMLElement>(`.${TOGGLE_CLASS}`)
  if (!toggle) return
  toggle.setAttribute('aria-expanded', String(expanded))
  toggle.textContent = expanded ? 'Collapse' : showAllLabel(toggle.getAttribute(CODE_LINES_ATTRIBUTE) ?? '')
}

/**
 * Expand the collapsed code block that contains the node, if any, so that the node can be shown.
 * Returns true when a block was expanded.
 */
export function expandEnclosingCodeBlock(node: Node | null): boolean {
  const element = node instanceof Element ? node : (node?.parentElement ?? null)
  const block = element?.closest(`.${COLLAPSIBLE_CLASS}`)
  if (!block || block.classList.contains(EXPANDED_CLASS)) return false
  setCodeBlockExpanded(block, true)
  return true
}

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
   * Collapse fenced blocks longer than COLLAPSE_CODE_MIN_LINES lines to a preview with a toggle (default false).
   * Chat only.
   */
  collapseLongCode?: boolean
}

function isExternal(href: string): boolean {
  if (!href || href.startsWith('/') || href.startsWith('#') || href.startsWith('?')) return false
  try {
    return new URL(href, window.location.href).hostname !== window.location.hostname
  } catch {
    return href.startsWith('//')
  }
}

function buildRenderer(copyButton: boolean, collapseLongCode: boolean): Renderer {
  const renderer = new Renderer()
  const link = renderer.link.bind(renderer)
  const code = renderer.code.bind(renderer)
  const table = renderer.table.bind(renderer)
  renderer.code = (token): string => {
    const lines = codeLineCount(token.text)
    const collapsible = collapseLongCode && lines > COLLAPSE_CODE_MIN_LINES
    return (
      `<div class="${CODE_CLASS}${collapsible ? ` ${COLLAPSIBLE_CLASS}` : ''}">` +
      code(token).replace('<pre>', '<pre class="agentos-chat-code-block">') +
      (copyButton
        ? `<button type="button" aria-label="Copy code" class="${COPY_BUTTON_CLASS}">` +
          '<span class="material-symbols-outlined" aria-hidden="true">content_copy</span></button>'
        : '') +
      (collapsible
        ? `<button type="button" class="${TOGGLE_CLASS}" aria-expanded="false" ` +
          `${CODE_LINES_ATTRIBUTE}="${lines}">${showAllLabel(lines)}</button>`
        : '') +
      '</div>'
    )
  }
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

// Four fixed renderers (copy button x collapse) keep rendering stateless.
const renderers = {
  plain: buildRenderer(false, false),
  copy: buildRenderer(true, false),
  collapse: buildRenderer(false, true),
  copyAndCollapse: buildRenderer(true, true),
}

function rendererFor(copyButton: boolean, collapseLongCode: boolean): Renderer {
  if (copyButton) return collapseLongCode ? renderers.copyAndCollapse : renderers.copy
  return collapseLongCode ? renderers.collapse : renderers.plain
}

function onCodeClick(event: Event): void {
  const target = event.target as Element | null
  const toggle = target?.closest?.<HTMLElement>(`.${TOGGLE_CLASS}`)
  if (toggle) {
    const block = toggle.closest(`.${CODE_CLASS}`)
    if (block) setCodeBlockExpanded(block, !block.classList.contains(EXPANDED_CLASS))
    return
  }
  const button = target?.closest?.<HTMLElement>(`.${COPY_BUTTON_CLASS}`)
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

let codeListenerInstalled = false

/**
 * Delegated listener (copy and expand/collapse): streaming replaces the innerHTML, so the buttons cannot hold their
 * own listener. Installed once, lazily, so it also works for callers of `renderSanitizedMarkdown` that never inject
 * the service.
 */
function ensureCodeListener(): void {
  if (codeListenerInstalled || typeof document === 'undefined') return
  codeListenerInstalled = true
  document.addEventListener('click', onCodeClick)
}

/**
 * THE sanitized Markdown pipeline (marked, then DOMPurify) as an HTML string, shared by the chat messages, the
 * delegation outcomes and the editor of the exchange viewer (which needs the markup itself, not a trusted value).
 */
export function renderSanitizedMarkdown(
  text: string,
  { copyButton = true, collapseLongCode = false }: MarkdownRenderOptions = {}
): string {
  if (!text) return ''
  if (copyButton || collapseLongCode) ensureCodeListener()
  const renderer = rendererFor(copyButton, collapseLongCode)
  const html = markdown.parse(text, { renderer, breaks: true, gfm: true, async: false }) as string
  return DOMPurify.sanitize(html, {
    ADD_TAGS: ['span'],
    ADD_ATTR: [
      'aria-hidden',
      'aria-expanded',
      'aria-label',
      'target',
      'rel',
      CASE_REF_ATTRIBUTE,
      CASE_REF_LABEL_ATTRIBUTE,
      CODE_LINES_ATTRIBUTE,
    ],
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
