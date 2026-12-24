import { Component, signal } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { OptionContentDirective } from './option-content.directive'
import { OptionListComponent, OptionListItem, OptionListLayout } from './option-list.component'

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

const GROUPED: OptionListItem<string | null>[] = [
  { value: 'A', label: 'A', group: 'Recent' },
  { value: 'B', label: 'B', group: 'Other' },
  { value: 'C', label: 'C', group: 'Other' },
  { value: 'D', label: 'D' },
]

@Component({
  standalone: true,
  imports: [OptionListComponent],
  template: `
    <ds-option-list
      [options]="options()"
      [selected]="selected()"
      [(active)]="active"
      idPrefix="grp"
      (optionSelected)="picked.push($event)"
    />
  `,
})
class ControlledHostComponent {
  readonly options = signal<OptionListItem<string | null>[]>(GROUPED)
  readonly selected = signal<string | null>(null)
  readonly active = signal<number | null>(null)
  readonly picked: (string | null)[] = []
}

describe('OptionListComponent groups and controlled active option', () => {
  function setup() {
    TestBed.configureTestingModule({ imports: [ControlledHostComponent] })
    const fixture = TestBed.createComponent(ControlledHostComponent)
    fixture.detectChanges()
    const el = fixture.nativeElement as HTMLElement
    const list = () => el.querySelector<HTMLElement>('[role="listbox"]')!
    const options = () => Array.from(el.querySelectorAll<HTMLElement>('[role="option"]'))
    const press = (name: string) => {
      list().dispatchEvent(new KeyboardEvent('keydown', { key: name, bubbles: true, cancelable: true }))
      fixture.detectChanges()
    }
    const instance = () => fixture.debugElement.children[0]!.componentInstance as OptionListComponent<string | null>
    return { fixture, host: fixture.componentInstance, el, list, options, press, instance }
  }

  beforeAll(() => {
    Element.prototype.scrollIntoView = jest.fn()
  })
  afterEach(() => TestBed.resetTestingModule())

  it('renders a presentational header once per change of group, without changing option ids', () => {
    const { el, options } = setup()

    const headers = Array.from(el.querySelectorAll<HTMLElement>('.ds-option-list__group'))

    expect(headers.map((h) => h.textContent?.trim())).toEqual(['Recent', 'Other'])
    expect(headers.every((h) => h.getAttribute('role') === 'presentation')).toBe(true)
    expect(options().map((o) => o.id)).toEqual(['grp-option-0', 'grp-option-1', 'grp-option-2', 'grp-option-3'])
  })

  it('shows no header when no option has a group', () => {
    const { el, host, fixture } = setup()

    host.options.set([{ value: 'A', label: 'A' }])
    fixture.detectChanges()

    expect(el.querySelectorAll('.ds-option-list__group')).toHaveLength(0)
  })

  it('follows the active index given by the host, clamped, over the selected option', () => {
    const { list, host, fixture } = setup()
    host.selected.set('C')
    fixture.detectChanges()
    expect(list().getAttribute('aria-activedescendant')).toBe('grp-option-2')

    host.active.set(1)
    fixture.detectChanges()
    expect(list().getAttribute('aria-activedescendant')).toBe('grp-option-1')

    host.active.set(99)
    fixture.detectChanges()
    expect(list().getAttribute('aria-activedescendant')).toBe('grp-option-3')
  })

  it('writes the keys and the hover back to the host', () => {
    const { host, options, press, fixture } = setup()
    host.active.set(0)
    fixture.detectChanges()

    press('ArrowDown')
    expect(host.active()).toBe(1)
    press('End')
    expect(host.active()).toBe(3)
    options()[2]!.dispatchEvent(new MouseEvent('mouseenter'))
    expect(host.active()).toBe(2)
  })

  it('can be driven with navigate(), Enter included', () => {
    const { host, instance, fixture } = setup()
    host.active.set(0)
    fixture.detectChanges()

    instance().navigate('ArrowDown')
    instance().navigate('ArrowDown')
    instance().navigate('ArrowUp')
    instance().navigate('Enter')

    expect(host.active()).toBe(1)
    expect(host.picked).toEqual(['B'])
  })

  it('exposes the id of the active option, and null without options', () => {
    const { host, instance, fixture } = setup()
    host.active.set(2)
    fixture.detectChanges()
    expect(instance().activeOptionId()).toBe('grp-option-2')

    host.options.set([])
    fixture.detectChanges()
    expect(instance().activeOptionId()).toBeNull()
  })
})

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

interface Extra {
  hint: string
}

