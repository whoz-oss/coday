import { Component, signal } from '@angular/core'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { ConfirmDialogComponent } from './confirm-dialog.component'

@Component({
  standalone: true,
  imports: [ConfirmDialogComponent],
  template: `
    <button id="opener" type="button">Open</button>
    <ds-confirm-dialog
      [open]="open()"
      title="Delete this case?"
      message="This cannot be undone."
      confirmLabel="Delete case"
      [destructive]="destructive()"
      (confirmed)="confirmed = confirmed + 1"
      (cancelled)="cancelled = cancelled + 1"
    />
  `,
})
class HostComponent {
  readonly open = signal(false)
  readonly destructive = signal(false)
  confirmed = 0
  cancelled = 0
}

describe('ConfirmDialogComponent', () => {
  let fixture: ComponentFixture<HostComponent>
  let host: HostComponent

  async function settle(): Promise<void> {
    fixture.detectChanges()
    await fixture.whenStable()
    fixture.detectChanges()
  }

  async function open(destructive = false): Promise<void> {
    TestBed.configureTestingModule({ imports: [HostComponent] })
    fixture = TestBed.createComponent(HostComponent)
    host = fixture.componentInstance
    host.destructive.set(destructive)
    fixture.detectChanges()
    el('#opener').focus()
    host.open.set(true)
    await settle()
  }

  const root = () => fixture.nativeElement as HTMLElement
  const el = (selector: string) => root().querySelector<HTMLElement>(selector)!
  const confirmButton = () => el('.ds-confirm-dialog__button--confirm') as HTMLButtonElement
  const cancelButton = () => el('.ds-confirm-dialog__button--cancel') as HTMLButtonElement
  const press = (target: HTMLElement, key: string): void => {
    target.dispatchEvent(new KeyboardEvent('keydown', { key, bubbles: true, cancelable: true }))
  }

  afterEach(() => TestBed.resetTestingModule())

  it('renders nothing while closed', async () => {
    TestBed.configureTestingModule({ imports: [HostComponent] })
    fixture = TestBed.createComponent(HostComponent)
    await settle()

    expect(root().querySelector('[role="dialog"]')).toBeNull()
    expect(root().querySelector('.ds-dialog__panel')).toBeNull()
  })

  it('is a labelled dialog described by its message', async () => {
    await open()

    const dialog = el('[role="dialog"]')
    expect(dialog.getAttribute('aria-modal')).toBe('true')
    expect(el('h2').textContent).toContain('Delete this case?')
    expect(dialog.getAttribute('aria-labelledby')).toBe(el('h2').id)
    expect(el(`#${dialog.getAttribute('aria-describedby')}`).textContent).toContain('This cannot be undone.')
  })

  it('emits confirmed from the Confirm button, once', async () => {
    await open()

    confirmButton().click()

    expect(host.confirmed).toBe(1)
    expect(host.cancelled).toBe(0)
  })

  it('emits cancelled from the Cancel button, on Escape and on the backdrop', async () => {
    await open()

    cancelButton().click()
    press(el('.ds-dialog__panel'), 'Escape')
    el('.ds-dialog__backdrop').click()

    expect(host.cancelled).toBe(3)
    expect(host.confirmed).toBe(0)
  })

  it('confirms on Enter when the focus is not on a button', async () => {
    await open()

    press(el('.ds-dialog__panel'), 'Enter')

    expect(host.confirmed).toBe(1)
  })

  it('does not confirm twice on Enter pressed on a button', async () => {
    await open()

    press(confirmButton(), 'Enter')

    expect(host.confirmed).toBe(0)
  })

  describe('default', () => {
    it('has a primary Confirm button, which has the focus', async () => {
      await open()

      expect(confirmButton().classList.contains('ds-button--primary')).toBe(true)
      expect(confirmButton().classList.contains('ds-button--danger-solid')).toBe(false)
      expect(document.activeElement).toBe(confirmButton())
    })

    it('has a secondary Cancel button', async () => {
      await open()

      expect(cancelButton().classList.contains('ds-button--secondary')).toBe(true)
    })
  })

  describe('destructive', () => {
    it('has a danger-solid Confirm button, and the focus on Cancel', async () => {
      await open(true)

      expect(confirmButton().classList.contains('ds-button--danger-solid')).toBe(true)
      expect(document.activeElement).toBe(cancelButton())
    })

    it('keeps role dialog, for the consumers that query it', async () => {
      await open(true)

      expect(el('.ds-dialog__panel').getAttribute('role')).toBe('dialog')
    })
  })

  it('gives the focus back to the opener once closed', async () => {
    await open()
    expect(document.activeElement).toBe(confirmButton())

    host.open.set(false)
    await settle()

    expect(document.activeElement).toBe(el('#opener'))
  })
})
