import { Component, signal } from '@angular/core'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { By } from '@angular/platform-browser'
import { Subject } from 'rxjs'
import { AgentStateService } from '../../services/agent-state.service'
import { PromptStateService } from '../../services/prompt-state.service'
import { renderSanitizedMarkdown } from '../../services/markdown-renderer.service'
import { USER_PREFERENCES_PORT } from '../../services/user-preferences.service'
import { DraftAnnotation } from './message-annotations'
import { MessageAnnotatorComponent } from './message-annotator.component'

@Component({
  standalone: true,
  imports: [MessageAnnotatorComponent],
  template: `
    <div class="region" style="position: relative">
      <div #list class="list">
        <div data-message-id="m-1" data-annotatable>
          <p>First answer, with step two inside.</p>
          <p>Last line of the first.</p>
        </div>
        <time class="stamp">19:54</time>
        <div data-message-id="m-2" data-annotatable><p>Second answer.</p></div>
        <div data-message-id="m-3"><p>Not commentable.</p></div>
      </div>
      <agentos-message-annotator
        [container]="list"
        [drafts]="drafts()"
        [disabled]="disabled()"
        (added)="added.push($event)"
      />
    </div>
  `,
})
class HostComponent {
  readonly drafts = signal<DraftAnnotation[]>([])
  readonly disabled = signal(false)
  readonly added: Omit<DraftAnnotation, 'id'>[] = []
}

