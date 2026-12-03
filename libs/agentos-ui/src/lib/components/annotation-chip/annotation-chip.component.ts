import { ChangeDetectionStrategy, Component, computed, input, output } from '@angular/core'
import { IconButtonComponent } from '@whoz-oss/design-system'
import { excerpt } from '../message-annotator/message-annotations'

/**
 * AnnotationChipComponent — a comment on a passage, waiting in the composer to go with the next message.
 *
 * Shows the start of the passage and of the comment; pressing it shows the passage in the conversation (`opened`),
 * the cross takes the comment out of the message (`removed`). Same box as the file chips beside it.
 */
@Component({
  selector: 'agentos-annotation-chip',
  standalone: true,
  imports: [IconButtonComponent],
  templateUrl: './annotation-chip.component.html',
  styleUrl: './annotation-chip.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class AnnotationChipComponent {
  readonly quote = input.required<string>()
  readonly comment = input.required<string>()
  readonly disabled = input(false)

  readonly opened = output<void>()
  readonly removed = output<void>()

  protected readonly shownQuote = computed(() => excerpt(this.quote(), 40))
  protected readonly shownComment = computed(() => excerpt(this.comment(), 60))
  protected readonly fullText = computed(() => `“${excerpt(this.quote(), 400)}”\n${this.comment()}`)
}
