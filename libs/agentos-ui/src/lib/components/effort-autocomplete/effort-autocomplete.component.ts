import { ChangeDetectionStrategy, Component, computed, effect, input, output, signal, viewChild } from '@angular/core'
import { OptionListComponent, OptionListItem } from '@whoz-oss/design-system'
import { ReasoningEffort } from '@whoz-oss/agentos-api-client'
import { EffortOption } from '../composer-autocomplete/effort-command'

/** Source of the default id prefixes: two pickers on the same page never share an id. */
let nextPickerId = 0

/**
 * EffortAutocompleteComponent — presentational picker opened by the /effort composer command.
 *
 * Lists the effort levels, marks the one the case currently uses and emits the chosen option.
 * Keyboard navigation is delegated from the parent through `navigate(key)`, like the prompt
 * dropdown, whose look it shares (all are a `ds-option-list`).
 *
 * Accessibility: the list and each of its options carry an id derived from `idPrefix`, so that the element which
 * keeps the focus (the chip, or the composer textarea) can point at the active option with `aria-activedescendant`
 * (see `listboxId` and `activeOptionId`). `aria-selected` marks the level in use, not the active entry; the options
 * never take the focus, a mousedown on the list is cancelled (the list is not focusable).
 */
@Component({
  selector: 'agentos-effort-autocomplete',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [OptionListComponent],
  templateUrl: './effort-autocomplete.component.html',
})
export class EffortAutocompleteComponent {
  /** Options matching what the user typed after /effort. */
  readonly options = input.required<EffortOption[]>()

  /** The case-level effort in use; null when each agent uses the effort of its model. */
  readonly current = input<ReasoningEffort | null>(null)

  /** Prefix of the ids of the list (`<prefix>-listbox`) and of its options (`<prefix>-option-<index>`). */
  readonly idPrefix = input(`agentos-effort-picker-${nextPickerId++}`)

  /** Emits the option chosen by the user (click or Enter). */
  readonly selected = output<EffortOption>()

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

  protected readonly rows = computed<OptionListItem<EffortOption>[]>(() =>
    this.options().map((option) => ({
      value: option,
      label: `/effort ${option.label}`,
      description: option.description + (option.effort === this.current() ? ' · current' : ''),
    }))
  )

  /** The level in use: it gets the check and `aria-selected`. */
  protected readonly currentChoice = computed(
    () => this.options().find((option) => option.effort === this.current()) ?? null
  )

  private readonly list = viewChild.required<OptionListComponent<EffortOption>>(OptionListComponent)

  constructor() {
    // Start on the level the case uses, so Enter right after /effort keeps it instead of resetting it.
    effect(() => {
      const index = this.options().findIndex((option) => option.effort === this.current())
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
