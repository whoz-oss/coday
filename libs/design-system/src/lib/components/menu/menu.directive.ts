import { afterNextRender, DestroyRef, Directive, ElementRef, inject, output } from '@angular/core'

const ITEM_SELECTOR = '[role^="menuitem"]:not([disabled]):not([aria-disabled="true"])'

/**
 * dsMenu — an in-place menu: a list of actions or toggles shown while rendered (the host wraps it in `@if`).
 *
 * Use it where a Material menu cannot be used (the host owns the open state and the position). The host keeps its
 * positioned element, its backdrop and its open state; dsMenu adds `role="menu"`, the look `.ds-menu` and the WAI-ARIA
 * menu keyboard. Name it with `aria-label`. The items are the `[role^="menuitem"]` descendants in DOM order, child
 * components included (`dsMenuItem`); a disabled item is skipped.
 *
 * Keyboard: ArrowDown / ArrowUp move the focus to the next / previous item (wrapping), Home / End to the first / last;
 * Enter and Space are the native click of the item. Escape emits `dismissed` and stops there (an enclosing drawer or
 * dialog does not close); Tab emits `dismissed` and lets the focus move on. No typeahead.
 *
 * Focus: on creation the first item takes the focus. On destruction the focus goes back to the element that had it at
 * creation (the trigger), only if the focus was still in the menu or nowhere (body): a click elsewhere keeps its focus.
 * The focus goes back to the trigger when the trigger had it; a keyboard opening always gives it (a browser that does
 * not focus a button on click, such as Safari, leaves the focus nowhere to go back to, as for `ds-dialog`).
 *
 * @example
 * @if (open()) {
 *   <div dsMenu class="my-menu" aria-label="User menu" (dismissed)="close()">
 *     <button dsMenuItem (click)="openSettings()">Settings</button>
 *     <div dsMenuSeparator></div>
 *     <button dsMenuItem [checked]="showToolCalls()" (click)="toggleToolCalls()">Tool calls</button>
 *   </div>
 * }
 */
@Directive({
  selector: '[dsMenu]',
  host: {
    role: 'menu',
    class: 'ds-menu',
    '(keydown)': 'onKeydown($event)',
  },
})
export class MenuDirective {
  /** Escape or Tab: the host closes the menu (it may ignore it). The event is the keydown. */
  readonly dismissed = output<Event>()

  private readonly host = inject<ElementRef<HTMLElement>>(ElementRef).nativeElement

  constructor() {
    const active = document.activeElement
    const opener = active instanceof HTMLElement && active !== document.body ? active : null

    inject(DestroyRef).onDestroy(() => {
      // Give the focus back only if it is still in the menu or nowhere (its element was removed): a click on another
      // focusable element keeps its focus.
      const current = document.activeElement
      const focusLost = current === null || current === document.body || this.host.contains(current)
      if (opener?.isConnected && focusLost) opener.focus()
    })
    afterNextRender(() => this.items()[0]?.focus())
  }

  protected onKeydown(event: KeyboardEvent): void {
    if (event.ctrlKey || event.metaKey || event.altKey) return

    switch (event.key) {
      case 'Escape':
        event.preventDefault()
        event.stopPropagation()
        this.dismissed.emit(event)
        return
      case 'Tab':
        this.dismissed.emit(event)
        return
      case 'ArrowDown':
        this.move(event, 1)
        return
      case 'ArrowUp':
        this.move(event, -1)
        return
      case 'Home':
        this.moveTo(event, 0)
        return
      case 'End':
        this.moveTo(event, -1)
        return
    }
  }

  private items(): HTMLElement[] {
    return Array.from(this.host.querySelectorAll<HTMLElement>(ITEM_SELECTOR))
  }

  private move(event: KeyboardEvent, step: 1 | -1): void {
    event.preventDefault()
    const items = this.items()
    if (items.length === 0) return
    const index = items.findIndex((item) => item === document.activeElement)
    // From outside the items (the menu itself): ArrowDown goes to the first, ArrowUp to the last.
    const next = index < 0 ? (step === 1 ? 0 : items.length - 1) : (index + step + items.length) % items.length
    items[next]?.focus()
  }

  private moveTo(event: KeyboardEvent, position: 0 | -1): void {
    event.preventDefault()
    const items = this.items()
    items[position === 0 ? 0 : items.length - 1]?.focus()
  }
}
