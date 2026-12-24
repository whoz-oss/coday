import { Component, signal } from '@angular/core'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { PopoverDirective } from './popover.directive'

@Component({
  imports: [PopoverDirective],
  template: `
    <div id="outer" tabindex="-1" (keydown)="outerKeydowns = outerKeydowns + 1">
      <button id="trigger" type="button">Open</button>
      <button id="elsewhere" type="button">Elsewhere</button>
      @if (open()) {
        <div dsPopover id="popover" aria-label="Test" (dismissed)="dismissed.push($event)">
          <input id="filter" aria-label="Filter" />
          <button id="first" type="button">First</button>
          <button id="second" type="button">Second</button>
        </div>
      }
    </div>
  `,
})
class HostComponent {
  readonly open = signal(true)
  readonly dismissed: Event[] = []
  outerKeydowns = 0
}

describe('PopoverDirective', () => {
  let fixture: ComponentFixture<HostComponent>
  let host: HostComponent

  async function settle(): Promise<void> {
    fixture.detectChanges()
    await fixture.whenStable()
    fixture.detectChanges()
  }

  /** The trigger has the focus when the popover is created, like a button that was just pressed. */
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

  it('is a non-modal dialog with the popover look', async () => {
    await render()

    expect(el('#popover').getAttribute('role')).toBe('dialog')
    expect(el('#popover').hasAttribute('aria-modal')).toBe(false)
    expect(el('#popover').classList).toContain('ds-popover')
    expect(el('#popover').getAttribute('aria-label')).toBe('Test')
  })

  it('leaves the initial focus to its content', async () => {
    await render()

    expect(activeId()).toBe('trigger')
  })

  describe('Escape', () => {
    it('emits dismissed once, prevents it and stops it before the enclosing element', async () => {
      await render()

      const event = press(el('#filter'), 'Escape')

      expect(host.dismissed).toHaveLength(1)
      expect(host.dismissed[0]).toBe(event)
      expect(event.defaultPrevented).toBe(true)
      expect(host.outerKeydowns).toBe(0)
    })

    it('works from any control inside', async () => {
      await render()

      press(el('#second'), 'Escape')

      expect(host.dismissed).toHaveLength(1)
    })

    it('ignores Escape pressed with Ctrl, Meta or Alt', async () => {
      await render()

      press(el('#filter'), 'Escape', { ctrlKey: true })
      press(el('#filter'), 'Escape', { metaKey: true })
      press(el('#filter'), 'Escape', { altKey: true })

      expect(host.dismissed).toHaveLength(0)
    })
  })

  it('leaves Tab to the browser: not prevented, not dismissed', async () => {
    await render()

    const event = press(el('#first'), 'Tab')

    expect(event.defaultPrevented).toBe(false)
    expect(host.dismissed).toHaveLength(0)
    expect(host.outerKeydowns).toBe(1)
  })

  describe('focus on close', () => {
    it('gives the focus back to the trigger when it closes with the focus inside', async () => {
      await render()
      el('#first').focus()

      host.open.set(false)
      await settle()

      expect(activeId()).toBe('trigger')
    })

    it('leaves the focus where it is when it closes after the focus moved outside', async () => {
      await render()
      el('#first').focus()
      el('#elsewhere').focus()

      host.open.set(false)
      await settle()

      expect(activeId()).toBe('elsewhere')
    })
  })
})
