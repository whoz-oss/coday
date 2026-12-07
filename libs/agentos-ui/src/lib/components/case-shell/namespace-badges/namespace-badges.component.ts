import { ChangeDetectionStrategy, Component, computed, input, output } from '@angular/core'
import { NamespaceListItem } from '@whoz-oss/agentos-api-client'
import { buildNamespaceGroups, namespaceInitials } from '../namespace-sections/namespace-order'

/**
 * NamespaceBadgesComponent — every namespace at once as a column of square badges, for the collapsed (compact)
 * sidebar, where the sections cannot fit. See {@link buildNamespaceGroups} for the order.
 *
 * Presentational: it renders the list it is given and emits the namespace the user picks; the shell owns the switch.
 */
@Component({
  selector: 'agentos-namespace-badges',
  templateUrl: './namespace-badges.component.html',
  styleUrl: './namespace-badges.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class NamespaceBadgesComponent {
  readonly namespaces = input.required<NamespaceListItem[]>()
  readonly selectedId = input<string | null>(null)

  readonly namespaceSelected = output<NamespaceListItem>()

  protected readonly groups = computed(() => buildNamespaceGroups(this.namespaces()))

  protected initials(name: string): string {
    return namespaceInitials(name)
  }
}
