import { booleanAttribute, ChangeDetectionStrategy, Component, input } from '@angular/core'
import { MatIcon } from '@angular/material/icon'

/**
 * DsEmptyState — the place of a list or a panel that has nothing to show, or whose content could not be loaded.
 *
 * `heading` is the main message (renamed from `title`, which also printed a native tooltip on the host), `hint` the next
 * step, `icon` a decorative ligature. `tone="error"` is for a failed load in place of the content: it is announced as
 * an alert and its heading uses the error text. `compact` is for a panel or a card (less padding, smaller icon).
 * Actions (Retry, Download instead…) are projected content.
 *
 * CSS contract: --color-text, --color-text-secondary, --color-error, --color-error-strong
 *
 * @example
 * <ds-empty-state icon="inbox" heading="No configurations yet" hint="Create one to get started.">
 *   <button dsButton variant="primary" (click)="create()">New configuration</button>
 * </ds-empty-state>
 */
@Component({
  selector: 'ds-empty-state',
  standalone: true,
  imports: [MatIcon],
  templateUrl: './empty-state.component.html',
  styleUrl: './empty-state.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class EmptyStateComponent {
  /** Optional Material icon name rendered above the heading. */
  readonly icon = input<string>()

  /** Primary message describing the empty state. */
  readonly heading = input<string>('')

  /** Optional secondary text giving more context or next steps. */
  readonly hint = input<string>()

  /** `error` for a failed load in place of the content (announced as an alert). */
  readonly tone = input<'neutral' | 'error'>('neutral')

  /** Less padding and a smaller icon, for a panel or a card. */
  readonly compact = input(false, { transform: booleanAttribute })
}
