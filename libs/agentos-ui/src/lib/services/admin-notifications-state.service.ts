import { HttpErrorResponse } from '@angular/common/http'
import { inject, Injectable, signal } from '@angular/core'
import {
  NotificationAdminConfiguration,
  NotificationAdminService,
  NotificationConfigurationFieldError,
} from '@whoz-oss/agentos-api-client'
import { catchError, concatMap, map, Observable, of, Subject } from 'rxjs'
import { ChannelUpdateBody } from '../utils/notification-channel-form'

interface Write {
  /** Shown at once; undone when the call fails. */
  optimistic?: (configuration: NotificationAdminConfiguration) => NotificationAdminConfiguration
  call: () => Observable<NotificationAdminConfiguration>
  /** The channel whose form the write comes from: where its field errors are kept. */
  channelId?: string
  onSuccess?: () => void
}

const SAVE_ERROR = 'The notification settings could not be saved.'

/**
 * State of the notification administration screen: the channels and the types of the instance, as the server describes
 * them. Nothing here knows a channel or a type.
 *
 * Every write answers with the whole configuration, which replaces the state. The writes are sent one after the other so
 * that an answer cannot overwrite a later change with an older view. A toggle shows at once and is undone, with a
 * message, when it fails; a configuration refused with field errors keeps the form as typed and keeps the errors of
 * that channel in [fieldErrors]. A secret never comes back from the server, so none is ever in this state.
 */
@Injectable({ providedIn: 'root' })
export class AdminNotificationsStateService {
  private readonly api = inject(NotificationAdminService)

  readonly configuration = signal<NotificationAdminConfiguration | null>(null)
  readonly loading = signal(false)
  /** A message when the configuration could not be loaded or a change could not be saved; null otherwise. */
  readonly error = signal<string | null>(null)
  /** The field errors of the last refused configuration, by channel id. */
  readonly fieldErrors = signal<Record<string, NotificationConfigurationFieldError[]>>({})

  private readonly writes = new Subject<Write>()

  constructor() {
    this.writes.pipe(concatMap((write) => this.run(write))).subscribe()
  }

  load(): void {
    this.loading.set(true)
    this.error.set(null)
    this.api.getNotificationAdminConfiguration().subscribe({
      next: (configuration) => {
        this.configuration.set(configuration)
        this.loading.set(false)
      },
      error: (error: unknown) => {
        console.warn('[AdminNotifications] could not load the configuration', error)
        this.error.set('The notification settings could not be loaded.')
        this.loading.set(false)
      },
    })
  }

  setChannelEnabled(channelId: string, enabled: boolean): void {
    this.enqueue({
      optimistic: (configuration) => ({
        ...configuration,
        channels: configuration.channels.map((channel) =>
          channel.id === channelId ? { ...channel, enabled } : channel
        ),
      }),
      call: () => this.api.updateNotificationAdminChannel(channelId, { enabled, clearSecrets: [] }),
    })
  }

  /** Saves the configuration form of a channel. [onSuccess] runs once the server has accepted it. */
  saveChannelConfiguration(channelId: string, body: ChannelUpdateBody, onSuccess?: () => void): void {
    this.enqueue({
      call: () =>
        this.api.updateNotificationAdminChannel(channelId, {
          configuration: body.configuration,
          clearSecrets: body.clearSecrets,
        }),
      channelId,
      onSuccess,
    })
  }

  setTypeEnabled(typeId: string, enabled: boolean): void {
    this.enqueue({
      optimistic: (configuration) => mapTypes(configuration, typeId, (type) => ({ ...type, enabled })),
      call: () => this.api.updateNotificationAdminType(typeId, { enabled, defaults: [] }),
    })
  }

  /** Sets the instance default of a type on a channel; null returns it to the default of the catalog. */
  setTypeDefault(typeId: string, channelId: string, value: boolean | null): void {
    this.enqueue({
      optimistic: (configuration) =>
        mapTypes(configuration, typeId, (type) => ({
          ...type,
          channels: type.channels.map((channel) =>
            channel.channelId !== channelId
              ? channel
              : {
                  ...channel,
                  instanceDefault: value ?? undefined,
                  effectiveDefault: value ?? channel.catalogDefault,
                }
          ),
        })),
      // enabled = null (not omitted) is what returns the pair to the default of the catalog.
      call: () =>
        this.api.updateNotificationAdminType(typeId, {
          defaults: [{ channelId, enabled: value as boolean }],
        }),
    })
  }

  private enqueue(write: Write): void {
    this.error.set(null)
    this.writes.next(write)
  }

  private run(write: Write): Observable<void> {
    const before = this.configuration()
    const { optimistic } = write
    if (optimistic) {
      this.configuration.update((configuration) => (configuration ? optimistic(configuration) : configuration))
    }
    return write.call().pipe(
      map((updated) => {
        this.configuration.set(updated)
        if (write.channelId) this.setFieldErrors(write.channelId, [])
        write.onSuccess?.()
      }),
      catchError((error: unknown) => {
        console.warn('[AdminNotifications] could not save the change', error)
        this.configuration.set(before)
        const fieldErrors = fieldErrorsOf(error)
        if (write.channelId && fieldErrors.length > 0) {
          this.setFieldErrors(write.channelId, fieldErrors)
        } else {
          this.error.set(SAVE_ERROR)
        }
        return of(undefined)
      })
    )
  }

  private setFieldErrors(channelId: string, errors: NotificationConfigurationFieldError[]): void {
    this.fieldErrors.update((current) => {
      const { [channelId]: _previous, ...others } = current
      return errors.length > 0 ? { ...others, [channelId]: errors } : others
    })
  }
}

/** The field errors of a refused configuration (a 400 whose body has them); empty for any other failure. */
function fieldErrorsOf(error: unknown): NotificationConfigurationFieldError[] {
  if (!(error instanceof HttpErrorResponse) || error.status !== 400) return []
  const fieldErrors = (error.error as { fieldErrors?: unknown } | null)?.fieldErrors
  return Array.isArray(fieldErrors) ? (fieldErrors as NotificationConfigurationFieldError[]) : []
}

type AdminType = NotificationAdminConfiguration['categories'][number]['types'][number]

function mapTypes(
  configuration: NotificationAdminConfiguration,
  typeId: string,
  change: (type: AdminType) => AdminType
): NotificationAdminConfiguration {
  return {
    ...configuration,
    categories: configuration.categories.map((category) => ({
      ...category,
      types: category.types.map((type) => (type.id === typeId ? change(type) : type)),
    })),
  }
}
