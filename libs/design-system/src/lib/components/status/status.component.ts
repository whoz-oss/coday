import { booleanAttribute, ChangeDetectionStrategy, Component, input } from '@angular/core'
import { MatIconModule } from '@angular/material/icon'

/** The state families of the design system. A consumer maps its own statuses onto them (never the other way round). */
export type DsStatusTone = 'running' | 'waiting' | 'blocked' | 'failed' | 'success' | 'paused' | 'neutral'

/**
 * ds-status — a status pill: a tone, an optional icon and a label.
 *
 * The label is the projected content and is mandatory: it is what makes the status readable without colour. The icon
 * is decorative (aria-hidden). `spin` turns the icon (only for an activity in progress; stopped under
 * prefers-reduced-motion).
 *
 * The component knows tones only, never a business status: each consumer keeps its own typed
 * `Record<BusinessStatus, DsStatusTone>` table. Use `ds-tag` for a kind (scope, source, category), not a state.
 *
 * <ds-status tone="running" icon="progress_activity" spin>Running</ds-status>
 */
@Component({
  selector: 'ds-status',
  imports: [MatIconModule],
  templateUrl: './status.component.html',
  styleUrl: './status.component.scss',
  host: {
    '[class]': "'ds-status ds-status--' + tone() + (size() === 'sm' ? ' ds-status--sm' : '')",
  },
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class StatusComponent {
  readonly tone = input.required<DsStatusTone>()
  /** Ligature of the icon font, decorative. */
  readonly icon = input<string>()
  readonly spin = input(false, { transform: booleanAttribute })
  readonly size = input<'md' | 'sm'>('md')
}
