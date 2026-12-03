import { inject, Injectable, signal } from '@angular/core'
import { NotificationCatalog, NotificationsService, NotificationTypeChannel } from '@whoz-oss/agentos-api-client'
import { catchError, concatMap, EMPTY, map, of, Subject } from 'rxjs'

interface PreferenceToggle {
  typeId: string
  channelId: string
  value: boolean
}

/**
 * State of the notification preferences screen: the catalog of what the user can configure, as the server describes it.
 *
 * Nothing here knows a notification type: the screen is built from [catalog], and a type added on the server shows up
 * with its default, with no change on this side.
 *
 * A toggle shows at once and is then sent; the changes are sent one after the other, so that an answer cannot overwrite
 * a later toggle with an older catalog. A failed one puts the previous catalog back and says so in [error].
 */
@Injectable({ providedIn: 'root' })
export class NotificationPreferencesStateService {
  private readonly api = inject(NotificationsService)

  readonly catalog = signal<NotificationCatalog | null>(null)
  readonly loading = signal(false)
  /** A message when the catalog could not be loaded or a choice could not be saved; null otherwise. */
  readonly error = signal<string | null>(null)

  private readonly toggles = new Subject<PreferenceToggle>()

  constructor() {
    this.toggles
      .pipe(
        concatMap((toggle) => {
          const before = this.catalog()
          this.catalog.update((catalog) => (catalog ? applyToggle(catalog, toggle) : catalog))
          const channel = before ? findChannel(before, toggle) : null
          if (!channel) return EMPTY
          return this.api
            .updateNotificationPreferences({
              changes: [
                {
                  typeId: toggle.typeId,
                  channelId: toggle.channelId,
                  // Equal to the default: the choice is dropped (the field omitted), not stored as an explicit one.
                  enabled: toggle.value === channel.defaultEnabled ? undefined : toggle.value,
                },
              ],
            })
            .pipe(
              map((updated) => this.catalog.set(updated)),
              catchError((error: unknown) => {
                console.warn('[NotificationPreferences] could not save the choice', error)
                this.catalog.set(before)
                this.error.set('Your choice could not be saved. Try again.')
                return of(undefined)
              })
            )
        })
      )
      .subscribe()
  }

  load(): void {
    this.loading.set(true)
    this.error.set(null)
    this.api.getNotificationCatalog().subscribe({
      next: (catalog) => {
        this.catalog.set(catalog)
        this.loading.set(false)
      },
      error: (error: unknown) => {
        console.warn('[NotificationPreferences] could not load the catalog', error)
        this.error.set('The notification settings could not be loaded.')
        this.loading.set(false)
      },
    })
  }

  /** Turns [typeId] on or off on [channelId]. Setting the default value again returns the pair to inheriting it. */
  toggle(typeId: string, channelId: string, value: boolean): void {
    this.error.set(null)
    this.toggles.next({ typeId, channelId, value })
  }
}

function findChannel(
  catalog: NotificationCatalog,
  { typeId, channelId }: PreferenceToggle
): NotificationTypeChannel | null {
  for (const category of catalog.categories) {
    const type = category.types.find((candidate) => candidate.id === typeId)
    const channel = type?.channels.find((candidate) => candidate.channelId === channelId)
    if (channel) return channel
  }
  return null
}

function applyToggle(catalog: NotificationCatalog, toggle: PreferenceToggle): NotificationCatalog {
  return {
    ...catalog,
    categories: catalog.categories.map((category) => ({
      ...category,
      types: category.types.map((type) =>
        type.id !== toggle.typeId
          ? type
          : {
              ...type,
              channels: type.channels.map((channel) =>
                channel.channelId !== toggle.channelId
                  ? channel
                  : { ...channel, enabled: toggle.value, overridden: toggle.value !== channel.defaultEnabled }
              ),
            }
      ),
    })),
  }
}
