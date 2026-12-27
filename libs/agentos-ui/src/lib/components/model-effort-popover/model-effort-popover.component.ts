import {
  afterNextRender,
  ChangeDetectionStrategy,
  Component,
  computed,
  ElementRef,
  inject,
  Injector,
  input,
  linkedSignal,
  output,
  signal,
  viewChild,
} from '@angular/core'
import { ReasoningEffort } from '@whoz-oss/agentos-api-client'
import {
  ControlDirective,
  EmptyStateComponent,
  IconButtonComponent,
  OptionListComponent,
  OptionListItem,
  SearchFieldComponent,
  SliderComponent,
  SliderStep,
} from '@whoz-oss/design-system'
import { EFFORT_LEVELS, effortLabel } from '../composer-autocomplete/effort-command'
import { ModelChoice, sameModel, searchModelChoices } from '../composer-autocomplete/model-command'
import { RECENT_MODELS_SHOWN } from '../../services/recent-models.service'

/** The six levels of the slider, in order, labelled as everywhere else (`/effort`, the chip, the messages). */
const EFFORT_STEPS: ReadonlyArray<SliderStep<ReasoningEffort>> = EFFORT_LEVELS.map((option) => ({
  value: option.effort!,
  label: option.label,
}))

/** A choice as the list shows it: "Default" stands for the way back to each agent's own model. */
function toItem(choice: ModelChoice, group?: string): OptionListItem<string | null> {
  const item: OptionListItem<string | null> =
    choice.model === null
      ? { value: null, label: 'Default', description: 'Recommended set of models' }
      : { value: choice.model, label: choice.label, description: choice.description || undefined }
  return group === undefined ? item : { ...item, group }
}

/**
 * ModelEffortPopoverComponent — the content of the popover that the settings chip of a composer opens: one surface
 * that is read from top to bottom, and tabbed through in the same order. A search field (focused on opening), the
 * list of AI models (the recent ones first while the field is empty, the matches while it is not) and the reasoning
 * effort on a stepped slider.
 *
 * Presentational: it shows what it is given (the model, the effort — the pending one while a change is being
 * debounced —, the model choices and the recent models) and says what the user chose; saving, gating and dismissal
 * (Escape, closing after a pick) belong to the host (`agentos-case-settings`). `effortChange` carries a level, or null
 * for the reset; `modelChange` carries the model name, or null for "Default" (each agent uses its own).
 *
 * Keyboard: in the field, ArrowDown / ArrowUp / Home / End move the active option of the list and Enter picks it, so
 * that the user can type and validate without leaving the field; Tab goes to the list (same active option), then to
 * the slider and the reset button. The model in use keeps its checkmark but is never the option active on opening,
 * so that Enter does not re-pick it; the first match is the active one while typing.
 *
 * Effort display: the header and the slider show `displayedEffort` (the case's level, or the one it inherits) and fall
 * back to `effort`; the reset is bound to the real `effort`, so it stays disabled while the case chose nothing.
 *
 * Accessibility: a `dialog` named "Model and reasoning effort"; the field is a combobox over the listbox, naming the
 * active option with `aria-activedescendant`. The slider is greyed out and skipped by Tab when the effort does not
 * apply to the model in use (`effortDisabled`).
 */
