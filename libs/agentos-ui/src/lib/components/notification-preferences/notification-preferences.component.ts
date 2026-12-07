import { ChangeDetectionStrategy, Component, computed, inject, OnInit } from '@angular/core'
import { NotificationCategory } from '@whoz-oss/agentos-api-client'
import { DS_PAGE_KIT, TableDirective } from '@whoz-oss/design-system'
import { NotificationPreferencesStateService } from '../../services/notification-preferences-state.service'

/**
 * The definition of a category as it reads after its title: the description without its final full stop, its first
 * letter lowercased only when the second one is lowercase too (an acronym such as "API calls" keeps its capitals).
 */
function definitionOf(description: string): string {
  const text = description.trim().replace(/\.$/, '')
  const first = text.charAt(0)
  const second = text.charAt(1)
  return text.length > 1 && first === first.toUpperCase() && second === second.toLowerCase()
    ? first.toLowerCase() + text.slice(1)
    : text
}

/**
 * The notification preferences: one table per category, one row per type, one column per channel.
 * A category heading carries its definition on the same line ("Shared cases: cases other people share with you").
 * Embedded in the user settings page (`UserProfileComponent`); it has no page or route of its own (#2016).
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

  protected heading(category: NotificationCategory): string {
    return category.description?.trim() ? `${category.title}: ${definitionOf(category.description)}` : category.title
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
