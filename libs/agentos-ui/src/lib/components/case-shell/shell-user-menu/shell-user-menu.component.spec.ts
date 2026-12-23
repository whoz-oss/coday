import { Component, signal } from '@angular/core'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { BrowserNotificationService } from '../../../services/browser-notification.service'
import { CompanionPipService } from '../../../services/companion-pip.service'
import { ShellUserMenuComponent } from './shell-user-menu.component'

@Component({
  standalone: true,
  imports: [ShellUserMenuComponent],
  template: `
    <agentos-shell-user-menu
      [open]="open()"
      [isAdmin]="isAdmin()"
      [isDark]="false"
      themeVariant="default"
      [showToolCalls]="showToolCalls()"
      (navigateTo)="paths.push($event)"
      (closed)="closes = closes + 1"
    />
  `,
})
class HostComponent {
  readonly open = signal(false)
  readonly isAdmin = signal(false)
  readonly showToolCalls = signal(false)
  readonly paths: string[] = []
  closes = 0
}

describe('ShellUserMenuComponent', () => {
  let fixture: ComponentFixture<HostComponent>
  let host: HostComponent

  beforeEach(() => {
    TestBed.configureTestingModule({
      imports: [HostComponent],
      providers: [
        { provide: BrowserNotificationService, useValue: { isSupported: () => false, enabled: signal(false) } },
        { provide: CompanionPipService, useValue: { isSupported: () => false, companionEnabled: signal(false) } },
      ],
    })
    fixture = TestBed.createComponent(HostComponent)
    host = fixture.componentInstance
    fixture.detectChanges()
  })

  afterEach(() => TestBed.resetTestingModule())

  async function settle(): Promise<void> {
    fixture.detectChanges()
    await fixture.whenStable()
    fixture.detectChanges()
  }

  const root = () => fixture.nativeElement as HTMLElement
  const menu = () => root().querySelector<HTMLElement>('[role="menu"]')
  const items = () => Array.from(root().querySelectorAll<HTMLButtonElement>('[role^="menuitem"]'))
  const labels = () => items().map((item) => item.textContent?.replace(/\s+/g, ' ').trim())

  it('renders nothing while closed', () => {
    expect(menu()).toBeNull()
  })

  it('is a named menu once open', async () => {
    host.open.set(true)
    await settle()

    expect(menu()?.getAttribute('aria-label')).toBe('User menu')
  })

  it('lists the actions in order, with Administration only for an admin', async () => {
    host.open.set(true)
    await settle()
    expect(labels()).toEqual(['User settings', 'Namespaces', 'Tool calls', 'Dark mode'])

    host.isAdmin.set(true)
    await settle()
    expect(labels()).toEqual(['User settings', 'Administration', 'Namespaces', 'Tool calls', 'Dark mode'])
  })

  it('makes Tool calls a toggle that follows showToolCalls, with the On badge only when on', async () => {
    host.open.set(true)
    await settle()
    const toolCalls = () => items().find((item) => item.textContent?.includes('Tool calls'))!

    expect(toolCalls().getAttribute('role')).toBe('menuitemcheckbox')
    expect(toolCalls().getAttribute('aria-checked')).toBe('false')
    expect(toolCalls().querySelector('.ds-menu-item__meta')).toBeNull()

    host.showToolCalls.set(true)
    await settle()

    expect(toolCalls().getAttribute('aria-checked')).toBe('true')
    expect(toolCalls().querySelector('.ds-menu-item__meta')?.textContent).toContain('On')
  })

  it('emits navigateTo with the user settings route on click', async () => {
    host.open.set(true)
    await settle()

    items()[0]!.click()

    expect(host.paths).toEqual(['/agentos/user'])
  })

  it('emits closed on Escape', async () => {
    host.open.set(true)
    await settle()

    items()[0]!.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true }))

    expect(host.closes).toBe(1)
  })
})
