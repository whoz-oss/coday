import { ChangeDetectionStrategy, Component, input, output } from '@angular/core'
import { CopyButtonComponent, IconButtonComponent } from '@whoz-oss/design-system'

/**
 * What the pencil of a user message says: a re-run starts the conversation again from that message, and
 * nothing it did is rolled back.
 */
export const RERUN_TOOLTIP =
  'Edit and re-run this message. Re-running does not undo what the tools already did (files, commits, tickets, sub-cases).'

/**
 * What the reload button of a user message says: it runs again from that message with its text untouched, and
 * nothing it did is rolled back.
 */
export const RELOAD_TOOLTIP =
  'Reload. Runs this message again as it is. Reloading does not undo what the tools already did (files, commits, tickets, sub-cases).'

/**
 * What the rewind button of a user message says: the message and everything after it leave the conversation.
 */
export const REWIND_TOOLTIP = 'Rewind to this message'

/**
 * What the delete button of a message says: the message is removed for good, for everyone, and the agents no longer
 * see it.
 */
export const DELETE_MESSAGE_TOOLTIP = 'Delete this message permanently'

/**
 * MessageActionsComponent: the actions under the bubble of a message, always visible.
 *
 * Every bubble can be copied. The reload button and the pencil are offered only when the host says the message can
 * be edited (a user message of the current user, while the case is idle and nothing else is being edited): reload
 * asks the host to run the message again as it is, the pencil asks it to open the editor. Neither does anything else.
 * The rewind button is offered only when the host says the case can be rewound to the message: it asks the host to
 * rewind (the host confirms first).
 * The delete button is offered only when the host says the message can be deleted: it asks the host to delete it for
 * good (the host confirms first).
 *
 * Usage:
 *   <agentos-message-actions
 *     [text]="text"
 *     [editable]="canEdit(item)"
 *     [rewindable]="canRewind(item)"
 *     [deletable]="canDelete(item)"
 *     (reloadRequested)="reload(item)"
 *     (editRequested)="edit(item)"
 *     (rewindRequested)="rewind(item)"
 *     (deleteRequested)="delete(item)"
 *   />
 */
@Component({
  selector: 'agentos-message-actions',
  imports: [CopyButtonComponent, IconButtonComponent],
  templateUrl: './message-actions.component.html',
  styleUrl: './message-actions.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class MessageActionsComponent {
  /** The text that the copy button puts in the clipboard. */
  readonly text = input.required<string>()
  /** Whether the message can be edited and run again. */
  readonly editable = input(false)
  /** Whether the case can be rewound to this message. */
  readonly rewindable = input(false)
  /** Whether the message can be deleted for good. */
  readonly deletable = input(false)

  readonly editRequested = output<void>()
  /** Run the message again, text untouched. */
  readonly reloadRequested = output<void>()
  /** Rewind the case to this message. */
  readonly rewindRequested = output<void>()
  /** Delete this message for good. */
  readonly deleteRequested = output<void>()

  protected readonly editTooltip = RERUN_TOOLTIP
  protected readonly reloadTooltip = RELOAD_TOOLTIP
  protected readonly rewindTooltip = REWIND_TOOLTIP
  protected readonly deleteTooltip = DELETE_MESSAGE_TOOLTIP
}
