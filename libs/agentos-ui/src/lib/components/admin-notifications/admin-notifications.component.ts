import { ChangeDetectionStrategy, Component, computed, inject, OnInit, signal } from '@angular/core'
import {
  NotificationAdminChannel,
  NotificationAdminChannelStatusEnum,
  NotificationAdminType,
  NotificationAdminTypeChannel,
  NotificationConfigurationFieldError,
} from '@whoz-oss/agentos-api-client'
import {
  DS_PAGE_KIT,
  JsonSchemaFormComponent,
  JsonSchemaObject,
  TableDirective,
  TagComponent,
} from '@whoz-oss/design-system'
import { AdminNotificationsStateService } from '../../services/admin-notifications-state.service'
import { formSchemaOf, initialFormValue, secretFieldsOf, toUpdateRequest } from '../../utils/notification-channel-form'

const STATUS_LABELS: Record<NotificationAdminChannelStatusEnum, string> = {
  [NotificationAdminChannelStatusEnum.AVAILABLE]: 'Available',
  [NotificationAdminChannelStatusEnum.DISABLED]: 'Disabled',
  [NotificationAdminChannelStatusEnum.NOT_CONFIGURED]: 'Not configured',
  [NotificationAdminChannelStatusEnum.INVALID_CONFIGURATION]: 'Invalid configuration',
}

const CONSEQUENCES: Partial<Record<NotificationAdminChannelStatusEnum, string>> = {
  [NotificationAdminChannelStatusEnum.DISABLED]: 'disabled',
  [NotificationAdminChannelStatusEnum.NOT_CONFIGURED]: 'not configured',
  [NotificationAdminChannelStatusEnum.INVALID_CONFIGURATION]: 'invalid',
}

/** The value of a default select: the catalog default, or an explicit on or off. */
type DefaultChoice = 'inherit' | 'on' | 'off'

/**
 * The administration of notifications: which channels and which types this instance sends, how a channel is configured,
 * and the default of a type per channel.
 *
 * Built from the configuration the server describes and nothing else: it names no channel and no type, so a channel or a
 * type added by the service or a plugin appears here with no change. The configuration form of a channel is generated
 * from its schema; a secret is write-only, so its input starts empty and the screen only says whether one is stored.
 */
