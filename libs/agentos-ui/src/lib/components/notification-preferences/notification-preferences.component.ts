import { ChangeDetectionStrategy, Component, computed, inject, OnInit } from '@angular/core'
import { NotificationCategory, NotificationCategoryPolicyEnum } from '@whoz-oss/agentos-api-client'
import { DS_PAGE_KIT, TableDirective } from '@whoz-oss/design-system'
import { NotificationPreferencesStateService } from '../../services/notification-preferences-state.service'

/** What a category says about how it is received by default, in the words of the screen. */
const POLICY_SENTENCES: Record<NotificationCategoryPolicyEnum, string> = {
  [NotificationCategoryPolicyEnum.OPT_OUT]: 'You receive these by default. Turn off what you no longer want.',
  [NotificationCategoryPolicyEnum.OPT_IN]: 'Turn on only what you need.',
  [NotificationCategoryPolicyEnum.MIXED]: 'Defaults differ by channel.',
}

/**
 * The notification preferences screen: one table per category, one row per type, one column per channel.
 *
 * Built from the catalog the server describes and nothing else: it names no type, no category and no channel, so a type
 * added on the server (by the service or by a plugin) appears here with its default, with no change on this side.
 * A channel that is not available is not in the catalog, hence has no column.
 */
@Component({
  selector: 'agentos-notification-preferences',
  imports: [DS_PAGE_KIT, TableDirective],
  templateUrl: './notification-preferences.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class NotificationPreferencesComponent implements OnInit {
  private readonly state = inject(NotificationPreferencesStateService)

  protected readonly catalog = this.state.catalog
  protected readonly loading = this.state.loading
  protected readonly error = this.state.error

  protected readonly channels = computed(() => this.catalog()?.channels ?? [])
  protected readonly categories = computed(() => this.catalog()?.categories ?? [])

  ngOnInit(): void {
    this.state.load()
  }

  protected policySentence(category: NotificationCategory): string {
    return POLICY_SENTENCES[category.policy]
  }

  /** The cell of a type for a channel, or null when the type does not offer that channel. */
  protected cell(
    category: NotificationCategory,
    typeId: string,
    channelId: string
  ): { enabled: boolean; overridden: boolean } | null {
    const channel = category.types.find((type) => type.id === typeId)?.channels.find((c) => c.channelId === channelId)
    return channel ? { enabled: channel.enabled, overridden: channel.overridden } : null
  }

  protected onToggle(typeId: string, channelId: string, event: Event): void {
    this.state.toggle(typeId, channelId, (event.target as HTMLInputElement).checked)
  }
}
