import { TestBed } from '@angular/core/testing'
import { NotificationCatalog, NotificationCategoryPolicyEnum, NotificationsService } from '@whoz-oss/agentos-api-client'
import { Subject, of, throwError } from 'rxjs'
import { NotificationPreferencesStateService } from './notification-preferences-state.service'

describe('NotificationPreferencesStateService', () => {
  let api: { getNotificationCatalog: jest.Mock; updateNotificationPreferences: jest.Mock }
  let service: NotificationPreferencesStateService

  /** `case.added`: on by default; `digest.weekly`: off by default. */
  const catalog = (): NotificationCatalog => ({
    channels: [{ id: 'in-app', title: 'In the app', description: 'd' }],
    categories: [
      {
        id: 'shared-cases',
        title: 'Shared cases',
        description: 'd',
        policy: NotificationCategoryPolicyEnum.OPT_OUT,
        types: [
          {
            id: 'case.added',
            title: 'Added to a case',
            description: 'd',
            channels: [{ channelId: 'in-app', enabled: true, defaultEnabled: true, overridden: false }],
          },
        ],
      },
      {
        id: 'digests',
        title: 'Digests',
        description: 'd',
        policy: NotificationCategoryPolicyEnum.OPT_IN,
        types: [
          {
            id: 'digest.weekly',
            title: 'Weekly digest',
            description: 'd',
            channels: [{ channelId: 'in-app', enabled: false, defaultEnabled: false, overridden: false }],
          },
        ],
      },
    ],
  })

  const channelOf = (typeId: string) =>
    service
      .catalog()
      ?.categories.flatMap((category) => category.types)
      .find((type) => type.id === typeId)?.channels[0]

  beforeEach(() => {
    TestBed.resetTestingModule()
    api = {
      getNotificationCatalog: jest.fn(() => of(catalog())),
      updateNotificationPreferences: jest.fn(() => of(catalog())),
    }
    TestBed.configureTestingModule({ providers: [{ provide: NotificationsService, useValue: api }] })
    service = TestBed.inject(NotificationPreferencesStateService)
  })

  it('loads the catalog as the server describes it', () => {
    service.load()

    expect(service.catalog()?.categories.map((category) => category.id)).toEqual(['shared-cases', 'digests'])
    expect(service.loading()).toBe(false)
    expect(service.error()).toBeNull()
  })

  it('says so when the catalog cannot be loaded', () => {
    const warn = jest.spyOn(console, 'warn').mockImplementation(() => undefined)
    try {
      api.getNotificationCatalog.mockReturnValue(throwError(() => new Error('502')))

      service.load()

      expect(service.catalog()).toBeNull()
      expect(service.error()).toBeTruthy()
      expect(service.loading()).toBe(false)
    } finally {
      warn.mockRestore()
    }
  })

  it('turning a default-on type off shows at once and sends the explicit choice', () => {
    service.load()
    const answer$ = new Subject<NotificationCatalog>()
    api.updateNotificationPreferences.mockReturnValue(answer$)

    service.toggle('case.added', 'in-app', false)

    expect(channelOf('case.added')).toEqual(
      expect.objectContaining({ enabled: false, overridden: true, defaultEnabled: true })
    )
    expect(api.updateNotificationPreferences).toHaveBeenCalledWith({
      changes: [{ typeId: 'case.added', channelId: 'in-app', enabled: false }],
    })
  })

  it('turning a type back to its default sends no choice, so that nothing is stored', () => {
    service.load()

    service.toggle('case.added', 'in-app', true)

    const change = api.updateNotificationPreferences.mock.calls[0][0].changes[0]
    expect(change.enabled).toBeUndefined()
    expect(channelOf('case.added')?.overridden).toBe(false)
  })

  it('turning a default-off type on sends the explicit choice', () => {
    service.load()

    service.toggle('digest.weekly', 'in-app', true)

    expect(api.updateNotificationPreferences).toHaveBeenCalledWith({
      changes: [{ typeId: 'digest.weekly', channelId: 'in-app', enabled: true }],
    })
  })

  it('takes the catalog the server answers with', () => {
    service.load()
    const answered = catalog()
    answered.categories[0].types[0].channels[0] = {
      channelId: 'in-app',
      enabled: false,
      defaultEnabled: true,
      overridden: true,
    }
    api.updateNotificationPreferences.mockReturnValue(of(answered))

    service.toggle('case.added', 'in-app', false)

    expect(service.catalog()).toEqual(answered)
  })

  it('puts the previous catalog back and says so when saving fails', () => {
    const warn = jest.spyOn(console, 'warn').mockImplementation(() => undefined)
    try {
      service.load()
      api.updateNotificationPreferences.mockReturnValue(throwError(() => new Error('400')))

      service.toggle('case.added', 'in-app', false)

      expect(channelOf('case.added')?.enabled).toBe(true)
      expect(service.error()).toBeTruthy()
    } finally {
      warn.mockRestore()
    }
  })

  it('clears the error on the next toggle', () => {
    const warn = jest.spyOn(console, 'warn').mockImplementation(() => undefined)
    try {
      service.load()
      api.updateNotificationPreferences.mockReturnValueOnce(throwError(() => new Error('400')))
      service.toggle('case.added', 'in-app', false)
      expect(service.error()).toBeTruthy()

      service.toggle('case.added', 'in-app', false)

      expect(service.error()).toBeNull()
    } finally {
      warn.mockRestore()
    }
  })

  it('sends the toggles one after the other, so that an old answer cannot overwrite a later toggle', () => {
    service.load()
    const first$ = new Subject<NotificationCatalog>()
    const second$ = new Subject<NotificationCatalog>()
    api.updateNotificationPreferences.mockReturnValueOnce(first$).mockReturnValueOnce(second$)

    service.toggle('case.added', 'in-app', false)
    service.toggle('digest.weekly', 'in-app', true)

    expect(api.updateNotificationPreferences).toHaveBeenCalledTimes(1)
    first$.next(catalog())
    first$.complete()
    expect(api.updateNotificationPreferences).toHaveBeenCalledTimes(2)
  })

  it('ignores a toggle on a pair the catalog does not hold', () => {
    service.load()

    service.toggle('ghost.type', 'in-app', true)

    expect(api.updateNotificationPreferences).not.toHaveBeenCalled()
  })
})
