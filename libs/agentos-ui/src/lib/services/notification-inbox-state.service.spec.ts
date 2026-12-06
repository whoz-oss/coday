import { TestBed } from '@angular/core/testing'
import { fakeAsync, tick } from '@angular/core/testing'
import { NotificationItem, NotificationsService } from '@whoz-oss/agentos-api-client'
import { Observable, of, Subject, throwError } from 'rxjs'
import { GlobalStreamService } from './global-stream.service'
import {
  NOTIFICATION_PAGE_SIZE,
  NOTIFICATION_POLL_INTERVAL_MS,
  NotificationInboxStateService,
} from './notification-inbox-state.service'

describe('NotificationInboxStateService', () => {
  let signals$: Subject<string>
  let updates$: Subject<string>
  let connected$: Subject<void>
  let api: {
    getNotificationUnreadCount: jest.Mock
    getNotificationInbox: jest.Mock
    markNotificationRead: jest.Mock
    markAllNotificationsRead: jest.Mock
    deleteNotifications: jest.Mock
  }
  let service: NotificationInboxStateService

  const item = (id: string, read = false): NotificationItem => ({
    id,
    typeId: 'case.added',
    title: 'Added to a case',
    createdAt: '2026-12-01T10:00:00Z',
    expiresAt: '2026-12-31T10:00:00Z',
    readAt: read ? '2026-12-01T10:05:00Z' : undefined,
    variables: {},
  })

  const page = (items: NotificationItem[], unreadCount: number, hasMore = false) => ({ items, unreadCount, hasMore })

  function configure(): void {
    TestBed.resetTestingModule()
    signals$ = new Subject<string>()
    updates$ = new Subject<string>()
    connected$ = new Subject<void>()
    api = {
      getNotificationUnreadCount: jest.fn(() => of({ count: 3 })),
      getNotificationInbox: jest.fn(() => of(page([item('a'), item('b')], 2))),
      markNotificationRead: jest.fn(() => of(undefined)),
      markAllNotificationsRead: jest.fn(() => of({ updated: 2 })),
      deleteNotifications: jest.fn(() => of({ deleted: 1 })),
    }
    TestBed.configureTestingModule({
      providers: [
        { provide: NotificationsService, useValue: api },
        {
          provide: GlobalStreamService,
          useValue: { connected$, notificationSignals$: signals$, notificationUpdates$: updates$ },
        },
      ],
    })
    service = TestBed.inject(NotificationInboxStateService)
  }

  beforeEach(configure)
  afterEach(() => {
    service.setOpen(false)
    TestBed.resetTestingModule()
  })

  it('loads the unread count when it starts, once however many bells start it', () => {
    service.start()
    service.start()

    expect(api.getNotificationUnreadCount).toHaveBeenCalledTimes(1)
    expect(service.unreadCount()).toBe(3)
  })

  it('refetches the count on a signal, and on every (re)connection of the stream', () => {
    service.start()
    api.getNotificationUnreadCount.mockClear()

    signals$.next('n-1')
    connected$.next()

    expect(api.getNotificationUnreadCount).toHaveBeenCalledTimes(2)
    expect(api.getNotificationInbox).not.toHaveBeenCalled()
  })

  it('refetches the count on an update signal, and the list too while the panel is open', () => {
    service.start()
    api.getNotificationUnreadCount.mockClear()

    updates$.next('n-1')

    expect(api.getNotificationUnreadCount).toHaveBeenCalledTimes(1)
    expect(api.getNotificationInbox).not.toHaveBeenCalled()

    service.setOpen(true)
    api.getNotificationInbox.mockClear()
    api.getNotificationUnreadCount.mockClear()

    updates$.next('n-1')

    expect(api.getNotificationInbox).toHaveBeenCalledWith(0, NOTIFICATION_PAGE_SIZE)
    expect(api.getNotificationUnreadCount).not.toHaveBeenCalled()
  })

  it('reloads the list too on a signal while the panel is open', () => {
    service.start()
    service.setOpen(true)
    api.getNotificationInbox.mockClear()
    api.getNotificationUnreadCount.mockClear()

    signals$.next('n-1')

    expect(api.getNotificationInbox).toHaveBeenCalledWith(0, NOTIFICATION_PAGE_SIZE)
    expect(api.getNotificationUnreadCount).not.toHaveBeenCalled()
  })

  it('opening loads the first page, with the count it carries', () => {
    service.setOpen(true)

    expect(api.getNotificationInbox).toHaveBeenCalledWith(0, NOTIFICATION_PAGE_SIZE)
    expect(service.items().map((entry) => entry.id)).toEqual(['a', 'b'])
    expect(service.unreadCount()).toBe(2)
    expect(service.open()).toBe(true)
  })

  it('polls only while the panel is open', fakeAsync(() => {
    service.start()
    api.getNotificationInbox.mockClear()

    tick(NOTIFICATION_POLL_INTERVAL_MS * 2)
    expect(api.getNotificationInbox).not.toHaveBeenCalled()

    service.setOpen(true)
    expect(api.getNotificationInbox).toHaveBeenCalledTimes(1)
    tick(NOTIFICATION_POLL_INTERVAL_MS)
    expect(api.getNotificationInbox).toHaveBeenCalledTimes(2)
    tick(NOTIFICATION_POLL_INTERVAL_MS)
    expect(api.getNotificationInbox).toHaveBeenCalledTimes(3)

    service.setOpen(false)
    tick(NOTIFICATION_POLL_INTERVAL_MS * 3)
    expect(api.getNotificationInbox).toHaveBeenCalledTimes(3)
  }))

  it('loads the next page from the number of entries it already holds, without duplicating one', () => {
    api.getNotificationInbox
      .mockReturnValueOnce(of(page([item('a'), item('b')], 2, true)))
      .mockReturnValueOnce(of(page([item('b'), item('c')], 2, false)))
    service.setOpen(true)

    service.loadMore()

    expect(api.getNotificationInbox).toHaveBeenLastCalledWith(2, NOTIFICATION_PAGE_SIZE)
    expect(service.items().map((entry) => entry.id)).toEqual(['a', 'b', 'c'])
    expect(service.hasMore()).toBe(false)
  })

  it('does not ask for more when there is no more', () => {
    service.setOpen(true)
    api.getNotificationInbox.mockClear()

    service.loadMore()

    expect(api.getNotificationInbox).not.toHaveBeenCalled()
  })

  it('marks an entry read at once, lowering the count, then tells the server', () => {
    const answer$ = new Subject<void>()
    api.markNotificationRead.mockReturnValue(answer$)
    service.setOpen(true)

    service.markRead('a')

    expect(service.items().find((entry) => entry.id === 'a')?.readAt).toBeTruthy()
    expect(service.unreadCount()).toBe(1)
    expect(api.markNotificationRead).toHaveBeenCalledWith('a')
  })

  it('does not lower the count again for an entry already read', () => {
    api.getNotificationInbox.mockReturnValue(of(page([item('a', true)], 0)))
    service.setOpen(true)

    service.markRead('a')

    expect(service.unreadCount()).toBe(0)
  })

  it('puts the server truth back when marking read fails', () => {
    const warn = jest.spyOn(console, 'warn').mockImplementation(() => undefined)
    try {
      service.setOpen(true)
      api.markNotificationRead.mockReturnValue(throwError(() => new Error('404')) as Observable<never>)
      api.getNotificationInbox.mockClear()

      service.markRead('a')

      // The panel is open: the list is reloaded, which also brings the count back.
      expect(api.getNotificationInbox).toHaveBeenCalledTimes(1)
    } finally {
      warn.mockRestore()
    }
  })

  it('marks everything read at once, then tells the server', () => {
    service.setOpen(true)

    service.markAllRead()

    expect(service.unreadCount()).toBe(0)
    expect(service.items().every((entry) => !!entry.readAt)).toBe(true)
    expect(api.markAllNotificationsRead).toHaveBeenCalledTimes(1)
  })

  describe('delete', () => {
    it('removes the entries at once, lowering the count only for the unread ones, then tells the server', () => {
      api.getNotificationInbox.mockReturnValue(of(page([item('a'), item('b', true), item('c')], 2)))
      service.setOpen(true)

      service.delete(['a', 'b'])

      expect(service.items().map((entry) => entry.id)).toEqual(['c'])
      expect(service.unreadCount()).toBe(1)
      expect(api.deleteNotifications).toHaveBeenCalledWith({ ids: ['a', 'b'] })
    })

    it('never lowers the count below zero', () => {
      api.getNotificationInbox.mockReturnValue(of(page([item('a')], 0)))
      service.setOpen(true)

      service.delete(['a'])

      expect(service.unreadCount()).toBe(0)
    })

    it('calls nothing for an empty list', () => {
      service.setOpen(true)

      service.delete([])

      expect(api.deleteNotifications).not.toHaveBeenCalled()
      expect(service.items()).toHaveLength(2)
    })

    it('reloads the server truth when the deletion fails', () => {
      const warn = jest.spyOn(console, 'warn').mockImplementation(() => undefined)
      try {
        service.setOpen(true)
        api.deleteNotifications.mockReturnValue(throwError(() => new Error('500')) as Observable<never>)
        api.getNotificationInbox.mockClear()

        service.delete(['a'])

        expect(warn).toHaveBeenCalled()
        expect(api.getNotificationInbox).toHaveBeenCalledTimes(1)
      } finally {
        warn.mockRestore()
      }
    })
  })

  it('logs a failure and keeps what it had, never throwing at the view', () => {
    const warn = jest.spyOn(console, 'warn').mockImplementation(() => undefined)
    try {
      api.getNotificationUnreadCount.mockReturnValue(throwError(() => new Error('502')))

      expect(() => service.start()).not.toThrow()

      expect(service.unreadCount()).toBe(0)
      expect(warn).toHaveBeenCalled()
    } finally {
      warn.mockRestore()
    }
  })
})
