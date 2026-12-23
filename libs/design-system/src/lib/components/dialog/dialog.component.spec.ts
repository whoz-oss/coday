import { Component, signal } from '@angular/core'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { DialogComponent, DsDialogRole } from './dialog.component'
import { DsDialogSize } from './dialog-size'

@Component({
  standalone: true,
  imports: [DialogComponent],
  template: `
    <button id="opener" type="button" (click)="open.set(true)">Open</button>
    @if (open()) {
      <ds-dialog
        heading="Delete the thing?"
        [description]="description()"
        [ariaDescribedBy]="ariaDescribedBy()"
        [size]="size()"
        [dialogRole]="role()"
        (dismissed)="dismissed = dismissed + 1"
      >
        @if (withContent()) {
          <button id="content-first" type="button" disabled>Disabled</button>
          <input id="content-field" type="text" />
          <button id="content-last" type="button" [attr.data-ds-dialog-focus]="marked() ? '' : null">Last</button>
        }
        @if (withRadios()) {
          <input id="radio-1" type="radio" name="g" />
          <input id="radio-2" type="radio" name="g" checked />
          <input id="radio-3" type="radio" name="g" />
          <input id="after-radios" type="text" />
        }
        @if (withUnreachable()) {
          <button id="hidden-attr" type="button" hidden>Hidden</button>
          <button id="inert-button" type="button" inert>Inert</button>
          <button id="display-none" type="button" style="display: none">None</button>
          <fieldset disabled><button id="in-fieldset" type="button">Fieldset</button></fieldset>
        }
        <p id="explainer">Explained</p>
        <ng-container ngProjectAs="[dsDialogActions]">
          <button id="action-cancel" type="button">Cancel</button>
          <button id="action-main" type="button">Delete</button>
        </ng-container>
      </ds-dialog>
    }
  `,
})
class HostComponent {
  readonly open = signal(true)
  readonly description = signal('')
  readonly ariaDescribedBy = signal<string | null>(null)
  readonly size = signal<DsDialogSize>('md')
  readonly role = signal<DsDialogRole>('dialog')
  readonly withContent = signal(true)
  readonly withRadios = signal(false)
  readonly withUnreachable = signal(false)
  readonly marked = signal(false)
  dismissed = 0
}

