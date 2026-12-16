import { Component, signal } from '@angular/core'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { ComposerMicControl, ComposerPrimaryAction, ComposerToolbarComponent } from './composer-toolbar.component'

@Component({
  imports: [ComposerToolbarComponent],
  template: `
    <agentos-composer-toolbar
      [primary]="primary()"
      [primaryTitle]="primary() === 'stop' ? 'Interrupt' : 'Send'"
      [primaryDisabled]="primaryDisabled()"
      [mic]="mic()"
      [micDisabled]="micDisabled()"
      [stoppable]="stoppable()"
      (primaryAction)="primaryCount = primaryCount + 1"
      (micAction)="micCount = micCount + 1"
      (stopAction)="stopCount = stopCount + 1"
    >
      <button type="button" class="projected">attach</button>
    </agentos-composer-toolbar>
  `,
})
class HostComponent {
  // Signals, because the host is OnPush (the default): a plain field would never re-render.
  readonly primary = signal<ComposerPrimaryAction>('send')
  readonly primaryDisabled = signal(false)
  readonly mic = signal<ComposerMicControl | null>('record')
  readonly micDisabled = signal(false)
  readonly stoppable = signal(false)
  primaryCount = 0
  micCount = 0
  stopCount = 0
}

describe('ComposerToolbarComponent', () => {
  let fixture: ComponentFixture<HostComponent>
  let host: HostComponent

  beforeEach(() => {
    TestBed.configureTestingModule({ imports: [HostComponent] })
    fixture = TestBed.createComponent(HostComponent)
    host = fixture.componentInstance
    fixture.detectChanges()
  })

  const root = (): HTMLElement => fixture.nativeElement as HTMLElement
  const buttons = (): HTMLButtonElement[] => Array.from(root().querySelectorAll('ds-icon-button button'))
  const primaryButton = (): HTMLButtonElement => root().querySelector('.composer-toolbar__primary button')!
  const micButton = (): HTMLButtonElement | null =>
    root().querySelector('.composer-toolbar__end ds-icon-button:not(.composer-toolbar__primary) button')
  const update = (change: {
    primary?: ComposerPrimaryAction
    primaryDisabled?: boolean
    mic?: ComposerMicControl | null
    micDisabled?: boolean
  }): void => {
    if (change.primary !== undefined) host.primary.set(change.primary)
    if (change.primaryDisabled !== undefined) host.primaryDisabled.set(change.primaryDisabled)
    if (change.mic !== undefined) host.mic.set(change.mic)
    if (change.micDisabled !== undefined) host.micDisabled.set(change.micDisabled)
    fixture.detectChanges()
  }

  it('puts the projected controls first, in the start group', () => {
    const start = root().querySelector('.composer-toolbar__start')!
    const end = root().querySelector('.composer-toolbar__end')!
    expect(start.querySelector('.projected')).not.toBeNull()
    expect(start.compareDocumentPosition(end) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
  })

  it('has exactly one primary button, the last control, that switches between Send and Stop', () => {
    expect(root().querySelectorAll('.composer-toolbar__primary')).toHaveLength(1)
    expect(buttons().at(-1)).toBe(primaryButton())
    expect(primaryButton().title).toBe('Send')
    expect(primaryButton().querySelector('mat-icon')!.textContent!.trim()).toBe('arrow_upward')
    expect(primaryButton().classList).toContain('variant-filled')

    update({ primary: 'stop' })

    expect(root().querySelectorAll('.composer-toolbar__primary')).toHaveLength(1)
    expect(buttons().at(-1)).toBe(primaryButton())
    expect(primaryButton().title).toBe('Interrupt')
    expect(primaryButton().querySelector('mat-icon')!.textContent!.trim()).toBe('stop')
  })

  it('disables Send when asked, and never disables Stop', () => {
    update({ primaryDisabled: true })
    expect(primaryButton().disabled).toBe(true)

    update({ primary: 'stop' })
    expect(primaryButton().disabled).toBe(false)
  })

  it('shows a Stop of its own just before Send when the host can do both', () => {
    update({ mic: null, primaryDisabled: true })
    host.stoppable.set(true)
    fixture.detectChanges()

    const [stop, primary] = buttons().slice(-2)
    expect(primary).toBe(primaryButton())
    expect(stop!.title).toBe('Interrupt')
    stop!.click()
    expect(host.stopCount).toBe(1)
    expect(host.primaryCount).toBe(0)
  })

  it('emits the primary action', () => {
    primaryButton().click()
    expect(host.primaryCount).toBe(1)
  })

  it('shows a record mic, a cancel control while recording, or no mic', () => {
    expect(micButton()!.title).toBe('Record a voice message')
    expect(micButton()!.querySelector('mat-icon')!.textContent!.trim()).toBe('mic')
    micButton()!.click()
    expect(host.micCount).toBe(1)

    update({ mic: 'cancel' })
    expect(micButton()!.title).toBe('Cancel recording')
    expect(micButton()!.querySelector('mat-icon')!.textContent!.trim()).toBe('close')
    micButton()!.click()
    expect(host.micCount).toBe(2)

    update({ mic: null })
    expect(micButton()).toBeNull()
    expect(buttons().at(-1)).toBe(primaryButton())
  })

  it('does not emit from a disabled mic', () => {
    update({ micDisabled: true })
    expect(micButton()!.disabled).toBe(true)
    micButton()!.click()
    expect(host.micCount).toBe(0)
  })
})
