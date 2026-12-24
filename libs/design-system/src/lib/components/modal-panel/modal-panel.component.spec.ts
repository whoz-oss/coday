import { Component, signal } from '@angular/core'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { DialogComponent } from '../dialog/dialog.component'
import { DsModalPanelSide, ModalPanelComponent } from './modal-panel.component'

@Component({
  imports: [ModalPanelComponent, DialogComponent],
  template: `
    <button id="opener" type="button">Open</button>
    @if (open()) {
      <ds-modal-panel label="Panel" [side]="side()" (dismissed)="dismissed = dismissed + 1">
        <button id="a" type="button" (click)="nestedOpen.set(true)">A</button>
        <button id="b" type="button">B</button>
        <button id="c" type="button" (click)="dialogOpen.set(true)">C</button>
        @if (nestedOpen()) {
          <ds-modal-panel label="Nested" (dismissed)="nestedOpen.set(false); nestedDismissed = nestedDismissed + 1">
            <button id="n1" type="button">N1</button>
          </ds-modal-panel>
        }
        @if (dialogOpen()) {
          <ds-dialog heading="Confirm" (dismissed)="dialogOpen.set(false)">
            <button id="d1" type="button">Cancel</button>
            <ng-container ngProjectAs="[dsDialogActions]">
              <button id="d2" type="button">Delete</button>
            </ng-container>
          </ds-dialog>
        }
      </ds-modal-panel>
    }
  `,
})
class HostComponent {
  readonly open = signal(true)
  readonly nestedOpen = signal(false)
  readonly dialogOpen = signal(false)
  readonly side = signal<DsModalPanelSide>('start')
  dismissed = 0
  nestedDismissed = 0
}

