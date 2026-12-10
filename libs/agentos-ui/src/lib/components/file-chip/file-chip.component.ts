import { NgTemplateOutlet } from '@angular/common'
import { ChangeDetectionStrategy, Component, computed, input, output } from '@angular/core'
import { IconButtonComponent } from '@whoz-oss/design-system'
import { ExchangeScope } from '../../services/exchange-state.service'
import { kindLabel, middleTruncate, scopeDisplayWord } from '../composer-attachments/composer-attachments.utils'

/**
 * FileChipComponent: presentational chip of a file of an exchange, as the composer shows the files picked in the file
 * drawer and as a message shows the files it carries: a kind icon, the name cut in the middle, its extension, and
 * the exchange (case or namespace) it is in.
 *
 * Read-only unless [removable]: then a remove button ends the chip and emits [removed]. [removeIcon] and
 * [removeLabel] let the host say what that button does (a close cross and "Remove" by default; a bin and "Delete"
 * when it deletes the file for good). With [openable], the icon and
 * the name become a button that emits [opened], the remove button staying outside of it. It knows nothing of the list
 * it is in, nor of what removing or opening means.
 *
 * Usage:
 *   <agentos-file-chip name="readme.md" path="docs/readme.md" [scope]="scope" />
 */
@Component({
  selector: 'agentos-file-chip',
  imports: [IconButtonComponent, NgTemplateOutlet],
  templateUrl: './file-chip.component.html',
  styleUrl: './file-chip.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class FileChipComponent {
  /** The file name, as shown (cut in the middle when long). */
  readonly name = input.required<string>()
  /** The path in its exchange, shown in full on hover. Defaults to the name. */
  readonly path = input<string | null>(null)
  readonly scope = input.required<ExchangeScope>()
  /** Ends the chip with a remove button. */
  readonly removable = input(false)
  /** Icon of the remove button. */
  readonly removeIcon = input('close')
  /** Verb of the remove button, followed by the file name in its title. */
  readonly removeLabel = input('Remove')
  /** Disables the remove button. */
  readonly disabled = input(false)
  /** Makes the icon and the name a button that emits [opened] (the host decides what opening means). */
  readonly openable = input(false)

  readonly removed = output<void>()
  readonly opened = output<void>()

  protected readonly scopeWord = computed(() => scopeDisplayWord(this.scope()))
  /** Scope-qualified path, as the agent reads it. */
  protected readonly fullPath = computed(() => `${this.scopeWord()}:${this.path() ?? this.name()}`)
  /** Label of the open button, as the agent reads the file. */
  protected readonly openTitle = computed(() => `Open ${this.fullPath()} in the files panel`)
  protected readonly icon = computed(() =>
    this.scopeWord() === 'case' ? 'description' : this.scopeWord() === 'namespace' ? 'folder_shared' : 'folder_special'
  )
  protected readonly shownName = computed(() => middleTruncate(this.name()))
  protected readonly kind = computed(() => kindLabel(this.name()))
}