describe('MessageAnnotatorComponent', () => {
  let fixture: ComponentFixture<HostComponent>

  const el = (): HTMLElement => fixture.nativeElement
  const list = (): HTMLElement => el().querySelector('.list') as HTMLElement
  const button = (): HTMLButtonElement | null => el().querySelector('.message-annotator__button')
  const commentInput = (): HTMLTextAreaElement | null => el().querySelector('.selection-composer__input')

  function textNode(text: string): Text {
    const walker = document.createTreeWalker(list(), NodeFilter.SHOW_TEXT)
    for (let node = walker.nextNode(); node; node = walker.nextNode()) {
      if ((node.nodeValue ?? '').includes(text)) return node as Text
    }
    throw new Error(`"${text}" not found`)
  }

  /** Selects from [from] to [to] (two texts, possibly in two messages) and releases the mouse. */
  async function select(from: string, to = from): Promise<void> {
    const start = textNode(from)
    const end = textNode(to)
    const range = document.createRange()
    range.setStart(start, (start.nodeValue ?? '').indexOf(from))
    range.setEnd(end, (end.nodeValue ?? '').indexOf(to) + to.length)
    const selection = window.getSelection()!
    selection.removeAllRanges()
    selection.addRange(range)
    list().dispatchEvent(new MouseEvent('mouseup', { bubbles: true }))
    await settle()
  }

  /** Selects from [start] to [end], two (node, offset) points, and releases the mouse. */
  async function selectBetween(start: [Node, number], end: [Node, number]): Promise<void> {
    const range = document.createRange()
    range.setStart(...start)
    range.setEnd(...end)
    const selection = window.getSelection()!
    selection.removeAllRanges()
    selection.addRange(range)
    list().dispatchEvent(new MouseEvent('mouseup', { bubbles: true }))
    await settle()
  }

  const annotator = (): MessageAnnotatorComponent =>
    fixture.debugElement.query(By.directive(MessageAnnotatorComponent)).componentInstance

  async function writeComment(text: string): Promise<HTMLTextAreaElement> {
    button()!.click()
    await settle()
    const input = commentInput()!
    input.value = text
    input.dispatchEvent(new Event('input'))
    await settle()
    return input
  }

  async function settle(): Promise<void> {
    fixture.detectChanges()
    await fixture.whenStable()
    fixture.detectChanges()
  }

  beforeEach(async () => {
    TestBed.configureTestingModule({
      imports: [HostComponent],
      providers: [
        { provide: USER_PREFERENCES_PORT, useValue: { shouldSend: (e: KeyboardEvent) => e.key === 'Enter' } },
        { provide: PromptStateService, useValue: { listEffective: jest.fn() } },
        { provide: AgentStateService, useValue: { listEffective: jest.fn().mockReturnValue(new Subject()) } },
      ],
    })
    fixture = TestBed.createComponent(HostComponent)
    await settle()
  })

  afterEach(() => window.getSelection()?.removeAllRanges())

  it('offers to comment on a passage selected in an answer, then adds the comment written on it', async () => {
    await select('step two')
    expect(commentInput()).toBeNull()

    button()!.click()
    await settle()
    const input = commentInput()!
    expect(input.placeholder).toBe('Comment on this passage…')
    input.value = 'Why two?'
    input.dispatchEvent(new Event('input'))
    input.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true }))
    await settle()

    const text = 'First answer, with step two inside.'
    expect(fixture.componentInstance.added).toEqual([
      {
        eventId: 'm-1',
        quote: 'step two',
        comment: 'Why two?',
        from: text.indexOf('step two'),
        to: text.indexOf(' inside'),
      },
    ])
    expect(button()).toBeNull()
    expect(commentInput()).toBeNull()
  })

  it('offers nothing over two messages, in a message that cannot be commented, or when disabled', async () => {
    await select('step two', 'Second')
    expect(button()).toBeNull()

    await select('Not commentable')
    expect(button()).toBeNull()

    fixture.componentInstance.disabled.set(true)
    await settle()
    await select('step two')
    expect(button()).toBeNull()
  })

  it('says why no comment can be added once a message carries the most comments', async () => {
    const draft: DraftAnnotation = { id: 'a', eventId: 'm-2', quote: 'Second', comment: 'c', from: 0, to: 6 }
    fixture.componentInstance.drafts.set(Array.from({ length: 50 }, (_, index) => ({ ...draft, id: `a-${index}` })))
    await settle()

    await select('step two')

    expect(button()).toBeNull()
    expect(el().querySelector('.message-annotator__notice')?.textContent).toContain('at most 50 comments')
  })

  it('closes on Escape, and on a press elsewhere while nothing is written', async () => {
    await select('step two')
    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
    await settle()
    expect(button()).toBeNull()

    await select('step two')
    button()!.click()
    await settle()
    document.body.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }))
    await settle()
    expect(commentInput()).toBeNull()
  })

  it('keeps a comment being written on an Escape pressed elsewhere, closes on the Escape of its field', async () => {
    await select('step two')
    await writeComment('half written')

    document.body.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
    await settle()
    expect(commentInput()?.value).toBe('half written')

    commentInput()!.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true }))
    await settle()
    expect(commentInput()).toBeNull()
  })

  it('closes, comment written or not, when the chat asks it to', async () => {
    await select('step two')
    await writeComment('half written')

    annotator().close()
    await settle()

    expect(commentInput()).toBeNull()
    expect(annotator().isWriting()).toBe(false)
  })

  it('keeps a comment being written on a press elsewhere', async () => {
    await select('step two')
    button()!.click()
    await settle()
    const input = commentInput()!
    input.value = 'half written'
    input.dispatchEvent(new Event('input'))
    await settle()

    document.body.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }))
    await settle()

    expect(commentInput()?.value).toBe('half written')
  })

  it('clips a selection that ends just outside the message (a triple click on its last paragraph)', async () => {
    const last = textNode('Last line of the first.')
    await selectBetween([last, 0], [el().querySelector('.stamp')!, 0])

    expect(button()).not.toBeNull()
    // The document selection is clipped too: it shows what is commented.
    expect(window.getSelection()!.toString().trim()).toBe('Last line of the first.')
    const input = await writeComment('Why last?')
    input.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true }))
    await settle()

    expect(fixture.componentInstance.added.map((added) => [added.eventId, added.quote])).toEqual([
      ['m-1', 'Last line of the first.'],
    ])
  })

  it('clips a selection that starts outside any message to the message it ends in', async () => {
    const second = textNode('Second answer.')
    await selectBetween([textNode('19:54'), 0], [second, 'Second'.length])

    expect(button()).not.toBeNull()
    expect(window.getSelection()!.toString().trim()).toBe('Second')
  })

  it('says why a passage longer than the limit cannot be commented', async () => {
    const paragraph = list().querySelector('[data-message-id="m-2"] p')!
    paragraph.textContent = 'x'.repeat(10_001)
    await select('x'.repeat(10_001))

    expect(button()).toBeNull()
    expect(el().querySelector('.message-annotator__notice')?.textContent).toContain('shorter passage')
  })

  it('keeps a comment longer than the limit in its field, without adding it', async () => {
    await select('step two')
    const input = await writeComment('c'.repeat(10_001))
    input.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true }))
    await settle()

    expect(fixture.componentInstance.added).toEqual([])
    expect(commentInput()?.value).toHaveLength(10_001)
    expect(el().querySelector('.selection-composer__limit')).not.toBeNull()
  })

  it('tells the chat a comment is being written, until the field closes', async () => {
    await select('step two')
    expect(annotator().isWriting()).toBe(false)
    await writeComment('half')
    expect(annotator().isWriting()).toBe(true)

    commentInput()!.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true }))
    await settle()

    expect(annotator().isWriting()).toBe(false)
  })

  describe('highlights', () => {
    class FakeHighlight {
      readonly ranges: Range[]
      constructor(...ranges: Range[]) {
        this.ranges = ranges
      }
    }
    const registry = new Map<string, FakeHighlight>()
    const globals = globalThis as unknown as { CSS?: unknown; Highlight?: unknown }
    let originalCss: unknown
    let originalHighlight: unknown
    const scrolled = jest.fn()
    let originalScroll: unknown

    beforeEach(() => {
      registry.clear()
      originalCss = globals.CSS
      originalHighlight = globals.Highlight
      globals.Highlight = FakeHighlight
      globals.CSS = {
        highlights: {
          set: (name: string, highlight: FakeHighlight) => registry.set(name, highlight),
          delete: (name: string) => registry.delete(name),
        },
      }
      originalScroll = (Element.prototype as { scrollIntoView?: unknown }).scrollIntoView
      ;(Element.prototype as { scrollIntoView?: unknown }).scrollIntoView = scrolled
      scrolled.mockClear()
    })

    afterEach(() => {
      globals.CSS = originalCss
      globals.Highlight = originalHighlight
      ;(Element.prototype as { scrollIntoView?: unknown }).scrollIntoView = originalScroll
      jest.useRealTimers()
    })

    const texts = (name: string): string[] => (registry.get(name)?.ranges ?? []).map((range) => range.toString())

    it('marks the passages of the comments waiting for the next message', async () => {
      const text = 'First answer, with step two inside.'
      fixture.componentInstance.drafts.set([
        {
          id: 'a',
          eventId: 'm-1',
          quote: 'step two',
          comment: 'c',
          from: text.indexOf('step two'),
          to: text.indexOf(' inside'),
        },
        { id: 'b', eventId: 'm-2', quote: 'Second', comment: 'c', from: -1, to: -1 },
      ])
      await settle()

      expect(texts('agentos-annotation')).toEqual(['step two', 'Second'])

      fixture.componentInstance.drafts.set([])
      await settle()
      expect(registry.has('agentos-annotation')).toBe(false)
    })

    it('marks the passage being commented while its comment is written', async () => {
      await select('step two')
      expect(registry.has('agentos-annotation-active')).toBe(false)

      await writeComment('why?')

      expect(texts('agentos-annotation-active')).toEqual(['step two'])
    })

    it('scrolls to a passage it is asked to show, and marks it for a moment', async () => {
      jest.useFakeTimers()
      annotator().reveal('m-2', 'Second')

      expect(scrolled).toHaveBeenCalledTimes(1)
      expect(texts('agentos-annotation-active')).toEqual(['Second'])
      jest.advanceTimersByTime(1600)
      expect(registry.has('agentos-annotation-active')).toBe(false)
    })

    it('opens the collapsed code block that holds the passage before scrolling to it', () => {
      const code = Array.from({ length: 30 }, (_, i) => `line ${i + 1}`).join('\n')
      const message = document.createElement('div')
      message.setAttribute('data-message-id', 'm-4')
      message.setAttribute('data-annotatable', '')
      message.innerHTML = renderSanitizedMarkdown('```\n' + code + '\n```', { collapseLongCode: true })
      list().appendChild(message)
      const block = message.querySelector('.ds-md-code') as HTMLElement
      expect(block.classList.contains('ds-md-code--expanded')).toBe(false)

      annotator().reveal('m-4', 'line 25')

      expect(block.classList.contains('ds-md-code--expanded')).toBe(true)
      expect(message.querySelector('.ds-md-code__toggle')?.getAttribute('aria-expanded')).toBe('true')
      expect(scrolled).toHaveBeenCalledTimes(1)
    })

    it('still scrolls to the message when the passage is no longer found in it', () => {
      annotator().reveal('m-2', 'not there')

      expect(scrolled).toHaveBeenCalledTimes(1)
      expect(registry.has('agentos-annotation-active')).toBe(false)
    })
  })
})
