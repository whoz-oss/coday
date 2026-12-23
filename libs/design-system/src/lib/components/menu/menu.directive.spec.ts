import { Component, signal } from '@angular/core'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { MenuItemDirective } from './menu-item.directive'
import { MenuSeparatorDirective } from './menu-separator.directive'
import { MenuDirective } from './menu.directive'

@Component({
  selector: 'ds-test-child-item',
  standalone: true,
  imports: [MenuItemDirective],
  template: `<button id="child-item" dsMenuItem>Child</button>`,
})
class ChildItemComponent {}

@Component({
  standalone: true,
  imports: [MenuDirective, MenuItemDirective, MenuSeparatorDirective, ChildItemComponent],
  template: `
    <div id="outer" (keydown)="outerKeydowns = outerKeydowns + 1">
      <button id="trigger" type="button">Open</button>
      <button id="elsewhere" type="button">Elsewhere</button>
      @if (open()) {
        <div dsMenu id="menu" aria-label="Test menu" (dismissed)="dismissed.push($event)">
          <button id="first" dsMenuItem>First</button>
          <button id="second" dsMenuItem disabled>Second</button>
          <div id="separator" dsMenuSeparator></div>
          <button id="toggle" dsMenuItem [checked]="toggled()">Toggle</button>
          <ds-test-child-item />
        </div>
      }
    </div>
  `,
})
class HostComponent {
  readonly open = signal(true)
  readonly toggled = signal(false)
  readonly dismissed: Event[] = []
  outerKeydowns = 0
}

describe('MenuDirective', () => {
  let fixture: ComponentFixture<HostComponent>
  let host: HostComponent

  async function settle(): Promise<void> {
    fixture.detectChanges()
    await fixture.whenStable()
    fixture.detectChanges()
  }

  /** The trigger has the focus when the menu is created, like a button that was just pressed. */
  async function render(): Promise<void> {
    TestBed.configureTestingModule({ imports: [HostComponent] })
    fixture = TestBed.createComponent(HostComponent)
    host = fixture.componentInstance
    host.open.set(false)
    fixture.detectChanges()
    el('#trigger').focus()
    host.open.set(true)
    await settle()
  }

  const root = () => fixture.nativeElement as HTMLElement
  const el = (selector: string) => root().querySelector<HTMLElement>(selector)!
  const press = (target: HTMLElement, key: string, init: KeyboardEventInit = {}): KeyboardEvent => {
    const event = new KeyboardEvent('keydown', { key, bubbles: true, cancelable: true, ...init })
    target.dispatchEvent(event)
    return event
  }
  const activeId = () => document.activeElement?.id

  afterEach(() => TestBed.resetTestingModule())

  describe('roles and look', () => {
    it('is a menu with the menu look', async () => {
      await render()

      expect(el('#menu').getAttribute('role')).toBe('menu')
      expect(el('#menu').classList).toContain('ds-menu')
      expect(el('#menu').getAttribute('aria-label')).toBe('Test menu')
    })

    it('makes an action a menuitem out of the Tab order, with a button type', async () => {
      await render()

      const first = el('#first')
      expect(first.getAttribute('role')).toBe('menuitem')
      expect(first.getAttribute('tabindex')).toBe('-1')
      expect(first.getAttribute('type')).toBe('button')
      expect(first.classList).toContain('ds-menu-item')
      expect(first.hasAttribute('aria-checked')).toBe(false)
    })

    it('makes a toggle a menuitemcheckbox whose aria-checked follows the input', async () => {
      await render()

      expect(el('#toggle').getAttribute('role')).toBe('menuitemcheckbox')
      expect(el('#toggle').getAttribute('aria-checked')).toBe('false')
      host.toggled.set(true)
      await settle()
      expect(el('#toggle').getAttribute('aria-checked')).toBe('true')
    })

    it('makes a separator a role=separator rule', async () => {
      await render()

      expect(el('#separator').getAttribute('role')).toBe('separator')
      expect(el('#separator').classList).toContain('ds-menu-separator')
    })
  })

  describe('focus', () => {
    it('puts the focus on the first item when it opens', async () => {
      await render()

      expect(activeId()).toBe('first')
    })

    it('gives the focus back to the trigger when it closes with the focus inside', async () => {
      await render()
      expect(activeId()).toBe('first')

      host.open.set(false)
      await settle()

      expect(activeId()).toBe('trigger')
    })

    it('leaves the focus where it is when it closes after the focus moved outside', async () => {
      await render()
      el('#elsewhere').focus()

      host.open.set(false)
      await settle()

      expect(activeId()).toBe('elsewhere')
    })
  })

  describe('keyboard', () => {
    it('moves to the next enabled item with ArrowDown, skipping a disabled one, and wraps', async () => {
      await render()

      press(el('#first'), 'ArrowDown')
      expect(activeId()).toBe('toggle')
      press(el('#toggle'), 'ArrowDown')
      expect(activeId()).toBe('child-item')
      press(el('#child-item'), 'ArrowDown')
      expect(activeId()).toBe('first')
    })

    it('moves to the previous enabled item with ArrowUp and wraps', async () => {
      await render()

      press(el('#first'), 'ArrowUp')
      expect(activeId()).toBe('child-item')
      press(el('#child-item'), 'ArrowUp')
      expect(activeId()).toBe('toggle')
    })

    it('prevents the default of the arrows', async () => {
      await render()

      expect(press(el('#first'), 'ArrowDown').defaultPrevented).toBe(true)
      expect(press(el('#toggle'), 'ArrowUp').defaultPrevented).toBe(true)
    })

    it('goes to the first item with Home and to the last with End', async () => {
      await render()

      press(el('#first'), 'End')
      expect(activeId()).toBe('child-item')
      press(el('#child-item'), 'Home')
      expect(activeId()).toBe('first')
    })

    it('reaches an item rendered by a child component', async () => {
      await render()

      press(el('#first'), 'End')

      expect(document.activeElement).toBe(el('#child-item'))
    })

    it('emits dismissed once on Escape, prevents it and stops it before the enclosing element', async () => {
      await render()

      const event = press(el('#first'), 'Escape')

      expect(host.dismissed).toHaveLength(1)
      expect(host.dismissed[0]).toBe(event)
      expect(event.defaultPrevented).toBe(true)
      expect(host.outerKeydowns).toBe(0)
    })

    it('emits dismissed on Tab and lets the focus move on', async () => {
      await render()

      const event = press(el('#first'), 'Tab')

      expect(host.dismissed).toHaveLength(1)
      expect(event.defaultPrevented).toBe(false)
    })

    it('ignores a key pressed with Ctrl, Meta or Alt', async () => {
      await render()

      press(el('#first'), 'ArrowDown', { ctrlKey: true })
      press(el('#first'), 'Escape', { metaKey: true })
      press(el('#first'), 'Tab', { altKey: true })

      expect(activeId()).toBe('first')
      expect(host.dismissed).toHaveLength(0)
    })
  })
})
