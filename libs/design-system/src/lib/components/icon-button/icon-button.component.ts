import { ChangeDetectionStrategy, Component, EventEmitter, Input, Output } from '@angular/core'
import { MatIcon } from '@angular/material/icon'
import { IconButtonDirective, IconButtonShape, IconButtonSize, IconButtonVariant } from './icon-button.directive'

/**
 * ds-icon-button — the component wrapper of the `dsIconButton` directive (the reference implementation of the icon
 * button, see icon-button.directive.ts). It only renders `<button dsIconButton>` + `<mat-icon>`: the look is the global
 * `.ds-icon-button` of styles/_primitives.scss.
 *
 * Use the directive directly on a native `<button>` when the button needs `matMenuTriggerFor`, `type="submit"`, a raw
 * `<svg>` glyph or a focus the host must own: the host of this component is not focusable.
 * Contextual animations (pulse, gradient shift...) remain the host's responsibility.
 *
 * Inputs: `icon` and `title` (the accessible name, required in practice), `disabled`, `variant`, `size` (`sm` 32 px,
 * `md` 40 px; both 44 px on a coarse pointer), `shape` (`square` / `round`: the composer toolbar is round), `pressed`
 * (toggle such as a favourite: `null` = not a toggle), `inputTrack`, `iconFilled`. Output: `action`.
 *
 * CSS contract: relies on the tokens consumed by styles/_primitives.scss (--color-accent, --color-error,
 * --color-text-secondary, --color-state-hover, --color-focus-ring, --opacity-disabled).
 *
 * @example
 * <ds-icon-button icon="send" variant="primary" title="Send" (action)="send()" />
 * <ds-icon-button icon="attach_file" variant="neutral" shape="round" title="Attach files" (action)="attach()" />
 * <ds-icon-button icon="star" size="sm" [pressed]="favorite" [iconFilled]="favorite" title="Favorite" (action)="toggle()" />
 */
@Component({
  selector: 'ds-icon-button',
  imports: [IconButtonDirective, MatIcon],
  templateUrl: './icon-button.component.html',
  changeDetection: ChangeDetectionStrategy.Eager,
  styleUrl: './icon-button.component.scss',
  host: { '[class.ds-icon-button--round]': "shape === 'round'" },
})
export class IconButtonComponent {
  @Input({ required: true }) icon!: string
  /** Accessible name and tooltip of the button. */
  @Input({ required: true }) title!: string
  @Input() disabled: boolean = false
  @Input() variant: IconButtonVariant = 'default'
  @Input() size: IconButtonSize = 'md'
  @Input() shape: IconButtonShape = 'square'
  /** `null`: not a toggle; `true` / `false`: a toggle button (aria-pressed). */
  @Input() pressed: boolean | null = null
  /** Optional automation identifier forwarded to the native button. */
  @Input() inputTrack: string | null = null
  /** Fills the glyph (FILL axis), for an icon whose filled form is a state, such as a favourite. */
  @Input() iconFilled = false

  @Output() action = new EventEmitter<void>()
}
