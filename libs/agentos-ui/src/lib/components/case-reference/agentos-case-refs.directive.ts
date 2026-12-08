import { booleanAttribute, Directive, effect, ElementRef, inject, Injector, input, signal } from '@angular/core'
import { Router } from '@angular/router'
import { caseReference } from '../../services/case-reference.utils'
import { CaseTitleStateService } from '../../services/case-title-state.service'
import {
  CASE_REF_ATTRIBUTE,
  CASE_REF_LABEL_ATTRIBUTE,
  caseRefPlaceholder,
} from '../../services/markdown-renderer.service'

/** Class of an anchor whose title is not (yet) known to the reader: styled as unavailable. */
const UNAVAILABLE_CLASS = 'agentos-case-ref--unavailable'
const ANCHOR_SELECTOR = `a[${CASE_REF_ATTRIBUTE}]`
const NOT_AVAILABLE_TOOLTIP = 'Case not available'

/**
 * Labels and opens the case references of the markdown rendered inside its host (`a[data-case-ref]`, see
 * `renderSanitizedMarkdown`). It is put on the containers that host rendered markdown in READ-ONLY mode.
 *
 * - **Labels.** A bare reference (`data-case-label="auto"`) shows the title of the case as the reader may see it
 *   (`CaseTitleStateService`), `Case <first 8 characters>` while it is unknown or unreadable. A markdown link
 *   (`own`) keeps the label its author wrote, and gets the title as its tooltip. The label is set through
 *   `textContent`, never as HTML: a title is user and agent data. The host is re-labelled on every render (streaming
 *   replaces the HTML on each chunk) and when a title changes.
 * - **Clicks.** An `<a href>` inside `[innerHTML]` would load the whole page: a plain left click is turned into a
 *   router navigation. A middle or Ctrl click keeps the browser behaviour (a new tab).
 *
 * The input turns it off: the exchange viewer edits its rendered markdown in place and converts it back on save, so
 * a label rewritten there would change the file. Turned off, the directive stops observing and clicking, and puts back
 * the placeholder labels and the tooltips it changed.
 */
@Directive({
  selector: '[agentosCaseRefs]',
  standalone: true,
  host: { '(click)': 'onClick($event)' },
})
export class AgentosCaseRefsDirective {
  /** Whether the directive acts. Written without a value (`agentosCaseRefs`) it is on. */
  readonly enabled = input(true, { alias: 'agentosCaseRefs', transform: booleanAttribute })

  private readonly host = inject<ElementRef<HTMLElement>>(ElementRef).nativeElement
  private readonly router = inject(Router)
  private readonly injector = inject(Injector)
  private titleState: CaseTitleStateService | null = null

  /**
   * Resolved on the first reference met, not at construction: most hosts never hold one, and the service needs the HTTP
   * client, which a host that renders no reference has no reason to ask for.
   */
  private get titles(): CaseTitleStateService {
    return (this.titleState ??= this.injector.get(CaseTitleStateService))
  }

  /** Bumped when the host content changed: the labelling effect runs again. */
  private readonly rendered = signal(0)

  constructor() {
    effect((onCleanup) => {
      if (!this.enabled() || typeof MutationObserver === 'undefined') return
      const observer = new MutationObserver(() => this.rendered.update((count) => count + 1))
      observer.observe(this.host, { childList: true, subtree: true })
      onCleanup(() => observer.disconnect())
    })

    effect(() => {
      if (!this.enabled()) {
        this.restore()
        return
      }
      this.rendered()
      this.label()
    })
  }

  protected onClick(event: MouseEvent): void {
    if (!this.enabled() || event.defaultPrevented) return
    if (event.button !== 0 || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return
    const anchor = (event.target as Element | null)?.closest?.<HTMLAnchorElement>(ANCHOR_SELECTOR)
    const href = anchor?.getAttribute('href')
    if (!anchor || !href || !this.host.contains(anchor)) return
    event.preventDefault()
    void this.router.navigateByUrl(href)
  }

  private anchors(): HTMLAnchorElement[] {
    return Array.from(this.host.querySelectorAll<HTMLAnchorElement>(ANCHOR_SELECTOR))
  }

  /** Reads the titles (so that the effect follows them) and writes the labels. */
  private label(): void {
    for (const anchor of this.anchors()) {
      const id = anchor.getAttribute(CASE_REF_ATTRIBUTE)
      if (!id) continue
      const title = this.titles.titleOf(id)()
      const auto = anchor.getAttribute(CASE_REF_LABEL_ATTRIBUTE) === 'auto'
      const known = title.state === 'known'
      anchor.classList.toggle(UNAVAILABLE_CLASS, !known)
      if (auto) setText(anchor, known ? title.title : caseRefPlaceholder(id))
      setAttribute(
        anchor,
        'title',
        known && !auto ? title.title : title.state === 'unavailable' ? NOT_AVAILABLE_TOOLTIP : caseReference(id)
      )
    }
  }

  /** Puts back what the markdown renderer wrote: the placeholder labels, the reference as tooltip, no dimming. */
  private restore(): void {
    for (const anchor of this.anchors()) {
      const id = anchor.getAttribute(CASE_REF_ATTRIBUTE)
      if (!id) continue
      anchor.classList.remove(UNAVAILABLE_CLASS)
      if (anchor.getAttribute(CASE_REF_LABEL_ATTRIBUTE) === 'auto') setText(anchor, caseRefPlaceholder(id))
      setAttribute(anchor, 'title', caseReference(id))
    }
  }
}

/** Sets the text of [element] when it differs (so that the observer is not woken for nothing). Never HTML. */
function setText(element: HTMLElement, text: string): void {
  if (element.textContent !== text) element.textContent = text
}

function setAttribute(element: HTMLElement, name: string, value: string): void {
  if (element.getAttribute(name) !== value) element.setAttribute(name, value)
}
