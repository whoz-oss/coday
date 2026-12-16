import { ChangeDetectionStrategy, Component, input, output } from '@angular/core'
import { IconButtonComponent } from '@whoz-oss/design-system'

export type ComposerPrimaryAction = 'send' | 'stop'
export type ComposerMicControl = 'record' | 'cancel'

/**
 * ComposerToolbarComponent — the single row under a composer field: the controls of the host on the left (projected),
 * then the mic and the primary action on the right.
 *
 * The row never wraps. There is ONE primary button: its icon and title switch between Send and Stop, so both share
 * position, size and colour. A host that can do both at once also gets a quiet Stop before it ([stoppable]).
 *
 * Usage:
 *   <agentos-composer-toolbar primary="send" primaryTitle="Send" (primaryAction)="send()">
 *     <ds-icon-button icon="attach_file" variant="neutral" title="Attach files" />
 *   </agentos-composer-toolbar>
 */
@Component({
  selector: 'agentos-composer-toolbar',
  imports: [IconButtonComponent],
  templateUrl: './composer-toolbar.component.html',
  styleUrl: './composer-toolbar.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ComposerToolbarComponent {
  /** What the primary button does: send the message or stop the running agent. */
  readonly primary = input.required<ComposerPrimaryAction>()
  /** Disables the primary button when it sends. Stop is never disabled. */
  readonly primaryDisabled = input(false)
  readonly primaryTitle = input.required<string>()
  /** The mic control: record, cancel the recording in progress, or absent. */
  readonly mic = input<ComposerMicControl | null>(null)
  readonly micDisabled = input(false)

  /** Shows Stop next to a primary Send. */
  readonly stoppable = input(false)

  readonly primaryAction = output<void>()
  readonly micAction = output<void>()
  readonly stopAction = output<void>()
}