@Component({
  imports: [OptionListComponent, OptionContentDirective],
  template: `
    <ds-option-list [options]="options" idPrefix="cus" label="Custom">
      <ng-template dsOptionContent let-option let-index="index">
        <span class="ds-option-list__label custom-label">{{ index }}:{{ option.label }}</span>
        <span class="ds-option-list__description custom-description">{{ option.value.hint }}</span>
      </ng-template>
    </ds-option-list>
  `,
})
class CustomContentHostComponent {
  readonly options: OptionListItem<Extra>[] = [
    { value: { hint: 'one' }, label: '/one' },
    { value: { hint: 'two' }, label: '/two' },
    { value: { hint: 'three' }, label: '/three' },
  ]
}

@Component({
  imports: [OptionListComponent],
  template: `
    <ds-option-list
      [options]="options()"
      [selected]="selected()"
      [layout]="layout()"
      [focusable]="focusable()"
      idPrefix="ext"
      label="Extra"
    />
  `,
})
class ExtendedHostComponent {
  readonly options = signal<OptionListItem<Extra>[]>([
    { value: { hint: 'one' }, label: '/one', group: 'First' },
    { value: { hint: 'two' }, label: '/two', group: 'Second', ariaLabel: 'Second command' },
    { value: { hint: 'three' }, label: '/three', group: 'Second' },
  ])
  readonly selected = signal<Extra>(null as unknown as Extra)
  readonly layout = signal<OptionListLayout>('stacked')
  readonly focusable = signal(true)
}

describe('OptionListComponent layout, row template, focus and chosen value', () => {
  function setup() {
    TestBed.configureTestingModule({ imports: [ExtendedHostComponent] })
    const fixture = TestBed.createComponent(ExtendedHostComponent)
    fixture.detectChanges()
    const el = fixture.nativeElement as HTMLElement
    const list = () => el.querySelector<HTMLElement>('[role="listbox"]')!
    const options = () => Array.from(el.querySelectorAll<HTMLElement>('[role="option"]'))
    return { fixture, host: fixture.componentInstance, el, list, options }
  }

  afterEach(() => TestBed.resetTestingModule())

  it('adds the columns class only for the columns layout', () => {
    const { fixture, host, list } = setup()
    expect(list().classList).not.toContain('ds-option-list--columns')

    host.layout.set('columns')
    fixture.detectChanges()

    expect(list().classList).toContain('ds-option-list--columns')
  })

  it('renders the row template instead of the label and description, with the option and its index', () => {
    TestBed.configureTestingModule({ imports: [CustomContentHostComponent] })
    const fixture = TestBed.createComponent(CustomContentHostComponent)
    fixture.detectChanges()
    const options = Array.from((fixture.nativeElement as HTMLElement).querySelectorAll<HTMLElement>('[role="option"]'))

    expect(options.map((o) => o.querySelector('.custom-label')?.textContent)).toEqual(['0:/one', '1:/two', '2:/three'])
    expect(options.map((o) => o.querySelector('.custom-description')?.textContent)).toEqual(['one', 'two', 'three'])
    expect(options[0]!.querySelectorAll('.ds-option-list__label')).toHaveLength(1)
  })

  it('names an option with its ariaLabel when it has one', () => {
    const { options } = setup()

    expect(options().map((o) => o.getAttribute('aria-label'))).toEqual([null, 'Second command', null])
  })

  it('separates every group but the first', () => {
    const { el } = setup()
    const groups = Array.from(el.querySelectorAll<HTMLElement>('.ds-option-list__group'))

    expect(groups.map((g) => g.classList.contains('ds-option-list__group--separated'))).toEqual([false, true])
  })

  it('stays in the Tab order and takes the press by default', () => {
    const { list, options } = setup()
    const press = new MouseEvent('mousedown', { bubbles: true, cancelable: true })

    options()[0]!.dispatchEvent(press)

    expect(list().getAttribute('tabindex')).toBe('0')
    expect(press.defaultPrevented).toBe(false)
  })

  it('leaves the Tab order and cancels a press when it is not focusable', () => {
    const { fixture, host, list, options } = setup()
    host.focusable.set(false)
    fixture.detectChanges()
    const press = new MouseEvent('mousedown', { bubbles: true, cancelable: true })

    options()[0]!.dispatchEvent(press)

    expect(list().hasAttribute('tabindex')).toBe(false)
    expect(press.defaultPrevented).toBe(true)
  })

  it('marks no option as chosen when no value is selected, whatever the active row', () => {
    const { options } = setup()

    expect(options().map((o) => o.getAttribute('aria-selected'))).toEqual(['false', 'false', 'false'])
    expect(options()[0]!.classList).toContain('ds-option-list__item--active')
  })
})
