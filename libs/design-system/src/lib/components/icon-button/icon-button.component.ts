import { Component, EventEmitter, Input, Output, ChangeDetectionStrategy } from '@angular/core'
import { MatIconButton } from '@angular/material/button'
import { MatIcon } from '@angular/material/icon'

export type IconButtonVariant = 'default' | 'primary' | 'danger' | 'neutral' | 'filled'

/**
 * WhozIconButton — a rounded Material icon button with variant support.
 *
 * Encapsulates mat-icon-button + mat-icon with design-system styling.
 * Contextual animations (pulse, gradient shift...) remain the host's responsibility.
 *
 * The `neutral` and `filled` variants are the composer toolbar controls: round, fixed size (36px, 40px on a
 * coarse pointer), no hover scale. `neutral` is a quiet tinted button, `filled` is the single
 * accent-filled primary action of a toolbar. Every variant renders its icon with the app icon font (the `mat-icon`
 * default font set, see `provideDsIcons`).
 *
 * CSS contract: relies on --color-primary, --color-error, --color-text-secondary,
 * --color-text-inverse, --color-bg-hover from the host theme.
 *
 * @example
 * <whoz-icon-button icon="send" variant="primary" title="Send" (action)="send()" />
 * <whoz-icon-button icon="stop" variant="danger" title="Stop" (action)="stop()" />
 * <whoz-icon-button icon="mic" [disabled]="isRecording" (action)="toggle()" />
 * <ds-icon-button icon="attach_file" variant="neutral" title="Attach files" (action)="attach()" />
 * <ds-icon-button icon="arrow_upward" variant="filled" title="Send" (action)="send()" />
 */
@Component({
  selector: 'ds-icon-button',
  imports: [MatIconButton, MatIcon],
  templateUrl: './icon-button.component.html',
  changeDetection: ChangeDetectionStrategy.Eager,
  styleUrl: './icon-button.component.scss',
  host: { '[class.ds-icon-button--round]': 'isRound' },
})
export class IconButtonComponent {
  @Input({ required: true }) icon!: string
  @Input() title: string = ''
  @Input() disabled: boolean = false
  @Input() variant: IconButtonVariant = 'default'
  /** Optional automation identifier forwarded to the native button. */
  @Input() inputTrack: string | null = null
  /** Fills the glyph (FILL axis), for an icon whose filled form is a state, such as a favourite. */
  @Input() iconFilled = false

  @Output() action = new EventEmitter<void>()

  get isRound(): boolean {
    return this.variant === 'neutral' || this.variant === 'filled'
  }

  protected onClick(): void {
    // Guard needed: Angular Material's mat-icon-button emits click events even
    // when the native disabled attribute is set. The [disabled] binding disables
    // the visual state but does not prevent the event from bubbling.
    if (!this.disabled) {
      this.action.emit()
    }
  }
}
