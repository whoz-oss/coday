import {
  ChangeDetectionStrategy,
  Component,
  afterNextRender,
  computed,
  ElementRef,
  inject,
  input,
  output,
  signal,
  viewChild,
} from '@angular/core'
import { NamespaceListItem } from '@whoz-oss/agentos-api-client'
import { NamespaceVisibilityStateService } from '../../../services/namespace-visibility-state.service'
import { FAVORITE_NAMESPACE_LABEL } from '../namespace-visibility'
import { buildNamespaceMenu } from './namespace-menu'

/**
 * NamespaceMenuComponent — the content of the namespace picker, shared by the expanded sidebar, the compact rail and
 * the mobile top bar (the three keep only their own positioning container, trigger and backdrop).
 *
 * It shows the favorite namespace first, then the personal one and the others, a separator between the groups (see
 * {@link buildNamespaceMenu}). Above the visibility threshold it collapses to favorite, personal and open namespaces
 * behind a "Show N more" line, whose state is shared with the sidebar sections and the rail badges
 * ({@link NamespaceVisibilityStateService}). A filter searches every namespace and a star sits on each entry: it makes
 * the namespace the favorite (radio-style, the favorite cannot be cleared).
 * It owns the filter text only; selection, starring and configuration are emitted for the shell to act on. The
 * configuration row is offered only when the host asks for it (`showConfigureEntry`): the other hosts show a gear on
 * their trigger.
 */
@Component({
  selector: 'agentos-namespace-menu',
  templateUrl: './namespace-menu.component.html',
  styleUrl: './namespace-menu.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class NamespaceMenuComponent {
  readonly namespaces = input.required<NamespaceListItem[]>()
  readonly selectedId = input<string | null>(null)
  /** Name shown in the "Configure <name>" entry. */
  readonly selectedName = input<string | null>(null)
  readonly canConfigure = input(false)
  /** Shows the "Configure <name>" row. Only the compact rail, whose trigger has no room for a gear, sets it. */
  readonly showConfigureEntry = input(false)

  readonly namespaceSelected = output<NamespaceListItem>()
  readonly starToggled = output<{ id: string; starred: boolean }>()
  readonly configureRequested = output<void>()
  /** Asked by Escape in the filter: the host owns the open state of the menu. */
  readonly closeRequested = output<void>()

  private readonly visibility = inject(NamespaceVisibilityStateService)

  protected readonly query = signal('')
  protected readonly starLabel = FAVORITE_NAMESPACE_LABEL
  protected readonly showAll = this.visibility.showAll
  protected readonly model = computed(() =>
    buildNamespaceMenu(this.namespaces(), this.query(), this.selectedId(), this.visibility.showAll())
  )

  private readonly filterInput = viewChild<ElementRef<HTMLInputElement>>('filterInput')

  constructor() {
    // The menu is created when it opens: the filter takes the focus so that typing starts at once.
    afterNextRender(() => this.filterInput()?.nativeElement.focus())
  }

  protected initial(name: string): string {
    return (name ?? '?').charAt(0).toUpperCase()
  }

  /** Stays inside the menu: it neither selects a namespace nor closes the menu. */
  protected toggleShowAll(event: Event): void {
    event.stopPropagation()
    this.visibility.toggleShowAll()
  }

  /** Stays inside the menu. Asks to make the namespace the favorite; the favorite itself is already it: no-op. */
  protected onStarClick(event: Event, ns: NamespaceListItem): void {
    event.stopPropagation()
    if (ns.favorite) return
    this.starToggled.emit({ id: ns.id, starred: true })
  }
}
