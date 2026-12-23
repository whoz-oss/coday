import { signal } from '@angular/core'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { AppVersion, AppVersionService } from '../../services/app-version.service'
import { UpdateBadgeComponent } from './update-badge.component'

describe('UpdateBadgeComponent', () => {
  let fixture: ComponentFixture<UpdateBadgeComponent>
  let service: {
    running: ReturnType<typeof signal<AppVersion | null>>
    latest: ReturnType<typeof signal<AppVersion | null>>
    updateAvailable: ReturnType<typeof signal<boolean>>
    start: jest.Mock
    reload: jest.Mock
  }

  const element = (): HTMLElement => fixture.nativeElement as HTMLElement
  const button = (): HTMLButtonElement | null => element().querySelector('.update-badge__button')
  const panel = (): HTMLElement | null => element().querySelector('.update-badge__panel')
  const render = (): void => fixture.detectChanges()

  function update(from: AppVersion, to: AppVersion): void {
    service.running.set(from)
    service.latest.set(to)
    service.updateAvailable.set(true)
    render()
  }

  beforeEach(() => {
    service = {
      running: signal<AppVersion | null>(null),
      latest: signal<AppVersion | null>(null),
      updateAvailable: signal(false),
      start: jest.fn(),
      reload: jest.fn(),
    }
    TestBed.configureTestingModule({
      imports: [UpdateBadgeComponent],
      providers: [{ provide: AppVersionService, useValue: service }],
    })
    fixture = TestBed.createComponent(UpdateBadgeComponent)
    render()
  })

  afterEach(() => TestBed.resetTestingModule())

  it('starts the version check when it is created', () => {
    expect(service.start).toHaveBeenCalled()
  })

  it('renders nothing while no update is available', () => {
    expect(button()).toBeNull()
  })

  it('shows the badge with the new version in its tooltip', () => {
    update({ version: '3.56.0', build: '3.56.0+aaa' }, { version: '3.57.0', build: '3.57.0+bbb' })
    expect(button()).not.toBeNull()
    expect(button()?.getAttribute('title')).toBe('New version available: v3.57.0')
    expect(button()?.getAttribute('aria-label')).toBe('New version available: v3.57.0')
    expect(panel()).toBeNull()
  })

  it('opens a popover with the version change', () => {
    update({ version: '3.56.0', build: '3.56.0+aaa' }, { version: '3.57.0', build: '3.57.0+bbb' })
    button()?.click()
    render()
    expect(panel()).not.toBeNull()
    expect(panel()?.textContent).toContain('v3.56.0 → v3.57.0')
    expect(panel()?.textContent).toContain('Your draft is kept')
  })

  it('shows the build ids when both releases have the same version', () => {
    update({ version: '3.56.0', build: '3.56.0+aaa' }, { version: '3.56.0', build: '3.56.0+bbb' })
    button()?.click()
    render()
    expect(panel()?.textContent).toContain('3.56.0+aaa → 3.56.0+bbb')
  })

  it('closes the popover on "Later" and keeps the badge', () => {
    update({ version: '3.56.0', build: '3.56.0+aaa' }, { version: '3.57.0', build: '3.57.0+bbb' })
    button()?.click()
    render()
    ;(element().querySelector('.update-badge__later') as HTMLButtonElement).click()
    render()
    expect(panel()).toBeNull()
    expect(button()).not.toBeNull()
    expect(service.reload).not.toHaveBeenCalled()
  })

  it('reloads exactly once on "Reload"', () => {
    update({ version: '3.56.0', build: '3.56.0+aaa' }, { version: '3.57.0', build: '3.57.0+bbb' })
    button()?.click()
    render()
    ;(element().querySelector('.update-badge__reload') as HTMLButtonElement).click()
    expect(service.reload).toHaveBeenCalledTimes(1)
  })

  it('closes the popover on Escape without reloading', () => {
    update({ version: '3.56.0', build: '3.56.0+aaa' }, { version: '3.57.0', build: '3.57.0+bbb' })
    button()?.click()
    render()
    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
    render()
    expect(panel()).toBeNull()
    expect(service.reload).not.toHaveBeenCalled()
  })
})
