import { Component, signal } from '@angular/core'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { DsModalPanelSide, ModalPanelComponent } from './modal-panel.component'

@Component({
  standalone: true,
  imports: [ModalPanelComponent],
  template: `
    <button id="opener" type="button">Open</button>
    @if (open()) {
      <ds-modal-panel label="Panel" [side]="side()" (dismissed)="dismissed = dismissed + 1">
        <button id="a" type="button" (click)="nestedOpen.set(true)">A</button>
        <button id="b" type="button">B</button>
        @if (nestedOpen()) {
          <ds-modal-panel label="Nested" (dismissed)="nestedOpen.set(false)">
            <button id="n1" type="button">N1</button>
          </ds-modal-panel>
        }
      </ds-modal-panel>
    }
  `,
})
class HostComponent {
  readonly open = signal(true)
  readonly nestedOpen = signal(false)
  readonly side = signal<DsModalPanelSide>('start')
  dismissed = 0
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

    el('#b').focus()
    const tab = press(el('#b'), 'Tab')
    expect(tab.defaultPrevented).toBe(true)
    expect(document.activeElement).toBe(el('#a'))

    press(el('#a'), 'Tab', { shiftKey: true })
    expect(document.activeElement).toBe(el('#b'))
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
})
