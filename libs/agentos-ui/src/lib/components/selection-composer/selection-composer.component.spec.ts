import { ComponentFixture, TestBed } from '@angular/core/testing'
import { Subject } from 'rxjs'
import { AgentStateService } from '../../services/agent-state.service'
import { PromptStateService } from '../../services/prompt-state.service'
import { USER_PREFERENCES_PORT } from '../../services/user-preferences.service'
import { ComposerAutocompleteService } from '../composer-autocomplete/composer-autocomplete.service'
import { SelectionComposerComponent } from './selection-composer.component'

describe('SelectionComposerComponent', () => {
  let fixture: ComponentFixture<SelectionComposerComponent>

  const el = (): HTMLElement => fixture.nativeElement
  const input = (): HTMLTextAreaElement => el().querySelector('.selection-composer__input') as HTMLTextAreaElement

  beforeEach(() => {
    TestBed.configureTestingModule({
      imports: [SelectionComposerComponent],
      providers: [
        { provide: USER_PREFERENCES_PORT, useValue: { shouldSend: (e: KeyboardEvent) => e.key === 'Enter' } },
        { provide: PromptStateService, useValue: { listEffective: jest.fn() } },
        { provide: AgentStateService, useValue: { listEffective: jest.fn().mockReturnValue(new Subject()) } },
      ],
    })
    fixture = TestBed.createComponent(SelectionComposerComponent)
    fixture.detectChanges()
  })

  function write(text: string): void {
    input().value = text
    input().dispatchEvent(new Event('input'))
    fixture.detectChanges()
  }

  it('has a short placeholder, one line high by default', () => {
    expect(input().placeholder).toBe('Ask an agent… (@ to pick one)')
    expect(input().rows).toBe(1)
  })

  it('does not take the focus on its own', () => {
    expect(document.activeElement).not.toBe(input())
  })

  it('tells whether an instruction is written', () => {
    expect(fixture.componentInstance.hasText()).toBe(false)
    write('  ')
    expect(fixture.componentInstance.hasText()).toBe(false)
    write('fix it')
    expect(fixture.componentInstance.hasText()).toBe(true)
  })

  it('takes a typed key and the focus, with the caret after it', () => {
    document.body.appendChild(el())
    fixture.componentInstance.type('h')
    fixture.detectChanges()
    TestBed.flushEffects?.()
    fixture.detectChanges()
    expect(input().value).toBe('h')
    expect(fixture.componentInstance.isFocused()).toBe(true)
    el().remove()
  })

  it('opens its suggestions away from the selection when asked to', () => {
    expect(el().querySelector('.selection-composer--suggestions-below')).toBeNull()
    fixture.componentRef.setInput('suggestionsPlacement', 'below')
    fixture.detectChanges()
    expect(el().querySelector('.selection-composer--suggestions-below')).not.toBeNull()
  })

  it('sends the trimmed instruction on Enter and closes on Escape', () => {
    const sent = jest.fn()
    const closed = jest.fn()
    fixture.componentInstance.sent.subscribe(sent)
    fixture.componentInstance.closed.subscribe(closed)
    write(' @Writer fix ')
    input().dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', cancelable: true }))
    expect(sent).toHaveBeenCalledWith('@Writer fix')
    input().dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', cancelable: true }))
    expect(closed).toHaveBeenCalledTimes(1)
  })

  it('looks for agents on @ only while agent mentions are on', () => {
    const autocomplete = fixture.debugElement.injector.get(ComposerAutocompleteService)
    const lookup = jest.spyOn(autocomplete, 'onInput')
    write('ask @Wri')
    expect(lookup).toHaveBeenCalledTimes(1)

    fixture.componentRef.setInput('agentMentions', false)
    fixture.detectChanges()
    write('ask @Writ')

    expect(lookup).toHaveBeenCalledTimes(1)
    expect(fixture.componentInstance['value']()).toBe('ask @Writ')
  })

  it('takes its labels and its send icon from its inputs', () => {
    fixture.componentRef.setInput('placeholder', 'Comment on this passage…')
    fixture.componentRef.setInput('label', 'Comment on the selected passage')
    fixture.componentRef.setInput('sendTitle', 'Add the comment')
    fixture.componentRef.setInput('sendIcon', 'add_comment')
    fixture.detectChanges()

    expect(input().placeholder).toBe('Comment on this passage…')
    expect(input().getAttribute('aria-label')).toBe('Comment on the selected passage')
    expect(el().querySelector('.selection-composer__send button')?.getAttribute('title')).toBe('Add the comment')
    expect(el().querySelector('.selection-composer__send mat-icon')?.textContent?.trim()).toBe('add_comment')
  })

  it('keeps a text longer than its maximum and does not send it, saying why', () => {
    const sent = jest.fn()
    fixture.componentInstance.sent.subscribe(sent)
    fixture.componentRef.setInput('maxLength', 5)
    write('123456')

    input().dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', cancelable: true }))
    fixture.detectChanges()

    expect(sent).not.toHaveBeenCalled()
    expect(input().value).toBe('123456')
    expect(el().querySelector('.selection-composer__limit')?.textContent).toContain('6 / 5 characters')
    expect(el().querySelector('.selection-composer__send button')?.hasAttribute('disabled')).toBe(true)

    write('12345')
    expect(el().querySelector('.selection-composer__limit')).toBeNull()
    input().dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', cancelable: true }))
    expect(sent).toHaveBeenCalledWith('12345')
  })
})
