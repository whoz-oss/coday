import { DestroyRef, Directive, ElementRef, inject, output } from '@angular/core'

/**
 * dsPopover — an in-place, non-modal popover: a floating surface shown while rendered (the host wraps it in `@if`),
 * holding controls that a menu or a listbox cannot hold (a search field, several buttons per row).
 *
 * The host keeps its positioned element, its backdrop and its open state; dsPopover adds `role="dialog"` (name it with
 * `aria-label`), the look `.ds-popover` (the menu surface) and Escape. The content keeps the native Tab order and
 * decides the initial focus (the namespace menu focuses its filter). The trigger says `aria-haspopup="dialog"` and
 * `aria-expanded`.
 *
 * Escape (anywhere inside) emits `dismissed` and stops there: an enclosing drawer stays open. On destruction the focus
 * goes back to the element that had it at creation (the trigger) when the focus was in the popover or nowhere (body);
 * a click elsewhere keeps its focus. Same opener rule as dsMenu.
 *
 * @example
 * @if (open()) {
 *   <div dsPopover class="my-popover" aria-label="Namespaces" (dismissed)="close()">
 *     <input dsControl aria-label="Filter" />
 *     <ul><li><button dsListButton (click)="pick()">One</button></li></ul>
 *   </div>
 * }
 */
@Directive({
  selector: '[dsPopover]',
  host: {
    role: 'dialog',
    class: 'ds-popover',
    '(keydown)': 'onKeydown($event)',
  },
})
export class PopoverDirective {
  /** Escape: the host closes the popover. The event is the keydown. */
  readonly dismissed = output<Event>()

  private readonly host = inject<ElementRef<HTMLElement>>(ElementRef).nativeElement

  constructor() {
    const active = document.activeElement
    const opener = active instanceof HTMLElement && active !== document.body ? active : null

    inject(DestroyRef).onDestroy(() => {
      // Give the focus back only if it is still in the popover or nowhere (its element was removed): a click on another
      // focusable element keeps its focus.
      const current = document.activeElement
      const focusLost = current === null || current === document.body || this.host.contains(current)
      if (opener?.isConnected && focusLost) opener.focus()
    })
  }

  protected onKeydown(event: KeyboardEvent): void {
    if (event.key !== 'Escape' || event.ctrlKey || event.metaKey || event.altKey) return
    event.preventDefault()
    event.stopPropagation()
    this.dismissed.emit(event)
  }
}
