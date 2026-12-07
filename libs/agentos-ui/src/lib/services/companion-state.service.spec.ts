import { signal } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import {
  Case,
  CaseControllerService,
  CaseEvent,
  NotificationItem,
  NotificationsService,
} from '@whoz-oss/agentos-api-client'
import { Observable, Subject, of, throwError } from 'rxjs'
import { BrowserNotificationService } from './browser-notification.service'
import { CaseStateService } from './case-state.service'
import { CompanionPipService } from './companion-pip.service'
import { CompanionStateService } from './companion-state.service'
import { GlobalStreamService } from './global-stream.service'

/**
 * The aggregated stream itself — its ownership, relay and retry — is covered by
 * global-stream.service.spec.ts. Here it is two plain subjects: this service only turns the notifications they signal
 * into Companion cards, fetched by id.
 */
describe('CompanionStateService', () => {
  let events$: Subject<CaseEvent>
  let signals$: Subject<string>
  let updates$: Subject<string>
  let casesSignal: ReturnType<typeof signal<Case[]>>
  let isOpenSignal: ReturnType<typeof signal<boolean>>
  let items: Map<string, NotificationItem>
  let getNotification: jest.Mock
  let getByIdCase: jest.Mock
  let playAlertBeep: jest.Mock
  let browserNotify: jest.Mock
  let browserClose: jest.Mock
  let browserCloseMany: jest.Mock
  let service: CompanionStateService

  /** An in-app notification of the case `case-1`, as the server returns it. */
  function item(
    id: string,
    typeId: string,
    variables: Record<string, unknown>,
    overrides: Partial<NotificationItem> = {},
    caseId = 'case-1'
  ): NotificationItem {
    return {
      id,
      typeId,
      title: typeId,
      createdAt: '2026-12-02T10:00:00Z',
      expiresAt: '2027-01-01T10:00:00Z',
      entity: { type: 'Case', id: caseId },
      variables: { namespaceId: 'ns-1', caseId, ...variables },
      ...overrides,
    }
  }

  /** The server has [notification], and the stream signals that it was created. */
  function created(notification: NotificationItem): void {
    items.set(notification.id, notification)
    signals$.next(notification.id)
  }

  const question = (id = 'n-q', extra: Record<string, unknown> = {}, caseId = 'case-1') =>
    item(
      id,
      'agent.question',
      {
        sourceEventId: 'q-1',
        agentName: 'Archay',
        question: 'Proceed?',
        questionType: 'OPEN_CHOICE',
        options: ['Yes', 'No'],
        ...extra,
      },
      {},
      caseId
    )

  function configure(): void {
    TestBed.resetTestingModule()
    events$ = new Subject<CaseEvent>()
    signals$ = new Subject<string>()
    updates$ = new Subject<string>()
    casesSignal = signal<Case[]>([])
    isOpenSignal = signal<boolean>(false)
    items = new Map()
    getNotification = jest.fn((id: string): Observable<NotificationItem> => {
      const found = items.get(id)
      return found ? of(found) : throwError(() => new Error('404'))
    })
    getByIdCase = jest.fn()
    playAlertBeep = jest.fn()
    browserNotify = jest.fn()
    browserClose = jest.fn()
    browserCloseMany = jest.fn()

    TestBed.configureTestingModule({
      providers: [
        CompanionStateService,
        {
          provide: GlobalStreamService,
          useValue: {
            caseEvents$: events$.asObservable(),
            notificationSignals$: signals$.asObservable(),
            notificationUpdates$: updates$.asObservable(),
          },
        },
        { provide: NotificationsService, useValue: { getNotification } },
        { provide: CaseStateService, useValue: { cases: casesSignal } },
        { provide: CaseControllerService, useValue: { getByIdCase } },
        { provide: CompanionPipService, useValue: { playAlertBeep, isOpen: isOpenSignal } },
        {
          provide: BrowserNotificationService,
          useValue: { notify: browserNotify, close: browserClose, closeMany: browserCloseMany },
        },
      ],
    })

    service = TestBed.inject(CompanionStateService)
    service.startSse()
  }

  beforeEach(() => configure())

  afterEach(() => TestBed.resetTestingModule())

  const mainCase = () =>
    casesSignal.set([{ id: 'case-1', namespaceId: 'ns-1', title: 'Main Case', status: 'RUNNING' } as Case])

  it('turns a created question into a card of its root case, keyed by the notification id, with a popup and no beep when the Companion is closed', () => {
    mainCase()

    created(question())

    expect(getNotification).toHaveBeenCalledWith('n-q')
    expect(service.groups()).toEqual([
      {
        caseId: 'case-1',
        namespaceId: 'ns-1',
        caseTitle: 'Main Case',
        notifications: [
          {
            id: 'n-q',
            caseId: 'case-1',
            namespaceId: 'ns-1',
            kind: 'question',
            blocking: true,
            sourceEventId: 'q-1',
            agentName: 'Archay',
            question: 'Proceed?',
            options: ['Yes', 'No'],
          },
        ],
      },
    ])
    expect(browserNotify).toHaveBeenCalledWith(
      'case-1',
      'ns-1',
      'Main Case',
      expect.objectContaining({ id: 'n-q', kind: 'question', question: 'Proceed?' })
    )
    // The browser and the OS own the sound of a popup: the app plays no beep for it.
    expect(playAlertBeep).not.toHaveBeenCalled()
  })

  it('beeps for a blocking card, and shows no popup, when the Companion is open', () => {
    isOpenSignal.set(true)
    mainCase()

    created(question())

    expect(service.groups()).toHaveLength(1)
    expect(playAlertBeep).toHaveBeenCalledTimes(1)
    expect(browserNotify).not.toHaveBeenCalled()
  })

  it('beeps for a confirmation too, but never for a finished agent or a mention', () => {
    isOpenSignal.set(true)
    mainCase()

    created(
      item('n-c', 'agent.confirmation_required', {
        sourceEventId: 'p-1',
        toolName: 'GIT__git_push',
        inputPreview: '{}',
      })
    )
    expect(playAlertBeep).toHaveBeenCalledTimes(1)

    created(item('n-f', 'agent.finished', { agentName: 'Archay' }))
    created(item('n-m', 'case.mention', { byName: 'Bob', snippet: 'hello' }))
    expect(playAlertBeep).toHaveBeenCalledTimes(1)
    expect(service.groups()[0]?.notifications.map((n) => n.kind)).toEqual(['confirmation', 'finished', 'mention'])
  })

  it('shows a finished agent and a mention as cards with no beep, whether the Companion is open or not', () => {
    mainCase()

    created(item('n-f', 'agent.finished', { agentName: 'Archay' }))
    created(item('n-m', 'case.mention', { byName: 'Bob', snippet: 'hello @alice' }))

    expect(service.groups()[0]?.notifications.map((n) => n.id)).toEqual(['n-f', 'n-m'])
    expect(playAlertBeep).not.toHaveBeenCalled()
    expect(browserNotify).toHaveBeenCalledTimes(2)
  })

  it('removes the card, and closes its popup, when the notification is resolved', () => {
    mainCase()
    created(question())
    expect(service.groups()).toHaveLength(1)

    items.set('n-q', { ...question(), resolvedAt: '2026-12-02T10:05:00Z' })
    updates$.next('n-q')

    expect(browserClose).toHaveBeenCalledWith('n-q')
    expect(service.groups()).toEqual([])
  })

  it('keeps the card when an update does not resolve the notification', () => {
    mainCase()
    created(question())

    updates$.next('n-q')

    expect(service.groups()).toHaveLength(1)
    expect(browserClose).not.toHaveBeenCalled()
  })

  it('removes the card when the notification can no longer be read (404)', () => {
    mainCase()
    created(question())

    items.delete('n-q')
    updates$.next('n-q')

    expect(service.groups()).toEqual([])
    expect(browserClose).toHaveBeenCalledWith('n-q')
  })

  it('removes a card still waiting for its root case to be resolved', () => {
    getByIdCase.mockReturnValueOnce(new Subject<Case>())
    created(question('n-q', {}, 'remote-1'))
    expect(service.groups()).toEqual([])

    items.set('n-q', { ...question('n-q', {}, 'remote-1'), resolvedAt: '2026-12-02T10:05:00Z' })
    updates$.next('n-q')

    expect(service.groups()).toEqual([])
  })

  it('ignores the raw case events of the stream: a card comes from a notification only', () => {
    mainCase()

    events$.next({
      id: 'q-1',
      type: 'QuestionEvent',
      caseId: 'case-1',
      namespaceId: 'ns-1',
      agentName: 'Archay',
      question: 'Proceed?',
    } as unknown as CaseEvent)
    events$.next({
      id: 'f-1',
      type: 'AgentFinishedEvent',
      caseId: 'case-1',
      namespaceId: 'ns-1',
    } as unknown as CaseEvent)
    events$.next({
      id: 'e-1',
      type: 'ErrorEvent',
      caseId: 'case-1',
      namespaceId: 'ns-1',
      message: 'boom',
    } as unknown as CaseEvent)

    expect(service.groups()).toEqual([])
    expect(getNotification).not.toHaveBeenCalled()
    expect(browserNotify).not.toHaveBeenCalled()

    // An answer of the case does not clear a card either: only the resolution of the notification does.
    created(question())
    events$.next({
      id: 'a-1',
      type: 'AnswerEvent',
      caseId: 'case-1',
      namespaceId: 'ns-1',
      questionId: 'q-1',
    } as unknown as CaseEvent)
    expect(service.groups()).toHaveLength(1)
  })

  it('shows one card and calls the popup once when the same signal arrives twice', () => {
    mainCase()

    created(question())
    signals$.next('n-q')

    expect(service.groups()[0]?.notifications).toHaveLength(1)
    expect(browserNotify).toHaveBeenCalledTimes(1)
  })

  it('shows no card for a type the Companion does not display (case.added)', () => {
    mainCase()

    created(item('n-a', 'case.added', { caseTitle: 'Plan' }))

    expect(getNotification).toHaveBeenCalledWith('n-a')
    expect(service.groups()).toEqual([])
    expect(browserNotify).not.toHaveBeenCalled()
  })

  it('shows no card for a notification already resolved when it is fetched', () => {
    mainCase()

    created({ ...question('n-r'), resolvedAt: '2026-12-02T10:05:00Z' })

    expect(getNotification).toHaveBeenCalledWith('n-r')
    expect(service.groups()).toEqual([])
    expect(browserNotify).not.toHaveBeenCalled()
    expect(playAlertBeep).not.toHaveBeenCalled()
  })

  it('shows nothing, and does not throw, when the notification cannot be fetched', () => {
    mainCase()

    signals$.next('unknown')

    expect(getNotification).toHaveBeenCalledWith('unknown')
    expect(service.groups()).toEqual([])
    expect(browserNotify).not.toHaveBeenCalled()
  })

  it('ignores non-blocking notifications from sub-cases', () => {
    casesSignal.set([
      { id: 'root-1', namespaceId: 'ns-1', title: 'Main Case', status: 'RUNNING' } as Case,
      { id: 'sub-1', namespaceId: 'ns-1', title: 'Sub Case', parentCaseId: 'root-1', status: 'RUNNING' } as Case,
    ])

    created(item('n-f', 'agent.finished', { agentName: 'Sway' }, {}, 'sub-1'))
    created(item('n-e', 'agent.error', { agentName: 'Sway' }, {}, 'sub-1'))

    expect(service.groups()).toEqual([])
    expect(browserNotify).not.toHaveBeenCalled()
  })

  it('attaches a question of a sub-case to its root case group, and clears it when resolved', () => {
    casesSignal.set([{ id: 'root-1', namespaceId: 'ns-1', title: 'Main Case', status: 'RUNNING' } as Case])
    getByIdCase.mockReturnValueOnce(
      of({ id: 'sub-1', namespaceId: 'ns-1', title: 'Sub Case', parentCaseId: 'root-1', status: 'RUNNING' } as Case)
    )

    created(question('n-sub', { sourceEventId: 'q-sub', agentName: 'Sway' }, 'sub-1'))

    expect(getByIdCase).toHaveBeenCalledWith('sub-1')
    expect(browserNotify).toHaveBeenCalledWith(
      'root-1',
      'ns-1',
      'Main Case',
      expect.objectContaining({ id: 'n-sub', caseId: 'sub-1', kind: 'question' })
    )
    expect(service.groups()[0]).toMatchObject({ caseId: 'root-1', caseTitle: 'Main Case' })
    expect(service.groups()[0]?.notifications[0]).toMatchObject({
      id: 'n-sub',
      caseId: 'sub-1',
      sourceEventId: 'q-sub',
    })

    items.set('n-sub', { ...question('n-sub', {}, 'sub-1'), resolvedAt: '2026-12-02T10:05:00Z' })
    updates$.next('n-sub')

    expect(browserClose).toHaveBeenCalledWith('n-sub')
    expect(service.groups()).toEqual([])
  })

  it('buffers a notification while fetching an unknown case from CaseControllerService', () => {
    getByIdCase.mockReturnValueOnce(
      of({ id: 'remote-1', namespaceId: 'ns-1', title: 'Remote Case', status: 'RUNNING' } as Case)
    )

    created(
      item(
        'n-c',
        'agent.confirmation_required',
        { sourceEventId: 'p-1', toolName: 'GIT__git_push', inputPreview: '{}' },
        {},
        'remote-1'
      )
    )

    expect(getByIdCase).toHaveBeenCalledWith('remote-1')
    expect(service.groups()).toHaveLength(1)
    expect(service.groups()[0]?.caseTitle).toBe('Remote Case')
  })

  it('falls back to the short case id when CaseControllerService.getByIdCase fails', () => {
    getByIdCase.mockReturnValueOnce(throwError(() => new Error('network error')))

    created(item('n-e', 'agent.error', { agentName: 'Sway' }, {}, '12345678-aaaa-bbbb-cccc-ddddeeeeffff'))

    expect(service.groups()).toHaveLength(1)
    expect(service.groups()[0]?.caseTitle).toBe('12345678')
    expect(service.groups()[0]?.notifications[0]).toMatchObject({
      kind: 'error',
      message: 'The run stopped on an error.',
    })
  })

  it('dismissing a card, or a group, calls no API and resolves nothing', () => {
    mainCase()
    created(question())
    created(item('n-f', 'agent.finished', { agentName: 'Archay' }))
    getNotification.mockClear()

    service.removeNotification('case-1', 'n-f')
    expect(browserClose).toHaveBeenCalledWith('n-f')
    service.dismissGroup('case-1')

    expect(service.groups()).toEqual([])
    expect(getNotification).not.toHaveBeenCalled()
  })
})
