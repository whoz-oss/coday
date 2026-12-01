import { Annotation, MessageAnnotationRequest, MessageEvent as CaseMessageEvent } from '@whoz-oss/agentos-api-client'
import { locatePassage, PassageLocation, squash } from '../../services/exchange-passage'

/**
 * Pure helpers of the comments a user writes on passages of the messages of a case (annotations), sent with their
 * next message as `Annotation` parts (no Angular, no HTTP).
 */

/** Most comments a single message carries. The server holds the same limits (`MessageAnnotations.kt`). */
export const MAX_ANNOTATIONS_PER_MESSAGE = 50
/** Longest passage a comment is about, in characters. */
export const MAX_ANNOTATION_QUOTE_CHARS = 10_000
/** Longest comment, in characters. */
export const MAX_ANNOTATION_COMMENT_CHARS = 10_000

/** A comment written on a passage of a message and not sent yet: it goes with the next message. */
export interface DraftAnnotation {
  id: string
  /** Id of the commented message. */
  eventId: string
  /** The text the user selected, as displayed. */
  quote: string
  comment: string
  /** Offsets of the passage in the text of the displayed message (see `rangeTextOffsets`), to highlight it again. */
  from: number
  to: number
}

/** The comments on passages that a message carries, in their order. */
export function annotationsOf(event: CaseMessageEvent): Annotation[] {
  return (event.content ?? []).filter((part): part is Annotation => (part as { type?: string }).type === 'Annotation')
}

/** The body of the comments of a message to post. */
export function toAnnotationRequests(drafts: DraftAnnotation[]): MessageAnnotationRequest[] {
  return drafts.map(({ eventId, quote, comment }) => ({ eventId, quote, comment }))
}

/** [text] on one line, cut to [max] characters (code points: an emoji is never split) with an ellipsis. */
export function excerpt(text: string, max = 80): string {
  const line = text.replace(/\s+/g, ' ').trim()
  const characters = Array.from(line)
  return characters.length > max
    ? `${characters
        .slice(0, max - 1)
        .join('')
        .trimEnd()}…`
    : line
}

function escapeRegExp(text: string): string {
  return text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
}

/**
 * Where the passage [quote] is in [text], the text of a displayed message: at the offsets [from, to) it was selected
 * at when the text there is the same but for the whitespace, else at its first occurrence (from [from] on, then from
 * the start), else wherever its words follow one another whatever the whitespace between them (a selection across
 * paragraphs or list items carries line breaks that the text of the message does not have), else null.
 */
export function locateQuote(text: string, quote: string, from = -1, to = -1): PassageLocation | null {
  const found = locatePassage(text, from, to, [quote], (at, candidate) => squash(at) === squash(candidate))
  if (found) return found
  const words = quote.trim().split(/\s+/).filter(Boolean)
  if (!words.length) return null
  const pattern = new RegExp(words.map(escapeRegExp).join('\\s*'), 'g')
  for (const start of from > 0 ? [from, 0] : [0]) {
    pattern.lastIndex = start
    const match = pattern.exec(text)
    if (match) return { from: match.index, to: match.index + match[0].length }
  }
  return null
}