describe('DialogComponent', () => {
  let fixture: ComponentFixture<HostComponent>
  let host: HostComponent

  async function render(setup: (host: HostComponent) => void = () => undefined): Promise<void> {
    TestBed.configureTestingModule({ imports: [HostComponent] })
    fixture = TestBed.createComponent(HostComponent)
    host = fixture.componentInstance
    // The opener has the focus when the dialog is created, like a button that was just pressed.
    host.open.set(false)
    fixture.detectChanges()
    el('#opener').focus()
    setup(host)
    host.open.set(true)
    await settle()
  }

  async function settle(): Promise<void> {
    fixture.detectChanges()
    await fixture.whenStable()
    fixture.detectChanges()
  }

  const root = () => fixture.nativeElement as HTMLElement
  const el = (selector: string) => root().querySelector<HTMLElement>(selector)!
  const panel = () => el('.ds-dialog__panel')
  const backdrop = () => el('.ds-dialog__backdrop')
  const press = (target: HTMLElement, key: string, init: KeyboardEventInit = {}): KeyboardEvent => {
    const event = new KeyboardEvent('keydown', { key, bubbles: true, cancelable: true, ...init })
    target.dispatchEvent(event)
    return event
  }

  afterEach(() => TestBed.resetTestingModule())

  describe('roles and names', () => {
    it('is a modal dialog named by its heading, with no role or title attribute on the host', async () => {
      await render()

      expect(panel().getAttribute('role')).toBe('dialog')
      expect(panel().getAttribute('aria-modal')).toBe('true')
      const title = el('h2')
      expect(title.textContent).toContain('Delete the thing?')
      expect(panel().getAttribute('aria-labelledby')).toBe(title.id)
      const dialogHost = el('ds-dialog')
      expect(dialogHost.hasAttribute('role')).toBe(false)
      expect(dialogHost.hasAttribute('title')).toBe(false)
    })

    it('can be an alertdialog', async () => {
      await render((h) => h.role.set('alertdialog'))

      expect(panel().getAttribute('role')).toBe('alertdialog')
    })

    it('is described by its description paragraph', async () => {
      await render((h) => h.description.set('This cannot be undone.'))

      const description = el('.ds-dialog__description')
      expect(description.textContent).toContain('This cannot be undone.')
      expect(panel().getAttribute('aria-describedby')).toBe(description.id)
    })

    it('is described by an element of the content when one is given, over the description', async () => {
      await render((h) => {
        h.description.set('This cannot be undone.')
        h.ariaDescribedBy.set('explainer')
      })

      expect(panel().getAttribute('aria-describedby')).toBe('explainer')
    })

    it('has no description and no aria-describedby when neither is given', async () => {
      await render()

      expect(root().querySelector('.ds-dialog__description')).toBeNull()
      expect(panel().hasAttribute('aria-describedby')).toBe(false)
    })

    it('gives each dialog its own title id', async () => {
      await render()
      const first = el('h2').id
      TestBed.resetTestingModule()
      await render()

      expect(el('h2').id).not.toBe(first)
    })
  })

  describe('size', () => {
    it.each([
      ['sm', '28rem'],
      ['md', '32rem'],
      ['lg', '47.5rem'],
    ] as const)('the %s size is %s wide at most', async (size, width) => {
      await render((h) => h.size.set(size))

      expect(panel().style.maxWidth).toBe(width)
    })
  })

  describe('initial focus', () => {
    it('goes to the element marked data-ds-dialog-focus', async () => {
      await render((h) => h.marked.set(true))

      expect(document.activeElement).toBe(el('#content-last'))
    })

    it('goes to the first enabled focusable of the content, disabled ones skipped', async () => {
      await render()

      expect(document.activeElement).toBe(el('#content-field'))
    })

    it('goes to the first action when the content has nothing focusable', async () => {
      await render((h) => h.withContent.set(false))

      expect(document.activeElement).toBe(el('#action-cancel'))
    })
  })

  describe('focus trap', () => {
    it('wraps Tab from the last focusable to the first', async () => {
      await render()
      el('#action-main').focus()

      const event = press(el('#action-main'), 'Tab')

      expect(event.defaultPrevented).toBe(true)
      expect(document.activeElement).toBe(el('#content-field'))
    })

    it('wraps Shift+Tab from the first focusable to the last', async () => {
      await render()
      el('#content-field').focus()

      const event = press(el('#content-field'), 'Tab', { shiftKey: true })

      expect(event.defaultPrevented).toBe(true)
      expect(document.activeElement).toBe(el('#action-main'))
    })

    it('moves the focus itself between two stops in the middle', async () => {
      await render()
      el('#content-last').focus()

      const event = press(el('#content-last'), 'Tab')

      expect(event.defaultPrevented).toBe(true)
      expect(document.activeElement).toBe(el('#action-cancel'))
    })

    it('goes to the first stop on Tab and the last on Shift+Tab when the focus is on the panel', async () => {
      await render()
      panel().focus()
      press(panel(), 'Tab')
      expect(document.activeElement).toBe(el('#content-field'))

      panel().focus()
      press(panel(), 'Tab', { shiftKey: true })
      expect(document.activeElement).toBe(el('#action-main'))
    })

    it('never focuses what is hidden, inert, display none or in a disabled fieldset', async () => {
      await render((h) => h.withUnreachable.set(true))
      const reached = new Set<string>()
      el('#content-field').focus()
      for (let i = 0; i < 8; i++) {
        press(document.activeElement as HTMLElement, 'Tab')
        reached.add((document.activeElement as HTMLElement).id)
      }
      for (let i = 0; i < 8; i++) {
        press(document.activeElement as HTMLElement, 'Tab', { shiftKey: true })
        reached.add((document.activeElement as HTMLElement).id)
      }

      expect([...reached].sort()).toEqual(['action-cancel', 'action-main', 'content-field', 'content-last'])
    })

    describe('with a radio group', () => {
      const withRadios = (h: HostComponent) => {
        h.withContent.set(false)
        h.withRadios.set(true)
      }

      it('puts the initial focus on the checked radio', async () => {
        await render(withRadios)

        expect(document.activeElement).toBe(el('#radio-2'))
      })

      it('leaves the group on Shift+Tab to the last action, and stays in the dialog', async () => {
        await render(withRadios)

        const event = press(el('#radio-2'), 'Tab', { shiftKey: true })

        expect(event.defaultPrevented).toBe(true)
        expect(document.activeElement).toBe(el('#action-main'))
      })

      it('comes back to the checked radio on Tab from the last action', async () => {
        await render(withRadios)
        el('#action-main').focus()

        press(el('#action-main'), 'Tab')

        expect(document.activeElement).toBe(el('#radio-2'))
      })

      it('goes from the checked radio to the next stop, not to the third radio', async () => {
        await render(withRadios)

        press(el('#radio-2'), 'Tab')

        expect(document.activeElement).toBe(el('#after-radios'))
      })

      it('treats a radio of the group that is focused but not checked as the group stop', async () => {
        await render(withRadios)
        el('#radio-3').focus()

        press(el('#radio-3'), 'Tab')

        expect(document.activeElement).toBe(el('#after-radios'))
      })
    })

    it('keeps the focus on the panel when nothing inside can take it', async () => {
      await render((h) => h.withContent.set(false))
      el('#action-cancel').remove()
      el('#action-main').remove()

      const event = press(panel(), 'Tab')

      expect(event.defaultPrevented).toBe(true)
      expect(document.activeElement).toBe(panel())
    })

    it('brings back into the panel a focus moved outside while open', async () => {
      await render()

      el('#opener').focus()

      expect(panel().contains(document.activeElement)).toBe(true)
    })

    it('brings a focus that lands on the backdrop back to the first stop, and Tab stays on the stops', async () => {
      await render()

      expect(backdrop().getAttribute('tabindex')).toBe('-1')
      backdrop().focus()
      expect(document.activeElement).toBe(el('#content-field'))

      backdrop().focus()
      press(document.activeElement as HTMLElement, 'Tab')
      expect(panel().contains(document.activeElement)).toBe(true)
      expect(document.activeElement).toBe(el('#content-last'))

      backdrop().focus()
      press(document.activeElement as HTMLElement, 'Tab', { shiftKey: true })
      expect(panel().contains(document.activeElement)).toBe(true)
    })
  })

  describe('dismissal', () => {
    it('emits dismissed once on Escape', async () => {
      await render()

      press(panel(), 'Escape')

      expect(host.dismissed).toBe(1)
    })

    it('emits dismissed on a click on the backdrop itself, not on a click in the panel', async () => {
      await render()

      panel().click()
      expect(host.dismissed).toBe(0)

      backdrop().click()
      expect(host.dismissed).toBe(1)
    })

    it('never closes itself: the host decides', async () => {
      await render()

      backdrop().click()
      await settle()

      expect(root().querySelector('ds-dialog')).not.toBeNull()
    })
  })

  describe('focus restoration', () => {
    it('gives the focus back to the opener when the host closes it', async () => {
      await render()
      expect(document.activeElement).not.toBe(el('#opener'))

      host.open.set(false)
      await settle()

      expect(document.activeElement).toBe(el('#opener'))
    })

    it('does not fail when the opener was removed meanwhile', async () => {
      await render()
      el('#opener').remove()

      host.open.set(false)
      await settle()

      expect(root().querySelector('ds-dialog')).toBeNull()
    })
  })
})
