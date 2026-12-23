import { ChangeDetectionStrategy, Component, input, output } from '@angular/core'
import { ButtonDirective } from '../button/button.directive'
import { DialogComponent } from '../dialog/dialog.component'

/**
 * DsConfirmDialog — an accessible confirmation dialog to replace native confirm()/alert().
 *
 * A composition of `ds-dialog` (size `sm`): the heading is `title`, the description is `message`. Visibility is
 * controlled externally via the `open` input. When confirmed or cancelled the matching output fires — the host is
 * responsible for closing the dialog (set open=false).
 *
 * Accessibility:
 *   - role="dialog" + aria-modal="true", labelled by the title, described by the message (by `ds-dialog`).
 *   - Esc and a click on the backdrop cancel, Enter confirms (when focus is not on a button, which activate natively).
 *   - The confirm button receives focus when the dialog opens; a `destructive` dialog focuses Cancel instead (the least
 *     destructive action). Tab is trapped inside and the focus goes back to the opener on close (by `ds-dialog`).
 *
 * The buttons are `dsButton` (cancel: secondary, confirm: primary, or danger-solid when `destructive`); the
 * `ds-confirm-dialog__button--cancel|confirm` classes are hooks with no style of their own.
 *
 * @example
 * <ds-confirm-dialog
 *   [open]="confirmOpen"
 *   title="Delete configuration"
 *   message="This action cannot be undone."
 *   confirmLabel="Delete"
 *   [destructive]="true"
 *   (confirmed)="onConfirm()"
 *   (cancelled)="confirmOpen = false"
 * />
 */
@Component({
  selector: 'ds-confirm-dialog',
  standalone: true,
  imports: [ButtonDirective, DialogComponent],
  templateUrl: './confirm-dialog.component.html',
  styleUrl: './confirm-dialog.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ConfirmDialogComponent {
  /** Dialog heading. */
  readonly title = input<string>('')

  /** Body text describing the action being confirmed. */
  readonly message = input<string>('')

  /** Label of the primary (confirm) button. */
  readonly confirmLabel = input<string>('Confirm')

  /** Label of the secondary (cancel) button. */
  readonly cancelLabel = input<string>('Cancel')

  /** Whether the dialog is visible. */
  readonly open = input<boolean>(false)

  /** The confirmed action deletes, stops or discards something: danger-solid confirm, initial focus on Cancel. */
  readonly destructive = input<boolean>(false)

  /** Emitted when the user confirms the action. */
  readonly confirmed = output<void>()

  /** Emitted when the user cancels (button, Esc or backdrop click). */
  readonly cancelled = output<void>()

  protected onConfirm(): void {
    this.confirmed.emit()
  }

  protected onCancel(): void {
    this.cancelled.emit()
  }

  protected onEnter(event: Event): void {
    // Buttons activate on Enter natively — only confirm when focus is elsewhere in the
    // dialog, so we never emit twice.
    if ((event.target as HTMLElement).tagName !== 'BUTTON') {
      this.onConfirm()
    }
  }
}
