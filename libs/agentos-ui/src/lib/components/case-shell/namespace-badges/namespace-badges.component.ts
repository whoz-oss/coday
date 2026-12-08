import { ChangeDetectionStrategy, Component, computed, inject, input, output } from '@angular/core'
import { NamespaceListItem } from '@whoz-oss/agentos-api-client'
import { NamespaceVisibilityStateService } from '../../../services/namespace-visibility-state.service'
import { buildNamespaceGroups, namespaceInitials } from '../namespace-sections/namespace-order'
import { visibleNamespaces } from '../namespace-visibility'

/**
 * NamespaceBadgesComponent — the namespaces of the "All at once" sidebar as a column of square badges, for the collapsed
 * (compact) sidebar, where the sections cannot fit. The same namespaces as the sections (see {@link visibleNamespaces})
 * in the order of {@link buildNamespaceGroups}. Above the visibility threshold, a `+N` badge expands the list and a
 * badge with a chevron collapses it back: the state is shared with the menu and the sections.
 *
 * It renders the list it is given and emits the namespace the user picks; the shell owns the switch.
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

  private readonly state = inject(NamespaceVisibilityStateService)

  protected readonly showAll = this.state.showAll
  protected readonly visibility = computed(() =>
    visibleNamespaces(this.namespaces(), this.selectedId(), '', this.state.showAll())
  )
  protected readonly groups = computed(() => buildNamespaceGroups(this.visibility().shown))

  protected initials(name: string): string {
    return namespaceInitials(name)
  }

  protected toggleShowAll(): void {
    this.state.toggleShowAll()
  }
}
