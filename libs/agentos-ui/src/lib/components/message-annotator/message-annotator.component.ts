import {
  afterNextRender,
  ChangeDetectionStrategy,
  Component,
  computed,
  DestroyRef,
  effect,
  ElementRef,
  inject,
  Injector,
  input,
  output,
  signal,
  untracked,
  viewChild,
} from '@angular/core'
import { ButtonDirective } from '@whoz-oss/design-system'
import { rangeFromTextOffsets, rangeTextOffsets } from '../../services/exchange-passage'
import { expandEnclosingCodeBlock } from '../../services/markdown-renderer.service'
import {
  anchorFromRects,
  computePopoverPosition,
  POPOVER_MARGIN,
  popoverWidth,
} from '../../services/exchange-popover-position'
import { SelectionComposerComponent } from '../selection-composer/selection-composer.component'
import {
  DraftAnnotation,
  locateQuote,
  MAX_ANNOTATION_COMMENT_CHARS,
  MAX_ANNOTATION_QUOTE_CHARS,
  MAX_ANNOTATIONS_PER_MESSAGE,
} from './message-annotations'

/** Attribute of a displayed message, holding its event id. */
export const MESSAGE_ID_ATTRIBUTE = 'data-message-id'
/** Attribute of a displayed message whose passages can be commented. */
export const ANNOTATABLE_ATTRIBUTE = 'data-annotatable'

/** Names of the CSS Custom Highlights: the passages commented in the draft, the one being commented, the one shown. */
const DRAFTS_HIGHLIGHT = 'agentos-annotation'
const ACTIVE_HIGHLIGHT = 'agentos-annotation-active'
const STYLE_ID = 'agentos-annotation-highlight-style'

/** How long a passage shown from a comment stays marked. */
const REVEAL_MS = 1600
/** Pause after the last key (or touch) of a selection before the button shows. */
const SETTLE_MS = 300
const POPOVER_GAP = 8
const BUTTON_WIDTH = 120
const ESTIMATED_HEIGHT = 48

/** The passage being commented: the selection, kept once the comment field takes the focus. */
interface CommentedPassage {
  eventId: string
  quote: string
  from: number
  to: number
  range: Range
  /** The displayed message the passage lies in. */
  element: HTMLElement
}

interface PopoverState {
  top: number
  left: number
  width: number
  placement: 'below' | 'above'
  hidden: boolean
}

interface CssHighlights {
  set(name: string, highlight: unknown): void
  delete(name: string): void
}

/** The CSS Custom Highlight registry, when the browser has it (without it, nothing is highlighted). */
function cssHighlights(): CssHighlights | null {
  const registry = (globalThis as { CSS?: { highlights?: CssHighlights } }).CSS?.highlights
  return registry && typeof (globalThis as { Highlight?: unknown }).Highlight === 'function' ? registry : null
}

function newHighlight(ranges: Range[]): unknown {
  const Highlight = (globalThis as unknown as { Highlight: new (...ranges: Range[]) => unknown }).Highlight
  return new Highlight(...ranges)
}

/** The `::highlight()` rules must be global: the highlighted text nodes carry no encapsulation attribute. */
function ensureHighlightStyle(): void {
  if (typeof document === 'undefined' || document.getElementById(STYLE_ID)) return
  const style = document.createElement('style')
  style.id = STYLE_ID
  style.textContent =
    `::highlight(${DRAFTS_HIGHLIGHT}){background-color:rgba(255,216,77,0.45);color:inherit}` +
    `::highlight(${ACTIVE_HIGHLIGHT}){background-color:#ffd84d;color:#1d1d1f}`
  document.head.appendChild(style)
}

/** The displayed message that [node] lies in, when its passages can be commented. */
function annotatableMessageOf(node: Node): HTMLElement | null {
  const element = node.nodeType === Node.ELEMENT_NODE ? (node as Element) : node.parentElement
  return element?.closest<HTMLElement>(`[${MESSAGE_ID_ATTRIBUTE}][${ANNOTATABLE_ATTRIBUTE}]`) ?? null
}

