import { ChangeDetectionStrategy, Component, computed, effect, input, output, signal, viewChild } from '@angular/core'
import { OptionListComponent, OptionListItem } from '@whoz-oss/design-system'
import { ModelChoice, sameModel } from '../composer-autocomplete/model-command'

/** Source of the default id prefixes: two pickers on the same page never share an id. */
let nextPickerId = 0

/**
 * ModelAutocompleteComponent — presentational picker opened by the /model composer command.
 *
 * Lists the models the case can use (and the way back to each agent's own model), marks the one the case
 * currently uses and emits the chosen entry. Keyboard navigation is delegated from the parent through
 * `navigate(key)`, like the prompt and effort dropdowns, whose look it shares (all are a `ds-option-list`).
 *
 * Accessibility: the list and each of its options carry an id derived from `idPrefix`, so that the element which
 * keeps the focus (the chip, or the composer textarea) can point at the active option with `aria-activedescendant`
 * (see `listboxId` and `activeOptionId`). `aria-selected` marks the model in use, not the active entry; the options
 * never take the focus, a mousedown on the list is cancelled (the list is not focusable).
 */
@Component({
  selector: 'agentos-model-autocomplete',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [OptionListComponent],
  templateUrl: './model-autocomplete.component.html',
})
export class ModelAutocompleteComponent {
  /** Entries matching what the user typed after /model. */
  readonly options = input.required<ModelChoice[]>()

  /** The case-level model in use; null when each agent uses its own model. */
  readonly current = input<string | null>(null)

  /** Prefix of the ids of the list (`<prefix>-listbox`) and of its options (`<prefix>-option-<index>`). */
  readonly idPrefix = input(`agentos-model-picker-${nextPickerId++}`)

  /** Emits the entry chosen by the user (click or Enter). */
  readonly selected = output<ModelChoice>()

  /** Emits when the user presses Escape — parent should close the dropdown. */
  readonly dismissed = output<void>()

  protected readonly activeIndex = signal<number | null>(0)

  /** Id of the list, for the `aria-controls` of the element that owns the picker. */
  readonly listboxId = computed(() => `${this.idPrefix()}-listbox`)

  /**
   * Id of the active option, for the `aria-activedescendant` of the element that owns the focus. Index-based on
   * purpose: it must not read `options`, a required input that a host may read this from before it is bound.
   */
  readonly activeOptionId = computed(() => `${this.idPrefix()}-option-${this.activeIndex() ?? 0}`)

  protected readonly rows = computed<OptionListItem<ModelChoice>[]>(() =>
    this.options().map((option) => ({
      value: option,
      label: `/model ${option.label}`,
      description:
        (option.model === null ? option.description : option.description || 'AI model') +
        (sameModel(option.model, this.current()) ? ' · current' : ''),
    }))
  )

  /** The entry in use: it gets the check and `aria-selected`. */
  protected readonly currentChoice = computed(
    () => this.options().find((option) => sameModel(option.model, this.current())) ?? null
  )

  private readonly list = viewChild.required<OptionListComponent<ModelChoice>>(OptionListComponent)

  constructor() {
    // Start on the model the case uses, so Enter right after /model keeps it instead of resetting it.
    effect(() => {
      const current = this.current()
      const index = this.options().findIndex((option) => sameModel(option.model, current))
      this.activeIndex.set(Math.max(index, 0))
    })
  }

  /**
   * Handle keyboard navigation delegated from the parent composer.
   * @param key ArrowUp | ArrowDown | Home | End | Enter | Escape
   */
  navigate(key: 'ArrowUp' | 'ArrowDown' | 'Home' | 'End' | 'Enter' | 'Escape'): void {
    if (key === 'Escape') this.dismissed.emit()
    else this.list().navigate(key)
  }
}
