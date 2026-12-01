import { Component, signal } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { OptionListComponent, OptionListItem } from './option-list.component'

const OPTIONS: OptionListItem<string | null>[] = [
  { value: null, label: 'Default', description: 'Recommended' },
  { value: 'BIG', label: 'BIG' },
  { value: 'SMALL', label: 'SMALL', description: 'cheap' },
]

const sameCase = (a: string | null, b: string | null): boolean => (a ?? '').toLowerCase() === (b ?? '').toLowerCase()

@Component({
  standalone: true,
  imports: [OptionListComponent],
  template: `
    <ds-option-list
      [options]="options"
      [selected]="selected()"
      [compareWith]="compare"
      label="Models"
      idPrefix="test"
      (optionSelected)="picked.push($event)"
    />
  `,
})
class HostComponent {
  readonly options = OPTIONS
  readonly selected = signal<string | null>(null)
  readonly compare = sameCase
  readonly picked: (string | null)[] = []
}

describe('OptionListComponent', () => {
  function setup(selected: string | null = null) {
    TestBed.configureTestingModule({ imports: [HostComponent] })
    const fixture = TestBed.createComponent(HostComponent)
    fixture.componentInstance.selected.set(selected)
    fixture.detectChanges()
    const el = fixture.nativeElement as HTMLElement
    const list = () => el.querySelector<HTMLElement>('[role="listbox"]')!
    const options = () => Array.from(el.querySelectorAll<HTMLElement>('[role="option"]'))
    const press = (name: string): KeyboardEvent => {
      const event = new KeyboardEvent('keydown', { key: name, bubbles: true, cancelable: true })
      list().dispatchEvent(event)
      fixture.detectChanges()
      return event
    }
    return { fixture, host: fixture.componentInstance, el, list, options, press }
  }

  beforeAll(() => {
    // jsdom has no layout: scrolling the active option into view is a no-op there.
    Element.prototype.scrollIntoView = jest.fn()
  })
  afterEach(() => TestBed.resetTestingModule())

  it('is a named listbox of options with ids derived from the prefix', () => {
    const { list, options } = setup()

    expect(list().id).toBe('test-listbox')
    expect(list().getAttribute('aria-label')).toBe('Models')
    expect(list().getAttribute('tabindex')).toBe('0')
    expect(options().map((o) => o.id)).toEqual(['test-option-0', 'test-option-1', 'test-option-2'])
  })

  it('shows the label and the description of each option', () => {
    const { options } = setup()

    expect(options()[0]!.textContent).toContain('Default')
    expect(options()[0]!.textContent).toContain('Recommended')
    expect(options()[1]!.textContent?.trim()).toBe('BIG')
    expect(options()[2]!.textContent).toContain('cheap')
  })

  it('puts the checkmark and the selected state on the selected option only, through compareWith', () => {
    const { options, fixture, host } = setup('big')

    expect(options().map((o) => o.getAttribute('aria-selected'))).toEqual(['false', 'true', 'false'])
    expect(options().map((o) => o.querySelector('.ds-option-list__check') !== null)).toEqual([false, true, false])
    expect(options()[1]!.classList).toContain('ds-option-list__item--selected')

    host.selected.set(null)
    fixture.detectChanges()
    expect(options().map((o) => o.getAttribute('aria-selected'))).toEqual(['true', 'false', 'false'])
  })

  it('starts on the selected option, and names it as the active descendant', () => {
    const { list } = setup('SMALL')

    expect(list().getAttribute('aria-activedescendant')).toBe('test-option-2')
  })

  it('moves the active option with the arrows, Home and End, clamped, and cancels those keys', () => {
    const { list, press } = setup(null)
    const active = () => list().getAttribute('aria-activedescendant')

    expect(press('ArrowUp').defaultPrevented).toBe(true)
    expect(active()).toBe('test-option-0')
    press('ArrowDown')
    expect(active()).toBe('test-option-1')
    press('End')
    expect(active()).toBe('test-option-2')
    press('ArrowDown')
    expect(active()).toBe('test-option-2')
    press('Home')
    expect(active()).toBe('test-option-0')
    expect(Element.prototype.scrollIntoView).toHaveBeenCalled()
  })

  it('picks the active option on Enter and on Space', () => {
    const { host, press } = setup(null)

    press('ArrowDown')
    const enter = press('Enter')
    press('End')
    press(' ')

    expect(host.picked).toEqual(['BIG', 'SMALL'])
    expect(enter.defaultPrevented).toBe(true)
  })

  it('picks the option that is clicked, the null one included', () => {
    const { host, options } = setup('BIG')

    options()[2]!.click()
    options()[0]!.click()

    expect(host.picked).toEqual(['SMALL', null])
  })

  it('makes the hovered option the active one', () => {
    const { list, options, fixture } = setup(null)

    options()[2]!.dispatchEvent(new MouseEvent('mouseenter'))
    fixture.detectChanges()

    expect(list().getAttribute('aria-activedescendant')).toBe('test-option-2')
  })

  it('leaves Escape, Tab and the other keys to the host', () => {
    const { host, press } = setup(null)

    for (const name of ['Escape', 'Tab', 'a']) {
      expect(press(name).defaultPrevented).toBe(false)
    }
    expect(host.picked).toEqual([])
  })

  it('takes the focus when asked', () => {
    const { fixture, list } = setup()
    const list$ = fixture.debugElement.children[0]!.componentInstance as OptionListComponent<string | null>

    list$.focus()

    expect(document.activeElement).toBe(list())
  })
})