/** [range] clipped to [message]: its start and end are moved inside the message when they lie outside it. */
function clipTo(range: Range, message: HTMLElement): Range {
  const clipped = range.cloneRange()
  if (annotatableMessageOf(range.startContainer) !== message) clipped.setStart(message, 0)
  if (annotatableMessageOf(range.endContainer) !== message) clipped.setEnd(message, message.childNodes.length)
  return clipped
}

/**
 * The passage that the selection [range] of [container] comments: the selection clipped to the one commentable
 * message whose text it covers. A selection that starts or ends just outside that message is clipped to it, and the
 * document selection follows, to show what is commented: a triple click on the last paragraph of an answer ends at
 * the start of the next element. A selection covering the text of no commentable message, or of several, comments
 * nothing.
 */
function passageIn(container: HTMLElement, selection: Selection, range: Range): CommentedPassage | null {
  const covered = Array.from(
    container.querySelectorAll<HTMLElement>(`[${MESSAGE_ID_ATTRIBUTE}][${ANNOTATABLE_ATTRIBUTE}]`)
  ).filter((message) => range.intersectsNode(message) && clipTo(range, message).toString().trim() !== '')
  if (covered.length !== 1) return null
  const message = covered[0]!
  const eventId = message.getAttribute(MESSAGE_ID_ATTRIBUTE)
  if (!eventId) return null
  const clipped = clipTo(range, message)
  if (
    clipped.compareBoundaryPoints(Range.START_TO_START, range) !== 0 ||
    clipped.compareBoundaryPoints(Range.END_TO_END, range) !== 0
  ) {
    selection.removeAllRanges()
    selection.addRange(clipped)
  }
  const quote = selection.toString().trim()
  const offsets = rangeTextOffsets(message, clipped)
  if (!quote || !offsets) return null
  return { eventId, quote, ...offsets, range: clipped.cloneRange(), element: message }
}

/**
 * MessageAnnotatorComponent — comments on passages of the messages of the case chat.
 *
 * Selecting a passage of a message that can be commented (an element carrying [MESSAGE_ID_ATTRIBUTE] and
 * [ANNOTATABLE_ATTRIBUTE] in [container]) shows a small "Comment" button under it, so that a selection made to copy
 * is left alone. The button opens the comment field there (the selection composer, without agent suggestions);
 * adding the comment emits `added`, and the parent keeps it in the draft of the next message. The passages
 * commented in the draft ([drafts]) stay highlighted, and [reveal] scrolls to a passage and marks it for a moment.
 *
 * Placed in the positioned region of the messages, over them: it takes no room and lets every pointer event
 * through, but its popover.
 */
@Component({
  selector: 'agentos-message-annotator',
  standalone: true,
  imports: [ButtonDirective, SelectionComposerComponent],
  templateUrl: './message-annotator.component.html',
  styleUrl: './message-annotator.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
  host: {
    '(document:mousedown)': 'onDocumentMousedown($event)',
    '(document:keydown.escape)': 'onEscape()',
    '(window:resize)': 'reposition()',
  },
})
export class MessageAnnotatorComponent {
  /** The scrolling list of the messages. */
  readonly container = input<HTMLElement | null>(null)
  /** The comments not sent yet: their passages are highlighted. */
  readonly drafts = input<DraftAnnotation[]>([])
  /** Changes whenever the displayed messages may have changed, so that the highlights are laid again. */
  readonly revision = input<unknown>(null)
  /** No comment can be added (the case takes no more messages). */
  readonly disabled = input(false)

  readonly added = output<Omit<DraftAnnotation, 'id'>>()

  private readonly host = inject<ElementRef<HTMLElement>>(ElementRef)
  private readonly injector = inject(Injector)
  private readonly popoverEl = viewChild<ElementRef<HTMLElement>>('popover')
  private readonly composer = viewChild(SelectionComposerComponent)

