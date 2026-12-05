import { ChangeDetectionStrategy, Component, computed, input, output } from '@angular/core'
import { NamespaceListItem } from '@whoz-oss/agentos-api-client'
import { buildNamespaceRail, namespaceInitials } from './namespace-rail'

/**
 * NamespaceRailComponent — a Slack-like rail that shows every namespace at once, one square badge each, on the left
 * of the desktop sidebar (see {@link buildNamespaceRail} for the order).
 *
 * Presentational: it renders the list it is given and emits the namespace the user picks; the shell owns the
 * switch. Hidden under 900px, where the top bar picker stays the only one.
 */
@Component({
  selector: 'agentos-namespace-rail',
  templateUrl: './namespace-rail.component.html',
  styleUrl: './namespace-rail.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class NamespaceRailComponent {
  readonly namespaces = input.required<NamespaceListItem[]>()
  readonly selectedId = input<string | null>(null)

  readonly namespaceSelected = output<NamespaceListItem>()

  protected readonly groups = computed(() => buildNamespaceRail(this.namespaces()))

  protected initials(name: string): string {
    return namespaceInitials(name)
  }
}
