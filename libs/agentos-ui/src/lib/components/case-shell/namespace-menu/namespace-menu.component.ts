import {
  ChangeDetectionStrategy,
  Component,
  afterNextRender,
  computed,
  ElementRef,
  input,
  output,
  signal,
  viewChild,
} from '@angular/core'
import { NgTemplateOutlet } from '@angular/common'
import { NamespaceListItem } from '@whoz-oss/agentos-api-client'
import { buildNamespaceMenu, showsSharedEntry } from './namespace-menu'
import { SHARED_WITH_ME_LABEL } from '../../../services/shared-with-me'

/**
 * NamespaceMenuComponent — the content of the namespace picker, shared by the expanded sidebar, the compact rail and
 * the mobile top bar (the three keep only their own positioning container, trigger and backdrop).
 *
 * Presentational: it shows the personal namespace first, then the "Shared with me" entry, a separator, then the
 * starred namespaces (see {@link buildNamespaceMenu}), with a filter that searches all of them and a star toggle on
 * each entry. It owns the filter text only; selection, starring and configuration are emitted for the shell to act on.
 */
@Component({
  selector: 'agentos-namespace-menu',
  imports: [NgTemplateOutlet],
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
  /** Whether the "Shared with me" view is the open one (no namespace is then selected). */
  readonly sharedActive = input(false)

  readonly namespaceSelected = output<NamespaceListItem>()
  /** Asked by a click on the "Shared with me" entry. */
  readonly sharedSelected = output<void>()
  readonly starToggled = output<{ id: string; starred: boolean }>()
  readonly configureRequested = output<void>()
  /** Asked by Escape in the filter: the host owns the open state of the menu. */
  readonly closeRequested = output<void>()

  protected readonly query = signal('')
  protected readonly model = computed(() => buildNamespaceMenu(this.namespaces(), this.query(), this.selectedId()))

  protected readonly sharedLabel = SHARED_WITH_ME_LABEL
  protected readonly showShared = computed(() => showsSharedEntry(this.query()))

  /** Whether anything at all is listed: the empty state shows only then. */
  protected readonly hasEntries = computed(
    () => this.showShared() || !!this.model().personal || this.model().others.length > 0
  )

  /** The separator closes the top block (personal namespace, "Shared with me") when others follow. */
  protected readonly showSeparator = computed(
    () => (this.showShared() || !!this.model().personal) && this.model().others.length > 0
  )

  private readonly filterInput = viewChild<ElementRef<HTMLInputElement>>('filterInput')

  constructor() {
    // The menu is created when it opens: the filter takes the focus so that typing starts at once.
    afterNextRender(() => this.filterInput()?.nativeElement.focus())
  }

  protected initial(name: string): string {
    return (name ?? '?').charAt(0).toUpperCase()
  }

  protected onStarClick(event: Event, ns: NamespaceListItem): void {
    event.stopPropagation()
    this.starToggled.emit({ id: ns.id, starred: !ns.favorite })
  }
}