  protected readonly passage = signal<CommentedPassage | null>(null)
  /** The button shows first; the comment field once it is pressed. */
  protected readonly writing = signal(false)
  protected readonly popover = signal<PopoverState | null>(null)
  protected readonly full = computed(() => this.drafts().length >= MAX_ANNOTATIONS_PER_MESSAGE)
  protected readonly tooLong = computed(() => (this.passage()?.quote.length ?? 0) > MAX_ANNOTATION_QUOTE_CHARS)
  protected readonly maxAnnotations = MAX_ANNOTATIONS_PER_MESSAGE
  protected readonly maxCommentLength = MAX_ANNOTATION_COMMENT_CHARS

  private settleTimer: ReturnType<typeof setTimeout> | null = null
  private revealed: { range: Range; timer: ReturnType<typeof setTimeout> } | null = null

  /** Whether the user is writing a comment: the chat must not move the focus elsewhere then. */
  isWriting(): boolean {
    return this.writing() && !!this.passage()
  }

  constructor() {
    ensureHighlightStyle()

    effect((onCleanup) => {
      const container = this.container()
      if (!container) return
      const settled = (event: Event): void => this.onSelectionSettled(event)
      const scrolled = (): void => this.reposition()
      container.addEventListener('mouseup', settled)
      container.addEventListener('keyup', settled)
      container.addEventListener('touchend', settled)
      container.addEventListener('scroll', scrolled, { passive: true })
      onCleanup(() => {
        container.removeEventListener('mouseup', settled)
        container.removeEventListener('keyup', settled)
        container.removeEventListener('touchend', settled)
        container.removeEventListener('scroll', scrolled)
      })
    })

    // The highlights follow the drafts, the passage being commented and the messages on display.
    effect(() => {
      this.drafts()
      this.revision()
      this.passage()
      this.writing()
      this.container()
      untracked(() => afterNextRender(() => this.paint(), { injector: this.injector }))
    })

    effect(() => {
      if (this.disabled()) untracked(() => this.close())
    })

    inject(DestroyRef).onDestroy(() => {
      if (this.settleTimer !== null) clearTimeout(this.settleTimer)
      if (this.revealed) clearTimeout(this.revealed.timer)
      const registry = cssHighlights()
      registry?.delete(DRAFTS_HIGHLIGHT)
      registry?.delete(ACTIVE_HIGHLIGHT)
    })
  }

  /** Scrolls to the passage [quote] of the message [eventId] and marks it for a moment. */
  reveal(eventId: string, quote: string, from = -1, to = -1): void {
    const range = this.rangeOf(eventId, quote, from, to)
    const element = this.messageElement(eventId)
    if (!element) return
    // A passage inside a collapsed long code block is hidden: open the block first (the text nodes do not change).
    expandEnclosingCodeBlock(range?.startContainer ?? null)
    const target = range?.startContainer.parentElement ?? element
    target.scrollIntoView?.({ block: 'center', behavior: 'smooth' })
    if (!range) return
    if (this.revealed) clearTimeout(this.revealed.timer)
    this.revealed = {
      range,
      timer: setTimeout(() => {
        this.revealed = null
        this.paint()
      }, REVEAL_MS),
    }
    this.paint()
  }

  protected openComposer(): void {
    if (!this.passage() || this.full() || this.tooLong()) return
    this.writing.set(true)
    afterNextRender(
      () => {
        this.composer()?.focus()
        this.reposition()
      },
      { injector: this.injector }
    )
  }

  protected onCommentSent(comment: string): void {
    const passage = this.passage()
    if (!passage) return
    this.added.emit({ eventId: passage.eventId, quote: passage.quote, comment, from: passage.from, to: passage.to })
    window.getSelection()?.removeAllRanges()
    this.close()
  }

  /**
   * Closes the button or the comment field, and lets go of the passage. The chat calls it when the messages on
   * display are replaced (another case, a reopen, a rewind): a comment written there would be about a message that
   * is no longer on screen.
   */
  close(): void {
    this.passage.set(null)
    this.writing.set(false)
    this.popover.set(null)
  }

