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
import { NamespaceListItem } from '@whoz-oss/agentos-api-client'
import { buildNamespaceMenu } from './namespace-menu'

/**
 * NamespaceMenuComponent — the content of the namespace picker, shared by the expanded sidebar, the compact rail and
 * the mobile top bar (the three keep only their own positioning container, trigger and backdrop).
 *
 * Presentational: it shows the personal namespace first, a separator, then the starred namespaces (see
 * {@link buildNamespaceMenu}), with a filter that searches all of them and a star toggle on each entry. It owns the
 * filter text only; selection, starring and configuration are emitted for the shell to act on. The configuration
 * row is offered only when the host asks for it (`showConfigureEntry`): the other hosts show a gear on their trigger.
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

  protected readonly query = signal('')
  protected readonly model = computed(() => buildNamespaceMenu(this.namespaces(), this.query(), this.selectedId()))

  /** The personal namespace (if any), then the others: a separator goes between them. */
  protected readonly entries = computed(() => {
    const { personal, others } = this.model()
    return personal ? [personal, ...others] : others
  })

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
