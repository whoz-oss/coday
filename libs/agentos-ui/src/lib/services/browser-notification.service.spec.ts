import { TestBed } from '@angular/core/testing'
import { MatSnackBar } from '@angular/material/snack-bar'
import { BrowserNotificationService } from './browser-notification.service'
import { CompanionNavigationService } from './companion-navigation.service'
import { CompanionNotification } from './companion-state.service'

/** Browser pop-ups: a device-local mute of what the in-app notifications already show, never a channel of its own. */
describe('BrowserNotificationService', () => {
  const STORAGE_KEY = 'agentos.notifications.enabled'

  let created: { title: string; options: NotificationOptions; close: jest.Mock }[]
  let requestPermission: jest.Mock
  let open: jest.Mock
  let permission: NotificationPermission
  let originalNotification: unknown
  /** Page state seen by the service; the default is "the user is away", so a pop-up is allowed. */
  let visibility: DocumentVisibilityState
  let focused: boolean

  const card = (id: string, overrides: Partial<CompanionNotification> = {}): CompanionNotification =>
    ({
      id,
      caseId: 'case-1',
      namespaceId: 'ns-1',
      kind: 'finished',
      blocking: false,
      agentName: 'Archay',
      ...overrides,
    }) as CompanionNotification

  function configure(
    initialPermission: NotificationPermission,
    stored: string | null = null
  ): BrowserNotificationService {
    TestBed.resetTestingModule()
    permission = initialPermission
    created = []
    requestPermission = jest.fn(async () => {
      permission = 'granted'
      return permission
    })
    open = jest.fn()
    if (stored === null) localStorage.removeItem(STORAGE_KEY)
    else localStorage.setItem(STORAGE_KEY, stored)

    class FakeNotification {
      static get permission(): NotificationPermission {
        return permission
      }
      static requestPermission = (...args: unknown[]) => requestPermission(...args)
      onclick: (() => void) | null = null
      onclose: (() => void) | null = null
      close = jest.fn()
      constructor(title: string, options: NotificationOptions) {
        created.push({ title, options, close: this.close })
      }
    }
    ;(window as unknown as { Notification: unknown }).Notification = FakeNotification

    TestBed.configureTestingModule({
      providers: [
        BrowserNotificationService,
        { provide: MatSnackBar, useValue: { open } },
        { provide: CompanionNavigationService, useValue: { navigateTo: jest.fn() } },
      ],
    })
    return TestBed.inject(BrowserNotificationService)
  }

  beforeAll(() => {
    originalNotification = (window as unknown as { Notification?: unknown }).Notification
  })

  afterAll(() => {
    ;(window as unknown as { Notification?: unknown }).Notification = originalNotification
    localStorage.removeItem(STORAGE_KEY)
  })

  beforeEach(() => {
    visibility = 'hidden'
    focused = false
    Object.defineProperty(document, 'visibilityState', { configurable: true, get: () => visibility })
    jest.spyOn(document, 'hasFocus').mockImplementation(() => focused)
  })

  afterEach(() => {
    TestBed.resetTestingModule()
    delete (document as unknown as Record<string, unknown>)['visibilityState']
    jest.restoreAllMocks()
  })

  it('shows one pop-up, tagged with the notification id, when the toggle is on and the permission granted', () => {
    const service = configure('granted')

    service.notify('case-1', 'ns-1', 'Main Case', card('n-1'))

    expect(created).toHaveLength(1)
    expect(created[0]?.title).toBe('Main Case')
    expect(created[0]?.options.tag).toBe('n-1')
  })

  it('shows no pop-up while the tab is visible and focused: the user already sees the inbox', () => {
    const service = configure('granted')
    visibility = 'visible'
    focused = true

    service.notify('case-1', 'ns-1', 'Main Case', card('n-1'))

    expect(created).toEqual([])
  })

  it('shows a pop-up when the tab is hidden, or the window minimized', () => {
    const service = configure('granted')
    visibility = 'hidden'
    focused = false

    service.notify('case-1', 'ns-1', 'Main Case', card('n-1'))

    expect(created).toHaveLength(1)
  })

  it('shows a pop-up when the tab is visible but the window is not focused (behind another app)', () => {
    const service = configure('granted')
    visibility = 'visible'
    focused = false

    service.notify('case-1', 'ns-1', 'Main Case', card('n-1'))

    expect(created).toHaveLength(1)
  })

  it('does not let a skipped pop-up block the same notification once the user has left', () => {
    const service = configure('granted')
    visibility = 'visible'
    focused = true
    service.notify('case-1', 'ns-1', 'Main Case', card('n-1'))
    expect(created).toEqual([])

    visibility = 'hidden'
    focused = false
    service.notify('case-1', 'ns-1', 'Main Case', card('n-1'))

    expect(created).toHaveLength(1)
  })

  it('shows a second pop-up for the same notification id only once', () => {
    const service = configure('granted')

    service.notify('case-1', 'ns-1', 'Main Case', card('n-1'))
    service.notify('case-1', 'ns-1', 'Main Case', card('n-1'))

    expect(created).toHaveLength(1)
  })

  it('shows nothing when the toggle is off, whatever the permission', () => {
    const service = configure('granted', 'false')

    expect(service.enabled()).toBe(false)
    service.notify('case-1', 'ns-1', 'Main Case', card('n-1'))

    expect(created).toEqual([])
  })

  it('shows nothing when the permission is denied, and does not enable itself', () => {
    const service = configure('denied')

    expect(service.enabled()).toBe(false)
    service.notify('case-1', 'ns-1', 'Main Case', card('n-1'))

    expect(created).toEqual([])
  })

  it('is on by default once the permission was granted and the user never turned it off', () => {
    expect(configure('granted').enabled()).toBe(true)
  })

  it('explains a denied permission without touching anything else: change it in the browser settings', async () => {
    const service = configure('denied')
    requestPermission.mockImplementation(async () => 'denied')

    await service.toggle()

    expect(service.enabled()).toBe(false)
    expect(open.mock.calls[0]?.[0]).toContain('Allow notifications in your browser settings')
    expect(open.mock.calls[0]?.[0]).toContain('stay in the inbox')
  })

  it('turning the toggle off closes the pop-ups on screen, and stores the choice on this device', async () => {
    const service = configure('granted')
    service.notify('case-1', 'ns-1', 'Main Case', card('n-1'))

    await service.toggle()

    expect(service.enabled()).toBe(false)
    expect(created[0]?.close).toHaveBeenCalled()
    expect(localStorage.getItem(STORAGE_KEY)).toBe('false')
  })

  it('closes a pop-up by notification id', () => {
    const service = configure('granted')
    service.notify('case-1', 'ns-1', 'Main Case', card('n-1'))

    service.close('n-1')

    expect(created[0]?.close).toHaveBeenCalled()
  })

  it('says in the body what an error is, with the fixed sentence of the card', () => {
    const service = configure('granted')

    service.notify(
      'case-1',
      'ns-1',
      'Main Case',
      card('n-e', { kind: 'error', agentName: null } as Partial<CompanionNotification>)
    )

    expect(created[0]?.options.body).toBe('Error\nThe run stopped on an error.')
  })

  it('words a question like the Companion: the title, then the question on the next line', () => {
    const service = configure('granted')

    service.notify(
      'case-1',
      'ns-1',
      'Main Case',
      card('n-q', {
        kind: 'question',
        blocking: true,
        sourceEventId: 'q-1',
        agentName: 'Archay',
        question: 'Proceed?',
        options: [],
      } as Partial<CompanionNotification>)
    )

    expect(created[0]?.options.body).toBe('Archay asks\nProceed?')
  })

  it('has no second line for a notification without a detail', () => {
    const service = configure('granted')

    service.notify('case-1', 'ns-1', 'Main Case', card('n-f'))

    expect(created[0]?.options.body).toBe('Archay finished')
  })
})
