import { MessageEvent as CaseMessageEvent } from '@whoz-oss/agentos-api-client'
import { annotationsOf, DraftAnnotation, excerpt, locateQuote, toAnnotationRequests } from './message-annotations'

describe('message annotations', () => {
  it('reads the comments a message carries, in their order, and nothing else', () => {
    const message = {
      content: [
        { type: 'Annotation', eventId: 'm-1', quote: 'step 2', comment: 'too vague' },
        { type: 'Text', content: 'fix it' },
        { type: 'Annotation', eventId: 'm-1', quote: 'step 4', comment: 'wrong' },
      ],
    } as unknown as CaseMessageEvent

    expect(annotationsOf(message).map((annotation) => annotation.quote)).toEqual(['step 2', 'step 4'])
    expect(annotationsOf({ content: undefined } as unknown as CaseMessageEvent)).toEqual([])
  })

  it('posts the passage and the comment of each draft, not its local id nor its offsets', () => {
    const draft: DraftAnnotation = { id: 'a-1', eventId: 'm-1', quote: 'step 2', comment: 'why?', from: 3, to: 9 }

    expect(toAnnotationRequests([draft])).toEqual([{ eventId: 'm-1', quote: 'step 2', comment: 'why?' }])
  })

  it('cuts an excerpt on one line, with an ellipsis', () => {
    expect(excerpt('  one\n two  ')).toBe('one two')
    expect(excerpt('abcdefghij', 6)).toBe('abcde…')
  })

  it('never splits an emoji when it cuts an excerpt', () => {
    // 🚀 is two UTF-16 units: counted as one character, kept whole.
    expect(excerpt('abc🚀def', 5)).toBe('abc🚀…')
    expect(excerpt('abc🚀', 4)).toBe('abc🚀')
  })

  describe('locateQuote', () => {
    const text = 'Plan. Step one. Step two. Step one.'

    it('keeps the offsets the passage was selected at, between two identical passages', () => {
      expect(locateQuote(text, 'Step one', 26, 34)).toEqual({ from: 26, to: 34 })
    })

    it('finds the passage again without offsets, at its first occurrence', () => {
      expect(locateQuote(text, 'Step one')).toEqual({ from: 6, to: 14 })
    })

    it('ignores the whitespace a selection across blocks adds', () => {
      // The rendered list "<li>first</li><li>second</li>" has the text "firstsecond",
      // its selection reads "first\nsecond".
      expect(locateQuote('Items: firstsecond done', 'first\nsecond')).toEqual({ from: 7, to: 18 })
    })

    it('is null when the passage is not in the message', () => {
      expect(locateQuote(text, 'Step three')).toBeNull()
      expect(locateQuote(text, '   ')).toBeNull()
    })
  })
})
