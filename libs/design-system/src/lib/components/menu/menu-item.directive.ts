import { computed, Directive, ElementRef, inject, input } from '@angular/core'

/**
 * dsMenuItem — an item of a dsMenu, on a native `<button>` (or `<a>`): an action (`menuitem`), or a toggle when
 * `checked` is set (`menuitemcheckbox` + `aria-checked`). Out of the Tab order (`tabindex="-1"`): dsMenu moves the focus.
 * The glyph is a child (`svg`, `.material-symbols-outlined`, `mat-icon`) with `aria-hidden="true"`; a trailing state text
 * ("On") is `<span class="ds-menu-item__meta">`.
 *
 * @example
 * <button dsMenuItem (click)="openSettings()">Settings</button>
 * <button dsMenuItem [checked]="showToolCalls()" (click)="toggle()">Tool calls <span class="ds-menu-item__meta">On</span></button>
 */
@Directive({
  selector: 'button[dsMenuItem], a[dsMenuItem]',
  host: {
    class: 'ds-menu-item',
    tabindex: '-1',
    '[attr.role]': 'role()',
    '[attr.aria-checked]': 'checked() === null ? null : checked()',
    '[attr.type]': 'typeAttribute()',
  },
})
export class MenuItemDirective {
  /** null: an action. true / false: a toggle, and its state. */
  readonly checked = input<boolean | null>(null)

  private readonly isNativeButton = inject<ElementRef<HTMLElement>>(ElementRef).nativeElement.tagName === 'BUTTON'

  protected readonly role = computed(() => (this.checked() === null ? 'menuitem' : 'menuitemcheckbox'))
  protected readonly typeAttribute = computed(() => (this.isNativeButton ? 'button' : null))
}
