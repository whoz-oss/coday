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
import type { MyProjectItem } from '@whoz-oss/agentos-api-client'
import {
  ControlDirective,
  EmptyStateComponent,
  IconButtonDirective,
  ListButtonDirective,
  MenuSeparatorDirective,
  SearchFieldComponent,
} from '@whoz-oss/design-system'
import { NamespaceVisibilityStateService } from '../../../services/namespace-visibility-state.service'
import { buildNamespaceMenu } from './namespace-menu'

/**
 * NamespaceMenuComponent — the content of the namespace popover (the `dsPopover` of each host): a filter and native
 * lists of row buttons (`dsListButton`). Escape belongs to the popover. It is shared by the expanded sidebar, the
 * compact rail and the mobile top bar and drawer (the hosts keep only their own positioning container, trigger and
 * backdrop).
 *
 * It shows the personal namespace, the starred ones, then the others, a separator between the groups (see
 * {@link buildNamespaceMenu}). Above the visibility threshold it collapses to personal, starred and open namespaces
 * behind a "Show N more" line, whose state is shared with the sidebar sections and the rail badges
 * ({@link NamespaceVisibilityStateService}). A filter searches every namespace and a star toggle sits on each entry.
 * It owns the filter text only; selection, starring and configuration are emitted for the shell to act on. The
 * configuration row is offered only when the host asks for it (`showConfigureEntry`), for every role: the hosts
 * whose trigger has no gear do.
 */
@Component({
  selector: 'agentos-namespace-menu',
  imports: [
    ControlDirective,
    EmptyStateComponent,
    IconButtonDirective,
    ListButtonDirective,
    MenuSeparatorDirective,
    SearchFieldComponent,
  ],
  templateUrl: './namespace-menu.component.html',
  styleUrl: './namespace-menu.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class NamespaceMenuComponent {
  readonly namespaces = input.required<NamespaceListItem[]>()
  readonly selectedId = input<string | null>(null)
  /** Name shown in the "Configure <name>" entry. */
  readonly selectedName = input<string | null>(null)
  /** Shows the "Configure <name>" row. Set by the hosts whose trigger carries no gear: the compact rail and the mobile drawer. */
  readonly showConfigureEntry = input(false)
  /**
   * The projects of the caller in namespaces they do not belong to (what a guest of a project has): listed under
   * "Shared projects", since such a namespace is in no other list. Empty for a caller who has none.
   */
  readonly sharedProjects = input<MyProjectItem[]>([])

  readonly projectSelected = output<MyProjectItem>()

  readonly namespaceSelected = output<NamespaceListItem>()
  readonly starToggled = output<{ id: string; starred: boolean }>()
  readonly configureRequested = output<void>()

  private readonly visibility = inject(NamespaceVisibilityStateService)

  protected readonly query = signal('')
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

  protected onStarClick(event: Event, ns: NamespaceListItem): void {
    event.stopPropagation()
    this.starToggled.emit({ id: ns.id, starred: !ns.favorite })
  }
}
