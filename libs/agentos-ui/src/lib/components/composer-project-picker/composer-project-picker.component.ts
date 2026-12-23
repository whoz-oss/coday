import { DOCUMENT } from '@angular/common'
import {
  afterNextRender,
  ChangeDetectionStrategy,
  Component,
  computed,
  DestroyRef,
  ElementRef,
  inject,
  Injector,
  input,
  NgZone,
  output,
  signal,
  viewChild,
} from '@angular/core'
import { IconButtonDirective, OptionListComponent, OptionListItem } from '@whoz-oss/design-system'

/** Source of the id prefix of each instance: a page may hold several composers. */
let nextInstanceId = 0

/** A project the new case can be created in. */
export interface ComposerProjectOption {
  readonly id: string
  readonly name: string
}

/**
 * ComposerProjectPickerComponent — the chip of the new case composer that says in which project the case is created,
 * and the popover it opens to add, change or remove that project.
 *
 * Presentational: the host owns the options (the projects the caller contributes to) and the choice, this component
 * owns what the user sees. Without a project the chip reads "Project" (an invitation to add one) and is not rendered
 * when there is nothing to choose from. With a project the chip shows its name, and a small button next to it removes
 * it: the case is then created in the namespace.
 *
 * The popover opens just above the chip (anchored on it, like the one of `agentos-case-settings`). A pointerdown
 * outside the component and Escape close it, Escape giving the focus back to the chip. The document listeners are
 * registered once, in the capture phase and outside the zone, and return at once while the popover is closed.
 */
@Component({
  selector: 'agentos-composer-project-picker',
  imports: [IconButtonDirective, OptionListComponent],
  templateUrl: './composer-project-picker.component.html',
  styleUrl: './composer-project-picker.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
  host: { '(focusout)': 'onFocusOut($event)' },
})
export class ComposerProjectPickerComponent {
  private readonly host = inject<ElementRef<HTMLElement>>(ElementRef)
  private readonly document = inject(DOCUMENT)
  private readonly zone = inject(NgZone)
  private readonly injector = inject(Injector)

  private readonly idBase = `composer-project-picker-${nextInstanceId++}`
  protected readonly listIdPrefix = `${this.idBase}-list`
  protected readonly popoverId = `${this.idBase}-popover`

  /** The projects the case can be created in. */
  readonly options = input<readonly ComposerProjectOption[]>([])
  /** The project the case is created in; null creates it in the namespace. */
  readonly selectedId = input<string | null>(null)
  /** Name of the selected project when it is not among the options (e.g. the page of an archived project). */
  readonly selectedName = input<string | null>(null)
  /** Nothing can be changed now (a case already created by a failed send, a case that cannot be edited). */
  readonly disabled = input(false)

  /** The project picked, or null for "no project". */
  readonly selectedChange = output<string | null>()

  private readonly chip = viewChild<ElementRef<HTMLButtonElement>>('chip')
  private readonly list = viewChild(OptionListComponent)

  protected readonly popoverOpen = signal(false)

  protected readonly items = computed<OptionListItem<string | null>[]>(() =>
    this.options().map((option) => ({ value: option.id, label: option.name }))
  )

  /** Nothing to choose from and nothing chosen: the chip has no reason to be there. */
  protected readonly visible = computed(() => this.options().length > 0 || this.selectedId() !== null)

  protected readonly chosenName = computed(() => {
    const id = this.selectedId()
    if (id === null) return null
    return this.options().find((option) => option.id === id)?.name ?? this.selectedName() ?? 'Project'
  })

  protected readonly chipText = computed(() => this.chosenName() ?? 'Project')
  protected readonly chipTitle = computed(() => (this.selectedId() === null ? 'Add a project' : 'Change the project'))
  protected readonly chipLabel = computed(() =>
    this.selectedId() === null ? 'Add a project' : `Change the project: ${this.chipText()}`
  )

  constructor() {
    const doc = this.document
    const onPointerDown = (event: Event) => this.onDocumentPointerDown(event)
    const onKeydown = (event: KeyboardEvent) => this.onDocumentKeydown(event)
    this.zone.runOutsideAngular(() => {
      doc.addEventListener('pointerdown', onPointerDown, true)
      doc.addEventListener('keydown', onKeydown, true)
    })
    inject(DestroyRef).onDestroy(() => {
      doc.removeEventListener('pointerdown', onPointerDown, true)
      doc.removeEventListener('keydown', onKeydown, true)
    })
  }

  protected toggle(): void {
    if (this.popoverOpen()) {
      this.close()
      return
    }
    if (this.disabled() || this.options().length === 0) return
    this.popoverOpen.set(true)
    afterNextRender(() => this.list()?.focus(), { injector: this.injector })
  }

  protected close(): void {
    this.popoverOpen.set(false)
  }

  protected pick(id: string | null): void {
    this.selectedChange.emit(id)
    this.chip()?.nativeElement.focus()
    this.close()
  }

  protected remove(): void {
    if (this.disabled()) return
    this.close()
    this.selectedChange.emit(null)
  }

  /** The focus left the component for something outside (Tab): the popover goes with it. */
  protected onFocusOut(event: FocusEvent): void {
    if (!this.popoverOpen()) return
    const next = event.relatedTarget
    if (next instanceof Node && !this.host.nativeElement.contains(next)) this.close()
  }

  private onDocumentPointerDown(event: Event): void {
    if (!this.popoverOpen()) return
    const target = event.target
    if (target instanceof Node && this.host.nativeElement.contains(target)) return
    this.zone.run(() => this.close())
  }

  private onDocumentKeydown(event: KeyboardEvent): void {
    if (event.key !== 'Escape' || !this.popoverOpen()) return
    event.preventDefault()
    event.stopPropagation()
    const focusInside = this.host.nativeElement.contains(this.document.activeElement)
    this.zone.run(() => this.close())
    if (focusInside) this.chip()?.nativeElement.focus()
  }
}
