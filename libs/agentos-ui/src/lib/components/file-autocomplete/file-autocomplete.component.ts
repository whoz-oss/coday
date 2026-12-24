import { ChangeDetectionStrategy, Component, computed, effect, input, output, signal, viewChild } from '@angular/core'
import { OptionContentDirective, OptionListComponent, OptionListItem, TagComponent } from '@whoz-oss/design-system'
import { getFileIcon } from '../../services/exchange-content.utils'
import { directoryOf, FileSuggestion, fileReference } from '../composer-autocomplete/file-mention'

/**
 * FileAutocompleteComponent — presentational `#` file suggestion dropdown.
 *
 * Lists the files the agent can reach through its exchange tools (namespace and case exchanges) and emits the
 * chosen one. Selecting a file inserts a plain-text, scope-qualified reference in the message —
 * `namespace:docs/readme.md` or `case:notes/todo.md` — so the agent knows which tool scope to read it from.
 *
 * Keyboard navigation (ArrowUp/Down/Enter/Escape) is delegated from the parent through `navigate(key)`, like the
 * agent dropdown whose behaviour it mirrors. No HTTP, no state: the list comes from ComposerAutocompleteService.
 * The list is a `ds-option-list` that never takes the focus (the textarea keeps it); no option is `aria-selected`.
 */
@Component({
  selector: 'agentos-file-autocomplete',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [OptionListComponent, OptionContentDirective, TagComponent],
  templateUrl: './file-autocomplete.component.html',
  styleUrl: './file-autocomplete.component.scss',
})
export class FileAutocompleteComponent {
  /** Filtered, ranked files to display. */
  readonly files = input.required<FileSuggestion[]>()

  /** Emits the file chosen by the user (click or Enter). */
  readonly selected = output<FileSuggestion>()

  /** Emits when the user presses Escape — parent should close the dropdown. */
  readonly dismissed = output<void>()

  protected readonly rows = computed<OptionListItem<FileSuggestion>[]>(() =>
    this.files().map((file) => ({ value: file, label: file.filename }))
  )

  protected readonly activeIndex = signal<number | null>(0)

  protected readonly iconFor = (file: FileSuggestion): string => getFileIcon(file.filename)
  protected readonly directoryOf = directoryOf

  private readonly list = viewChild.required<OptionListComponent<FileSuggestion>>(OptionListComponent)

  constructor() {
    // Reset selection index whenever the list changes.
    effect(() => {
      this.files()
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

  /** Text inserted into the textarea on selection: `<scope>:<path> ` with a trailing space. */
  completionFor(file: FileSuggestion): string {
    return fileReference(file)
  }
}
