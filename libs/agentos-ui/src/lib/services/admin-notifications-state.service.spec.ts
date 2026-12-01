import { HttpErrorResponse } from '@angular/common/http'
import { TestBed } from '@angular/core/testing'
import { NotificationAdminConfiguration, NotificationAdminService } from '@whoz-oss/agentos-api-client'
import { Subject, of, throwError } from 'rxjs'
import { AdminNotificationsStateService } from './admin-notifications-state.service'

describe('AdminNotificationsStateService', () => {
  const configuration = (): NotificationAdminConfiguration => ({
    channels: [
      {
        id: 'in-app',
        title: 'In the app',
        description: 'd',
        enabled: true,
        status: 'AVAILABLE',
        values: {},
        secrets: [],
      } as NotificationAdminConfiguration['channels'][number],
    ],
    categories: [
      {
        id: 'shared-cases',
        title: 'Shared cases',
        description: 'd',
        types: [
          {
            id: 'case.added',
            title: 'Added to a case',
            description: 'd',
            enabled: true,
            channels: [
              { channelId: 'in-app', registered: true, available: true, catalogDefault: true, effectiveDefault: true },
            ],
          },
        ],
      },
    ],
  })

  let api: {
    getNotificationAdminConfiguration: jest.Mock
    updateNotificationAdminChannel: jest.Mock
    updateNotificationAdminType: jest.Mock
  }
  let service: AdminNotificationsStateService
  let warn: jest.SpyInstance

  const channel = () => service.configuration()?.channels[0]
  const type = () => service.configuration()?.categories[0].types[0]

  beforeEach(() => {
    warn = jest.spyOn(console, 'warn').mockImplementation(() => undefined)
    api = {
      getNotificationAdminConfiguration: jest.fn().mockReturnValue(of(configuration())),
      updateNotificationAdminChannel: jest.fn(),
      updateNotificationAdminType: jest.fn(),
    }
    TestBed.configureTestingModule({ providers: [{ provide: NotificationAdminService, useValue: api }] })
    service = TestBed.inject(AdminNotificationsStateService)
    service.load()
  })

  afterEach(() => {
    warn.mockRestore()
    TestBed.resetTestingModule()
  })

  it('loads the configuration', () => {
    expect(service.configuration()).toEqual(configuration())
    expect(service.loading()).toBe(false)
    expect(service.error()).toBeNull()
  })

  it('says so when the configuration could not be loaded', () => {
    api.getNotificationAdminConfiguration.mockReturnValue(throwError(() => new Error('boom')))

    service.load()

    expect(service.error()).toBe('The notification settings could not be loaded.')
    expect(service.loading()).toBe(false)
  })

  it('shows a channel toggle at once, then keeps what the server answers', () => {
    const answer = new Subject<NotificationAdminConfiguration>()
    api.updateNotificationAdminChannel.mockReturnValue(answer)

    service.setChannelEnabled('in-app', false)

    expect(channel()?.enabled).toBe(false)
    expect(api.updateNotificationAdminChannel).toHaveBeenCalledWith('in-app', { enabled: false, clearSecrets: [] })
    const server = configuration()
    server.channels[0] = { ...server.channels[0], enabled: false, status: 'DISABLED' }
    answer.next(server)
    expect(channel()?.status).toBe('DISABLED')
  })

  it('puts a failed toggle back and says so', () => {
    api.updateNotificationAdminChannel.mockReturnValue(throwError(() => new HttpErrorResponse({ status: 500 })))

    service.setChannelEnabled('in-app', false)

    expect(channel()?.enabled).toBe(true)
    expect(service.error()).toBe('The notification settings could not be saved.')
  })

  it('toggles a type, and puts it back when that fails', () => {
    api.updateNotificationAdminType.mockReturnValue(throwError(() => new HttpErrorResponse({ status: 500 })))

    service.setTypeEnabled('case.added', false)

    expect(api.updateNotificationAdminType).toHaveBeenCalledWith('case.added', { enabled: false, defaults: [] })
    expect(type()?.enabled).toBe(true)
    expect(service.error()).toBe('The notification settings could not be saved.')
  })

  it('sets an instance default, and null returns it to the catalog default', () => {
    api.updateNotificationAdminType.mockReturnValue(new Subject())

    service.setTypeDefault('case.added', 'in-app', false)
    expect(type()?.channels[0]).toMatchObject({ instanceDefault: false, effectiveDefault: false })
    expect(api.updateNotificationAdminType).toHaveBeenLastCalledWith('case.added', {
      defaults: [{ channelId: 'in-app', enabled: false }],
    })

    service.setTypeDefault('case.added', 'in-app', null)
    // Queued behind the first write, which has not answered yet: nothing is shown twice, nothing is sent early.
    expect(api.updateNotificationAdminType).toHaveBeenCalledTimes(1)
  })

  it('stores the field errors of a refused configuration for that channel and leaves the configuration alone', () => {
    const fieldErrors = [{ field: 'port', code: 'INVALID_TYPE', message: 'Must be of type integer' }]
    api.updateNotificationAdminChannel.mockReturnValue(
      throwError(() => new HttpErrorResponse({ status: 400, error: { message: 'x', fieldErrors } }))
    )
    const onSuccess = jest.fn()

    service.saveChannelConfiguration('in-app', { configuration: { port: 'abc' }, clearSecrets: [] }, onSuccess)

    expect(service.fieldErrors()['in-app']).toEqual(fieldErrors)
    expect(service.error()).toBeNull()
    expect(service.configuration()).toEqual(configuration())
    expect(onSuccess).not.toHaveBeenCalled()
  })

  it('replaces the configuration, clears the errors of the channel and calls back on success', () => {
    api.updateNotificationAdminChannel.mockReturnValueOnce(
      throwError(
        () =>
          new HttpErrorResponse({
            status: 400,
            error: { fieldErrors: [{ field: 'host', code: 'TOO_LONG', message: 'm' }] },
          })
      )
    )
    service.saveChannelConfiguration('in-app', { configuration: {}, clearSecrets: [] })
    expect(service.fieldErrors()['in-app']).toHaveLength(1)
    const saved = configuration()
    saved.channels[0] = { ...saved.channels[0], values: { host: 'smtp' } }
    api.updateNotificationAdminChannel.mockReturnValueOnce(of(saved))
    const onSuccess = jest.fn()

    service.saveChannelConfiguration('in-app', { configuration: { host: 'smtp' }, clearSecrets: ['token'] }, onSuccess)

    expect(api.updateNotificationAdminChannel).toHaveBeenLastCalledWith('in-app', {
      configuration: { host: 'smtp' },
      clearSecrets: ['token'],
    })
    expect(channel()?.values).toEqual({ host: 'smtp' })
    expect(service.fieldErrors()['in-app']).toBeUndefined()
    expect(onSuccess).toHaveBeenCalledTimes(1)
  })

  it('sends the writes one after the other', () => {
    const first = new Subject<NotificationAdminConfiguration>()
    api.updateNotificationAdminChannel.mockReturnValueOnce(first).mockReturnValue(of(configuration()))

    service.setChannelEnabled('in-app', false)
    service.setChannelEnabled('in-app', true)

    expect(api.updateNotificationAdminChannel).toHaveBeenCalledTimes(1)
    first.next(configuration())
    first.complete()
    expect(api.updateNotificationAdminChannel).toHaveBeenCalledTimes(2)
  })
})
