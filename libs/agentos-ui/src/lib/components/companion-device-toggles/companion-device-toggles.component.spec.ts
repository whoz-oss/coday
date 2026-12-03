import { signal } from '@angular/core'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { BrowserNotificationService } from '../../services/browser-notification.service'
import { CompanionPipService } from '../../services/companion-pip.service'
import { CompanionDeviceTogglesComponent } from './companion-device-toggles.component'

describe('CompanionDeviceTogglesComponent', () => {
  let fixture: ComponentFixture<CompanionDeviceTogglesComponent>
  let toggle: jest.Mock

  beforeEach(() => {
    toggle = jest.fn()
    TestBed.configureTestingModule({
      imports: [CompanionDeviceTogglesComponent],
      providers: [
        {
          provide: BrowserNotificationService,
          useValue: { isSupported: () => true, enabled: signal(true), toggle },
        },
        {
          provide: CompanionPipService,
          useValue: { isSupported: () => true, companionEnabled: signal(false), toggle: jest.fn() },
        },
      ],
    })
    fixture = TestBed.createComponent(CompanionDeviceTogglesComponent)
    fixture.detectChanges()
  })

  afterEach(() => TestBed.resetTestingModule())

  const buttons = (): HTMLButtonElement[] =>
    Array.from((fixture.nativeElement as HTMLElement).querySelectorAll('button'))

  it('labels the pop-up toggle "Alerts on this device", and says what it does and does not touch', () => {
    const alerts = buttons()[0] as HTMLButtonElement

    expect(alerts.textContent).toContain('Alerts on this device')
    expect(alerts.textContent).toContain('On')
    expect(alerts.title).toBe(
      'Browser pop-ups on this device while AgentOS is open and the Companion is closed. Your notifications stay in the inbox. Choose which ones in Notification preferences.'
    )
  })

  it('toggles the browser alerts on click, and keeps the Companion item', () => {
    buttons()[0]?.click()

    expect(toggle).toHaveBeenCalledTimes(1)
    expect(buttons()[1]?.textContent).toContain('Companion')
  })
})
