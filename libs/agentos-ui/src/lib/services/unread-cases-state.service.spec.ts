import { signal } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { NotificationItem, NotificationsService } from '@whoz-oss/agentos-api-client'
import { Subject, of, throwError } from 'rxjs'
import { GlobalStreamService } from './global-stream.service'
import { NotificationInboxStateService } from './notification-inbox-state.service'
import { UNREAD_SCAN_LIMIT, UnreadCasesStateService, unreadCaseEntries } from './unread-cases-state.service'

const item = (id: string, extra: Partial<NotificationItem> = {}): NotificationItem => ({
  id,
  typeId: 'agent.finished',
  title: 'An agent finished',
  createdAt: '2026-12-01T10:00:00Z',
  expiresAt: '2026-12-31T10:00:00Z',
  entity: { type: 'Case', id: `case-of-${id}` },
  variables: { namespaceId: 'ns-1' },
  ...extra,
})

describe('unreadCaseEntries', () => {
  it('keeps the unread notifications that name a case, with their namespace', () => {
    expect(unreadCaseEntries([item('a'), item('b', { variables: { namespaceId: 'ns-2' } })])).toEqual([
      { notificationId: 'a', caseId: 'case-of-a', namespaceId: 'ns-1', waiting: false },
      { notificationId: 'b', caseId: 'case-of-b', namespaceId: 'ns-2', waiting: false },
    ])
  })

  it('marks a question or a confirmation not answered yet as waiting, and nothing else', () => {
    const waiting = (typeId: string, extra: Partial<NotificationItem> = {}) =>
      unreadCaseEntries([item('x', { typeId, ...extra })])[0]!.waiting

    expect(waiting('agent.question')).toBe(true)
    expect(waiting('agent.confirmation_required')).toBe(true)
    expect(waiting('agent.finished')).toBe(false)
    expect(waiting('agent.error')).toBe(false)
    expect(waiting('case.mention')).toBe(false)
  })

  it('stops waiting once the question is answered', () => {
    const answered = unreadCaseEntries([item('x', { typeId: 'agent.question', resolvedAt: '2026-12-01T10:05:00Z' })])

    expect(answered[0]!.waiting).toBe(false)
  })

  it('leaves out what is read, what names no case, and what names something else than a case', () => {
    const entries = unreadCaseEntries([
      item('read', { readAt: '2026-12-01T10:05:00Z' }),
      item('no-entity', { entity: undefined }),
      item('other-entity', { entity: { type: 'Namespace', id: 'ns-1' } }),
      item('kept'),
    ])

    expect(entries.map((entry) => entry.notificationId)).toEqual(['kept'])
  })

  it('has no namespace when the notification carries none, or a blank or odd one', () => {
    const entries = unreadCaseEntries([
      item('a', { variables: {} }),
      item('b', { variables: null }),
      item('c', { variables: { namespaceId: '' } }),
      item('d', { variables: { namespaceId: 42 } }),
    ])

    expect(entries.map((entry) => entry.namespaceId)).toEqual([null, null, null, null])
  })
})

