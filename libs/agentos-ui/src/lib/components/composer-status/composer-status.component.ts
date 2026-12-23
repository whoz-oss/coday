import { ChangeDetectionStrategy, Component, input, output } from '@angular/core'
import { ButtonDirective } from '@whoz-oss/design-system'
import { AgentActivityComponent } from '../agent-activity/agent-activity.component'
import { ComposerStatus } from './composer-status.utils'

/**
 * ComposerStatusComponent — the single status line above a composer: one state (error, warning, recording, `@all`
 * broadcast, agent activity, hand raised, guest) and one hint (the keys that apply).
 *
 * Presentational: the host computes the status with `resolveComposerStatus` and renders this component only when the
 * status is not null, so that an empty line takes no height.
 *
 * The state is never cut before the hint: the hint ellipsizes first, then disappears.
 *
 * Usage:
 *   @if (composerStatus(); as status) {
 *     <agentos-composer-status [status]="status" (retry)="onSendClick()" />
 *   }
 */
@Component({
  selector: 'agentos-composer-status',
  imports: [AgentActivityComponent, ButtonDirective],
  templateUrl: './composer-status.component.html',
  styleUrl: './composer-status.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ComposerStatusComponent {
  readonly status = input.required<ComposerStatus>()

  /** The user asked to resubmit the failed send. */
  readonly retry = output<void>()

  protected readonly stateIcons = {
    error: 'warning',
    warning: 'warning',
    info: 'info',
    broadcast: 'campaign',
    hand: 'pan_tool',
    guest: 'person',
  } as const
}
