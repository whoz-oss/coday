import { computed, Directive, ElementRef, inject, input } from '@angular/core'

export type ButtonVariant = 'primary' | 'secondary' | 'danger' | 'danger-solid' | 'ghost' | 'ghost-danger'
export type ButtonSize = 'md' | 'lg'

/**
 * dsButton — the text button: the one reference implementation of a button that carries a label.
 *
 * A directive on a native `<button>` (or `<a>`), so type="submit", disabled, click, routerLink, mat-dialog-close and
 * matMenuTriggerFor keep their native behaviour and nothing is re-emitted. The look is the global `.ds-button` of
 * styles/_primitives.scss. An icon-only button is NOT a dsButton: it is a `dsIconButton` (accessible name required).
 *
 * Interface
 * - `variant`: `primary` (accent fill), `secondary` (outline, default), `danger` (outlined destructive),
 *   `danger-solid` (filled destructive confirm), `ghost` (text action: back links, "Add…", row Edit),
 *   `ghost-danger` (text destructive: row Delete / Confirm).
 * - `size`: `md` (default) or `lg` (the Welcome "Start" button).
 * - `loading`: `aria-busy` + a spinner. The consumer still binds `[disabled]` when the action must not be repeated.
 * - `type`: `button` (default), `submit` or `reset`; bound on a `<button>` only, never on an `<a>`.
 *
 * Target size: at least 32 px high on desktop, 44 px with a coarse pointer or below 760 px (strategy/ux.md).
 *
 * @example
 * <button dsButton variant="primary" type="submit" [disabled]="form.invalid">Save</button>
 * <button dsButton variant="danger-solid" [loading]="deleting()" (click)="remove()">Delete</button>
 */
@Directive({
  selector: 'button[dsButton], a[dsButton]',
  host: {
    '[class]': 'hostClass()',
    '[attr.aria-busy]': 'loading() ? "true" : null',
    '[attr.type]': 'typeAttribute()',
  },
})
export class ButtonDirective {
  readonly variant = input<ButtonVariant>('secondary')
  readonly size = input<ButtonSize>('md')
  readonly loading = input(false)
  readonly type = input<'button' | 'submit' | 'reset'>('button')

  private readonly isNativeButton = inject<ElementRef<HTMLElement>>(ElementRef).nativeElement.tagName === 'BUTTON'

  protected readonly hostClass = computed(
    () =>
      `ds-button ds-button--${this.variant()} ds-button--${this.size()}` + (this.loading() ? ' ds-button--loading' : '')
  )
  protected readonly typeAttribute = computed(() => (this.isNativeButton ? this.type() : null))
}
