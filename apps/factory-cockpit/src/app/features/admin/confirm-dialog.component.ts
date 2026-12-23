import { ChangeDetectionStrategy, Component, inject } from '@angular/core'
import { MAT_DIALOG_DATA, MatDialogModule } from '@angular/material/dialog'
import { ButtonDirective } from '@whoz-oss/design-system'

/** Data passed to {@link ConfirmDialogComponent}. */
export interface ConfirmDialogData {
  title: string
  message: string
  /** Optional precise identity (artifact id, `type@version`, …) shown as code. */
  detail?: string
  confirmLabel?: string
  /** Applies the destructive styling to the confirm button. */
  destructive?: boolean
}

/**
 * Small confirmation modal used before destructive admin commands. Resolves
 * `true` on confirm and `false` on cancel/dismiss, so a destructive command is
 * never sent without an explicit confirmation.
 *
 * Material dialog; sizes `dsDialogSize`, actions per the Dialogs contract (dismiss secondary, main primary or danger-solid).
 */
@Component({
  selector: 'sf-confirm-dialog',
  imports: [ButtonDirective, MatDialogModule],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <h2 mat-dialog-title>{{ data.title }}</h2>
    <mat-dialog-content>
      <p>{{ data.message }}</p>
      @if (data.detail) {
        <code class="sf-mono dialog-detail">{{ data.detail }}</code>
      }
    </mat-dialog-content>
    <mat-dialog-actions align="end">
      <button dsButton [mat-dialog-close]="false">Cancel</button>
      <button dsButton [variant]="data.destructive ? 'danger-solid' : 'primary'" [mat-dialog-close]="true">
        {{ data.confirmLabel ?? 'Confirm' }}
      </button>
    </mat-dialog-actions>
  `,
  styles: `
    .dialog-detail {
      display: inline-block;
      margin-top: 10px;
      padding: 4px 8px;
      border-radius: var(--radius-sm, 0);
      background: var(--color-surface-muted);
      color: var(--color-accent-700);
    }
  `,
})
export class ConfirmDialogComponent {
  protected readonly data = inject<ConfirmDialogData>(MAT_DIALOG_DATA)
}
