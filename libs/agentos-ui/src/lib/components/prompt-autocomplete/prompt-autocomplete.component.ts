import { ChangeDetectionStrategy, Component, computed, effect, input, output, signal, viewChild } from '@angular/core'
import { Prompt } from '@whoz-oss/agentos-api-client'
import { OptionContentDirective, OptionListComponent, OptionListItem } from '@whoz-oss/design-system'

/**
 * PromptAutocompleteComponent — presentational slash-command suggestion dropdown.
 *
 * Receives the filtered list of prompts to display and emits the selected one.
 * Keyboard navigation (ArrowUp/Down/Enter/Escape) is delegated from the parent
 * via the `navigate(key)` method — the parent owns the textarea and intercepts keydown.
 * The list is a `ds-option-list` that never takes the focus (the textarea keeps it); no option is `aria-selected`.
 *
 * The component is purely presentational: no HTTP calls, no state management.
 */
@Component({
  selector: 'agentos-prompt-autocomplete',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [OptionListComponent, OptionContentDirective],
  templateUrl: './prompt-autocomplete.component.html',
})
export class PromptAutocompleteComponent {
  /** Filtered list of prompts to display. */
  readonly prompts = input.required<Prompt[]>()

  /** Emits the prompt chosen by the user (click or Enter). */
  readonly selected = output<Prompt>()

  /** Emits when the user presses Escape — parent should close the dropdown. */
  readonly dismissed = output<void>()

  protected readonly rows = computed<OptionListItem<Prompt>[]>(() =>
    this.prompts().map((prompt) => ({
      value: prompt,
      label: '/' + prompt.name,
      description: prompt.description || undefined,
    }))
  )

  protected readonly activeIndex = signal<number | null>(0)

  private readonly list = viewChild.required<OptionListComponent<Prompt>>(OptionListComponent)

  constructor() {
    // Reset selection index whenever the list changes.
    effect(() => {
      this.prompts()
      this.activeIndex.set(0)
    })
  }

  /**
   * Handle keyboard navigation delegated from the parent composer.
   * @param key ArrowUp | ArrowDown | Enter | Escape
   */
  navigate(key: 'ArrowUp' | 'ArrowDown' | 'Enter' | 'Escape'): void {
    if (key === 'Escape') this.dismissed.emit()
    else this.list().navigate(key)
  }

  /**
   * Builds the completion text inserted into the textarea on selection.
   *
   * Always `/{name} ` with a trailing space — the user types arguments freely.
   * The backend handles all parsing ($ARGUMENTS, $0, $1, …).
   * Parameter names/defaults are shown as hints in the dropdown, not pre-filled.
   */
  completionFor(prompt: Prompt): string {
    return `/${prompt.name} `
  }
}
