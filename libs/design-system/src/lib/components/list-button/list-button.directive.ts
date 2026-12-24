import { computed, Directive, ElementRef, inject, input } from '@angular/core'

/**
 * dsListButton — a full-width row button of a list in a popover or a sheet: an action or a choice that is NOT a
 * menuitem (it sits next to other controls, or in a modal sheet). Same geometry and type as a dsMenuItem (36 px,
 * 44 px with a coarse pointer, 14 px), in the Tab order. `current` marks the entry in use (`aria-current="true"`, the
 * selected tint). Children: a leading glyph (`aria-hidden`), `.ds-list-button__label` (the text, ellipsised, takes the
 * room), `.ds-list-button__hint` (a trailing dimmed text).
 *
 * @example
 * <button dsListButton [current]="ns.id === selectedId()" (click)="open(ns)">
 *   <span class="ds-list-button__label">{{ ns.name }}</span>
 *   <span class="ds-list-button__hint">{{ ns.hint }}</span>
 * </button>
 */
@Directive({
  selector: 'button[dsListButton], a[dsListButton]',
  host: {
    class: 'ds-list-button',
    '[class.ds-list-button--current]': 'current()',
    '[attr.aria-current]': "current() ? 'true' : null",
    '[attr.type]': 'typeAttribute()',
  },
})
export class ListButtonDirective {
  /** The entry in use: the selected tint and `aria-current="true"`. */
  readonly current = input(false)

  private readonly isNativeButton = inject<ElementRef<HTMLElement>>(ElementRef).nativeElement.tagName === 'BUTTON'

  protected readonly typeAttribute = computed(() => (this.isNativeButton ? 'button' : null))
}
