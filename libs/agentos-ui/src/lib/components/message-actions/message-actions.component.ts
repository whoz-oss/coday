import { ChangeDetectionStrategy, Component, computed, input, output } from '@angular/core'
import { CopyButtonComponent, IconButtonComponent, KebabMenuComponent, KebabMenuItem } from '@whoz-oss/design-system'
import { injectCopyFeedback } from '../../services/clipboard.utils'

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
 * In the compact mode (phone layout) the same actions are one menu (a kebab button) instead of a row of buttons.
 * The menu starts with the `detail` of the message (the model of an agent answer) as a disabled item, then offers
 * the same actions in the same order, with short labels because a touch screen has no tooltip.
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
  imports: [CopyButtonComponent, IconButtonComponent, KebabMenuComponent],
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
  /** Phone layout: the actions are one menu instead of a row of buttons (#2045). */
  readonly compact = input(false)
  /**
   * What the message says about itself, shown first in the compact menu, not clickable: the model of an agent answer.
   * Ignored outside the compact mode (the header of the turn shows it there).
   */
  readonly detail = input<string | null>(null)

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

  private readonly copyFeedback = injectCopyFeedback()
  protected readonly copyState = this.copyFeedback.state

  /** The compact menu: the same actions as the buttons, in the same order. */
  protected readonly menuItems = computed<KebabMenuItem[]>(() => {
    const items: KebabMenuItem[] = []
    const detail = this.detail()
    if (detail) {
      items.push({ key: 'detail', label: detail, icon: 'smart_toy', disabled: true })
      items.push({ key: 'sep-detail', label: '', variant: 'separator' })
    }
    items.push({ key: 'copy', label: 'Copy message', icon: 'content_copy' })
    if (this.editable()) {
      items.push({ key: 'reload', label: 'Reload', icon: 'refresh', track: 'CaseChat-reloadMessage' })
      items.push({ key: 'edit', label: 'Edit and re-run', icon: 'edit', track: 'CaseChat-editMessage' })
    }
    if (this.rewindable()) {
      items.push({ key: 'rewind', label: REWIND_TOOLTIP, icon: 'history', track: 'CaseChat-rewindMessage' })
    }
    if (this.deletable()) {
      items.push({
        key: 'delete',
        label: 'Delete message',
        icon: 'delete',
        variant: 'danger',
        track: 'CaseChat-deleteMessage',
      })
    }
    return items
  })

  protected onMenuAction(key: string): void {
    switch (key) {
      case 'copy':
        void this.copyFeedback.copy(this.text())
        break
      case 'reload':
        this.reloadRequested.emit()
        break
      case 'edit':
        this.editRequested.emit()
        break
      case 'rewind':
        this.rewindRequested.emit()
        break
      case 'delete':
        this.deleteRequested.emit()
        break
    }
  }
}
