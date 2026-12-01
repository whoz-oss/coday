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
   * The channels with the schema and the values their form is given. Computed once per configuration: the form rebuilds
   * itself when it is handed a new schema, so these must keep their identity between two change detections.
   */
  protected readonly channelViews = computed(() =>
    this.channels().map((channel) => ({
      channel,
      schema: formSchemaOf(channel.configurationSchema as JsonSchemaObject | null, channel.secrets),
      value: initialFormValue(channel.values),
    }))
  )

  /** What the admin typed in each channel form, by channel id; never read back from the server. */
  private readonly formValues = signal<Record<string, Record<string, unknown> | null>>({})
  /** The secrets the admin chose to clear, by channel id. */
  protected readonly clearing = signal<Record<string, string[]>>({})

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
    return this.clearing()[channelId]?.includes(field) ?? false
  }

  protected onChannelEnabled(channel: NotificationAdminChannel, event: Event): void {
    this.state.setChannelEnabled(channel.id, (event.target as HTMLInputElement).checked)
  }

  protected onFormChange(channelId: string, value: Record<string, unknown> | null): void {
    this.formValues.update((values) => ({ ...values, [channelId]: value }))
  }

  protected onClearChange(channelId: string, field: string, event: Event): void {
    const checked = (event.target as HTMLInputElement).checked
    this.clearing.update((current) => {
      const others = (current[channelId] ?? []).filter((name) => name !== field)
      return { ...current, [channelId]: checked ? [...others, field] : others }
    })
  }

  protected saveConfiguration(channel: NotificationAdminChannel): void {
    const body = toUpdateRequest(
      this.formValues()[channel.id] ?? null,
      secretFieldsOf(channel.configurationSchema as JsonSchemaObject | null),
      this.clearing()[channel.id] ?? []
    )
    this.state.saveChannelConfiguration(channel.id, body, () =>
      this.clearing.update((current) => ({ ...current, [channel.id]: [] }))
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
