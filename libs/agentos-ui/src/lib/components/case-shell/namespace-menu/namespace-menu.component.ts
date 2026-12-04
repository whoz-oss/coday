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
 * Presentational: it pins the favorite first and lists the other namespaces below. The star chooses the default
 * namespace; the menu owns only the filter text and emits selection, favorite and configuration requests.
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

  readonly namespaceSelected = output<NamespaceListItem>()
  readonly starToggled = output<{ id: string; starred: boolean }>()
  readonly configureRequested = output<void>()
  /** Asked by Escape in the filter: the host owns the open state of the menu. */
  readonly closeRequested = output<void>()

  protected readonly query = signal('')
  protected readonly starLabel = 'Default namespace when accessing Coday'
  protected readonly model = computed(() => buildNamespaceMenu(this.namespaces(), this.query()))

  /** The favorite (if visible), then the others: a separator goes between them. */
  protected readonly entries = computed(() => {
    const { favorite, others } = this.model()
    return favorite ? [favorite, ...others] : others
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
    if (ns.favorite) return
    this.starToggled.emit({ id: ns.id, starred: true })
  }
}
