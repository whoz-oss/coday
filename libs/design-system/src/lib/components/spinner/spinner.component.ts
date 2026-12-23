import { booleanAttribute, ChangeDetectionStrategy, Component, input } from '@angular/core'

export type SpinnerSize = 'sm' | 'md' | 'lg'

/**
 * ds-spinner — a loading indicator.
 *
 * By default it is a polite live region whose accessible name is `label`. `showLabel` also prints the label next to the
 * circle (it is then the visible text, no aria-label). `decorative` is for a spinner placed in an element that already
 * announces or names the loading (a status line, an aria-hidden icon slot): no role, hidden from assistive technology.
 * Under prefers-reduced-motion it turns slowly instead of stopping: the loading must stay visible.
 *
 * CSS contract: --color-divider, --color-accent, --color-text-secondary
 *
 * @example
 * <ds-spinner size="lg" showLabel label="Loading definitions…" />
 */
@Component({
  selector: 'ds-spinner',
  standalone: true,
  templateUrl: './spinner.component.html',
  styleUrl: './spinner.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class SpinnerComponent {
  /** Visual size of the spinner. */
  readonly size = input<SpinnerSize>('md')

  /** Accessible name (or visible text with `showLabel`). */
  readonly label = input<string>('Loading')

  /** Prints the label next to the circle. */
  readonly showLabel = input(false, { transform: booleanAttribute })

  /** For a spinner inside an element that already announces or names the loading: no role, hidden. */
  readonly decorative = input(false, { transform: booleanAttribute })
}
