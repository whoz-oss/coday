import { computed, Directive, ElementRef, inject, input } from '@angular/core'

export type IconButtonVariant = 'default' | 'primary' | 'danger' | 'neutral' | 'filled' | 'outlined'
/** `sm`: 32 px, `md`: 40 px on desktop; both are at least 44 px with a coarse pointer. */
export type IconButtonSize = 'sm' | 'md'
export type IconButtonShape = 'square' | 'round'

/**
 * dsIconButton — the icon button: the one reference implementation of a button that carries only a glyph.
 *
 * A directive on a native `<button>` (or `<a>`), so `matMenuTriggerFor`, `type="submit"`, `disabled`, focus
 * restoration and `click` keep their native behaviour. The glyph is the content of the element (`<mat-icon>`, a
 * `.material-symbols-outlined` span or an inline `<svg>`, `aria-hidden="true"`). The look is the global
 * `.ds-icon-button` of styles/_primitives.scss; `ds-icon-button` is its thin component wrapper.
 *
 * Interface
 * - `label` (required): the accessible name, bound as `aria-label` and `title`.
 * - `variant`: `default` (quiet), `primary` (accent), `danger`, `neutral` and `filled` (composer toolbar: tinted /
 *   accent fill), `outlined` (shell chrome: divider border).
 * - `size`: `sm` (32 px) or `md` (40 px, default); both grow to 44 px with `(pointer: coarse)`. Layouts that need
 *   another size set `--ds-icon-button-size` / `--ds-icon-button-icon-size` on the element or its class (no other size
 *   exists: there is no compact variant).
 * - `shape`: `square` (default) or `round`.
 * - `pressed`: `null` (default, not a toggle), `true` / `false` for a toggle such as a favourite
 *   (`aria-pressed` + the pressed look).
 * - `type`: `button` (default) or `submit`; bound on a `<button>` only.
 *
 * @example
 * <button dsIconButton variant="danger" size="sm" label="Remove row" (click)="remove()">
 *   <mat-icon aria-hidden="true">close</mat-icon>
 * </button>
 */
@Directive({
  selector: 'button[dsIconButton], a[dsIconButton]',
  host: {
    '[class]': 'hostClass()',
    '[attr.aria-label]': 'label()',
    '[attr.title]': 'label()',
    '[attr.aria-pressed]': 'ariaPressed()',
    '[attr.type]': 'typeAttribute()',
  },
})
export class IconButtonDirective {
  readonly label = input.required<string>()
  readonly variant = input<IconButtonVariant>('default')
  readonly size = input<IconButtonSize>('md')
  readonly shape = input<IconButtonShape>('square')
  readonly pressed = input<boolean | null>(null)
  readonly type = input<'button' | 'submit'>('button')

  private readonly isNativeButton = inject<ElementRef<HTMLElement>>(ElementRef).nativeElement.tagName === 'BUTTON'

  protected readonly hostClass = computed(
    () =>
      `ds-icon-button ds-icon-button--${this.variant()} ds-icon-button--${this.size()} ds-icon-button--${this.shape()}` +
      (this.pressed() ? ' ds-icon-button--pressed' : '')
  )
  protected readonly ariaPressed = computed(() => {
    const pressed = this.pressed()
    return pressed === null ? null : String(pressed)
  })
  protected readonly typeAttribute = computed(() => (this.isNativeButton ? this.type() : null))
}