@Component({
  selector: 'agentos-model-effort-popover',
  imports: [
    ControlDirective,
    EmptyStateComponent,
    IconButtonComponent,
    OptionListComponent,
    SearchFieldComponent,
    SliderComponent,
  ],
  templateUrl: './model-effort-popover.component.html',
  styleUrl: './model-effort-popover.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ModelEffortPopoverComponent {
  private readonly injector = inject(Injector)

  /** The model in use; null when each agent uses its own. */
  readonly model = input<string | null>(null)

  /** The effort in use (already the pending one while a change is debounced); null when none is set. */
  readonly effort = input<ReasoningEffort | null>(null)

  /**
   * The level to display (header, slider): the case's, or the inherited effective one; undefined = the effort itself.
   * Display only: the reset stays bound to the real effort.
   */
  readonly displayedEffort = input<ReasoningEffort | null | undefined>(undefined)

  /** The model choices of the host, the way back to each agent's own model (null model) first. */
  readonly models = input<ModelChoice[]>([])

  /** The models validated recently, most recent first; the ones that are no choice any more are not shown. */
  readonly recent = input<string[]>([])

  /** True when the effort does not apply to the model in use: the slider and the reset are inert. */
  readonly effortDisabled = input(false)

  /** Prefix of the ids of the popover (`<prefix>-dialog`, `<prefix>-models`). */
  readonly idPrefix = input.required<string>()

  /** A level picked on the slider, or null when the reset was pressed. */
  readonly effortChange = output<ReasoningEffort | null>()

  /** The model picked in the list; null = "Default". */
  readonly modelChange = output<string | null>()

  protected readonly steps = EFFORT_STEPS
  /** Same model as the server matches them (case-insensitively); typed on the values of the list, null included. */
  protected readonly sameModel = (a: string | null, b: string | null): boolean => sameModel(a, b)

  protected readonly dialogId = computed(() => `${this.idPrefix()}-dialog`)
  protected readonly listboxId = computed(() => `${this.idPrefix()}-models-listbox`)
  protected readonly shownEffort = computed(() => this.displayedEffort() ?? this.effort())
  protected readonly level = computed(() => effortLabel(this.shownEffort()))
  protected readonly placeholder = computed(() => this.model()?.trim() || 'Default')

  /** What the user typed in the field. */
  protected readonly query = signal('')
  protected readonly searching = computed(() => this.query().trim().length > 0)

  /** The entries of the list, grouped: the recent models then the others, or the matches of the query. */
  protected readonly items = computed<OptionListItem<string | null>[]>(() => {
    const choices = this.models()
    if (this.searching()) {
      // "Default" is found by the label it shows, not by the description of the agent choice.
      return searchModelChoices(
        choices.map((choice) => (choice.model === null ? { ...choice, label: 'Default', description: '' } : choice)),
        this.query()
      ).map((choice) => toItem(choices.find((candidate) => candidate.model === choice.model) ?? choice, 'Results'))
    }
    const current = this.model()
    const recents: ModelChoice[] = []
    for (const name of this.recent()) {
      const choice = choices.find((candidate) => candidate.model !== null && sameModel(candidate.model, name))
      if (choice && !sameModel(choice.model, current) && !recents.includes(choice)) recents.push(choice)
      if (recents.length === RECENT_MODELS_SHOWN) break
    }
    if (recents.length === 0) return choices.map((choice) => toItem(choice))
    return [
      ...recents.map((choice) => toItem(choice, 'Recent')),
      ...choices.filter((choice) => !recents.includes(choice)).map((choice) => toItem(choice, 'Other models')),
    ]
  })

  /**
   * The active option of the list: the first match while typing; on opening the first recent model, or else the
   * first one that is not the model in use (Enter must not re-pick it). Recomputed when the list changes; the keys
   * and the hover move it meanwhile. Null when there is no option.
   */
  protected readonly active = linkedSignal<number | null>(() => {
    const items = this.items()
    if (items.length === 0) return null
    if (this.searching() || items[0]?.group === 'Recent') return 0
    const current = this.model()
    return Math.max(
      items.findIndex((item) => !sameModel(item.value, current)),
      0
    )
  })

  private readonly search = viewChild<ElementRef<HTMLInputElement>>('search')
  private readonly list = viewChild(OptionListComponent)
  private readonly slider = viewChild(SliderComponent)

  /**
   * The id of the active option, for the `aria-activedescendant` of the field. Derived from this component's own state
   * (the ids are `<prefix>-models-option-<index>`), not read from the list: the field comes before the list in the
   * template, and a query read there would change after the first check.
   */
  protected readonly activeOptionId = computed(() => {
    const active = this.active()
    const count = this.items().length
    return active === null || count === 0 ? null : `${this.idPrefix()}-models-option-${Math.min(active, count - 1)}`
  })

  constructor() {
    // Opening the popover is creating it: the focus goes to the search field, once rendered.
    afterNextRender(() => (this.models().length > 0 ? this.focusSearch() : this.slider()?.focus()), {
      injector: this.injector,
    })
  }

  /** Puts the focus on the search field. */
  focusSearch(): void {
    this.search()?.nativeElement.focus()
  }

  protected onInput(event: Event): void {
    this.query.set((event.target as HTMLInputElement).value)
  }

  /** The keys of the list, from the field: the focus stays in the field, the list follows. */
  protected onSearchKeydown(event: KeyboardEvent): void {
    if (event.ctrlKey || event.metaKey || event.altKey) return
    switch (event.key) {
      case 'ArrowDown':
      case 'ArrowUp':
      case 'Home':
      case 'End':
        this.list()?.navigate(event.key)
        break
      case 'Enter':
        // Never a submit, never a pick while composing text (IME) or when nothing matches.
        if (!event.isComposing) this.list()?.navigate('Enter')
        break
      default:
        return
    }
    event.preventDefault()
  }

  protected pick(model: string | null): void {
    this.modelChange.emit(model)
  }
}