describe('UnreadCasesStateService', () => {
  let signals$: Subject<string>
  let updates$: Subject<string>
  let connected$: Subject<void>
  let api: { getNotificationInbox: jest.Mock; markNotificationRead: jest.Mock }
  let inbox: { unreadCount: ReturnType<typeof signal<number>>; start: jest.Mock; refresh: jest.Mock }
  let service: UnreadCasesStateService

  const page = (items: NotificationItem[]) => ({ items, unreadCount: items.length, hasMore: false })

  function configure(first: NotificationItem[] = [item('a'), item('b')]): void {
    signals$ = new Subject<string>()
    updates$ = new Subject<string>()
    connected$ = new Subject<void>()
    api = {
      getNotificationInbox: jest.fn(() => of(page(first))),
      markNotificationRead: jest.fn(() => of(undefined)),
    }
    inbox = { unreadCount: signal(first.length), start: jest.fn(), refresh: jest.fn() }
    TestBed.configureTestingModule({
      providers: [
        { provide: NotificationsService, useValue: api },
        { provide: NotificationInboxStateService, useValue: inbox },
        {
          provide: GlobalStreamService,
          useValue: { connected$, notificationSignals$: signals$, notificationUpdates$: updates$ },
        },
      ],
    })
    service = TestBed.inject(UnreadCasesStateService)
  }

  afterEach(() => {
    jest.restoreAllMocks()
    TestBed.resetTestingModule()
  })

  it('knows nothing before it starts', () => {
    configure()

    expect(service.unreadCaseIds().size).toBe(0)
    expect(api.getNotificationInbox).not.toHaveBeenCalled()
  })

  it('loads the largest page of the inbox when it starts, once however many times it is started', () => {
    configure()

    service.start()
    service.start()

    expect(api.getNotificationInbox).toHaveBeenCalledTimes(1)
    expect(api.getNotificationInbox).toHaveBeenCalledWith(0, UNREAD_SCAN_LIMIT)
    expect(inbox.start).toHaveBeenCalledTimes(1)
    expect([...service.unreadCaseIds()].sort()).toEqual(['case-of-a', 'case-of-b'])
    expect([...service.unreadNamespaceIds()]).toEqual(['ns-1'])
  })

  it('lists the cases and the namespaces where an agent waits for the user, apart from the unread ones', () => {
    configure([
      item('q', { typeId: 'agent.question', variables: { namespaceId: 'ns-q' } }),
      item('c', { typeId: 'agent.confirmation_required', variables: { namespaceId: 'ns-c' } }),
      item('f'),
    ])

    service.start()

    expect([...service.waitingCaseIds()].sort()).toEqual(['case-of-c', 'case-of-q'])
    expect([...service.waitingNamespaceIds()].sort()).toEqual(['ns-c', 'ns-q'])
    expect([...service.unreadCaseIds()].sort()).toEqual(['case-of-c', 'case-of-f', 'case-of-q'])
  })

  it('does not list an answered question as waiting', () => {
    configure([item('q', { typeId: 'agent.question', resolvedAt: '2026-12-01T10:05:00Z' })])

    service.start()

    expect(service.waitingCaseIds().size).toBe(0)
    expect(service.waitingNamespaceIds().size).toBe(0)
  })

  it('reads the inbox again on a signal, an update and every (re)connection of the stream', () => {
    configure()
    service.start()
    api.getNotificationInbox.mockClear()

    signals$.next('n-1')
    updates$.next('n-1')
    connected$.next()

    expect(api.getNotificationInbox).toHaveBeenCalledTimes(3)
  })

  it('follows what the inbox says: a case with a new unread notification is added, a read one leaves', () => {
    configure()
    service.start()
    api.getNotificationInbox.mockReturnValue(of(page([item('b'), item('c')])))

    signals$.next('n-1')

    expect([...service.unreadCaseIds()].sort()).toEqual(['case-of-b', 'case-of-c'])
  })

  it('reads the inbox again when the count of the bell moves, which is how a read in the panel gets here', () => {
    configure()
    service.start()
    TestBed.flushEffects()
    api.getNotificationInbox.mockClear()

    inbox.unreadCount.set(1)
    TestBed.flushEffects()

    expect(api.getNotificationInbox).toHaveBeenCalledTimes(1)
  })

  it('makes one more request, not several, for the hints that come while one is in flight', () => {
    configure()
    const first = new Subject<ReturnType<typeof page>>()
    api.getNotificationInbox.mockReturnValueOnce(first)
    service.start()

    signals$.next('n-1')
    signals$.next('n-2')
    expect(api.getNotificationInbox).toHaveBeenCalledTimes(1)

    first.next(page([item('a')]))
    first.complete()
    expect(api.getNotificationInbox).toHaveBeenCalledTimes(2)
  })

  it('logs a failure and keeps what it had', () => {
    const warn = jest.spyOn(console, 'warn').mockImplementation(() => undefined)
    configure()
    service.start()
    api.getNotificationInbox.mockReturnValue(throwError(() => new Error('502')))

    signals$.next('n-1')

    expect(warn).toHaveBeenCalled()
    expect(service.unreadCaseIds().size).toBe(2)
  })

  describe('markCaseRead', () => {
    it('marks every unread notification of the case read, and the case stops being unread at once', () => {
      configure([item('a'), item('b', { entity: { type: 'Case', id: 'case-of-a' } }), item('c')])
      service.start()

      service.markCaseRead('case-of-a')

      expect(api.markNotificationRead).toHaveBeenCalledTimes(2)
      expect(api.markNotificationRead).toHaveBeenCalledWith('a')
      expect(api.markNotificationRead).toHaveBeenCalledWith('b')
      expect([...service.unreadCaseIds()]).toEqual(['case-of-c'])
    })

    it('brings the bell up to date once the server has answered', () => {
      configure()
      service.start()

      service.markCaseRead('case-of-a')

      expect(inbox.refresh).toHaveBeenCalledTimes(1)
    })

    it('does nothing for a case that is not unread', () => {
      configure()
      service.start()

      service.markCaseRead('case-of-unknown')

      expect(api.markNotificationRead).not.toHaveBeenCalled()
      expect(inbox.refresh).not.toHaveBeenCalled()
    })

    it('only logs a refusal: the next hint reads the truth again, with no loop', () => {
      const warn = jest.spyOn(console, 'warn').mockImplementation(() => undefined)
      configure()
      service.start()
      api.getNotificationInbox.mockClear()
      api.markNotificationRead.mockReturnValue(throwError(() => new Error('404')))

      service.markCaseRead('case-of-a')

      expect(warn).toHaveBeenCalled()
      expect(api.getNotificationInbox).not.toHaveBeenCalled()
      expect(inbox.refresh).not.toHaveBeenCalled()
    })
  })
})