@Component({
  selector: 'agentos-admin-notifications',
  imports: [DS_PAGE_KIT, TableDirective, TagComponent, JsonSchemaFormComponent],
  templateUrl: './admin-notifications.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class AdminNotificationsComponent implements OnInit {
  private readonly state = inject(AdminNotificationsStateService)

  protected readonly configuration = this.state.configuration
  protected readonly loading = this.state.loading
  protected readonly error = this.state.error
  protected readonly fieldErrors = this.state.fieldErrors

  protected readonly channels = computed(() => this.configuration()?.channels ?? [])
  protected readonly categories = computed(() => this.configuration()?.categories ?? [])

  /**
   * The generated form of a channel rebuilds itself, and drops what was typed, when it is handed a new schema object.
   * The schema and the initial value of a channel are therefore kept as long as what they are built from (schema,
   * secret states, stored values) is unchanged: saving another channel or toggling a type leaves this form alone, and a
   * save of this channel, which changes its stored values, rebuilds it from the server state.
   */
  private readonly viewCache = new Map<
    string,
    { key: string; schema: JsonSchemaObject | null; value: Record<string, unknown> }
  >()

  protected readonly channelViews = computed(() => {
    const channels = this.channels()
    const seen = new Set<string>()
    const views = channels.map((channel) => {
      seen.add(channel.id)
      const key = JSON.stringify([channel.configurationSchema, channel.secrets, channel.values])
      let cached = this.viewCache.get(channel.id)
      if (cached?.key !== key) {
        cached = {
          key,
          schema: formSchemaOf(channel.configurationSchema as JsonSchemaObject | null, channel.secrets),
          value: initialFormValue(channel.values),
        }
        this.viewCache.set(channel.id, cached)
      }
      return { channel, schema: cached.schema, value: cached.value }
    })
    for (const id of [...this.viewCache.keys()]) if (!seen.has(id)) this.viewCache.delete(id)
    return views
  })

  /**
   * What the admin typed in each channel form, by channel id, with the key of the form it was typed in; never read back
   * from the server. A value typed in a form that was rebuilt since is stale and ignored.
   */
  private readonly formValues = signal<Record<string, { key: string; value: Record<string, unknown> | null }>>({})
  /** The secrets the admin chose to clear, by channel id, with the key of the form they were chosen in. */
  protected readonly clearing = signal<Record<string, { key: string; fields: string[] }>>({})

  /** Identity of the form currently shown for a channel (see [viewCache]). */
  private keyOf(channelId: string): string {
    this.channelViews()
    return this.viewCache.get(channelId)?.key ?? ''
  }

  private clearingOf(channelId: string): string[] {
    const entry = this.clearing()[channelId]
    return entry && entry.key === this.keyOf(channelId) ? entry.fields : []
  }

  ngOnInit(): void {
    this.state.load()
  }

  protected statusLabel(channel: NotificationAdminChannel): string {
    return STATUS_LABELS[channel.status]
  }

  protected consequence(channel: NotificationAdminChannel): string | null {
    const word = CONSEQUENCES[channel.status]
    return word ? `Not sent and hidden from user preferences while ${word}.` : null
  }

  protected configuredSecrets(channel: NotificationAdminChannel): string[] {
    return channel.secrets.filter((secret) => secret.configured).map((secret) => secret.field)
  }

  protected labelOf(channel: NotificationAdminChannel, field: string): string {
    const property = (channel.configurationSchema as JsonSchemaObject | null)?.properties?.[field]
    return property?.title ?? field
  }

  protected errorsOf(channel: NotificationAdminChannel): NotificationConfigurationFieldError[] {
    return this.fieldErrors()[channel.id] ?? []
  }

  protected isClearing(channelId: string, field: string): boolean {
    return this.clearingOf(channelId).includes(field)
  }

  protected onChannelEnabled(channel: NotificationAdminChannel, event: Event): void {
    this.state.setChannelEnabled(channel.id, (event.target as HTMLInputElement).checked)
  }

  protected onFormChange(channelId: string, value: Record<string, unknown> | null): void {
    const key = this.keyOf(channelId)
    this.formValues.update((values) => ({ ...values, [channelId]: { key, value } }))
  }

  protected onClearChange(channelId: string, field: string, event: Event): void {
    const checked = (event.target as HTMLInputElement).checked
    const key = this.keyOf(channelId)
    this.clearing.update((current) => {
      const others = this.clearingOf(channelId).filter((name) => name !== field)
      return { ...current, [channelId]: { key, fields: checked ? [...others, field] : others } }
    })
  }

  protected saveConfiguration(channel: NotificationAdminChannel): void {
    const typed = this.formValues()[channel.id]
    const body = toUpdateRequest(
      typed && typed.key === this.keyOf(channel.id) ? typed.value : null,
      secretFieldsOf(channel.configurationSchema as JsonSchemaObject | null),
      this.clearingOf(channel.id)
    )
    this.state.saveChannelConfiguration(channel.id, body, () =>
      this.clearing.update((current) => ({ ...current, [channel.id]: { key: '', fields: [] } }))
    )
  }

  protected onTypeEnabled(type: NotificationAdminType, event: Event): void {
    this.state.setTypeEnabled(type.id, (event.target as HTMLInputElement).checked)
  }

  /** The channels some type offers, in the order of the configuration, one column each. */
  protected readonly typeColumns = computed(() => {
    const offered = new Set(
      this.categories().flatMap((category) =>
        category.types.flatMap((type) => type.channels.map((channel) => channel.channelId))
      )
    )
    return this.channels().filter((channel) => offered.has(channel.id))
  })

  /** The cell of a type for a channel, or null when the type does not offer that channel. */
  protected cell(type: NotificationAdminType, channelId: string): NotificationAdminTypeChannel | null {
    return type.channels.find((channel) => channel.channelId === channelId) ?? null
  }

  protected choiceOf(cell: NotificationAdminTypeChannel): DefaultChoice {
    return cell.instanceDefault === undefined || cell.instanceDefault === null
      ? 'inherit'
      : cell.instanceDefault
        ? 'on'
        : 'off'
  }

  protected inheritLabel(cell: NotificationAdminTypeChannel): string {
    return `Default (${cell.catalogDefault ? 'On' : 'Off'})`
  }

  protected onDefaultChange(type: NotificationAdminType, channelId: string, event: Event): void {
    const choice = (event.target as HTMLSelectElement).value as DefaultChoice
    this.state.setTypeDefault(type.id, channelId, choice === 'inherit' ? null : choice === 'on')
  }
}
