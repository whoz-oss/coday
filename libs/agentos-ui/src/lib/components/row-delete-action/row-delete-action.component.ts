import { ChangeDetectionStrategy, Component, computed, input, output } from '@angular/core'
import { ButtonDirective } from '@whoz-oss/design-system'
import { RowDeletionState } from '../../utils/row-deletion-state'

/**
 * Two-step row deletion (Delete, then Confirm / Cancel). It adds the confirmation responsibility only: the look of
 * its buttons is delegated to `dsButton` (`ghost-danger` for Delete and Confirm, `ghost` for Cancel).
 */
@Component({
  selector: 'agentos-row-delete-action',
  imports: [ButtonDirective],
  templateUrl: './row-delete-action.component.html',
  styleUrl: './row-delete-action.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
  host: { class: 'row-delete-action' },
})
export class RowDeleteActionComponent {
  readonly rowKey = input.required<string>()
  readonly rowLabel = input.required<string>()
  readonly state = input.required<RowDeletionState>()
  readonly confirmLabelClass = input<string>('')

  readonly deleteRequested = output<void>()
  readonly deleteConfirmed = output<void>()
  readonly deleteCancelled = output<void>()

  protected readonly isConfirming = computed(() => this.state().confirmingId() === this.rowKey())
  protected readonly isDeleting = computed(() => this.state().deletingId() === this.rowKey())

  protected requestDelete(): void {
    this.deleteRequested.emit()
  }

  protected confirmDelete(): void {
    this.deleteConfirmed.emit()
  }

  protected cancelDelete(): void {
    this.deleteCancelled.emit()
  }
}