  /** Escape closes the popover, except over a comment being written: the field itself closes on its own Escape. */
  protected onEscape(): void {
    if (!this.passage() || (this.writing() && this.composer()?.hasText())) return
    this.close()
  }

  /** A press elsewhere closes the popover, unless a comment is being written. */
  protected onDocumentMousedown(event: MouseEvent): void {
    if (!this.passage()) return
    const popover = this.popoverEl()?.nativeElement
    if (popover && event.target instanceof Node && popover.contains(event.target)) return
    if (this.writing() && this.composer()?.hasText()) return
    this.close()
  }

  private onSelectionSettled(event: Event): void {
    if (this.disabled() || this.writing()) return
    if (this.settleTimer !== null) clearTimeout(this.settleTimer)
    // A mouse release is final; a selection made with keys or by touch settles after a pause.
    if (event.type === 'mouseup') this.settle()
    else this.settleTimer = setTimeout(() => this.settle(), SETTLE_MS)
  }

  private settle(): void {
    this.settleTimer = null
    if (this.writing()) return
    const container = this.container()
    const selection = window.getSelection()
    const range = selection && !selection.isCollapsed && selection.rangeCount ? selection.getRangeAt(0) : null
    const passage = container && selection && range ? passageIn(container, selection, range) : null
    if (!passage) {
      this.close()
      return
    }
    this.passage.set(passage)
    afterNextRender(() => this.reposition(), { injector: this.injector })
  }

  /** Places the popover under the passage (above it when there is no room), in the region of the messages. */
  protected reposition(): void {
    const passage = this.passage()
    if (!passage) return
    // One rect per line of the passage; the box of the message when the browser gives none.
    const rects = typeof passage.range.getClientRects === 'function' ? Array.from(passage.range.getClientRects()) : []
    const anchor = anchorFromRects(rects.length ? rects : [passage.element.getBoundingClientRect()])
    if (!anchor) {
      this.close()
      return
    }
    const region = this.host.nativeElement.getBoundingClientRect()
    const width = this.writing() ? popoverWidth(region) : Math.min(BUTTON_WIDTH, popoverWidth(region))
    const height = this.popoverEl()?.nativeElement.offsetHeight || ESTIMATED_HEIGHT
    const position = computePopoverPosition(anchor, region, { width, height }, POPOVER_GAP, POPOVER_MARGIN)
    this.popover.set({ ...position, width })
  }

  private messageElement(eventId: string): HTMLElement | null {
    const container = this.container()
    if (!container) return null
    const messages = Array.from(container.querySelectorAll<HTMLElement>(`[${MESSAGE_ID_ATTRIBUTE}]`))
    return messages.find((element) => element.getAttribute(MESSAGE_ID_ATTRIBUTE) === eventId) ?? null
  }

  /** The DOM range of the passage [quote] of the displayed message [eventId], or null when it is not found. */
  private rangeOf(eventId: string, quote: string, from: number, to: number): Range | null {
    const element = this.messageElement(eventId)
    if (!element) return null
    const location = locateQuote(element.textContent ?? '', quote, from, to)
    return location ? rangeFromTextOffsets(element, location.from, location.to) : null
  }

  private paint(): void {
    const registry = cssHighlights()
    if (!registry) return
    const drafts = this.drafts()
      .map((draft) => this.rangeOf(draft.eventId, draft.quote, draft.from, draft.to))
      .filter((range): range is Range => range !== null)
    if (drafts.length) registry.set(DRAFTS_HIGHLIGHT, newHighlight(drafts))
    else registry.delete(DRAFTS_HIGHLIGHT)
    const active = [this.writing() ? this.passage()?.range : undefined, this.revealed?.range].filter(
      (range): range is Range => !!range
    )
    if (active.length) registry.set(ACTIVE_HIGHLIGHT, newHighlight(active))
    else registry.delete(ACTIVE_HIGHLIGHT)
  }
}