describe('ModalPanelComponent', () => {
  let fixture: ComponentFixture<HostComponent>
  let host: HostComponent
  let outsideOverlay: HTMLElement | null = null

  async function render(setup: (host: HostComponent) => void = () => undefined): Promise<void> {
    TestBed.configureTestingModule({ imports: [HostComponent] })
    fixture = TestBed.createComponent(HostComponent)
    document.body.appendChild(fixture.nativeElement)
    host = fixture.componentInstance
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
  const panel = () => el('ds-modal-panel .ds-modal-panel__panel')
  const backdrop = () => el('ds-modal-panel .ds-modal-panel__backdrop')
  const press = (target: HTMLElement, key: string, init: KeyboardEventInit = {}): KeyboardEvent => {
    const event = new KeyboardEvent('keydown', { key, bubbles: true, cancelable: true, ...init })
    target.dispatchEvent(event)
    return event
  }

  afterEach(() => {
    outsideOverlay?.remove()
    outsideOverlay = null
    fixture?.nativeElement.remove()
    TestBed.resetTestingModule()
  })

  it('is a modal dialog named by its label', async () => {
    await render()

    expect(panel().getAttribute('role')).toBe('dialog')
    expect(panel().getAttribute('aria-modal')).toBe('true')
    expect(panel().getAttribute('aria-label')).toBe('Panel')
  })

  it('sets the modifier class of each side', async () => {
    await render()
    expect(panel().classList).toContain('ds-modal-panel__panel--start')
    expect(backdrop().classList).toContain('ds-modal-panel__backdrop--start')
    expect(panel().classList).toContain('ds-modal-panel__panel')

    host.side.set('bottom')
    await settle()
    expect(panel().classList).toContain('ds-modal-panel__panel--bottom')
    expect(panel().classList).not.toContain('ds-modal-panel__panel--start')
    expect(backdrop().classList).toContain('ds-modal-panel__backdrop--bottom')
  })

  it('moves the focus to the first tab stop on open', async () => {
    await render()

    expect(document.activeElement).toBe(el('#a'))
  })

  it('traps Tab and Shift+Tab inside the panel', async () => {
    await render()

    // The panel holds three tab stops (#a, #b, #c): Tab goes forward, wraps from the last to the first, and Shift+Tab
    // wraps from the first to the last.
    press(el('#a'), 'Tab')
    expect(document.activeElement).toBe(el('#b'))

    el('#c').focus()
    const tab = press(el('#c'), 'Tab')
    expect(tab.defaultPrevented).toBe(true)
    expect(document.activeElement).toBe(el('#a'))

    press(el('#a'), 'Tab', { shiftKey: true })
    expect(document.activeElement).toBe(el('#c'))
  })

  it('brings back a focus moved outside by a script', async () => {
    await render()

    el('#opener').focus()

    expect(document.activeElement).toBe(el('#a'))
  })

  it('does not pull back a focus that lands in a CDK overlay', async () => {
    await render()
    outsideOverlay = document.createElement('div')
    outsideOverlay.className = 'cdk-overlay-container'
    const item = document.createElement('button')
    outsideOverlay.appendChild(item)
    document.body.appendChild(outsideOverlay)

    item.focus()

    expect(document.activeElement).toBe(item)
  })

  it('emits dismissed on Escape and stops every key at the panel', async () => {
    await render()
    const seen: string[] = []
    const listener = (event: KeyboardEvent) => seen.push(event.key)
    document.addEventListener('keydown', listener)
    try {
      const escape = press(el('#a'), 'Escape')
      press(el('#a'), 'x')

      expect(host.dismissed).toBe(1)
      expect(escape.defaultPrevented).toBe(true)
      expect(seen).toEqual([])
    } finally {
      document.removeEventListener('keydown', listener)
    }
  })

  it('emits dismissed on a click on the backdrop but not on the panel', async () => {
    await render()

    panel().click()
    expect(host.dismissed).toBe(0)

    backdrop().click()
    expect(host.dismissed).toBe(1)
  })

  it('gives the focus back to the opener when closed', async () => {
    await render()
    expect(document.activeElement).toBe(el('#a'))

    host.open.set(false)
    await settle()

    expect(document.activeElement).toBe(el('#opener'))
  })

  it('lets a nested panel hold the containment, then gives the focus back to the first panel', async () => {
    await render()

    el('#a').focus()
    el('#a').click()
    await settle()
    expect(document.activeElement).toBe(el('#n1'))

    // The outer panel no longer pulls the focus back: only the last modal opened holds it.
    el('#b').focus()
    expect(document.activeElement).toBe(el('#n1'))

    host.nestedOpen.set(false)
    await settle()
    expect(document.activeElement).toBe(el('#a'))
  })

  it('dismisses only the nested panel on Escape typed in it', async () => {
    await render()
    el('#a').focus()
    el('#a').click()
    await settle()

    press(el('#n1'), 'Escape')
    await settle()

    expect(host.nestedDismissed).toBe(1)
    expect(host.dismissed).toBe(0)
    expect(host.nestedOpen()).toBe(false)
  })

  describe('with a ds-dialog opened inside', () => {
    async function openDialog(): Promise<void> {
      await render()
      // The opener of the dialog has the focus when it is created, like a button that was just pressed.
      el('#c').focus()
      el('#c').click()
      await settle()
    }

    it('focuses the dialog, not the panel', async () => {
      await openDialog()

      expect(host.dialogOpen()).toBe(true)
      expect(document.activeElement).toBe(el('#d1'))
    })

    it('closes the dialog only on Escape, the panel is not dismissed and stays rendered', async () => {
      await openDialog()

      press(el('#d1'), 'Escape')
      await settle()

      expect(host.dialogOpen()).toBe(false)
      expect(host.dismissed).toBe(0)
      expect(el('ds-modal-panel')).not.toBeNull()
    })

    it('leaves Tab and Shift+Tab to the dialog, which traps them over its own stops', async () => {
      await openDialog()

      const forward = press(el('#d1'), 'Tab')
      expect(forward.defaultPrevented).toBe(true)
      expect(document.activeElement).toBe(el('#d2'))

      press(el('#d2'), 'Tab')
      expect(document.activeElement).toBe(el('#d1'))

      press(el('#d1'), 'Tab', { shiftKey: true })
      expect(document.activeElement).toBe(el('#d2'))
    })

    it('gives the focus back to its opener in the panel, then Escape dismisses the panel', async () => {
      await openDialog()

      press(el('#d1'), 'Escape')
      await settle()
      expect(document.activeElement).toBe(el('#c'))

      press(el('#c'), 'Escape')
      expect(host.dismissed).toBe(1)
    })
  })
})
