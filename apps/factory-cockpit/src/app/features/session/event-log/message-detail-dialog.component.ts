import { ChangeDetectionStrategy, Component, inject } from '@angular/core'
import { MAT_DIALOG_DATA, MatDialogModule } from '@angular/material/dialog'
import { ButtonDirective } from '@whoz-oss/design-system'

export interface MessageDetailDialogData {
  actorLabel?: string
  time: string
  messageText: string
}

/** Material dialog; sizes `dsDialogSize`, actions per the Dialogs contract. */
@Component({
  selector: 'sf-message-detail-dialog',
  imports: [ButtonDirective, MatDialogModule],
  template: `
    <h2 mat-dialog-title>Agent message</h2>
    <mat-dialog-content>
      <p class="message-meta">
        @if (data.actorLabel) {
          <span>{{ data.actorLabel }}</span>
        }
        <time>{{ data.time }}</time>
      </p>
      @if (data.messageText) {
        <pre class="message-body">{{ data.messageText }}</pre>
      } @else {
        <p class="message-empty">No textual message content is available for this event.</p>
      }
    </mat-dialog-content>
    <mat-dialog-actions align="end">
      <button dsButton mat-dialog-close>Close</button>
    </mat-dialog-actions>
  `,
  styles: `
    .message-meta {
      display: flex;
      gap: 12px;
      margin: 0 0 16px;
      color: var(--color-text-secondary);
      font-family: var(--font-heading);
      font-size: 12px;
    }
    .message-body {
      margin: 0;
      color: var(--color-text);
      font-family: var(--font-heading);
      font-size: 13px;
      line-height: 1.55;
      white-space: pre-wrap;
      overflow-wrap: anywhere;
    }
    .message-empty {
      color: var(--color-text-secondary);
      font-style: italic;
    }
  `,
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class MessageDetailDialogComponent {
  protected readonly data = inject<MessageDetailDialogData>(MAT_DIALOG_DATA)
}
