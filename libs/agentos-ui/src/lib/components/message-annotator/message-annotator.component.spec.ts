import { Component, signal } from '@angular/core'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { Subject } from 'rxjs'
import { AgentStateService } from '../../services/agent-state.service'
import { PromptStateService } from '../../services/prompt-state.service'
import { USER_PREFERENCES_PORT } from '../../services/user-preferences.service'
import { DraftAnnotation } from './message-annotations'
import { MessageAnnotatorComponent } from './message-annotator.component'

@Component({
  standalone: true,
  imports: [MessageAnnotatorComponent],
  template: `
    <div class="region" style="position: relative">
      <div #list class="list">
        <div data-message-id="m-1" data-annotatable><p>First answer, with step two inside.</p></div>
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

  it('offers nothing for a selection over two messages, in a message that cannot be commented, or when disabled', async () => {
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
})
